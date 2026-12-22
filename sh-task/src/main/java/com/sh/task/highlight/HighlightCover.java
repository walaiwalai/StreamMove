package com.sh.task.highlight;

import java.awt.*;
import java.awt.font.TextLayout;
import java.awt.geom.AffineTransform;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.awt.image.RescaleOp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Random;

/** 一秒片头的静态封面。按最终画幅排版，游戏主体、主播和字形分别缩放。 */
public final class HighlightCover {
    private static final Color BACKGROUND = new Color(5, 11, 28);
    private static final Color RED = new Color(0xe81012);
    private static final Color YELLOW = new Color(0xffc407);
    private static final int EFFECT_SEED = 10407;
    private static final int RAY_COUNT = 175;
    private static final int SPARK_COUNT = 190;
    private static final double PORTRAIT_ZOOM = 1.15;
    private static final Color INK = new Color(4, 7, 15);
    private static final Font FONT = new Font(Font.SANS_SERIF, Font.BOLD, 120);
    private static final double LANDSCAPE_VISIBLE_WIDTH = .61;
    private static final double CAMERA_INSET = .045;
    private static final double BANNER_DARK_FRACTION = .56;
    private static final int DARK_THRESHOLD = 42;
    private final String title;
    private final BufferedImage game;
    private final Point center;
    private final Webcam camera;
    private final List<String> lines;

    /** 无法选出可靠画面时继续使用原始的透明标题图层。 */
    HighlightCover(String title) {
        this(title, null, null, null, Collections.emptyList());
    }

    HighlightCover(String title, BufferedImage game, Point center, Webcam camera, List<String> lines) {
        this.title = title;
        this.game = game;
        this.center = center == null ? null : new Point(center);
        this.camera = camera;
        this.lines = Collections.unmodifiableList(new ArrayList<>(lines));
    }

    List<String> getLines() { return lines; }
    String getTitle() { return title; }
    String cameraStyle() { return camera == null ? "none" : camera.hasMask() ? "cutout" : "inset"; }
    boolean hasFrame() { return game != null; }

