package dev.vocallab;

import java.util.Arrays;

/** Hann-windowed, single-sided peak spectrum of the microphone only, in dBFS. */
final class Spectrum {
    static final int BANDS = 160, HARMONICS = 134;
    static final float HZ_PER_BAND = 50f;
    private final int size, rate;
    private final short[] pcm;
    private final int[] reversed;
    private final double[] noteBins = new double[128];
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
        for (int n = 0; n < noteBins.length; n++)
            noteBins[n] = 440 * Math.pow(2, (n - 69) / 12.0) * size / rate;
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

    void transform(short[] samples, int count) {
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
        for (int i = 1; i < power.length; i++) {
            power[i] = real[i] * real[i] + imaginary[i] * imaginary[i];
        }
    }

    /** A narrow measured peak can corroborate an ambiguous period during a slide. */
    double dominantHz() {
        double total = 0;
        int peak = 1;
        for (int i = 1; i < power.length; i++) {
            total += power[i];
            if (power[i] > power[peak]) peak = i;
        }
        if (peak < 2 || peak >= power.length - 1 || total < 1e-10) return 0;
        double a = power[peak - 1], b = power[peak], c = power[peak + 1];
        if (a + b + c < total * .4 || 2 * b <= a + c) return 0;
        return (peak + .5 * (c - a) / (2 * b - a - c)) * rate / size;
    }

    // Resample the measured FFT onto the piano scale before grouping into 50 Hz bins.
    // These are display levels; a bright band need not be a sung fundamental.
    void noteLevels(byte[] levels) {
        for (int n = 0; n < levels.length; n++) {
            double bin = noteBins[n];
            int k = (int) bin;
            if (k < 1 || k >= power.length - 1) {
                levels[n] = -120;
                continue;
            }
            double p = power[k] + (power[k + 1] - power[k]) * (bin - k);
            // Preserve peaks between note centers when a semitone spans several bins.
            int end = Math.min(power.length - 1, (int) (bin * 1.029302));
            for (int i = (int) Math.ceil(bin / 1.029302); i <= end; i++)
                p = Math.max(p, power[i]);
            levels[n] = (byte) Math.min(0, Math.round(db(p)));
        }
    }

    void measure(VoiceAnalysis.Frame frame) {
        double hz = frame.hz;
        float[] bands = frame.spectrum, harmonics = frame.harmonics;
        Arrays.fill(bands, -120f);
        double total = 0, selected = 0;
        Arrays.fill(harmonics, -120f);
        double step = rate / (double) size;
        for (int i = 1; i < power.length; i++) {
            int band = (int) (i * step / HZ_PER_BAND);
            if (band >= bands.length) break;
            bands[band] = Math.max(bands[band], db(power[i]));
            total += power[i];
            if (band >= 2000 / HZ_PER_BAND && band < 4000 / HZ_PER_BAND) selected += power[i];
        }
        frame.power0to8k = total;
        frame.power2to4k = selected;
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
