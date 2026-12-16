package com.sh.engine.processor.plugin.highlight.valorant;

import com.sh.engine.model.highlight.core.HighlightEvidence.Event;
import com.sh.engine.processor.plugin.highlight.RemoteHighlightRules;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class ValorantEventDeduplicatorTest {
    @Test public void exactTextOrSimilarTextWithMatchingHashRequired() {
        Event first = row("testname", 0L, 10);
        assertTrue(ValorantEventDeduplicator.sameRow(first, row("testname", -1L, 11)));
        assertFalse(ValorantEventDeduplicator.sameRow(first, row("stranger", 0L, 11)));
        assertTrue(ValorantEventDeduplicator.sameRow(first, row("testnane", 1L, 11)));
        assertFalse(ValorantEventDeduplicator.sameRow(first, row("testnane", -1L, 11)));
    }

    @Test public void oneMatchPerFrameAndExpiry() {
        List<Event> rows = new ArrayList<>();
        for (double at : new double[]{10, 10, 12, 12, 17, 23}) {
            ValorantEventDeduplicator.appendFeed(rows, row("target", 0L, at));
        }
        assertEquals(3, rows.size());
    }

    private Event row(String text, long hash, double at) {
        Event row = RemoteHighlightRules.event("feed", "self", text, at, at - 1);
        row.setRowHash(hash);
        return row;
    }
}
