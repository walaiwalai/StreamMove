package com.sh.task.worker;

import com.sh.common.delivery.HighlightGame;
import com.sh.common.delivery.PublicationPlan;
import com.sh.common.delivery.RecordingJob;
import java.util.Collections;
import static com.sh.task.ReviewPolicyFixture.policy;

/** 供调度和存储测试使用的完整交付请求。 */
final class RecordingTaskFixture {
    static RecordingJob job() {
        RecordingJob job = new RecordingJob();
        job.setJobId(String.join("", Collections.nCopies(64, "b")));
        job.setStreamerName("neutral");
        job.setRecordedAt("2026-12-11-00-00-00");
        job.setGame(HighlightGame.LOL);
        job.setReviewPolicy(policy());
        PublicationPlan publication = new PublicationPlan(); job.setPublication(publication);
        RecordingJob.Asset asset = new RecordingJob.Asset(); asset.setUposAuth("temp-token");
        asset.setFilename("P01.mp4");
        asset.setDownloadUrl("https://upos-test.bilivideo.com/P01.mp4");
        asset.setDownloadExpiresAt(System.currentTimeMillis() + 86400000); asset.setBytes(1); asset.setSha256(job.getJobId());
        job.setVideos(Collections.singletonList(asset)); return job;
    }

}
