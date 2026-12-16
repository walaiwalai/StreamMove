package com.sh.config.utils;

import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import java.io.File;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class PictureFileUtilTest {

    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void highlightHeaderLeavesTheEntireGameAreaTransparent() throws IOException {
        File file = temporary.newFile("header.png");
        PictureFileUtil.createHeaderCaption("英雄联盟｜fixture：连续操作", 1080, 1920, 352, file);
        BufferedImage image = ImageIO.read(file);
        int textPixels = 0;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                int alpha = image.getRGB(x, y) >>> 24;
                if (y >= 352) { assertEquals(0, alpha); }
                else if (alpha > 200) { textPixels++; }
            }
        }
        assertTrue(textPixels > 100);
    }

    @Test public void longVideoCoverUsesThreeReadableWhiteLines() throws IOException {
        File imageFile = temporary.newFile("title.png");
        PictureFileUtil.createTextWithVeil("TES-369-local 2026-12-04-18-06-10 直播精彩片段",
                1080, 1920, 1920 / 13, imageFile);
        BufferedImage image = ImageIO.read(imageFile);
        boolean[] whiteRows = new boolean[image.getHeight()];
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                Color pixel = new Color(image.getRGB(x, y), true);
                if (pixel.getAlpha() > 200 && pixel.getRed() > 200
                        && pixel.getGreen() > 200 && pixel.getBlue() > 200) {
                    assertTrue(x >= 60 && x < 1020);
                    whiteRows[y] = true;
                }
            }
        }
        int bands = 0, first = -1, previous = -20;
        for (int y = 0; y < whiteRows.length; y++) {
            if (!whiteRows[y]) { continue; }
            if (y - previous > 10) {
                if (first >= 0) { assertTrue(previous - first >= 40); }
                bands++;
                first = y;
            }
            previous = y;
        }
        assertTrue(previous - first >= 40);
        assertEquals(3, bands);
    }

    @Test
    public void rendersStreamerNameAtCenterOfOssCover() throws IOException {
        BufferedImage source = new BufferedImage(400, 240, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = source.createGraphics();
        graphics.setColor(Color.WHITE);
        graphics.fillRect(0, 0, source.getWidth(), source.getHeight());
        graphics.dispose();

        ByteArrayOutputStream sourceBytes = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(source, "png", sourceBytes));
        String sourceDataUrl = "data:image/png;base64,"
                + Base64.getEncoder().encodeToString(sourceBytes.toByteArray());

        String renderedDataUrl = PictureFileUtil.createTextWithVeilOnImage(sourceDataUrl, "芒果鱼");
        assertTrue(renderedDataUrl.startsWith("data:image/png;base64,"));
        byte[] renderedBytes = Base64.getDecoder().decode(renderedDataUrl.substring("data:image/png;base64,".length()));
        BufferedImage rendered = ImageIO.read(new ByteArrayInputStream(renderedBytes));
        assertEquals(400, rendered.getWidth());
        assertEquals(240, rendered.getHeight());
        assertTrue(rendered.getRGB(0, 0) != Color.WHITE.getRGB());

        boolean centeredBlueTextFound = false;
        for (int y = 60; y < 180; y++) {
            for (int x = 100; x < 300; x++) {
                Color pixel = new Color(rendered.getRGB(x, y), true);
                if (pixel.getBlue() > pixel.getRed() + 40 && pixel.getBlue() > pixel.getGreen() + 40) {
                    centeredBlueTextFound = true;
                }
            }
        }
        assertTrue(centeredBlueTextFound);
    }

    @Test
    public void shrinksVerticalTitleIntoSafeAreaWithoutChangingExplicitLines() {
        BufferedImage image = new BufferedImage(1080, 1920, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        try {
            PictureFileUtil.TextLayout layout = PictureFileUtil.createTextLayout(
                    graphics,
                    "2026-08-15 中午1点直播\n芒果鱼直播精彩片段",
                    1080,
                    1920,
                    1920 / 13);

            assertEquals(2, layout.lines.size());
            assertTrue(layout.font.getSize() < 1920 / 13);
            assertFitsSafeArea(layout, 1080, 1920);
        } finally {
            graphics.dispose();
        }
    }

    @Test
    public void wrapsVeryLongTitleWhenMinimumReadableFontStillDoesNotFit() {
        BufferedImage image = new BufferedImage(120, 500, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        try {
            PictureFileUtil.TextLayout layout = PictureFileUtil.createTextLayout(
                    graphics,
                    "这是一个非常非常长的精彩视频标题",
                    120,
                    500,
                    20);

            assertTrue(layout.lines.size() > 1);
            assertFitsSafeArea(layout, 120, 500);
        } finally {
            graphics.dispose();
        }
    }

    @Test
    public void wrappedLineKeepsTheColorIndexOfItsOriginalLine() {
        BufferedImage image = new BufferedImage(120, 500, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        try {
            PictureFileUtil.TextLayout layout = PictureFileUtil.createTextLayout(
                    graphics,
                    "短标题\n这是第二行非常非常长的白色标题",
                    120,
                    500,
                    20);

            assertEquals(0, layout.lines.get(0).sourceLineIndex);
            for (int i = 1; i < layout.lines.size(); i++) {
                assertEquals(1, layout.lines.get(i).sourceLineIndex);
            }
            assertFitsSafeArea(layout, 120, 500);
        } finally {
            graphics.dispose();
        }
    }

    private static void assertFitsSafeArea(PictureFileUtil.TextLayout layout, int width, int height) {
        int availableWidth = width - 2 * layout.horizontalPadding;
        int availableHeight = height - 2 * layout.verticalPadding;
        for (PictureFileUtil.TextLine line : layout.lines) {
            assertTrue(layout.fontMetrics.stringWidth(line.text) <= availableWidth);
        }
        assertTrue(layout.lines.size() * layout.fontMetrics.getHeight() <= availableHeight);
    }
}
