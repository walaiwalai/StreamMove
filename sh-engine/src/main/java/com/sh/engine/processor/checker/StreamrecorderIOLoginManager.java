package com.sh.engine.processor.checker;

import com.alibaba.fastjson.JSON;
import com.sh.common.exception.ErrorCode;
import com.sh.common.exception.StreamMoveException;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Cookie;
import okhttp3.CookieJar;
import okhttp3.FormBody;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 统一管理 Streamrecorder.io 的登录、Cookie 持久化和失效刷新。
 */
@Component
@Slf4j
public class StreamrecorderIOLoginManager {

    private static final String DOMAIN = "streamrecorder.io";
    private static final String COOKIES_FILE_NAME = "streamrecorder-io-cookies.txt";

    private static final long LOGIN_COOLDOWN_MILLIS = TimeUnit.MINUTES.toMillis(1);
    private static final int READ_TIMEOUT_SECONDS = 30;
    private static final int CALL_TIMEOUT_SECONDS = 60;
    private static final String NOT_AUTHENTICATED = "Not authenticated";

    private final Object loginMonitor = new Object();
    private final CustomCookieJar cookieJar = new CustomCookieJar();
    private final OkHttpClient client = new OkHttpClient.Builder()
            .cookieJar(cookieJar)
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build();

    // 录像请求只携带本次快照，避免 OkHttp 用登录中的临时 Cookie 覆盖请求头。
    private final OkHttpClient recordingsClient = client.newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .build();

    private long cookieGeneration;
    private long loginRetryAtMillis;

    @Value("${streamerrecord.io.name}")
    private String name;
    @Value("${streamerrecord.io.password}")
    private String password;
    @Value("${sh.account-save.path}")
    private String accountSavePath;

    /**
     * 获取录像列表。仅在明确未认证时刷新一次，网络故障留给下一轮房间检查。
     */
    String executeWithCookies(Request request) {
        AuthenticationSnapshot authentication = authenticationFor(null);
        for (int attempt = 0; ; attempt++) {
            Request authenticated = request.newBuilder().header("Cookie", authentication.cookieString).build();
            try (Response response = recordingsClient.newCall(authenticated).execute()) {
                if (response.isSuccessful()) {
                    return response.body().string();
                }
                if (attempt > 0 || !isUnauthenticated(response)) {
                    throw new StreamMoveException(ErrorCode.HTTP_REQUEST_ERROR,
                            "Streamrecorder recordings request failed, HTTP " + response.code());
                }
            } catch (IOException e) {
                throw new StreamMoveException(ErrorCode.HTTP_REQUEST_ERROR,
                        "Failed to fetch Streamrecorder recordings", e);
            }
            authentication = authenticationFor(authentication);
        }
    }

    /** 普通 403 也可能来自访问限制，只有明确的未认证响应才允许重新登录。 */
    private boolean isUnauthenticated(Response response) throws IOException {
        if (response.code() == HttpURLConnection.HTTP_UNAUTHORIZED) {
            return true;
        }
        if (response.code() != HttpURLConnection.HTTP_FORBIDDEN) {
            return false;
        }
        String body = response.body().string();
        return JSON.isValidObject(body) && NOT_AUTHENTICATED.equals(JSON.parseObject(body).getString("detail"));
    }

    /**
     * 首次请求传入 null。收到未认证响应后，只清理被拒绝的版本，复用其他线程已刷新的会话。
     */
    private AuthenticationSnapshot authenticationFor(AuthenticationSnapshot rejected) {
        synchronized (loginMonitor) {
            if (System.currentTimeMillis() < loginRetryAtMillis) {
                throw new StreamMoveException(ErrorCode.PROCESS_LATER, "Streamrecorder login is cooling down");
            }
            if (rejected != null && rejected.cookieGeneration == cookieGeneration) {
                log.info("Refreshing expired Streamrecorder cookies");
                clearAllCookies();
                return loginAndUpdateGeneration();
            }
            if (!cookieJar.getCookiesByDomain(DOMAIN).isEmpty()) {
                return captureAuthenticationSnapshot();
            }
            if (loadCookiesFromFile()) {
                cookieGeneration++;
                return captureAuthenticationSnapshot();
            }
            return loginAndUpdateGeneration();
        }
    }

    /** 必须持有 loginMonitor。只有登录成功并取得 Cookie 后才能发布新版本。 */
    private AuthenticationSnapshot loginAndUpdateGeneration() {
        try {
            doLogin();
            if (cookieJar.getCookiesByDomain(DOMAIN).isEmpty()) {
                throw new StreamMoveException(ErrorCode.HTTP_REQUEST_ERROR, "Streamrecorder login returned no cookies");
            }
        } catch (RuntimeException e) {
            loginRetryAtMillis = System.currentTimeMillis() + LOGIN_COOLDOWN_MILLIS;
            clearAllCookies();
            throw e;
        }
        cookieGeneration++;
        return captureAuthenticationSnapshot();
    }

    private AuthenticationSnapshot captureAuthenticationSnapshot() {
        return new AuthenticationSnapshot(cookieJar.getCookieString(DOMAIN), cookieGeneration);
    }

    private boolean loadCookiesFromFile() {
        try {
            File cookiesFile = new File(accountSavePath, COOKIES_FILE_NAME);
            if (!cookiesFile.exists()) {
                return false;
            }

            String cookieString = new String(Files.readAllBytes(cookiesFile.toPath()), StandardCharsets.UTF_8);
            if (StringUtils.isBlank(cookieString)) {
                return false;
            }

            cookieJar.loadCookiesFromString(cookieString, DOMAIN);
            if (cookieJar.getCookiesByDomain(DOMAIN).isEmpty()) {
                return false;
            }
            log.info("Loaded cookies from file");
            return true;
        } catch (Exception e) {
            log.error("Failed to load cookies from file", e);
            return false;
        }
    }

