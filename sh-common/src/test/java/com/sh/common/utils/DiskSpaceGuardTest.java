package com.sh.common.utils;

import org.junit.Test;
import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Path;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class DiskSpaceGuardTest {
    @Test public void checksRemainingSpaceBeforeStartAndWhileWriting() throws Exception {
        Path path = mock(Path.class, RETURNS_DEEP_STUBS);
        FileStore store = mock(FileStore.class);
        when(path.getFileSystem().provider().getFileStore(path)).thenReturn(store);
        long gib = 1024L * 1024 * 1024;
        when(store.getUsableSpace()).thenReturn(21 * gib, 21 * gib, 5 * gib, 5 * gib - 1);
        DiskSpaceGuard.start(path, gib);
        try { DiskSpaceGuard.start(path, gib + 1); fail("start reserve ignored"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("before starting")); }
        DiskSpaceGuard.writing(path);
        try { DiskSpaceGuard.writing(path); fail("stop reserve ignored"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("stop reserve")); }
    }
}
