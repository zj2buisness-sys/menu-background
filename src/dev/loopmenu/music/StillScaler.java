package dev.loopmenu.music;

import java.io.IOException;

/** Resizes pictures. Each new pixel is the average of the area that it covers, so nothing flickers or gets jagged. */
final class StillScaler {
    static final int MAX_WIDTH = 1920;
    static final int MAX_HEIGHT = 1080;
    private static final int ONE = 1 << 12;

    interface Rows {
        void read(int row, int[] into) throws IOException;
    }

    private final int[] row;
    private final int[] red;
    private final int[] green;
    private final int[] blue;
    private final int[] fromX;
    private final int[] fromY;
    private final short[][] weightX;
    private final short[][] weightY;

    /** From an area of a picture of fullW x fullH to dw x dh. */
    StillScaler(double x, double y, double w, double h, int fullW, int fullH, int dw, int dh) {
        row = new int[fullW];
        red = new int[dw];
        green = new int[dw];
        blue = new int[dw];
        fromX = new int[dw];
        fromY = new int[dh];
        weightX = weights(x, w, fullW, fromX);
        weightY = weights(y, h, fullH, fromY);
    }

    /** The size at which a picture is shown: at most 1920 x 1080. */
    static int[] fit(int w, int h) {
        double scale = Math.min(1, Math.min((double) MAX_WIDTH / w, (double) MAX_HEIGHT / h));
        return new int[] {Math.max(1, (int) Math.round(w * scale)), Math.max(1, (int) Math.round(h * scale))};
    }

    private static short[][] weights(double start, double length, int full, int[] from) {
        short[][] all = new short[from.length][];
        double step = length / from.length;
        for (int i = 0; i < from.length; i++) {
            double a = Math.max(0, start + i * step);
            double b = Math.min(full, start + (i + 1) * step);
            int first = Math.min(full - 1, (int) (a + 1e-6));
            int last = Math.max(first + 1, Math.min(full, (int) Math.ceil(b - 1e-6)));
            short[] weights = new short[last - first];
            int left = ONE;
            int largest = 0;
            for (int k = 0; k < weights.length; k++) {
                double part = Math.min(b, first + k + 1) - Math.max(a, first + k);
                weights[k] = (short) Math.max(0, Math.min(ONE, Math.round(part / (b - a) * ONE)));
                left -= weights[k];
                largest = weights[k] > weights[largest] ? k : largest;
            }
            weights[largest] += (short) left;
            from[i] = first;
            all[i] = weights;
        }
        return all;
    }

    /** Fills those rows of the result that depend on the given rows of the picture. */
    void scale(Rows source, int[] into, int firstRow, int endRow) throws IOException {
        int dw = fromX.length;
        for (int y = 0; y < fromY.length; y++) {
            short[] down = weightY[y];
            if (fromY[y] >= endRow || fromY[y] + down.length <= firstRow) {
                continue;
            }
            for (int k = 0; k < down.length; k++) {
                source.read(fromY[y] + k, row);
                add(down[k], k == 0);
            }
            for (int x = 0, to = y * dw; x < dw; x++, to++) {
                into[to] = 0xFF000000 | red[x] + (1 << 17) >> 18 << 16 | green[x] + (1 << 17) >> 18 << 8
                        | blue[x] + (1 << 17) >> 18;
            }
        }
    }

    private void add(int down, boolean first) {
        int[] row = this.row;
        for (int x = 0; x < fromX.length; x++) {
            short[] across = weightX[x];
            int from = fromX[x];
            int r = 32;
            int g = 32;
            int b = 32;
            for (int k = 0; k < across.length; k++) {
                int color = row[from + k];
                int weight = across[k];
                r += (color >> 16 & 0xFF) * weight;
                g += (color >> 8 & 0xFF) * weight;
                b += (color & 0xFF) * weight;
            }
            red[x] = (first ? 0 : red[x]) + (r >> 6) * down;
            green[x] = (first ? 0 : green[x]) + (g >> 6) * down;
            blue[x] = (first ? 0 : blue[x]) + (b >> 6) * down;
        }
    }
}
