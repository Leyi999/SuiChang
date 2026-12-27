package dev.vocallab;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class VoiceAnalysisTest {
    private VoiceAnalysis.Frame measure(int rate, double hz, double fundamental, double harmonic) {
        VoiceAnalysis a = new VoiceAnalysis(rate);
        short[] samples = new short[rate/40];
        VoiceAnalysis.Frame frame = null;
        int j = 0;
        for (int b = 0; b < 9; b++) {
            for (int i = 0; i < samples.length; i++) {
                double t = 2 * Math.PI * hz * j++ / rate;
                samples[i] = (short) Math.round(fundamental * Math.sin(t) + harmonic * Math.sin(2*t));
            }
            frame = a.process(samples, samples.length);
        }
        return frame;
    }

    @Test public void weakG4UnderLoudG5() {
        for (int rate : new int[]{48000,44100,32000,16000}) {
            double value = measure(rate,395.7,2600,20500).hz;
            assertEquals(395.7,value,2);
            assertEquals("G4",VoiceAnalysis.note((int)Math.round(VoiceAnalysis.midi(value))));
        }
    }
    @Test public void pureHighNoteIsNotHalved() {
        assertEquals(791.4,measure(48000,791.4,15000,0).hz,4);
    }
    @Test public void spanAndFallbackRates() {
        for (int rate : new int[]{48000,44100,32000,16000}) {
            for (double f : new double[]{65.4, 82.4,110,220,261.63,440,523.25,880,1046.5}) {
                assertEquals("rate " + rate + ", hz " + f, f,measure(rate,f,14000,0).hz,f*.009);
            }
        }
    }
    @Test public void silenceAndDcHaveNoPitch() {
        short[] s = new short[4800];
        VoiceAnalysis a = new VoiceAnalysis(48000);
        var f = a.process(s,s.length);
        assertEquals(0,f.hz,0);
        assertEquals(-120,f.peakDb,0);
        assertEquals(100,f.timeMs);
        Arrays.fill(s,(short) 2000);
        assertEquals(0,a.process(s,s.length).hz,0);
        assertEquals(0,measure(48000,220,20,0).hz,0);
    }
    @Test public void seededNoiseIsNotVoiced() {
        VoiceAnalysis a = new VoiceAnalysis(48000);
        Random r = new Random(48112);
        short[] s = new short[1200];
        for (int i=0;i<40;i++) {
            for (int j=0;j<s.length;j++) s[j] = (short) (r.nextInt(10000) - 5000);
            assertEquals(0, a.process(s,s.length).hz,0);
        }
    }
    @Test public void correctUnitsAndNoteNames() {
        var f = measure(48000,440,16384,0);
        assertEquals(-6.02,f.peakDb,.02);
        assertEquals(-9.03,f.rmsDb,.02);
        assertEquals("A4",VoiceAnalysis.note(69));
        assertEquals("C4",VoiceAnalysis.note(60));
        assertEquals("F♯3",VoiceAnalysis.note(54));
        assertEquals(0,VoiceAnalysis.cents(440));
        assertEquals(-40,VoiceAnalysis.cents(440*Math.pow(2,-40/1200.0)));
        assertEquals(25,VoiceAnalysis.cents(440*Math.pow(2,25/1200.0)));
    }
    @Test public void consecutiveWarningAcrossBuffersAndDecay() {
        var a = new VoiceAnalysis(48000);
        short[] hot = {-32768,32767};
        assertFalse(a.process(hot,2).nearFull);
        var f = a.process(hot,1);
        assertTrue(f.nearFull);
        assertEquals(0, f.peakDb,0);
        assertFalse(a.process(new short[48000],48000).nearFull);
    }
    @Test public void isolatedPeaksDoNotTrigger() {
        assertFalse(new VoiceAnalysis(44100).process(new short[]{32767,0,32767,0,32767},5).nearFull);
    }
}
