package com.example.rawcam;

/**
 * HDR by exposure fusion, plain Java. Each area takes most from the frame that
 * exposed it well, so bright skies and dark corners both keep detail.
 */
final class Fuse {
    private static final int BLOCK = 16;

    private static int luma(int c) {
        return (((c >> 16) & 255) * 3 + ((c >> 8) & 255) * 6 + (c & 255)) / 10;
    }

    /** Brightness below which the given share of the picture falls. */
    private static int level(int[] p, double share) {
        int[] histogram = new int[256];
        int count = 0;
        for (int i = 0; i < p.length; i += 31, count++) histogram[luma(p[i])]++;
        int wanted = (int) (count * share), seen = 0;
        for (int v = 0; v < 256; v++) {
            seen += histogram[v];
            if (seen > wanted) return v;
        }
        return 255;
    }

    /**
     * Movement between two exposures. Comparing "above or below the median" ignores
     * the brightness difference (Ward's method).
     */
    static int[] align(int[] base, int[] other, int w, int h) {
        // Pick a split point that is neither pure black nor pure white in either frame.
        int middle = 0, otherMiddle = 0;
        for (double share : new double[]{0.5, 0.3, 0.7, 0.15, 0.85}) {
            middle = level(base, share);
            otherMiddle = level(other, share);
            if (Math.min(middle, otherMiddle) > 8 && Math.max(middle, otherMiddle) < 247) break;
        }
        int bx = 0, by = 0;
        for (int step = 16; step >= 1; step /= 2) {
            double lowest = Double.MAX_VALUE;
            int nx = bx, ny = by;
            int stride = Math.max(3, step) | 1;
            for (int dy = by - step; dy <= by + step; dy += step) {
                for (int dx = bx - step; dx <= bx + step; dx += step) {
                    int wrong = 0, used = 0;
                    for (int y = 80; y < h - 80; y += stride) {
                        for (int x = 80; x < w - 80; x += stride) {
                            int xx = x + dx, yy = y + dy;
                            if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue;
                            int a = luma(base[y * w + x]);
                            if (Math.abs(a - middle) < 6) continue;  // too close to call
                            used++;
                            if (a > middle != luma(other[yy * w + xx]) > otherMiddle) wrong++;
                        }
                    }
                    double error = used < 16 ? Double.MAX_VALUE : (double) wrong / used;
                    if (error < lowest) {
                        lowest = error;
                        nx = dx;
                        ny = dy;
                    }
                }
            }
            bx = nx;
            by = ny;
        }
        return new int[]{bx, by};
    }

    /** frames[reference] is overwritten with the result. */
    static int[] fuse(int[][] frames, int reference, int w, int h) {
        int n = frames.length, across = w / BLOCK + 1, down = h / BLOCK + 1;
        int[][] move = new int[n][];
        float[][] weight = new float[n][across * down];
        for (int f = 0; f < n; f++) {
            move[f] = f == reference ? new int[]{0, 0} : align(frames[reference], frames[f], w, h);
            for (int by = 0; by < down; by++) {
                for (int bx = 0; bx < across; bx++) {
                    float sum = 0;
                    for (int j = 2; j < BLOCK; j += 4) {
                        for (int i = 2; i < BLOCK; i += 4) {
                            int x = Math.max(0, Math.min(w - 1, bx * BLOCK + i + move[f][0]));
                            int y = Math.max(0, Math.min(h - 1, by * BLOCK + j + move[f][1]));
                            float d = luma(frames[f][y * w + x]) - 125;
                            sum += (float) Math.exp(-d * d / (2 * 55f * 55f)) + 0.002f;
                        }
                    }
                    weight[f][by * across + bx] = sum / 16;
                }
            }
            // Smooth the map so there are no visible edges between areas.
            for (int pass = 0; pass < 3; pass++) weight[f] = blur(weight[f], across, down);
        }
        int[] out = frames[reference];
        for (int y = 0; y < h; y++) {
            float gy = Math.max(0, Math.min(down - 1.001f, (y - BLOCK / 2f) / BLOCK));
            int y0 = (int) gy;
            float fy = gy - y0;
            for (int x = 0; x < w; x++) {
                float gx = Math.max(0, Math.min(across - 1.001f, (x - BLOCK / 2f) / BLOCK));
                int x0 = (int) gx, at = y0 * across + x0;
                float fx = gx - x0, r = 0, g = 0, b = 0, total = 0;
                int own = out[y * w + x];
                for (int f = 0; f < n; f++) {
                    float[] m = weight[f];
                    float k = (m[at] * (1 - fx) + m[at + 1] * fx) * (1 - fy)
                            + (m[at + across] * (1 - fx) + m[at + across + 1] * fx) * fy;
                    int c = own;
                    if (f != reference) {
                        int xx = Math.max(0, Math.min(w - 1, x + move[f][0]));
                        int yy = Math.max(0, Math.min(h - 1, y + move[f][1]));
                        c = frames[f][yy * w + xx];
                    }
                    r += k * (c >> 16 & 255);
                    g += k * (c >> 8 & 255);
                    b += k * (c & 255);
                    total += k;
                }
                out[y * w + x] = 0xff000000 | Math.round(r / total) << 16
                        | Math.round(g / total) << 8 | Math.round(b / total);
            }
        }
        return out;
    }

    private static float[] blur(float[] m, int w, int h) {
        float[] out = new float[m.length];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float sum = 0;
                for (int j = -1; j <= 1; j++)
                    for (int i = -1; i <= 1; i++)
                        sum += m[Math.max(0, Math.min(h - 1, y + j)) * w + Math.max(0, Math.min(w - 1, x + i))];
                out[y * w + x] = sum / 9;
            }
        }
        return out;
    }
}