    private void saveCookiesToFile() {
        try {
            String cookieString = cookieJar.getCookieString(DOMAIN);
            if (StringUtils.isNotBlank(cookieString)) {
                File cookiesFile = new File(accountSavePath, COOKIES_FILE_NAME);
                Files.write(cookiesFile.toPath(), cookieString.getBytes(StandardCharsets.UTF_8));
                log.info("Saved cookies to file");
            }
        } catch (Exception e) {
            log.error("Failed to save cookies to file", e);
        }
    }

    private void clearAllCookies() {
        cookieJar.clearAllCookies();

        File cookiesFile = new File(accountSavePath, COOKIES_FILE_NAME);
        if (cookiesFile.exists() && cookiesFile.delete()) {
            log.info("Deleted cookies file");
        }
    }

    protected void doLogin() {
        try {
            getLoginPage();
            postLoginRequest();
        } catch (IOException e) {
            throw new StreamMoveException(ErrorCode.HTTP_REQUEST_ERROR, "Failed to login to streamrecorder.io", e);
        }
    }

    private void getLoginPage() throws IOException {
        Request getRequest = new Request.Builder()
                .url("https://streamrecorder.io/login")
                .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36")
                .addHeader("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .addHeader("Referer", "https://streamrecorder.io/login")
                .addHeader("Priority", "u=0, i")
                .build();

        try (Response response = client.newCall(getRequest).execute()) {
            if (!response.isSuccessful() && response.code() != 304) {
                throw new IOException("Failed to get login page: " + response);
            }
        }
    }

    private void postLoginRequest() throws IOException {
        RequestBody formBody = new FormBody.Builder()
                .add("username", name)
                .add("password", password)
                .add("remember", "on")
                .add("target", "/login")
                .build();

        Request loginRequest = new Request.Builder()
                .url("https://streamrecorder.io/login")
                .addHeader("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7")
                .addHeader("Accept-Language", "zh-CN,zh;q=0.9")
                .addHeader("Cache-Control", "max-age=0")
                .addHeader("Content-Type", "application/x-www-form-urlencoded")
                .addHeader("Origin", "https://streamrecorder.io")
                .addHeader("Priority", "u=0, i")
                .addHeader("Referer", "https://streamrecorder.io/login")
                .addHeader("Sec-Ch-Ua", "\"Not)A;Brand\";v=\"8\", \"Chromium\";v=\"138\", \"Google Chrome\";v=\"138\"")
                .addHeader("Sec-Ch-Ua-Mobile", "?0")
                .addHeader("Sec-Ch-Ua-Platform", "\"Windows\"")
                .addHeader("Sec-Fetch-Dest", "document")
                .addHeader("Sec-Fetch-Mode", "navigate")
                .addHeader("Sec-Fetch-Site", "same-origin")
                .addHeader("Sec-Fetch-User", "?1")
                .addHeader("Upgrade-Insecure-Requests", "1")
                .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36")
                .post(formBody)
                .build();

        try (Response response = client.newCall(loginRequest).execute()) {
            if (response.code() == 302) {
                String redirectUrl = response.header("Location");
                if (redirectUrl != null && redirectUrl.contains("/userdashboard")) {
                    saveCookiesToFile();
                    return;
                }
            }

            String responseBody = response.body().string();
            if (responseBody.contains("userdashboard") && !responseBody.contains("Sign in to Streamrecorder")) {
                saveCookiesToFile();
            } else {
                throw new IOException("Login failed: unexpected response");
            }
        }
    }

    CustomCookieJar getCookieJar() {
        return cookieJar;
    }

    private static final class AuthenticationSnapshot {
        private final String cookieString;
        private final long cookieGeneration;

        private AuthenticationSnapshot(String cookieString, long cookieGeneration) {
            this.cookieString = cookieString;
            this.cookieGeneration = cookieGeneration;
        }
    }

    static class CustomCookieJar implements CookieJar {
        private final Map<String, List<Cookie>> cookieStore = new HashMap<>();

        @Override
        public synchronized void saveFromResponse(HttpUrl url, List<Cookie> cookies) {
            String host = url.host();
            List<Cookie> existed = getCookiesByDomain(host);
            existed.addAll(cookies);
            cookieStore.put(host, existed);
        }

        @Override
        public synchronized List<Cookie> loadForRequest(HttpUrl url) {
            return getCookiesByDomain(url.host());
        }

        public synchronized List<Cookie> getCookiesByDomain(String domain) {
            return new ArrayList<>(cookieStore.getOrDefault(domain, Collections.emptyList()));
        }

        public synchronized void loadCookiesFromString(String cookieString, String domain) {
            List<Cookie> cookies = new ArrayList<>();
            String[] pairs = cookieString.split("; ");
            for (String pair : pairs) {
                int idx = pair.indexOf('=');
                if (idx > 0) {
                    String name = pair.substring(0, idx);
                    String value = pair.substring(idx + 1);
                    Calendar cal = Calendar.getInstance();
                    cal.add(Calendar.YEAR, 1);
                    Cookie cookie = new Cookie.Builder()
                            .name(name)
                            .value(value)
                            .domain(domain)
                            .path("/")
                            .expiresAt(cal.getTimeInMillis())
                            .build();
                    cookies.add(cookie);
                }
            }
            cookieStore.put(domain, cookies);
        }

        public synchronized void clearAllCookies() {
            cookieStore.clear();
        }

        public synchronized String getCookieString(String domain) {
            return getCookiesByDomain(domain).stream()
                    .map(cookie -> cookie.name() + "=" + cookie.value())
                    .collect(Collectors.joining("; "));
        }
    }
}
