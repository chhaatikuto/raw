package com.example.rawcam;

import java.util.List;

/**
 * Doubles resolution from several handheld frames. Each frame's sub-pixel shift is
 * measured, and its samples are placed on a finer grid. Plain Java, no model.
 */
final class SuperRes {
    private static final int TILE = 128, STRIP = 128, SEARCH = 24;

    private static int luma(int c) {
        return (((c >> 16) & 255) * 3 + ((c >> 8) & 255) * 6 + (c & 255)) / 10;
    }

    private static double error(int[] a, int[] b, int w, int h, int x0, int y0, int x1, int y1,
                                int dx, int dy, int step) {
        long sum = 0;
        int n = 0;
        for (int y = y0; y < y1; y += step) {
            if (y + dy < 0 || y + dy >= h) continue;
            for (int x = x0; x < x1; x += step) {
                if (x + dx < 0 || x + dx >= w) continue;
                int d = luma(a[y * w + x]) - luma(b[(y + dy) * w + x + dx]);
                sum += d * d;
                n++;
            }
        }
        return n < 16 ? Double.MAX_VALUE : (double) sum / n;
    }

    /** Lowest point of the parabola through three errors, between -0.5 and 0.5. */
    private static float fraction(double before, double at, double after) {
        double curve = before - 2 * at + after;
        if (curve <= 0 || before == Double.MAX_VALUE || after == Double.MAX_VALUE) return 0;
        return (float) Math.max(-0.5, Math.min(0.5, (before - after) / (2 * curve)));
    }

    /** Shift of one tile, in small-picture pixels with a fractional part. */
    private static float[] shift(int[] base, int[] other, int w, int h, int x0, int y0, int x1, int y1,
                                 int cx, int cy, int radius, int step) {
        int bx = cx, by = cy;
        double low = Double.MAX_VALUE;
        for (int dy = cy - radius; dy <= cy + radius; dy++) {
            for (int dx = cx - radius; dx <= cx + radius; dx++) {
                double e = error(base, other, w, h, x0, y0, x1, y1, dx, dy, step);
                if (e < low) {
                    low = e;
                    bx = dx;
                    by = dy;
                }
            }
        }
        float fx = fraction(error(base, other, w, h, x0, y0, x1, y1, bx - 1, by, step), low,
                error(base, other, w, h, x0, y0, x1, y1, bx + 1, by, step));
        float fy = fraction(error(base, other, w, h, x0, y0, x1, y1, bx, by - 1, step), low,
                error(base, other, w, h, x0, y0, x1, y1, bx, by + 1, step));
        return new float[]{bx + fx, by + fy};
    }

    private static float between(int[] p, int w, int h, float x, float y, int bits) {
        x = Math.max(0, Math.min(w - 1.001f, x));
        y = Math.max(0, Math.min(h - 1.001f, y));
        int ix = (int) x, iy = (int) y, at = iy * w + ix;
        float ax = x - ix, ay = y - iy;
        float top = (p[at] >> bits & 255) * (1 - ax) + (p[at + 1] >> bits & 255) * ax;
        float bottom = (p[at + w] >> bits & 255) * (1 - ax) + (p[at + w + 1] >> bits & 255) * ax;
        return top * (1 - ay) + bottom * ay;
    }

    /** frames.get(0) is the reference. The result is 2w by 2h. */
    static int[] upscale(List<int[]> frames, int w, int h) {
        int[] base = frames.get(0);
        int across = (w + TILE - 1) / TILE, down = (h + TILE - 1) / TILE;
        float[][][] shifts = new float[frames.size()][across * down][2];
        for (int f = 1; f < frames.size(); f++) {
            int[] other = frames.get(f);
            float[] whole = shift(base, other, w, h, 0, 0, w, h, 0, 0, SEARCH, 13);
            for (int t = 0; t < across * down; t++) {
                int x0 = t % across * TILE, y0 = t / across * TILE;
                shifts[f][t] = shift(base, other, w, h, x0, y0, Math.min(w, x0 + TILE),
                        Math.min(h, y0 + TILE), Math.round(whole[0]), Math.round(whole[1]), 2, 3);
            }
        }
        int outW = w * 2, outH = h * 2;
        int[] out = new int[outW * outH];
        float[] r = new float[outW * STRIP], g = new float[outW * STRIP], b = new float[outW * STRIP];
        float[] total = new float[outW * STRIP];
        for (int top = 0; top < outH; top += STRIP) {
            int rows = Math.min(STRIP, outH - top);
            java.util.Arrays.fill(r, 0);
            java.util.Arrays.fill(g, 0);
            java.util.Arrays.fill(b, 0);
            java.util.Arrays.fill(total, 0);
            for (int f = 0; f < frames.size(); f++) {
                int[] p = frames.get(f);
                for (int row = 0; row < rows; row++) {
                    float y = (top + row + 0.5f) / 2 - 0.5f;
                    int tileRow = Math.min(down - 1, (top + row) / 2 / TILE) * across;
                    for (int X = 0; X < outW; X++) {
                        float x = (X + 0.5f) / 2 - 0.5f;
                        float[] d = shifts[f][tileRow + X / 2 / TILE];
                        float px = x + d[0], py = y + d[1];
                        int qx = Math.round(px), qy = Math.round(py);
                        if (qx < 0 || qy < 0 || qx >= w || qy >= h) continue;
                        int c = p[qy * w + qx];
                        // Skip samples that disagree with the reference: something moved.
                        if (f > 0 && Math.abs(luma(c) - (between(base, w, h, qx - d[0], qy - d[1], 8))) > 90)
                            continue;
                        float ex = (qx - px) * 2, ey = (qy - py) * 2;
                        float weight = (float) Math.exp(-(ex * ex + ey * ey) / 0.3f);
                        int i = row * outW + X;
                        r[i] += weight * (c >> 16 & 255);
                        g[i] += weight * (c >> 8 & 255);
                        b[i] += weight * (c & 255);
                        total[i] += weight;
                    }
                }
            }
            for (int row = 0; row < rows; row++) {
                float y = (top + row + 0.5f) / 2 - 0.5f;
                for (int X = 0; X < outW; X++) {
                    int i = row * outW + X;
                    float x = (X + 0.5f) / 2 - 0.5f, spare = 0.04f;  // fills gaps between samples
                    float all = total[i] + spare;
                    int red = Math.round((r[i] + spare * between(base, w, h, x, y, 16)) / all);
                    int green = Math.round((g[i] + spare * between(base, w, h, x, y, 8)) / all);
                    int blue = Math.round((b[i] + spare * between(base, w, h, x, y, 0)) / all);
                    out[(top + row) * outW + X] = 0xff000000 | red << 16 | green << 8 | blue;
                }
            }
        }
        return out;
    }
}
