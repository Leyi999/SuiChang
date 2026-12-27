package dev.vocallab;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Little-endian RIFF/WAVE with a streaming PCM16 mono data chunk. */
public final class WavFile implements Closeable {
    private final RandomAccessFile out;
    private final int sampleRate;
    private byte[] buffer = new byte[4096];
    private long bytes;
    private boolean closed;

    public WavFile(File file, int rate) throws IOException {
        sampleRate = rate;
        out = new RandomAccessFile(file, "rw");
        try {
            if (out.length() != 0) throw new IOException("文件已存在");
            writeHeader();
        } catch (IOException e) {
            out.close();
            throw e;
        }
    }

    public long dataSize() { return bytes; }

    public void append(short[] pcm, int n) throws IOException {
        if (n < 0 || n > pcm.length) throw new IllegalArgumentException("length");
        if (bytes + 2L * n > 0xffffffffL - 36) throw new IOException("已达到 WAV 容量上限");
        if (buffer.length < n * 2) buffer = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            buffer[2 * i] = (byte) pcm[i];
            buffer[2 * i + 1] = (byte) (pcm[i] >> 8);
        }
        out.write(buffer, 0, n * 2);
        bytes += n * 2L;
    }

    private void writeHeader() throws IOException {
        ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        h.putInt(0x46464952).putInt((int) (36 + bytes)).putInt(0x45564157);
        h.putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 1);
        h.putInt(sampleRate).putInt(2 * sampleRate).putShort((short) 2).putShort((short) 16);
        h.putInt(0x61746164).putInt((int) bytes);
        out.seek(0);
        out.write(h.array());
    }

    @Override public void close() throws IOException {
        if (closed) return;
        closed = true;
        try {
            out.setLength(44 + bytes);
            writeHeader();
            out.getFD().sync();
        } finally {
            out.close();
        }
    }
}
