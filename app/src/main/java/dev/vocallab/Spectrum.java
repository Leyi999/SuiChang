package dev.vocallab;

import java.util.Arrays;

/** Hann-windowed, single-sided peak spectrum of the microphone only, in dBFS. */
final class Spectrum {
    static final int BANDS = 160, HARMONICS = 134;
    static final float HZ_PER_BAND = 50f;
    private final int size, rate;
    private final short[] pcm;
    private final int[] reversed;
    private final double[] real, imaginary, cosine, sine, window, power;
    private int next;

    Spectrum(int sampleRate) {
        rate = sampleRate;
        size = rate >= 32000 ? 2048 : 1024;
        pcm = new short[size];
        reversed = new int[size];
        real = new double[size];
        imaginary = new double[size];
        window = new double[size];
        cosine = new double[size / 2];
        sine = new double[size / 2];
        power = new double[size / 2 + 1];
        int shift = Integer.numberOfLeadingZeros(size) + 1;
        for (int i = 0; i < size; i++) {
            reversed[i] = Integer.reverse(i) >>> shift;
            double angle = 2 * Math.PI * i / size;
            window[i] = (0.5 - 0.5 * Math.cos(angle)) * 4 / (size * 32768.0);
            if (i < size / 2) {
                cosine[i] = Math.cos(angle);
                sine[i] = -Math.sin(angle);
            }
        }
    }

    void reset() {
        Arrays.fill(pcm, (short) 0);
        next = 0;
    }

    void analyze(short[] samples, int count, double hz, float[] bands, float[] bandPower, float[] harmonics) {
        for (int i = Math.max(0, count - size); i < count; i++) {
            pcm[next] = samples[i];
            next = (next + 1) & (size - 1);
        }
        double mean = 0;
        for (short value : pcm) mean += value;
        mean /= size;
        for (int i = 0; i < size; i++) {
            real[reversed[i]] = (pcm[(next + i) & (size - 1)] - mean) * window[i];
            imaginary[i] = 0;
        }
        for (int span = 2; span <= size; span *= 2) {
            int half = span / 2, increment = size / span;
            for (int base = 0; base < size; base += span) {
                for (int j = 0, phase = 0; j < half; j++, phase += increment) {
                    int a = base + j, b = a + half;
                    double re = cosine[phase] * real[b] - sine[phase] * imaginary[b];
                    double im = sine[phase] * real[b] + cosine[phase] * imaginary[b];
                    real[b] = real[a] - re;
                    imaginary[b] = imaginary[a] - im;
                    real[a] += re;
                    imaginary[a] += im;
                }
            }
        }
        Arrays.fill(bands, -120f);
        Arrays.fill(bandPower, 0f);
        Arrays.fill(harmonics, -120f);
        double step = rate / (double) size;
        for (int i = 1; i < power.length; i++) {
            power[i] = real[i] * real[i] + imaginary[i] * imaginary[i];
            int band = (int) (i * step / HZ_PER_BAND);
            if (band < bands.length) {
                bands[band] = Math.max(bands[band], db(power[i]));
                bandPower[band] += (float) power[i];
            }
        }
        if (hz <= 0) return;
        // A harmonic marker needs an observed local maximum, not only a predicted multiple.
        for (int k = 1; k <= harmonics.length && hz*k < BANDS*HZ_PER_BAND; k++) {
            int center = (int) Math.round(hz * k / step);
            int radius = Math.max(1, (int) Math.round(Math.min(hz * 0.2, hz * k * 0.015) / step));
            for (int i = Math.max(1, center-radius); i <= Math.min(power.length-2, center+radius); i++) {
                if (power[i] >= power[i-1] && power[i] >= power[i+1]) {
                    harmonics[k-1] = Math.max(harmonics[k-1], db(power[i]));
                }
            }
        }
    }

    private static float db(double squared) {
        return squared > 1e-12 ? (float) (10 * Math.log10(squared)) : -120f;
    }
}