    /** 竖版为中部动作和底部人像留空间；横版使用左下动作、右下人像。 */
    BufferedImage render(int width, int height) {
        BufferedImage output = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = output.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
            boolean portrait = height > width;
            drawGame(graphics, width, height, portrait);
            new RescaleOp(1.26f, -17, null).filter(output, output);
            drawLighting(graphics, width, height, portrait);
            if (camera != null) { camera.draw(graphics, width, height, portrait); }
            double lineHeight = height * (portrait ? .083 : .14);
            for (int row = 0; row < lines.size(); row++) {
                drawLine(graphics, row, width, lineHeight, portrait);
            }
        } finally { graphics.dispose(); }
        return output;
    }

    /** 以选中的动作中心定位放大窗口；顶部的深色渐变衬托文字，不拉伸游戏。 */
    private void drawGame(Graphics2D graphics, int width, int height, boolean portrait) {
        double scale = Math.max(width / (game.getWidth() * (portrait ? 1 : LANDSCAPE_VISIBLE_WIDTH)),
                height * (portrait ? PORTRAIT_ZOOM : 1) / game.getHeight());
        int scaledWidth = (int) Math.ceil(game.getWidth() * scale);
        int scaledHeight = (int) Math.ceil(game.getHeight() * scale);
        double targetX = portrait || camera == null ? .5 : .385;
        double targetY = portrait ? .52 : .805;
        int left = Math.max(width - scaledWidth, Math.min(0, (int) Math.round(width * targetX - center.x * scale)));
        if (portrait && camera != null) {
            left = Math.max(width - scaledWidth, camera.avoidDuplicate(left, width, scale));
        }
        int top = Math.max(height - scaledHeight, Math.min((int) (height * (portrait ? .20 : .33)),
                (int) Math.round(height * targetY - center.y * scale)));
        graphics.setColor(BACKGROUND);
        graphics.fillRect(0, 0, width, height);
        graphics.drawImage(game, left, top, scaledWidth, scaledHeight, null);
    }

    /** 保持动作中心明亮，外围以冷暖光和固定分布的放射线衬托。重复编码不改变光效。 */
    private void drawLighting(Graphics2D graphics, int width, int height, boolean portrait) {
        float radius = portrait ? width * .87f : width * .68f;
        graphics.setPaint(new RadialGradientPaint(width * .49f, height * (portrait ? .48f : .72f), radius,
                new float[]{0, .37f, .63f, 1}, new Color[]{new Color(0, true), new Color(3, 12, 34, 0),
                new Color(3, 12, 34, 99), new Color(3, 12, 34, 205)}));
        graphics.fillRect(0, 0, width, height);
        Graphics2D light = (Graphics2D) graphics.create();
        try {
            // 使用相对坐标，使不同分辨率的片头具有相同构图。
            light.scale(width / 1080.0, height / 1920.0);
            glow(light, 110, 1220, 466, new Color(0, 123, 255, 95));
            glow(light, 1060, 720, 352, new Color(255, 106, 18, 100));
            glow(light, 225, 1560, 418, new Color(0, 232, 255, 115));
            glow(light, 1100, 1450, 390, new Color(40, 122, 255, 85));
            drawRays(light);
        } finally { light.dispose(); }
        int fade = (int) Math.ceil(height * (portrait ? .39 : .54));
        graphics.setPaint(new LinearGradientPaint(0, 0, 0, fade, new float[]{0, .54f, .84f, 1},
                new Color[]{BACKGROUND, new Color(5, 11, 28, 220), new Color(5, 11, 28, 135), new Color(5, 11, 28, 0)}));
        graphics.fillRect(0, 0, width, fade);
    }

    /** 光晕从中心向外逐渐透明。 */
    private void glow(Graphics2D graphics, int x, int y, int radius, Color color) {
        graphics.setPaint(new RadialGradientPaint(x, y, radius, new float[]{0, 1},
                new Color[]{color, new Color(color.getRGB() & 0xffffff, true)}));
        graphics.fillRect(x - radius, y - radius, radius * 2, radius * 2);
    }

    /** 让光线和火花避开战果与血条所在的中心区域。 */
    private void drawRays(Graphics2D graphics) {
        Random random = new Random(EFFECT_SEED);
        graphics.translate(540, 920);
        for (int i = 0; i < RAY_COUNT; i++) {
            double angle = random.nextDouble() * Math.PI * 2;
            float start = 354 + random.nextFloat() * 495, end = start + 140 + random.nextFloat() * 485;
            int color = Math.cos(angle) > .18 && Math.sin(angle) < .35 ? 0xffab3d : 0x5fe9ff;
            float size = 1 + random.nextFloat() * 8;
            graphics.rotate(angle);
            graphics.setPaint(new GradientPaint(start, 0, new Color(color, true), end, 0,
                    new Color(color | ((80 + random.nextInt(130)) << 24), true)));
            Path2D ray = new Path2D.Float();
            ray.moveTo(start, 0);
            ray.lineTo(end, size);
            ray.lineTo(end, -size * .3);
            graphics.fill(ray);
            graphics.rotate(-angle);
        }
        for (int i = 0; i < SPARK_COUNT; i++) {
            int x = random.nextInt(1080) - 540, y = random.nextInt(1920) - 920;
            if (Math.hypot(x, y) < 392) { continue; }
            int size = random.nextInt(5) + 1;
            graphics.setColor(i % 3 == 0 ? new Color(255, 198, 99, 165) : new Color(175, 251, 255, 155));
            graphics.setStroke(new BasicStroke(size * .78f));
            graphics.drawLine(x, y, x + size, y - size * 2);
        }
    }

    /** 以实际字形边界计算安全宽度和描边，长标题不截字，竖版各行独立居中。 */
    private void drawLine(Graphics2D graphics, int row, int width, double step, boolean portrait) {
        Shape glyphs = new TextLayout(lines.get(row), FONT, graphics.getFontRenderContext()).getOutline(null);
        Rectangle2D bounds = glyphs.getBounds2D();
        double height = step * (row == 0 ? .89 : .79);
        double textWidth = Math.min(width * (portrait ? .87 : .8), bounds.getWidth() * height / bounds.getHeight() * 1.07);
        height = Math.min(height, textWidth * bounds.getHeight() / bounds.getWidth() * 1.35);
        double left = portrait ? (width - textWidth) / 2 : width * .12;
        double top = step * (row + .2) + (step - height) / 2;
        AffineTransform transform = AffineTransform.getTranslateInstance(left + textWidth / 2, top + height / 2);
        transform.shear(-.09, 0);
        transform.scale(textWidth / bounds.getWidth(), height / bounds.getHeight());
        transform.translate(-bounds.getCenterX(), -bounds.getCenterY());
        Shape text = transform.createTransformedShape(glyphs);
        double unit = height;
        Shape shadow = AffineTransform.getTranslateInstance(unit * .04, unit * .07).createTransformedShape(text);
        paint(graphics, shadow, INK, unit * .21);
        paint(graphics, text, row == 0 ? Color.WHITE : INK, unit * .18);
        Paint fill = new GradientPaint(0, (float) top, row == 0 ? new Color(0xff573b) : new Color(0xfffc8a),
                0, (float) (top + height), row == 0 ? RED : YELLOW);
        paint(graphics, text, fill, unit * .032);
    }

    /** 圆角描边防止尖角超出标题安全区。 */
    private void paint(Graphics2D graphics, Shape glyphs, Paint color, double width) {
        graphics.setPaint(color);
        graphics.setStroke(new BasicStroke((float) width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        graphics.draw(glyphs);
        graphics.fill(glyphs);
    }

    /** 保存原帧中的位置和裁出的摄像头，只有有效的明暗蒙版才替换小窗。 */
    static final class Webcam {
        private static final int RING_SAMPLES = 16;
        private final Rectangle bounds;
        private final BufferedImage image;
        private final BufferedImage person;

        Webcam(Rectangle bounds, BufferedImage image, Optional<BufferedImage> mask) {
            this.bounds = bounds;
            this.image = image;
            this.person = mask.map(this::cutout).orElse(null);
        }

        boolean hasMask() { return person != null; }

        /** 保留完整头部，裁掉窗口两侧常见的边框。 */
        static BufferedImage crop(BufferedImage source, Rectangle box) {
            int inset = (int) Math.round(box.width * CAMERA_INSET);
            return source.getSubimage(box.x + inset, box.y, box.width - 2 * inset, box.height);
        }

        /** 原摄像头只在竖屏取景边缘时微调构图，不能为了避让而移走动作主体。 */
        int avoidDuplicate(int left, int width, double scale) {
            int rightCrop = width - (int) ((bounds.x - bounds.width * CAMERA_INSET) * scale);
            int leftCrop = -(int) ((bounds.getMaxX() + bounds.width * CAMERA_INSET) * scale);
            if (rightCrop > left && rightCrop <= 0 && rightCrop - left < width * .16) { return rightCrop; }
            if (leftCrop < left && left - leftCrop < width * .16) { return leftCrop; }
            return left;
        }

        /** 收紧灰度过渡，保留边缘抗锯齿。纯底色、全前景及极少量噪点不作为有效人像。 */
        private BufferedImage cutout(BufferedImage mask) {
            int width = image.getWidth(), height = image.getHeight();
            BufferedImage result = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            int foreground = 0, background = 0;
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int gray = mask.getRGB(x, y) & 255;
                    int alpha = Math.max(0, Math.min(255, (int) ((gray - 128) * 2.35 + 128)));
                    if (alpha == 255) { foreground++; }
                    if (alpha == 0) { background++; }
                    result.setRGB(x, y, (alpha << 24) | (image.getRGB(x, y) & 0xffffff));
                }
            }
            if (Math.min(foreground, background) <= width * height * .01) { return null; }
            new RescaleOp(new float[]{1.17f, 1.17f, 1.17f, 1}, new float[]{-6, -6, -6, 0}, null).filter(result, result);
            return result;
        }

        /** 人像右下贴边。抠图不可用时沿用原矩形小窗及顶部姓名条裁切。 */
        void draw(Graphics2D graphics, int width, int height, boolean portrait) {
            if (person == null) {
                drawInset(graphics, width, height, portrait);
                return;
            }
            double scale = Math.min(width * (portrait ? .74 : .39) / person.getWidth(),
                    height * (portrait ? .41 : .52) / person.getHeight());
            int w = (int) Math.round(person.getWidth() * scale), h = (int) Math.round(person.getHeight() * scale);
            int x = width - w + (int) (w * .06), y = height - h;
            // 在原摄像头分辨率描边，合并后只放大一次。
            int padding = (int) Math.ceil(person.getWidth() * .04);
            BufferedImage sticker = new BufferedImage(person.getWidth() + padding * 2, person.getHeight() + padding,
                    BufferedImage.TYPE_INT_ARGB);
            Graphics2D layer = sticker.createGraphics();
            try {
                layer.translate(padding, padding);
                drawOutline(layer, new Color(35, 206, 255, 80), .032);
                drawOutline(layer, new Color(4, 15, 32, 190), .02);
                drawOutline(layer, new Color(0xf4fcff), .01);
                layer.drawImage(person, 0, 0, null);
            } finally { layer.dispose(); }
            int offset = (int) Math.round(padding * scale);
            graphics.drawImage(sticker, x - offset, y - offset, w + 2 * offset, h + offset, null);
        }

        /** 轮廓由同一张透明人像沿圆周偏移生成，不依赖主播坐标。 */
        private void drawOutline(Graphics2D graphics, Color color, double fraction) {
            BufferedImage silhouette = new BufferedImage(person.getWidth(), person.getHeight(), BufferedImage.TYPE_INT_ARGB);
            Graphics2D tint = silhouette.createGraphics();
            try {
                tint.drawImage(person, 0, 0, null);
                tint.setComposite(AlphaComposite.SrcIn);
                tint.setColor(color);
                tint.fillRect(0, 0, person.getWidth(), person.getHeight());
            } finally { tint.dispose(); }
            double radius = person.getWidth() * fraction;
            for (int i = 0; i < RING_SAMPLES; i++) {
                double angle = Math.PI * 2 * i / RING_SAMPLES;
                graphics.drawImage(silhouette, (int) Math.round(Math.cos(angle) * radius),
                        (int) Math.round(Math.sin(angle) * radius), null);
            }
        }

        /** 窗口上沿常带独立黑底姓名条，裁掉连续暗行。 */
        private void drawInset(Graphics2D graphics, int width, int height, boolean portrait) {
            int top = bannerHeight();
            int cropWidth = image.getWidth(), cropHeight = image.getHeight() - top;
            double scale = Math.min(width * (portrait ? .49 : .39) / cropWidth, height * (portrait ? .27 : .52) / cropHeight);
            int x = width - (int) Math.round(cropWidth * scale), y = height - (int) Math.round(cropHeight * scale);
            graphics.setColor(INK);
            int border = Math.max(1, width / 320);
            graphics.fillRect(x - border, y - border, width - x + border, height - y + border);
            graphics.drawImage(image, x, y, width, height, 0, top, cropWidth, image.getHeight(), null);
        }

        /** 只处理窗口顶部窄黑条，黑色房间或没有姓名条则保留原高度。 */
        private int bannerHeight() {
            int height = image.getHeight(), width = image.getWidth(), bottom = 0;
            for (int y = 0; y < height / 4; y++) {
                int dark = 0;
                for (int x = 0; x < width; x++) {
                    int rgb = image.getRGB(x, y);
                    if ((rgb >> 16 & 255) < DARK_THRESHOLD && (rgb >> 8 & 255) < DARK_THRESHOLD
                            && (rgb & 255) < DARK_THRESHOLD) { dark++; }
                }
                if (dark > width * BANNER_DARK_FRACTION) { bottom = y + 1; }
                else if (y > height * .025) { break; }
            }
            return bottom >= height * .03 && bottom < height * .22 ? bottom : 0;
        }
    }
}
