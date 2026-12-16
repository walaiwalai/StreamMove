package com.sh.engine.processor.checker;

import com.sh.config.exception.ErrorEnum;
import com.sh.config.exception.StreamerRecordException;
import com.sh.config.model.config.StreamerConfig;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.apache.commons.lang3.reflect.FieldUtils;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

public class StreamrecorderIOLoginManagerTest {
    private static final String DOMAIN = "streamrecorder.io";
    private static final String ORIGINAL = "session=original";
    private static final String FRESH = "session=fresh";
    private static final int ROOMS = 8;
    private static final Request REQUEST = new Request.Builder().url("https://streamrecorder.io/").build();

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final StreamrecorderIOLoginManager manager = spy(new StreamrecorderIOLoginManager());
    private Path cookies;
    private final AtomicInteger requests = new AtomicInteger();

    @Before
    public void setUp() throws Exception {
        FieldUtils.writeField(manager, "accountSavePath", folder.getRoot().getAbsolutePath(), true);
        cookies = folder.getRoot().toPath().resolve("streamrecorder-io-cookies.txt");
        Files.write(cookies, ORIGINAL.getBytes(StandardCharsets.UTF_8));
        stubSuccessfulLogin();
    }

    private void stubSuccessfulLogin() {
        doAnswer(invocation -> {
            manager.getCookieJar().loadCookiesFromString(FRESH, DOMAIN);
            return null;
        }).when(manager).doLogin();
    }

    @Test
    public void timeoutPreservesSessionAndNextRoomCanFetchRecordings() throws Exception {
        SocketTimeoutException timeout = new SocketTimeoutException("timeout");
        intercept(request -> {
            assertEquals(ORIGINAL, request.request().header("Cookie"));
            if (requests.get() == 1) {
                throw timeout;
            }
            return response(request.request(), 200, "{\"data\":[]}");
        });
        StreamrecorderIOChecker checker = new StreamrecorderIOChecker();
        FieldUtils.writeField(checker, "loginManager", manager, true);
        StreamerConfig room = new StreamerConfig();
        room.setRoomUrl("https://streamrecorder.io/123");
        try {
            checker.getStreamRecorder(room);
            fail("Expected timeout");
        } catch (StreamerRecordException e) {
            assertEquals(ErrorEnum.HTTP_REQUEST_ERROR, e.getErrorEnum());
            assertSame(timeout, e.getCause());
        }
        assertArrayEquals(ORIGINAL.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(cookies));
        assertNull(checker.getStreamRecorder(room));
        assertEquals(2, requests.get());
        verify(manager, never()).doLogin();
    }

    @Test
    public void accessRestrictionsAndServerErrorsDoNotInvalidateCookies() throws Exception {
        for (int status : new int[]{403, 429, 500, 503}) {
            intercept(chain -> response(chain.request(), status, "<html>Access denied</html>"));
            assertTrue(expectFailure().getMessage().contains("HTTP " + status));
        }
        assertEquals(4, requests.get());
        assertEquals(ORIGINAL, manager.getCookieJar().getCookieString(DOMAIN));
        assertArrayEquals(ORIGINAL.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(cookies));
        verify(manager, never()).doLogin();
    }

    @Test
    public void explicitNotAuthenticatedRefreshesOnlyOnceEvenIfRetryIsRejected() throws Exception {
        intercept(chain -> {
            assertEquals(requests.get() == 1 ? ORIGINAL : FRESH, chain.request().header("Cookie"));
            return response(chain.request(), 403, "{\"detail\":\"Not authenticated\"}");
        });
        assertTrue(expectFailure().getMessage().contains("HTTP 403"));
        verify(manager).doLogin();
        assertEquals(2, requests.get());
    }

    @Test
    public void onlyOneThreadLogsInWhenCookiesExpireConcurrently() throws Exception {
        runConcurrentChecks(false);
        verify(manager).doLogin();
        assertEquals(ROOMS * 2, requests.get());
    }

    @Test
    public void failedRefreshBlocksEmptyRetriesAndAllowsLoginAfterCooldown() throws Exception {
        doThrow(new StreamerRecordException(ErrorEnum.HTTP_REQUEST_ERROR, "Login timed out"))
                .when(manager).doLogin();
        runConcurrentChecks(true);
        assertFalse(Files.exists(cookies));
        assertEquals(ErrorEnum.PROCESS_LATER, expectFailure().getErrorEnum());
        verify(manager).doLogin();
        assertEquals(ROOMS, requests.get());

        FieldUtils.writeField(manager, "loginRetryAtMillis", System.currentTimeMillis() - 1, true);
        stubSuccessfulLogin();
        assertEquals("ok", manager.executeWithCookies(REQUEST));
        verify(manager, times(2)).doLogin();
        assertEquals(ROOMS + 1, requests.get());
    }

