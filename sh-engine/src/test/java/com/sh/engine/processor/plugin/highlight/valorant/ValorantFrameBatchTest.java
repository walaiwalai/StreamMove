package com.sh.engine.processor.plugin.highlight.valorant;

import com.sh.engine.processor.plugin.highlight.HighlightTimelineProvider;
import com.sh.engine.model.highlight.core.GameFrameDetection.ValorantFrameDetection;
import com.sh.engine.constant.HighlightGame;
import com.sh.engine.model.highlight.core.InMemoryVideoFrame;
import com.sh.engine.service.OcrService;
import org.junit.Test;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class ValorantFrameBatchTest {
    @Test public void twoConsumersProcessEveryFrameAndEachReceivesItsOwnEndMarker() throws Exception {
        HighlightTimelineProvider provider=new HighlightTimelineProvider();
        OcrService ocr=mock(OcrService.class);
        set(provider, "ocrClient", ocr);
        List<List<byte[]>> batches = Collections.synchronizedList(new ArrayList<>());
        when(ocr.detectFrames(eq(HighlightGame.VALORANT), anyList())).thenAnswer(call -> {
            List<byte[]> images = call.getArgument(1);
            assertTrue(images.size() <= 8);
            batches.add(new ArrayList<>(images));
            return Collections.nCopies(images.size(), new ValorantFrameDetection());
        });
        BlockingQueue<InMemoryVideoFrame> queue=new ArrayBlockingQueue<>(32);
        for(int i=0;i<19;i++)queue.add(new InMemoryVideoFrame(i*4,new byte[]{(byte) i}));
        Field end=HighlightTimelineProvider.class.getDeclaredField("END_OF_STREAM");end.setAccessible(true);
        InMemoryVideoFrame marker=(InMemoryVideoFrame)end.get(null);queue.add(marker);queue.add(marker);
        Method consume=HighlightTimelineProvider.class.getDeclaredMethod("consumeFrames",File.class,BlockingQueue.class,Queue.class,HighlightGame.class);consume.setAccessible(true);
        ExecutorService pool=Executors.newFixedThreadPool(2);
        try {
            Callable<Void> worker=() -> {consume.invoke(provider,new File("P01.mp4"),queue,new ConcurrentLinkedQueue<>(),HighlightGame.VALORANT);return null;};
            Future<Void> a=pool.submit(worker),b=pool.submit(worker);a.get(3,TimeUnit.SECONDS);b.get(3,TimeUnit.SECONDS);
        } finally {pool.shutdownNow();}
        assertTrue(queue.isEmpty());
        Set<Byte> frames = new HashSet<>();
        for (List<byte[]> batch : batches) {
            for (byte[] frame : batch) {
                assertTrue(frames.add(frame[0]));
            }
        }
        assertEquals(19, frames.size());
        assertTrue(batches.size() < 19);
        verify(ocr,never()).recognize(any(byte[].class),anyString());
    }
    private void set(Object bean,String name,Object value)throws Exception{Field f=bean.getClass().getDeclaredField(name);f.setAccessible(true);f.set(bean,value);}
}
