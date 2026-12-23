package com.sh.task.highlight.valorant;

import com.sh.task.highlight.HighlightTimelineScanner;
import com.sh.task.model.GameFrameDetection.ValorantFrameDetection;
import com.sh.common.delivery.HighlightGame;
import com.sh.task.model.InMemoryVideoFrame;
import com.sh.task.model.HighlightEvidence.Frame;
import com.sh.task.service.StreamDetectClient;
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
    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void twoConsumersProcessEveryFrameAndEachReceivesItsOwnEndMarker() throws Exception {
        HighlightTimelineScanner scanner=new HighlightTimelineScanner();
        StreamDetectClient streamDetectClient=mock(StreamDetectClient.class);
        set(scanner, "streamDetectClient", streamDetectClient);
        Queue<Frame> recognized = new ConcurrentLinkedQueue<>();
        when(streamDetectClient.detectFrames(eq(HighlightGame.VALORANT), anyList())).thenAnswer(call -> {
            List<byte[]> images = call.getArgument(1);
            assertEquals(1, images.size());
            ValorantFrameDetection detection = new ValorantFrameDetection();
            detection.setWidth(100 + images.get(0)[0]);
            return Collections.singletonList(detection);
        });
        BlockingQueue<InMemoryVideoFrame> queue=new ArrayBlockingQueue<>(32);
        for(int i=0;i<19;i++)queue.add(new InMemoryVideoFrame(i*4,new byte[]{(byte) i}));
        Field end=HighlightTimelineScanner.class.getDeclaredField("END_OF_STREAM");end.setAccessible(true);
        InMemoryVideoFrame marker=(InMemoryVideoFrame)end.get(null);queue.add(marker);queue.add(marker);
        Method consume = HighlightTimelineScanner.class.getDeclaredMethod("consumeFrames",
                File.class, BlockingQueue.class, Queue.class, HighlightGame.class, File.class);
        consume.setAccessible(true);
        ExecutorService pool=Executors.newFixedThreadPool(2);
        try {
            Callable<Void> worker = () -> {
                consume.invoke(scanner, new File("P01.mp4"), queue, recognized, HighlightGame.VALORANT, temporary.getRoot());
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
        verify(streamDetectClient,never()).recognize(any(byte[].class),anyString());
    }
    private void set(Object bean,String name,Object value)throws Exception{Field f=bean.getClass().getDeclaredField(name);f.setAccessible(true);f.set(bean,value);}
}
