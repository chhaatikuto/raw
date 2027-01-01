package com.example.rawcam;

/**
 * Averages a burst of frames to cut noise while keeping real detail. Plain Java.
 * Frames are lined up tile by tile; pixels that moved are left out to avoid ghosts.
 */
final class Merge {
    private static final int TILE = 256, LIMIT = 30, SEARCH = 48;
    private final int width, height;
    private final int[] base;
    private final short[] red, green, blue;
    private final byte[] count;

    /** The reference array is reused for the result, to save memory. At most 8 frames. */
    Merge(int width, int height, int[] reference) {
        this.width = width;
        this.height = height;
        base = reference;
        int n = width * height;
        red = new short[n];
        green = new short[n];
        blue = new short[n];
        count = new byte[n];
        for (int i = 0; i < n; i++) put(i, reference[i]);
    }

    private void put(int at, int c) {
        red[at] += (c >> 16) & 255;
        green[at] += (c >> 8) & 255;
        blue[at] += c & 255;
        count[at]++;
    }

    private static int luma(int c) {
        return (((c >> 16) & 255) * 3 + ((c >> 8) & 255) * 6 + (c & 255)) / 10;
    }

    private double error(int[] frame, int x0, int y0, int x1, int y1, int dx, int dy, int step) {
        long sum = 0;
        int samples = 0;
        for (int y = y0; y < y1; y += step) {
            if (y + dy < 0 || y + dy >= height) continue;
            for (int x = x0; x < x1; x += step) {
                if (x + dx < 0 || x + dx >= width) continue;
                sum += Math.abs(luma(base[y * width + x]) - luma(frame[(y + dy) * width + x + dx]));
                samples++;
            }
        }
        return samples < 16 ? Double.MAX_VALUE : (double) sum / samples;
    }

    private int[] search(int[] frame, int x0, int y0, int x1, int y1, int cx, int cy,
                         int radius, int move, int step) {
        int[] best = {cx, cy};
        double lowest = error(frame, x0, y0, x1, y1, cx, cy, step);
        for (int dy = cy - radius; dy <= cy + radius; dy += move) {
            for (int dx = cx - radius; dx <= cx + radius; dx += move) {
                double e = error(frame, x0, y0, x1, y1, dx, dy, step);
                if (e < lowest) {
                    lowest = e;
                    best[0] = dx;
                    best[1] = dy;
                }
            }
        }
        return best;
    }

    /** Brightness shrunk four times: smooth enough to find the movement reliably. */
    private int[] shrink(int[] frame) {
        int w = width / 4, h = height / 4;
        int[] out = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int sum = 0;
                for (int j = 0; j < 4; j++)
                    for (int i = 0; i < 4; i++) sum += luma(frame[(y * 4 + j) * width + x * 4 + i]);
                out[y * w + x] = sum / 16;
            }
        }
        return out;
    }

    private int[] smallBase;

    private int[] rough(int[] frame) {
        if (smallBase == null) smallBase = shrink(base);
        int[] other = shrink(frame);
        int w = width / 4, h = height / 4, radius = SEARCH / 4;
        int[] best = {0, 0};
        double lowest = Double.MAX_VALUE;
        for (int dy = -radius; dy <= radius; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                long sum = 0;
                int samples = 0;
                for (int y = radius; y < h - radius; y += 3) {
                    for (int x = radius; x < w - radius; x += 3) {
                        sum += Math.abs(smallBase[y * w + x] - other[(y + dy) * w + x + dx]);
                        samples++;
                    }
                }
                double e = (double) sum / Math.max(1, samples);
                if (e < lowest) {
                    lowest = e;
                    best[0] = dx * 4;
                    best[1] = dy * 4;
                }
            }
        }
        return best;
    }

    void add(int[] frame) {
        // Rough shift of the whole picture first, then a fine adjustment for each tile.
        int[] rough = rough(frame);
        int[] global = search(frame, 0, 0, width, height, rough[0], rough[1], 4, 1, 7);
        for (int y0 = 0; y0 < height; y0 += TILE) {
            for (int x0 = 0; x0 < width; x0 += TILE) {
                int x1 = Math.min(width, x0 + TILE), y1 = Math.min(height, y0 + TILE);
                int[] d = search(frame, x0, y0, x1, y1, global[0], global[1], 3, 1, 3);
                for (int y = y0; y < y1; y++) {
                    if (y + d[1] < 0 || y + d[1] >= height) continue;
                    for (int x = x0; x < x1; x++) {
                        if (x + d[0] < 0 || x + d[0] >= width) continue;
                        int c = frame[(y + d[1]) * width + x + d[0]];
                        int at = y * width + x;
                        if (Math.abs(luma(c) - luma(base[at])) <= LIMIT) put(at, c);
                    }
                }
            }
        }
    }

    /** Returns the merged picture, with gentle sharpening (0 for none). */
    int[] finish(float amount) {
        for (int i = 0; i < base.length; i++) {
            int n = count[i], half = n / 2;
            base[i] = 0xff000000 | (red[i] + half) / n << 16 | (green[i] + half) / n << 8 | (blue[i] + half) / n;
        }
        if (amount <= 0) return base;
        int[] above = new int[width], here = new int[width];
        System.arraycopy(base, 0, above, 0, width);
        for (int y = 1; y < height - 1; y++) {
            System.arraycopy(base, y * width, here, 0, width);
            for (int x = 1; x < width - 1; x++) {
                int c = here[x];
                int around = (luma(above[x]) + luma(base[(y + 1) * width + x])
                        + luma(here[x - 1]) + luma(here[x + 1])) / 4;
                int extra = luma(c) - around;
                if (Math.abs(extra) < 3) continue;  // leave faint noise alone
                int add = Math.max(-20, Math.min(20, Math.round(extra * amount)));
                base[y * width + x] = 0xff000000 | clip((c >> 16 & 255) + add) << 16
                        | clip((c >> 8 & 255) + add) << 8 | clip((c & 255) + add);
            }
            System.arraycopy(here, 0, above, 0, width);
        }
        return base;
    }

    private static int clip(int v) {
        return v < 0 ? 0 : v > 255 ? 255 : v;
    }
}
