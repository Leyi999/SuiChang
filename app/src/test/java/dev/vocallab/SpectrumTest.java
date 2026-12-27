package dev.vocallab;

import static org.junit.Assert.*;
import org.junit.Test;

public class SpectrumTest {
    @Test public void calibratedPeakAndHarmonic() {
        for (int rate : new int[]{16000,32000,44100,48000}) {
            short[] samples = new short[rate / 40];
            VoiceAnalysis analyzer = new VoiceAnalysis(rate);
            VoiceAnalysis.Frame frame = null;
            for (int b=0; b<5; b++) {
                for (int i=0; i<samples.length; i++) {
                    double phase = (i+b*samples.length)*2*Math.PI*440/rate;
                    samples[i] = (short)(16384*Math.sin(phase) + 8192*Math.sin(2*phase));
                }
                frame = analyzer.process(samples, samples.length);
            }
            assertEquals(-6.02, frame.harmonics[0], 1.55);
            assertEquals(-12.04, frame.harmonics[1], 1.55);
            assertTrue(frame.harmonics[2] < -65);
            assertTrue(frame.spectrum[8] > -8);
            assertTrue(frame.spectrum[17] > -14);
        }
    }

    @Test public void independentPlaybackSeek() {
        VoiceAnalysis a = new VoiceAnalysis(44100);
        short[] window = new short[2822];
        for (int i=0; i<window.length; i++) window[i] = (short) (22000*Math.sin(i*2*Math.PI*330/44100));
        VoiceAnalysis.Frame f = a.analyzeWindow(window, window.length, 90123);
        assertEquals(90123, f.timeMs);
        assertEquals(330, f.hz, 1.0);
        VoiceAnalysis.Frame back = a.analyzeWindow(new short[441], 441, 10);
        assertEquals(10, back.timeMs);
        assertEquals(0, back.hz, 0);
        for (float value : back.spectrum) assertEquals(-120, value, 0);
    }

    @Test public void silenceClearsAndSnapshotsStayIndependent() {
        VoiceAnalysis a = new VoiceAnalysis(48000);
        short[] pcm = new short[4800];
        for (int i=0; i<pcm.length; i++) pcm[i] = (short) (25000*Math.sin(i*2*Math.PI*375/48000));
        VoiceAnalysis.Frame sounding = a.process(pcm,pcm.length);
        VoiceAnalysis.Frame quiet = a.process(new short[4800],4800);
        for (float db : quiet.spectrum) assertEquals(-120,db,0);
        for (float db : quiet.harmonics) assertEquals(-120,db,0);
        assertTrue(sounding.spectrum[7] > -3);
    }
}
