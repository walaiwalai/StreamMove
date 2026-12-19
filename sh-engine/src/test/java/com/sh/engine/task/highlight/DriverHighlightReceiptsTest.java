package com.sh.engine.task.highlight;

import com.alibaba.fastjson.JSON;
import com.sh.message.service.MsgSendService;
import org.junit.Test;
import org.redisson.api.RMap;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class DriverHighlightReceiptsTest {
    @Test public void partialDeletionRetriesAndCannotBlockFinalNotifications() throws Exception {
        HighlightTaskQueue queue = mock(HighlightTaskQueue.class);
        RMap<String, String> accepted = mock(RMap.class), results = mock(RMap.class);
        when(queue.transfers("test")).thenReturn(accepted); when(queue.results("test")).thenReturn(results);
        HighlightTransfer value = takeover();
        String key = value.getKind() + ":" + value.getJobId();
        when(accepted.readAllMap()).thenReturn(Collections.singletonMap(key, JSON.toJSONString(value)));
        HighlightReceipt receipt = new HighlightReceipt(); receipt.setProducerId("test");
        receipt.setJobId(value.getJobId()); receipt.setOutcome(HighlightReceipt.Outcome.DELIVERED);
        when(results.readAllMap()).thenReturn(Collections.singletonMap(value.getJobId(), JSON.toJSONString(receipt)));
        CandidateObjectStore store = mock(CandidateObjectStore.class);
        doThrow(new IOException("delete unavailable")).doNothing().when(store).delete(any());
        MsgSendService messages = mock(MsgSendService.class);
        DriverHighlightReceipts driver = new DriverHighlightReceipts();
        set(driver, "queue", queue); set(driver, "store", store); set(driver, "messages", messages);
        set(driver, "producerId", "test");
        poll(driver);
        verify(accepted, never()).remove(key, JSON.toJSONString(value));
        verify(messages).sendText(anyString());
        poll(driver);
        verify(store, times(2)).delete(any());
        verify(accepted).remove(key, JSON.toJSONString(value));
    }

    @Test public void rejectsMismatchedDeletionReferencesBeforeCallingTheSdk() throws Exception {
        HighlightTransfer value = takeover();
        for (String key : Arrays.asList("candidates/another-job/c001.mp4", "danmaku/record.txt",
                "asr/audio/sample.wav", "candidates/" + value.getJobId() + "/../other.mp4",
                "candidates/" + value.getJobId() + "/c002.mp4")) {
            value.getAssets().get(0).setKey(key);
            try { value.validate(); fail("inconsistent deletion reference was allowed"); }
            catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("object reference")); }
        }
    }

    private HighlightTransfer takeover() {
        HighlightTransfer value = new HighlightTransfer();
        value.setJobId(String.join("", Collections.nCopies(64, "a"))); value.setProducerId("test"); value.setKind(HighlightTransfer.Kind.ACCEPTED);
        HighlightJob.Asset asset = new HighlightJob.Asset(); asset.setKey("candidates/" + value.getJobId() + "/c001.mp4");
        asset.setFilename("c001.mp4"); asset.setBytes(1); asset.setSha256(value.getJobId());
        asset.setVersionId("exact-version"); value.setAssets(Collections.singletonList(asset)); return value;
    }

    private void poll(DriverHighlightReceipts driver) throws Exception {
        Method method = DriverHighlightReceipts.class.getDeclaredMethod("poll");
        method.setAccessible(true); method.invoke(driver);
    }

    private void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true); field.set(target, value);
    }

    @Test public void badReceiptDoesNotBlockTheNextNotification() throws Exception {
        HighlightTaskQueue queue = mock(HighlightTaskQueue.class);
        RMap<String, String> transfers = mock(RMap.class);
        RMap<String, String> results = mock(RMap.class);
        when(queue.transfers("test")).thenReturn(transfers);
        when(queue.results("test")).thenReturn(results);
        HighlightReceipt valid = new HighlightReceipt();
        valid.setProducerId("test");
        valid.setJobId("ready");
        valid.setOutcome(HighlightReceipt.Outcome.DELIVERED);
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("broken", "{broken");
        entries.put("ready", JSON.toJSONString(valid));
        when(results.readAllMap()).thenReturn(entries);
        DriverHighlightReceipts driver = new DriverHighlightReceipts();
        set(driver, "queue", queue);
        set(driver, "messages", mock(MsgSendService.class));
        set(driver, "producerId", "test");
        poll(driver);
        verify(results, never()).remove("broken", "{broken");
        verify(results).remove("ready", JSON.toJSONString(valid));
    }
}
