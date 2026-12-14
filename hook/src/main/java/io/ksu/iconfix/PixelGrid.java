package io.ksu.iconfix;

/**
 * Pure-JVM ARGB_8888 pixel buffer so IconAnalyzer and IconReconstructor
 * can be unit-tested on macOS without Android Bitmap dependencies.
 */
public final class PixelGrid {
    public static final class Bounds {
        public final int left;
        public final int top;
        public final int right;   // inclusive
        public final int bottom;  // inclusive

        public Bounds(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        public int width() {
            return right >= left ? (right - left + 1) : 0;
        }

        public int height() {
            return bottom >= top ? (bottom - top + 1) : 0;
        }

        public boolean isEmpty() {
            return width() <= 0 || height() <= 0;
        }

        public Bounds inset(int dx, int dy) {
            int nl = left + dx;
            int nt = top + dy;
            int nr = right - dx;
            int nb = bottom - dy;
            if (nl > nr || nt > nb) return this;
            return new Bounds(nl, nt, nr, nb);
        }
    }

    public final int width;
    public final int height;
    public final int[] pixels;

    public PixelGrid(int width, int height) {
        this(width, height, new int[width * height]);
    }

    public PixelGrid(int width, int height, int[] pixels) {
        this.width = width;
        this.height = height;
        this.pixels = pixels;
    }

    public int get(int x, int y) {
        return pixels[y * width + x];
    }

    public void set(int x, int y, int argb) {
        pixels[y * width + x] = argb;
    }
}
