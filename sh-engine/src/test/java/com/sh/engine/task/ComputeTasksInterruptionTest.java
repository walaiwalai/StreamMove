package com.sh.engine.task;

import com.sh.engine.service.LlmService;
import com.sh.engine.service.OcrService;
import com.sh.engine.service.OssUploadService;
import org.apache.commons.io.IOUtils;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.fail;
import static org.mockito.Mockito.*;

public class ComputeTasksInterruptionTest {
    @Test
    public void interruptedDownloadDoesNotStartAnotherOcrRequest() throws Exception {
        ComputeTasks.OcrTask task = new ComputeTasks.OcrTask(new ComputeTasks.ImageBatch(Collections.singletonList("frame.jpg"), null, "batch.zip"));
        OcrService ocr = mock(OcrService.class);
        OssUploadService oss = mock(OssUploadService.class); HttpInputs http = mock(HttpInputs.class);
        set(task, "ocr", ocr); set(task, "http", http);
        doAnswer(call -> { Thread.currentThread().interrupt(); return null; })
                .when(http).read(anyString(), any(OutputStream.class));
        try { task.call(); fail("interrupted input was sent to OCR"); }
        catch (InterruptedException expected) { verifyZeroInteractions(ocr); }
        finally { Thread.interrupted(); }
    }

    @Test
    public void interruptedTaskDoesNotStartModelRequest() throws Exception {
        ComputeTasks.LlmTextTask task = new ComputeTasks.LlmTextTask("review");
        LlmService llm = mock(LlmService.class);
        set(task, "llm", llm);
        Thread.currentThread().interrupt();
        try { task.call(); fail("interrupted input was sent to model"); }
        catch (InterruptedException expected) { verifyZeroInteractions(llm); }
        finally { Thread.interrupted(); }
    }

    @Test
    public void remoteTaskCanRunWithAnIndependentClassLoader() throws Exception {
        Class<?> type = ComputeTasks.OcrTask.class;
        byte[] code;
        try (InputStream in = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            code = IOUtils.toByteArray(in);
        }
        Class<?> remoteType = new ClassLoader(type.getClassLoader()) {
            Class<?> defineTask() { return defineClass(type.getName(), code, 0, code.length); }
        }.defineTask();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(new ComputeTasks.OcrTask(new ComputeTasks.ImageBatch(Collections.singletonList("frame.jpg"),
                    Collections.singletonList(new byte[]{1}), null)));
        }
        Object task;
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray())) {
            @Override protected Class<?> resolveClass(ObjectStreamClass descriptor) throws IOException, ClassNotFoundException {
                return descriptor.getName().equals(type.getName()) ? remoteType : super.resolveClass(descriptor);
            }
        }) { task = in.readObject(); }
        OcrService ocr = mock(OcrService.class);
        OssUploadService oss = mock(OssUploadService.class); HttpInputs http = mock(HttpInputs.class);
        set(task, "ocr", ocr); set(task, "http", http);
        ((Callable<?>) task).call();
        verify(ocr).recognize(any(byte[].class), eq("frame.jpg"));
    }

    @Test
    public void missingImageInZipFailsBeforeAnyModelCall() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("0")); zip.write(new byte[]{1}); zip.closeEntry();
        }
        OssUploadService oss = mock(OssUploadService.class); HttpInputs http = mock(HttpInputs.class);
        doAnswer(call -> { ((OutputStream) call.getArgument(1)).write(bytes.toByteArray()); return null; })
                .when(http).read(eq("batch.zip"), any(OutputStream.class));
        OcrService ocr = mock(OcrService.class);
        ComputeTasks.OcrTask task = new ComputeTasks.OcrTask(new ComputeTasks.ImageBatch(
                Arrays.asList("first.jpg", "second.jpg"), null, "batch.zip"));
        set(task, "http", http); set(task, "ocr", ocr);
        try { task.call(); fail("incomplete archive accepted"); }
        catch (IOException expected) { verifyZeroInteractions(ocr); }
    }

    private void set(Object bean, String name, Object value) throws Exception {
        Field field = bean.getClass().getDeclaredField(name); field.setAccessible(true); field.set(bean, value);
    }
}
