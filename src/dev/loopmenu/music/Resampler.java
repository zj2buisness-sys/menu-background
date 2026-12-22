package dev.loopmenu.music;

/**
 * Stereo sample rate conversion with a windowed sinc (Kaiser window, polyphase). Push input, pull output.
 * The stream has no added delay and no gap where one push follows another.
 */
final class Resampler {
    private static final int TAPS = 96;
    private static final int MAX_PHASES = 1024;
    private static final double BETA = 8.5; // about 85 dB
    private static final int BLOCK = 2048;
    /** Damaged input can overshoot. */
    private static final float LIMIT = 2f;

    private final int taps;
    private final int up;
    private final int down;
    private final int phases;
    private final float[][] table; // one more phase than used, for interpolation
    private final float[] left;
    private final float[] right;
    private int filled;
    private int pos;
    private int phase;

    Resampler(int from, int to) {
        if (from < 1000 || from > 400_000 || to < 1000 || to > 400_000) {
            throw new IllegalArgumentException("rate " + from);
        }
        int g = gcd(from, to);
        up = to / g;
        down = from / g;
        phases = Math.min(up, MAX_PHASES);
        double ratio = Math.min(1.0, (double) to / from);
        taps = ((int) Math.ceil(TAPS / ratio) + 1) & ~1;
        // Cutoff in cycles per input sample. Slightly below the lower Nyquist rate against images and aliases.
        double cutoff = 0.5 * ratio * 0.975;
        table = new float[phases + 1][taps];
        double[] h = new double[taps];
        double half = taps / 2.0;
        for (int p = 0; p <= phases; p++) {
            double centre = taps / 2 - 1 + (double) p / phases;
            double sum = 0;
            for (int k = 0; k < taps; k++) {
                double t = k - centre;
                double x = 2 * cutoff * t;
                double sinc = Math.abs(x) < 1e-9 ? 1 : Math.sin(Math.PI * x) / (Math.PI * x);
                double w = t / half;
                h[k] = sinc * bessel(BETA * Math.sqrt(Math.max(0, 1 - w * w)));
                sum += h[k];
            }
            for (int k = 0; k < taps; k++) {
                table[p][k] = (float) (h[k] / sum);
            }
        }
        left = new float[taps + BLOCK];
        right = new float[taps + BLOCK];
        reset();
    }

    void reset() {
        java.util.Arrays.fill(left, 0f);
        java.util.Arrays.fill(right, 0f);
        filled = taps / 2 - 1; // so that the first output sits on the first input
        pos = 0;
        phase = 0;
    }

    /** Takes as much input as fits, at least one frame if pull() had nothing left, and returns the count. */
    int push(float[] inL, float[] inR, int offset, int max) {
        if (pos > 0) {
            int drop = Math.min(pos, filled);
            filled -= drop;
            System.arraycopy(left, drop, left, 0, filled);
            System.arraycopy(right, drop, right, 0, filled);
            pos -= drop;
        }
        int n = Math.min(max, left.length - filled);
        System.arraycopy(inL, offset, left, filled, n);
        System.arraycopy(inR, offset, right, filled, n);
        filled += n;
        return n;
    }

    /** Writes up to max frames and returns the count, 0 if more input is needed. */
    int pull(float[] outL, float[] outR, int offset, int max) {
        int done = 0;
        while (done < max && pos + taps <= filled) {
            float l = 0;
            float r = 0;
            if (phases == up) {
                float[] h = table[phase];
                for (int k = 0, i = pos; k < taps; k++, i++) {
                    l += left[i] * h[k];
                    r += right[i] * h[k];
                }
            } else {
                double at = (double) phase * phases / up;
                int p = (int) at;
                float b = (float) (at - p);
                float a = 1 - b;
                float[] h = table[p];
                float[] h2 = table[p + 1];
                for (int k = 0, i = pos; k < taps; k++, i++) {
                    float c = a * h[k] + b * h2[k];
                    l += left[i] * c;
                    r += right[i] * c;
                }
            }
            outL[offset + done] = Math.max(-LIMIT, Math.min(LIMIT, l));
            outR[offset + done] = Math.max(-LIMIT, Math.min(LIMIT, r));
            done++;
            phase += down;
            pos += phase / up;
            phase %= up;
        }
        return done;
    }

    private static double bessel(double x) {
        double sum = 1;
        double term = 1;
        for (int k = 1; k < 60 && term > sum * 1e-12; k++) {
            term *= (x / (2 * k)) * (x / (2 * k));
            sum += term;
        }
        return sum;
    }

    private static int gcd(int a, int b) {
        return b == 0 ? a : gcd(b, a % b);
    }
}
