package com.sh.task.highlight;

import com.sh.common.delivery.HighlightGame;
import com.sh.common.delivery.RecordingJob;
import com.sh.common.model.storage.RecordingProgress.RecordingStatus;
import com.sh.task.highlight.analysis.SeiMediaClock;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;

import java.nio.file.Path;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.*;

@RunWith(MockitoJUnitRunner.class)
public class HighlightProcessorTest {
    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();
    @Mock
    private SeiMediaClock clock;
    @Mock
    private HighlightTimelineScanner timeline;
    @Mock
    private CandidateRecallPlanner planner;
    @InjectMocks
    private HighlightProcessor processor;

    @Test public void negativeLolSamplesBypassEvenDanmakuRecallAndNeverFilterOtherGames() throws Exception {
        Path directory = temporary.getRoot().toPath();
        RecordingJob job = new RecordingJob();
        RecordingJob.Asset asset = new RecordingJob.Asset();
        asset.setFilename("P01.mp4");
        job.getVideos().add(asset);
        job.setGame(HighlightGame.LOL);
        when(clock.read(anyList())).thenReturn(Collections.singletonList(
                new SeiMediaClock.Source(directory.resolve(asset.getFilename()).toFile(), 60, 0, Collections.emptyList())));
        when(timeline.canSkipLolScan(any(), anyList())).thenReturn(true);
        assertEquals(RecordingStatus.NO_HIGHLIGHT, processor.process(job, directory));
        verify(timeline, never()).scan(any(), any(), anyList());
        verifyZeroInteractions(planner);

        job.setGame(HighlightGame.VALORANT);
        assertEquals(RecordingStatus.NO_HIGHLIGHT, processor.process(job, directory));
        verify(timeline, times(1)).canSkipLolScan(any(), anyList());
        verify(timeline).scan(any(), eq(HighlightGame.VALORANT), anyList());
        verify(planner).recall(any(), anyList(), anyList(), eq(HighlightGame.VALORANT), isNull());
    }
}