    @Test
    public void loginPageTimeoutClearsPartialSessionAndStartsCooldown() throws Exception {
        Files.delete(cookies);
        SocketTimeoutException timeout = new SocketTimeoutException("timeout");
        OkHttpClient loginClient = new OkHttpClient.Builder().addInterceptor(chain -> {
            assertEquals("GET", chain.request().method());
            assertEquals("/login", chain.request().url().encodedPath());
            manager.getCookieJar().loadCookiesFromString("session=partial", DOMAIN);
            throw timeout;
        }).build();
        FieldUtils.writeField(manager, "client", loginClient, true);
        doCallRealMethod().when(manager).doLogin();
        intercept(chain -> { throw new AssertionError("Unexpected recordings request"); });

        long before = System.currentTimeMillis();
        assertSame(timeout, expectFailure().getCause());
        long retryAt = (long) FieldUtils.readField(manager, "loginRetryAtMillis", true);
        assertTrue(retryAt >= before + TimeUnit.MINUTES.toMillis(1));
        assertTrue(retryAt <= System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(1));
        assertTrue(manager.getCookieJar().getCookiesByDomain(DOMAIN).isEmpty());
        assertEquals(ErrorEnum.PROCESS_LATER, expectFailure().getErrorEnum());
        verify(manager).doLogin();
        assertEquals(0, requests.get());
    }

    @Test
    public void invalidCookieFileRequiresLoginBeforeFirstRequest() throws Exception {
        Files.write(cookies, "invalid-cookie".getBytes(StandardCharsets.UTF_8));
        intercept(chain -> {
            assertEquals(FRESH, chain.request().header("Cookie"));
            return response(chain.request(), 200, "ok");
        });
        assertEquals("ok", manager.executeWithCookies(REQUEST));
        assertEquals(1, requests.get());
        verify(manager).doLogin();
    }

    @Test
    public void missingCookiesAfterLoginAreNeverSentToRecordings() throws Exception {
        Files.delete(cookies);
        doNothing().when(manager).doLogin();
        intercept(chain -> { throw new AssertionError("Request without cookies"); });
        assertEquals(ErrorEnum.HTTP_REQUEST_ERROR, expectFailure().getErrorEnum());
        assertEquals(ErrorEnum.PROCESS_LATER, expectFailure().getErrorEnum());
        verify(manager).doLogin();
        assertEquals(0, requests.get());
    }

    /** 所有房间先拿到相同快照，再同时收到 401，保证覆盖等待刷新结果的线程。 */
    private void runConcurrentChecks(boolean loginFails) throws Exception {
        CountDownLatch initialRequests = new CountDownLatch(ROOMS);
        intercept(chain -> {
            String cookie = chain.request().header("Cookie");
            if (ORIGINAL.equals(cookie)) {
                initialRequests.countDown();
                awaitRequests(initialRequests);
                return response(chain.request(), 401, "");
            }
            assertEquals(FRESH, cookie);
            return response(chain.request(), 200, "ok");
        });
        ThreadPoolExecutor executor = new ThreadPoolExecutor(ROOMS, ROOMS, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(ROOMS), task -> new Thread(task, "test-streamrecorder-room"),
                new ThreadPoolExecutor.AbortPolicy());
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < ROOMS; i++) {
                futures.add(executor.submit(() -> manager.executeWithCookies(REQUEST)));
            }
            int failedLogins = 0;
            for (Future<String> future : futures) {
                if (loginFails) {
                    failedLogins += countLoginFailure(future);
                } else {
                    assertEquals("ok", future.get(5, TimeUnit.SECONDS));
                }
            }
            assertEquals(loginFails ? 1 : 0, failedLogins);
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static int countLoginFailure(Future<String> future) throws Exception {
        try {
            throw new AssertionError("Unexpected result " + future.get(5, TimeUnit.SECONDS));
        } catch (ExecutionException e) {
            assertTrue(e.getCause() instanceof StreamerRecordException);
            ErrorEnum error = ((StreamerRecordException) e.getCause()).getErrorEnum();
            if (error == ErrorEnum.HTTP_REQUEST_ERROR) {
                return 1;
            }
            assertEquals(ErrorEnum.PROCESS_LATER, error);
            return 0;
        }
    }

    private static void awaitRequests(CountDownLatch initialRequests) throws IOException {
        try {
            assertTrue(initialRequests.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    private StreamerRecordException expectFailure() {
        try {
            throw new AssertionError("Unexpected result " + manager.executeWithCookies(REQUEST));
        } catch (StreamerRecordException e) {
            return e;
        }
    }

    private void intercept(Interceptor interceptor) throws Exception {
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            requests.incrementAndGet();
            return interceptor.intercept(chain);
        }).build();
        FieldUtils.writeField(manager, "recordingsClient", client, true);
    }

    private static Response response(Request request, int status, String body) {
        return new Response.Builder().request(request).protocol(Protocol.HTTP_2).code(status)
                .message("").body(ResponseBody.create(body, null)).build();
    }
}
