package com.sh.engine.service.impl.asr;

import com.sh.engine.model.ffmpeg.MediaCmd;
import org.junit.rules.TemporaryFolder;
import com.sh.engine.service.OssUploadService;
import org.mockito.ArgumentCaptor;
import org.junit.*;
import java.io.File;
import java.lang.reflect.Field;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class CloudAudioCleanupTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    @Test public void cloudTaskCleansTemporaryAudioWithoutDriverStreamerContext() throws Exception {
        File source = new File(temp.getRoot(), "source.wav");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "sine=duration=1:sample_rate=48000", source.toString());
        AliyunAsrServiceImpl aliyun = new AliyunAsrServiceImpl();
        assertEquals(300, aliyun.extractionTimeoutSeconds());
        set(aliyun, "apiKey", "test");
        set(aliyun, "model", "test");
        OssUploadService storage = mock(OssUploadService.class);
        set(aliyun, "ossUploadService", storage);
        IllegalStateException failure = new IllegalStateException("Upload failed");
        when(storage.uploadAndGetUrl(any(), anyString())).thenThrow(failure);
        try {
            aliyun.transcribeSegment(source, 0, 1);
            fail("Cloud upload failure ignored");
        } catch (IllegalStateException expected) {
            assertSame(failure, expected);
        }
        ArgumentCaptor<File> audio = ArgumentCaptor.forClass(File.class);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(storage).uploadAndGetUrl(audio.capture(), key.capture());
        assertTrue(key.getValue().startsWith("asr/audio/"));
        verify(storage).delete(key.getValue());
        assertFalse(audio.getValue().exists());
        assertTrue(source.isFile());
    }

    private void set(Object bean,String name,Object value) throws Exception {
        Field field=bean.getClass().getDeclaredField(name);field.setAccessible(true);field.set(bean,value);
    }
}
