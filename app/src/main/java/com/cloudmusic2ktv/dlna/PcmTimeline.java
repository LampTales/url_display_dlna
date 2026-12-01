package com.cloudmusic2ktv.dlna;

import java.util.ArrayDeque;
import java.util.Deque;

/** PCM positions are sample frames, never repeatedly rounded through microseconds. */
final class PcmTimeline {
    private final int rate, frameBytes;
    private final Deque<Chunk> chunks = new ArrayDeque<>();
    private long bytes, nextFrame;
    private boolean anchored;

    private static final class Chunk {
        final long start;
        final byte[] data;
        Chunk(long start, byte[] data) { this.start = start; this.data = data; }
    }

    PcmTimeline(int rate, int channels) { this.rate = rate; frameBytes = channels * 2; }

    static long sampleFrame(long timeUs, int rate) { return Math.round(timeUs * (double) rate / 1_000_000); }

    void append(long timeUs, byte[] data) {
        if (data.length % frameBytes != 0) throw new IllegalArgumentException("Unaligned PCM");
        long start = sampleFrame(timeUs, rate);
        // Decoder timestamps have microsecond precision. Adjacent blocks must remain adjacent
        // even if a codec rounds their timestamps differently. Preserve genuine gaps.
        if (anchored && Math.abs(start - nextFrame) <= 2) start = nextFrame;
        nextFrame = start + data.length / frameBytes;
        anchored = true;
        chunks.add(new Chunk(start, data));
        bytes += data.length;
    }

    boolean coversThrough(long endFrame) { return anchored && nextFrame >= endFrame; }
    long bufferedBytes() { return bytes; }

    void discardBefore(long frame) {
        while (!chunks.isEmpty()) {
            Chunk first = chunks.peek();
            if (first.start + first.data.length / frameBytes > frame) break;
            bytes -= chunks.remove().data.length;
        }
    }

    byte[] read(long startFrame, int frames) {
        byte[] output = new byte[frames * frameBytes];
        for (Chunk chunk : chunks) {
            long from = Math.max(chunk.start, startFrame);
            long to = Math.min(chunk.start + chunk.data.length / frameBytes, startFrame + frames);
            if (to > from) System.arraycopy(chunk.data, (int)(from - chunk.start) * frameBytes,
                    output, (int)(from - startFrame) * frameBytes, (int)(to - from) * frameBytes);
        }
        discardBefore(startFrame + frames);
        return output;
    }

    void clear() { chunks.clear(); bytes = 0; nextFrame = 0; anchored = false; }
}
