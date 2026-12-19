package com.sh.engine.task;

import com.sh.engine.model.highlight.core.GameFrameDetection;
import com.sh.engine.model.ffmpeg.MediaCmd;
import org.junit.rules.TemporaryFolder;
import com.sh.engine.constant.HighlightGame;
import cn.hutool.extra.spring.SpringUtil;
import com.alibaba.fastjson.JSONObject;
import com.sh.engine.service.OcrService;
import com.sh.engine.service.OssUploadService;
import org.mockito.ArgumentCaptor;
import com.sh.engine.service.impl.LlmServiceImpl;
import com.sh.engine.service.impl.asr.AliyunAsrServiceImpl;
import com.sh.engine.service.impl.asr.WhisperAsrServiceImpl;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import org.junit.*;
import org.springframework.context.ApplicationContext;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.core.env.MapPropertySource;
import java.io.File;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class DriverComputeRoutingTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private ApplicationContext previous;
    private StaticApplicationContext context;
    private ComputeTasks tasks;
    @Before public void start() {
        previous = SpringUtil.getApplicationContext(); context = new StaticApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("role", Collections.singletonMap("streammove.mode", "driver")));
        new SpringUtil().setApplicationContext(context); tasks = mock(ComputeTasks.class);
    }
    @After public void stop() { new SpringUtil().setApplicationContext(previous); context.close(); }

    @Test public void existingOcrEntryRoutesWithoutCallingConfiguredHttpEndpoint() throws Exception {
        OcrService service = new OcrService(); set(service, "computeTasks", tasks);
        byte[] image = {1,2}; when(tasks.recognize(image, "frame.jpg")).thenReturn(Collections.emptyList());
        assertTrue(service.recognize(image, "frame.jpg").isEmpty()); verify(tasks).recognize(image, "frame.jpg");
        assertTrue(service.recognize(new byte[0], "empty.jpg").isEmpty()); verifyNoMoreInteractions(tasks);
    }

    @Test public void bothAsrProvidersRouteBeforeCheckingCloudOrWhisperSettings() throws Exception {
        File video = new File(temp.getRoot(), "source.wav");
        MediaCmd.command("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "sine=duration=2:sample_rate=48000", video.toString());
        AliyunAsrServiceImpl aliyun = new AliyunAsrServiceImpl(); set(aliyun,"computeTasks",tasks);
        WhisperAsrServiceImpl whisper = new WhisperAsrServiceImpl(); set(whisper,"computeTasks",tasks);
        assertEquals(120, aliyun.extractionTimeoutSeconds());
        assertEquals(120, whisper.extractionTimeoutSeconds());
        List<File> extracted = new ArrayList<>();
        when(tasks.transcribeAudio(any(File.class), eq(1))).thenAnswer(call -> {
            File audio = call.getArgument(0);
            assertEquals(1, MediaCmd.duration(audio), .01);
            extracted.add(audio);
            return Collections.emptyList();
        });
        aliyun.transcribeSegment(video, 1, 2);
        whisper.transcribeSegment(video, 1, 2);
        assertEquals(2, extracted.size());
        for (File audio : extracted) { assertFalse(audio.exists()); }
        assertTrue(video.isFile());
        aliyun.transcribeAudio(video, 40);
        whisper.transcribeAudio(video, 40);
        verify(tasks, times(2)).transcribeAudio(video, 40);
    }

    @Test public void cloudTaskCleansTemporaryAudioWithoutDriverStreamerContext() throws Exception {
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("task",
                Collections.singletonMap("streammove.mode", "task")));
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

    @Test public void textMultimodalAndAsyncModelCallsRouteWithoutDriverModelCredentials() throws Exception {
        LlmServiceImpl service = new LlmServiceImpl(); set(service,"computeTasks",tasks); service.init();
        assertTrue(service.isEnabled());
        JSONObject answer = new JSONObject(); answer.put("ok",true); when(tasks.chatText("text")).thenReturn(answer);
        assertTrue(service.chat("text",JSONObject.class).getBooleanValue("ok"));
        assertTrue(service.chatAsync("text",JSONObject.class).get(2,TimeUnit.SECONDS).getBooleanValue("ok"));
        List<Content> content=Collections.singletonList(TextContent.from("review")); when(tasks.chat(content)).thenReturn(answer);
        assertSame(answer,service.chat(content)); verify(tasks,times(2)).chatText("text"); verify(tasks).chat(content);
    }
    @Test
    public void gameFramesUseOneRemoteBatchPerGame() throws Exception {
        OcrService service = new OcrService();
        set(service, "computeTasks", tasks);
        List<byte[]> images = Arrays.asList(new byte[]{1}, new byte[]{2});
        for (HighlightGame game : HighlightGame.values()) {
            List<GameFrameDetection> result = Arrays.asList(mock(GameFrameDetection.class), mock(GameFrameDetection.class));
            when(tasks.detectFrames(game, images)).thenReturn(result);
            assertSame(result, service.detectFrames(game, images));
            verify(tasks).detectFrames(game, images);
        }
        verifyNoMoreInteractions(tasks);
    }

    private void set(Object bean,String name,Object value) throws Exception {
        Field field=bean.getClass().getDeclaredField(name);field.setAccessible(true);field.set(bean,value);
    }
}
