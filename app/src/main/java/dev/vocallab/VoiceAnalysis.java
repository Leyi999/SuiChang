package dev.vocallab;

/** Streaming mono PCM16 analysis. One instance per recording, on the recording thread. */
public final class VoiceAnalysis {
    private static final String[] NAMES =
        {"C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B"};
    private final int stride, span, minLag, maxLag;
    private final double analysisRate;
    private final float[] signal;
    private final double[] yin;
    private int head, filled, subtotal, count, hotRun;
    private long samples, warnUntil;
    private final int rate;
    private final Spectrum spectrum;
    private double lastHz, lowerCandidate;
    private long lowerSince;
    private long lastVoicedMs;

    public VoiceAnalysis(int sampleRate) {
        if (sampleRate < 8000) throw new IllegalArgumentException("sampleRate");
        rate = sampleRate;
        spectrum = new Spectrum(rate);
        stride = Math.max(1, rate / 16000);
        analysisRate = rate / (double) stride;
        minLag = (int) (analysisRate / 1250);
        maxLag = (int) Math.ceil(analysisRate / 60);
        span = (int) Math.ceil(analysisRate * 0.025);
        int size = span + maxLag + 2;
        signal = new float[2 * size];
        yin = new double[maxLag + 2];
    }

    public static final class Frame {
        public final double hz, peakDb, rmsDb;
        public final boolean nearFull;
        public final long timeMs;
        public final byte[] noteDb = new byte[128];
        public final float[] spectrum = new float[Spectrum.BANDS];
        // Summed squared FFT magnitudes per band. Never average display peaks for energy ratios.
        public final float[] bandPower = new float[Spectrum.BANDS];
        public final float[] harmonics = new float[Spectrum.HARMONICS];
        Frame(double freq, double peak, double rms, boolean hot, long time) {
            hz = freq;
            peakDb = db(peak);
            rmsDb = db(rms);
            nearFull = hot;
            timeMs = time;
        }
    }

    /** Analyze an independent trailing block (ideally 64 ms) at a playback cursor. */
    public Frame analyzeWindow(short[] data, int length, long endTimeMs) {
        head = filled = subtotal = count = hotRun = 0;
        samples = warnUntil = 0;
        lastHz = lowerCandidate = 0;
        spectrum.reset();
        return analyze(data, length, endTimeMs);
    }

    public Frame process(short[] data, int length) {
        return analyze(data, length, (samples + length) * 1000 / rate);
    }

    /** Continue streaming analysis of a recording at an absolute file timestamp. */
    Frame processAt(short[] data, int length, long endTimeMs) {
        return analyze(data, length, endTimeMs);
    }

    private Frame analyze(short[] data, int length, long endTimeMs) {
        if (length < 1 || length > data.length) throw new IllegalArgumentException("length");
        int max = 0;
        double sum = 0;
        final int size = signal.length / 2;
        for (int i = 0; i < length; i++) {
            int x = data[i], abs = Math.abs(x);
            max = Math.max(max, abs);
            sum += (double) x * x;
            samples++;
            hotRun = abs >= 32440 ? hotRun + 1 : 0;
            if (hotRun >= 3) warnUntil = samples + rate;
            subtotal += x;
            if (++count == stride) {
                signal[head] = signal[head + size] = subtotal / (float) stride;
                head = (head + 1) % size;
                if (filled < size) filled++;
                subtotal = count = 0;
            }
        }
        double rms = Math.sqrt(sum / length);
        spectrum.transform(data, length);
        if (rms < 46 || endTimeMs <= lastVoicedMs || endTimeMs - lastVoicedMs > 75) lastHz = 0;
        double f = filled == size && rms >= 46 ? estimate() : 0;
        if (f > 0) {
            lastHz = f;
            lastVoicedMs = endTimeMs;
        }
        Frame result = new Frame(f, max, rms, samples < warnUntil, endTimeMs);
        spectrum.noteLevels(result.noteDb);
        spectrum.measure(f, result.spectrum, result.bandPower, result.harmonics);
        return result;
    }

