package com.sh.common.delivery;

import org.junit.Test;
import java.util.Collections;
import static org.junit.Assert.fail;

public class PublicationPlanTest {
    @Test public void publicationSnapshotRejectsBilibiliBeforeHandoff() {
        PublicationPlan plan = new PublicationPlan();
        for (String type : new String[]{"BILI_WEB", "BILI_CLIENT", "unknown"}) {
            plan.setPlatforms(Collections.singletonList(type));
            try { plan.validate(); fail("unsupported publication accepted"); }
            catch (IllegalArgumentException expected) { }
        }
    }
}
