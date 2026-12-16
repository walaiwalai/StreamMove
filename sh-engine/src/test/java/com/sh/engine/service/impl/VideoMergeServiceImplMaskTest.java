package com.sh.engine.service.impl;

import com.sh.engine.model.highlight.core.HighlightMask;
import com.sh.engine.model.highlight.core.HighlightMaskPlan;
import com.sh.engine.model.ffmpeg.MediaCmd;
import org.junit.Test;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Arrays;
import java.io.ByteArrayOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class VideoMergeServiceImplMaskTest {

    @Test
    public void smallYuv420MaskActuallyEncodesWithoutCrossingTheChromaRadiusLimit() throws Exception {
        VideoMergeServiceImpl service = new VideoMergeServiceImpl();
        HighlightMaskPlan plan = new HighlightMaskPlan(Collections.singletonList(
                new HighlightMask(1119d / 1920, 1004d / 1080, 424d / 1920, 76d / 1080)));
        StringBuilder filter = new StringBuilder();
        Method method = VideoMergeServiceImpl.class.getDeclaredMethod(
                "appendMaskFilters", StringBuilder.class, int.class, HighlightMaskPlan.class, int.class, int.class);
        method.setAccessible(true);
        String output = (String) method.invoke(service, filter, 0, plan, 1920, 1080);
        filter.setLength(filter.length() - 1);
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        MediaCmd command = new MediaCmd(Arrays.asList("ffmpeg", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "color=c=black:s=1920x1080:r=30:d=0.1", "-filter_complex", filter.toString(),
                "-map", "[" + output + "]", "-f", "null", "-"), new ByteArrayOutputStream(), errors);
        command.execute(30);
        assertTrue(new String(errors.toByteArray(), StandardCharsets.UTF_8), command.isNormalExit());
    }

    @Test
    public void shouldBuildBlurAndDarkenFilterForEachVideoInput() throws Exception {
        VideoMergeServiceImpl service = new VideoMergeServiceImpl();
        HighlightMaskPlan plan = new HighlightMaskPlan(Collections.singletonList(
                new HighlightMask(0.1, 0.8, 0.2, 0.1)));
        StringBuilder filter = new StringBuilder();

        Method method = VideoMergeServiceImpl.class.getDeclaredMethod(
                "appendMaskFilters", StringBuilder.class, int.class,
                HighlightMaskPlan.class, int.class, int.class);
        method.setAccessible(true);
        String outputLabel = (String) method.invoke(service, filter, 2, plan, 1920, 1080);

        assertEquals("mask2_0out", outputLabel);
        assertTrue(filter.toString().contains("[2:v]split=2"));
        assertTrue(filter.toString().contains("crop=384:108:192:864"));
        assertTrue(filter.toString().contains("boxblur=luma_radius=20"));
        assertTrue(filter.toString().contains("drawbox=x=192:y=864:w=384:h=108"));
    }
}
