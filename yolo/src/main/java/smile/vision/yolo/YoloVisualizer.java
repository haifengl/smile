/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE YOLO is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * SMILE YOLO is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public
 * License along with SMILE YOLO. If not, see
 * <https://www.gnu.org/licenses/>.
 */
package smile.vision.yolo;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import smile.vision.yolo.result.*;

/** Draws results over images with Java 2D. */
public final class YoloVisualizer {
    /** The pairs of the 17 COCO person keypoints that a skeleton connects. */
    private static final int[][] SKELETON = {
            {0, 1}, {0, 2}, {1, 3}, {2, 4}, {5, 6}, {5, 7}, {7, 9}, {6, 8}, {8, 10},
            {5, 11}, {6, 12}, {11, 12}, {11, 13}, {13, 15}, {12, 14}, {14, 16}};

    private YoloVisualizer() {
    }

    /**
     * Returns a copy of an image with a result drawn over it.
     *
     * @param image the image that the result describes.
     * @param result the result.
     * @return the annotated copy.
     */
    public static BufferedImage draw(BufferedImage image, YoloResult result) {
        int width = image.getWidth(), height = image.getHeight();
        if (width != result.imageWidth() || height != result.imageHeight()) {
            throw new IllegalArgumentException("The result belongs to an image of another size");
        }
        var canvas = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = canvas.createGraphics();
        try {
            g.drawImage(image, 0, 0, null);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setStroke(new BasicStroke(Math.max(2, Math.round(Math.max(width, height) / 500f))));
            switch (result) {
                case DetectionResult r -> r.detections().forEach(d -> box(g, d.box(), d.classId(), text(d.label(), d.confidence())));
                case SegmentationResult r -> r.segmentations().forEach(s -> {
                    boolean[] mask = s.mask().toFullMask();
                    for (int p = 0; p < mask.length; p++) {
                        if (mask[p]) blend(canvas, p % width, p / width, color(s.classId()));
                    }
                    box(g, s.box(), s.classId(), text(s.label(), s.confidence()));
                });
                case PoseResult r -> r.poses().forEach(p -> {
                    box(g, p.box(), p.classId(), text(p.label(), p.confidence()));
                    var points = p.keypoints();
                    if (points.size() == 17) {
                        for (int[] bone : SKELETON) {
                            Keypoint a = points.get(bone[0]), b = points.get(bone[1]);
                            if (a.confidence() > 0.5 && b.confidence() > 0.5) {
                                g.drawLine(Math.round(a.x()), Math.round(a.y()), Math.round(b.x()), Math.round(b.y()));
                            }
                        }
                    }
                    int radius = Math.max(2, Math.max(width, height) / 300);
                    for (Keypoint k : points) {
                        if (k.confidence() > 0.5) {
                            g.fillOval(Math.round(k.x()) - radius, Math.round(k.y()) - radius, 2 * radius, 2 * radius);
                        }
                    }
                });
                case ObbResult r -> r.detections().forEach(d -> {
                    float[] c = d.box().xyxyxyxy();
                    g.setColor(color(d.classId()));
                    for (int i = 0; i < 8; i += 2) {
                        g.drawLine(Math.round(c[i]), Math.round(c[i + 1]), Math.round(c[(i + 2) % 8]), Math.round(c[(i + 3) % 8]));
                    }
                });
                case ClassificationResult r -> {
                    var top = r.topK().getFirst();
                    label(g, text(top.label(), top.probability()), 4, 4, color(top.classId()));
                }
                case SemanticResult r -> {
                    for (int p = 0; p < r.classMap().length; p++) blend(canvas, p % width, p / width, color(r.classMap()[p]));
                }
                case DepthResult r -> {
                    float range = Math.max(r.maxDepth() - r.minDepth(), 1e-6f);
                    for (int p = 0; p < r.depthMap().length; p++) {
                        float t = (r.depthMap()[p] - r.minDepth()) / range;
                        // Red is near and blue is far.
                        canvas.setRGB(p % width, p / width, Color.HSBtoRGB(0.7f * t, 1, 1));
                    }
                }
            }
        } finally {
            g.dispose();
        }
        return canvas;
    }

    private static String text(String label, float score) {
        return String.format(java.util.Locale.ROOT, "%s %.2f", label, score);
    }

    /** A distinct color per class: hues spaced by the golden ratio. */
    private static Color color(int classId) {
        return Color.getHSBColor((float) (classId * 0.618033988749895 % 1), 0.85f, 0.95f);
    }

    private static void box(Graphics2D g, BoundingBox b, int classId, String text) {
        Color color = color(classId);
        g.setColor(color);
        g.drawRect(Math.round(b.x1()), Math.round(b.y1()), Math.round(b.width()), Math.round(b.height()));
        label(g, text, Math.round(b.x1()), Math.round(b.y1()), color);
    }

    private static void label(Graphics2D g, String text, int x, int y, Color background) {
        var metrics = g.getFontMetrics();
        g.setColor(background);
        g.fillRect(x, y, metrics.stringWidth(text) + 4, metrics.getHeight());
        g.setColor(Color.BLACK);
        g.drawString(text, x + 2, y + metrics.getAscent());
        g.setColor(background);
    }

    private static void blend(BufferedImage image, int x, int y, Color color) {
        int p = image.getRGB(x, y);
        int red = (((p >> 16) & 0xff) + color.getRed()) / 2;
        int green = (((p >> 8) & 0xff) + color.getGreen()) / 2;
        int blue = ((p & 0xff) + color.getBlue()) / 2;
        image.setRGB(x, y, red << 16 | green << 8 | blue);
    }
}
