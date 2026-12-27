package dev.vocallab;

import org.junit.Test;
import static org.junit.Assert.*;

/** Independent steady tones spanning C2 through 25 cents above C6. No audio fixtures. */
public class PitchSweepTest {
    @Test public void fundamentalVsSecondHarmonic() {
        int cases = 0;
        double worst = 0;
        for (int rate : new int[]{16000, 32000, 44100, 48000}) {
            for (double midi = 36; midi <= 84.25; midi += 0.25) {
                double hz = 440 * Math.pow(2, (midi - 69) / 12.);
                for (double ratio : new double[]{0.125, 1, 4}) {
                    VoiceAnalysis a = new VoiceAnalysis(rate);
                    VoiceAnalysis.Frame frame = null;
                    short[] pcm = new short[rate/40];
                    for (int k = 0; k < 5; k++) {
                        for (int i = 0; i < pcm.length; i++) {
                            double phi = 2*Math.PI*hz*(k*pcm.length + i)/rate;
                            pcm[i] = (short) Math.round(24000/(1+ratio) *
                                    (ratio*Math.sin(phi) + Math.sin(2*phi)));
                        }
                        frame = a.process(pcm, pcm.length);
                    }
                    double error = 100*Math.abs(VoiceAnalysis.midi(frame.hz)-midi);
                    assertTrue("rate="+rate+" midi="+midi+" ratio="+ratio+" detected="+frame.hz,
                            error < 10);
                    worst = Math.max(worst, error);
                    cases++;
                }
            }
        }
        assertEquals(2328,cases);
        System.out.println("Synthetic cases: "+cases+" worst error in cents: "+worst);
    }
}
