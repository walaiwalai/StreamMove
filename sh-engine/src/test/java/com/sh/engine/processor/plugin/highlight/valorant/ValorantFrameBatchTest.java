package com.sh.engine.processor.plugin.highlight.valorant;

import com.sh.engine.processor.plugin.highlight.HighlightTimelineProvider;
import com.sh.engine.model.highlight.core.GameFrameDetection.ValorantFrameDetection;
import com.sh.engine.constant.HighlightGame;
import com.sh.engine.model.highlight.core.InMemoryVideoFrame;
import com.sh.engine.model.highlight.core.HighlightEvidence.Frame;
import com.sh.engine.service.OcrService;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class ValorantFrameBatchTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void twoConsumersProcessEveryFrameAndEachReceivesItsOwnEndMarker() throws Exception {
        HighlightTimelineProvider provider=new HighlightTimelineProvider();
        OcrService ocr=mock(OcrService.class);
        set(provider, "ocrClient", ocr);
        Queue<Frame> recognized = new ConcurrentLinkedQueue<>();
        when(ocr.detectFrames(eq(HighlightGame.VALORANT), anyList())).thenAnswer(call -> {
            List<byte[]> images = call.getArgument(1);
            assertEquals(1, images.size());
            ValorantFrameDetection detection = new ValorantFrameDetection();
            detection.setWidth(100 + images.get(0)[0]);
            return Collections.singletonList(detection);
        });
        BlockingQueue<InMemoryVideoFrame> queue=new ArrayBlockingQueue<>(32);
        for(int i=0;i<19;i++)queue.add(new InMemoryVideoFrame(i*4,new byte[]{(byte) i}));
        Field end=HighlightTimelineProvider.class.getDeclaredField("END_OF_STREAM");end.setAccessible(true);
        InMemoryVideoFrame marker=(InMemoryVideoFrame)end.get(null);queue.add(marker);queue.add(marker);
        Method consume = HighlightTimelineProvider.class.getDeclaredMethod("consumeFrames",
                File.class, BlockingQueue.class, Queue.class, HighlightGame.class, File.class);
        consume.setAccessible(true);
        ExecutorService pool=Executors.newFixedThreadPool(2);
        try {
            Callable<Void> worker = () -> {
                consume.invoke(provider, new File("P01.mp4"), queue, recognized, HighlightGame.VALORANT, temporary.getRoot());
                return null;
            };
            Future<Void> a=pool.submit(worker),b=pool.submit(worker);a.get(3,TimeUnit.SECONDS);b.get(3,TimeUnit.SECONDS);
        } finally {pool.shutdownNow();}
        assertTrue(queue.isEmpty());
        Set<Double> timestamps = new HashSet<>();
        for (Frame frame : recognized) {
            assertTrue(timestamps.add(frame.getPts()));
            assertEquals(100 + frame.getPts() / 4, frame.getDetection().getWidth(), 0);
        }
        assertEquals(19, timestamps.size());
        verify(ocr,never()).recognize(any(byte[].class),anyString());
    }
    private void set(Object bean,String name,Object value)throws Exception{Field f=bean.getClass().getDeclaredField(name);f.setAccessible(true);f.set(bean,value);}
}