    private double estimate() {
        // Cumulative mean normalized difference (YIN), same comparison span at every lag.
        double running = 0;
        for (int lag = 1; lag <= maxLag + 1; lag++) {
            double diff = 0;
            for (int i = head; i < head + span; i++) {
                double v = signal[i] - signal[i + lag];
                diff += v * v;
            }
            running += diff;
            yin[lag] = running == 0 ? 1 : diff * lag / running;
        }
        int best = 0;
        for (int i = minLag; i <= maxLag; i++) {
            if (yin[i] < 0.14 && yin[i] <= yin[i - 1] && yin[i] < yin[i + 1]) {
                best = i;
                break;
            }
        }
        if (best == 0) return trackSlide(0, 1);
        // A weak fundamental under a strong second harmonic can produce a half-period dip.
        // Compare interpolated minima to avoid halving a pure high note on rounding error.
        double first = minimum(best);
        int margin = Math.max(2, best / 20);
        for (int i = Math.max(best + 1, best * 2 - margin); i <= Math.min(maxLag, best * 2 + margin); i++) {
            if (yin[i] <= yin[i - 1] && yin[i] < yin[i + 1] && first > 0.012
                    && minimum(i) < first * 0.35) {
                best = i;
                break;
            }
        }
        double freq = analysisRate / (best + offset(best));
        return trackSlide(freq >= 60 && freq <= 1250 ? freq : 0, minimum(best));
    }

    // A glide can weaken the first YIN trough while a double/triple period
    // passes the normal threshold. Require both a local trough and a spectral
    // peak near the preceding pitch. Never manufacture a pitch from history.
    private double trackSlide(double detected, double error) {
        // A very clean period or a sustained lower note may be a real octave
        // change, even if its second harmonic is louder than its fundamental.
        if (lastHz == 0 || detected >= lastHz * .8 || error < .001) {
            lowerCandidate = 0;
            return detected;
        }
        if (detected == 0 || error > .02) {
            lowerCandidate = 0;
        } else if (Math.abs(detected - lowerCandidate) > detected * .025) {
            lowerCandidate = detected;
            lowerSince = samples;
        } else if (samples - lowerSince >= rate / 10) {
            return detected;
        }
        double peak = spectrum.dominantHz();
        if (peak < lastHz * .85 || peak > lastHz * 1.18) return detected;
        // The YIN interval and the FFT window have different centers. Allow
        // extra separation on a fast slide only when the normal pass missed.
        double tolerance = Math.max(12, peak * (detected == 0 ? .12 : .045));
        int start = Math.max(minLag, (int) (analysisRate / (peak + tolerance)));
        int end = Math.min(maxLag, (int) Math.ceil(analysisRate / (peak - tolerance)));
        for (int i = start; i <= end; i++) {
            if (yin[i] > yin[i - 1] || yin[i] >= yin[i + 1] || minimum(i) > .60) continue;
            double candidate = analysisRate / (i + offset(i));
            if (candidate < lastHz * .86 || candidate > lastHz * 1.16) continue;
            if (minimum(i) > .32 && Math.abs(candidate - peak) > peak * .025) continue;
            if (candidate >= 60 && candidate <= 1250 && Math.abs(candidate - peak) <= tolerance)
                return candidate;
        }
        return detected;
    }

    private double offset(int i) {
        double denom = yin[i - 1] + yin[i + 1] - 2 * yin[i];
        return denom <= 0 ? 0 : 0.5 * (yin[i - 1] - yin[i + 1]) / denom;
    }

    private double minimum(int i) {
        return yin[i] + 0.25 * (yin[i + 1] - yin[i - 1]) * offset(i);
    }

    private static double db(double raw) {
        return raw == 0 ? -120 : 20 * Math.log10(raw / 32768.0);
    }

    public static double midi(double hz) {
        return 69 + 12 * Math.log(hz / 440.0) / Math.log(2);
    }
    public static int cents(double hz) {
        double m = midi(hz);
        return (int) Math.round((m - Math.round(m)) * 100);
    }
    public static String note(int midi) {
        return NAMES[Math.floorMod(midi, 12)] + (Math.floorDiv(midi, 12) - 1);
    }
}
