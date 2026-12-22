package com.sh.common.model.storage;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class RecordingProgressPostedWorkTest {
    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void savesPostedAidAcrossRetries() throws Exception {
        File recordDirectory = temporaryFolder.newFolder("record");
        RecordingProgress status = new RecordingProgress();
        assertNull(status.getBiliWebPostedAid());

        status.setBiliWebPostedAid(112861976201494L);
        status.writeSelfToFile(recordDirectory.getAbsolutePath());

        RecordingProgress reloaded = RecordingProgress.loadFromFile(recordDirectory.getAbsolutePath());
        assertEquals(Long.valueOf(112861976201494L), reloaded.getBiliWebPostedAid());
    }
}
