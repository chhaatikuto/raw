package com.example.rawcam;

import java.util.ArrayList;
import java.util.List;

/** Basic left-to-right sweep panorama. Plain Java: finds the sideways shift between frames. */
final class Panorama {
    static final int ADDED = 0, WAITING = 1, LOST = 2, FULL = 3;
    private static final int MAX_WIDTH = 8000;

    final int width, height;
    private final List<int[]> strips = new ArrayList<>();  // each strip is (columns x height)
    private int[] previous;
    private int total;

    Panorama(int width, int height) {
        this.width = width;
        this.height = height;
    }

    int add(int[] frame) {
        if (previous == null) {
            previous = frame.clone();
            append(frame, 0, width / 2);
            return ADDED;
        }
        int best = 0;
        double bestError = Double.MAX_VALUE;
        for (int dx = 0; dx <= width / 3; dx++) {
            long sum = 0;
            int count = 0;
            for (int y = 0; y < height; y += 6) {
                for (int x = 0; x + dx < width; x += 3) {
                    sum += Math.abs(gray(previous[y * width + x + dx]) - gray(frame[y * width + x]));
                    count++;
                }
            }
            double error = (double) sum / count;
            if (error < bestError) {
                bestError = error;
                best = dx;
            }
        }
        if (bestError > 28) return LOST;
        if (best < 6) return WAITING;
        if (total + best + width / 2 > MAX_WIDTH) return FULL;
        append(frame, width / 2 - best, width / 2);
        previous = frame.clone();
        return ADDED;
    }

    /** Width of the finished picture. */
    int resultWidth() {
        return previous == null ? 0 : total + width - width / 2;
    }

    int[] result() {
        int w = resultWidth();
        int[] out = new int[w * height];
        int at = 0;
        for (int[] strip : strips) {
            int columns = strip.length / height;
            for (int y = 0; y < height; y++) System.arraycopy(strip, y * columns, out, y * w + at, columns);
            at += columns;
        }
        for (int y = 0; y < height; y++)
            System.arraycopy(previous, y * width + width / 2, out, y * w + at, width - width / 2);
        return out;
    }

    private void append(int[] frame, int from, int to) {
        int[] strip = new int[(to - from) * height];
        for (int y = 0; y < height; y++)
            System.arraycopy(frame, y * width + from, strip, y * (to - from), to - from);
        strips.add(strip);
        total += to - from;
    }

    private static int gray(int c) {
        return (((c >> 16) & 255) * 3 + ((c >> 8) & 255) * 6 + (c & 255)) / 10;
    }
}
