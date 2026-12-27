package dev.vocallab;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.nio.*;
import java.nio.file.Files;
import static org.junit.Assert.*;

public class WavFileTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();
    @Test public void mono16leRoundtrip() throws IOException {
        File f = folder.newFile("take.wav");
        try (WavFile wav = new WavFile(f,44100)) {
            wav.append(new short[]{-32768,0,333},2);
            wav.append(new short[]{32767},1);
            assertEquals(6,wav.dataSize());
        }
        byte[] raw = Files.readAllBytes(f.toPath());
        ByteBuffer b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(50,raw.length);
        assertEquals("RIFF",new String(raw,0,4,"US-ASCII"));
        assertEquals("WAVEfmt ",new String(raw,8,8,"US-ASCII"));
        assertEquals("data",new String(raw,36,4,"US-ASCII"));
        assertEquals(42,b.getInt(4));
        assertEquals(1,b.getShort(20));
        assertEquals(1,b.getShort(22));
        assertEquals(44100,b.getInt(24));
        assertEquals(88200,b.getInt(28));
        assertEquals(16,b.getShort(34));
        assertEquals(6,b.getInt(40));
        assertEquals(-32768,b.getShort(44));
        assertEquals(0,b.getShort(46));
        assertEquals(32767,b.getShort(48));
    }
    @Test public void emptyAndCloseTwice() throws IOException {
        File f = folder.newFile();
        WavFile wav = new WavFile(f,48000);
        wav.close(); wav.close();
        assertEquals(44,f.length());
    }
    @Test(expected=IOException.class) public void neverOverwrite() throws IOException {
        File f = folder.newFile();
        Files.write(f.toPath(), new byte[]{55});
        new WavFile(f,48000).close();
    }
}
