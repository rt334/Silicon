package silicon.audio;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.function.IntConsumer;

/**
 * 纯 Java 流式 PCM WAV 帧级倒序生成器（零外部依赖，便于独立单测）。
 * <p>
 * 目的：用「真实采样倒序 WAV → SoLoud 正常顺序流式播放」取代旧版「每 25ms 反复回跳 seek」的伪倒放，
 * 彻底消除倒放时的卡顿、爆音与跳帧。按完整音频帧（{@code channels * (bits / 8)} 字节）倒序，
 * 保持每个采样字节序（小端）与左右声道顺序不变。
 */
public final class WavReverser {
    /** 每批倒序读写的块大小上限（约 1MB，运行时向下对齐到 frameBytes 整数倍） */
    private static final int CHUNK_TARGET_BYTES = 1024 * 1024;

    private WavReverser() {}

    /**
     * 把 PCM WAV {@code srcWav} 按采样帧倒序写出到 {@code dstWav}。
     *
     * @param onPercent 可选进度回调（0..100）
     * @return 成功写出至少 1 帧返回 true
     */
    public static boolean reverseWav(File srcWav, File dstWav, IntConsumer onPercent) throws IOException {
        if (srcWav == null || !srcWav.isFile() || dstWav == null) return false;
        WavDownsampler.Header h = WavDownsampler.readHeader(srcWav);
        if (h.bits != 8 && h.bits != 16 && h.bits != 24 && h.bits != 32) {
            throw new IOException("unsupported PCM bit depth: " + h.bits);
        }
        int frameBytes = h.channels * (h.bits / 8);
        if (frameBytes <= 0) throw new IOException("invalid frame size");
        long alignedDataSize = (h.dataSize / frameBytes) * frameBytes;
        if (alignedDataSize <= 0L) return false;

        int chunkBytes = Math.max(frameBytes, (CHUNK_TARGET_BYTES / frameBytes) * frameBytes);
        byte[] inBuf = new byte[chunkBytes];
        byte[] outBuf = new byte[chunkBytes];

        File parent = dstWav.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();

        try (RandomAccessFile raf = new RandomAccessFile(srcWav, "r");
             OutputStream out = new BufferedOutputStream(new FileOutputStream(dstWav), 1 << 18)) {
            writeWavHeader(out, h.isFloat ? 3 : 1, h.rate, h.channels, h.bits, alignedDataSize);

            long remaining = alignedDataSize;
            long written = 0L;
            int lastPct = -1;
            while (remaining > 0L) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new IOException("interrupted");
                }
                int len = (int) Math.min(chunkBytes, remaining);
                len -= len % frameBytes;
                if (len <= 0) break;

                long chunkStart = h.dataOffset + remaining - len;
                raf.seek(chunkStart);
                raf.readFully(inBuf, 0, len);

                reverseFrames(inBuf, outBuf, len, frameBytes);
                out.write(outBuf, 0, len);

                remaining -= len;
                written += len;
                if (onPercent != null) {
                    int pct = (int) Math.min(100L, (written * 100L) / alignedDataSize);
                    if (pct != lastPct) {
                        lastPct = pct;
                        onPercent.accept(pct);
                    }
                }
            }
            out.flush();
        }
        return dstWav.isFile() && dstWav.length() == 44L + alignedDataSize;
    }

    /** 将长度为 {@code len}（{@code frameBytes} 整数倍）的 PCM 缓冲按完整采样帧倒序写入 {@code dst} */
    static void reverseFrames(byte[] src, byte[] dst, int len, int frameBytes) {
        int frames = len / frameBytes;
        for (int f = 0; f < frames; f++) {
            int srcOff = (frames - 1 - f) * frameBytes;
            int dstOff = f * frameBytes;
            System.arraycopy(src, srcOff, dst, dstOff, frameBytes);
        }
    }

    private static void writeWavHeader(OutputStream out, int formatTag, int sampleRate, int channels, int bitsPerSample, long dataSize) throws IOException {
        byte[] hdr = new byte[44];
        int byteRate = sampleRate * channels * (bitsPerSample / 8);
        int blockAlign = channels * (bitsPerSample / 8);
        long riffSize = Math.min(0xFFFFFFFFL, 36L + dataSize);
        long clampedData = Math.min(0xFFFFFFFFL, dataSize);

        hdr[0] = 'R'; hdr[1] = 'I'; hdr[2] = 'F'; hdr[3] = 'F';
        putIntLE(hdr, 4, (int) riffSize);
        hdr[8] = 'W'; hdr[9] = 'A'; hdr[10] = 'V'; hdr[11] = 'E';
        hdr[12] = 'f'; hdr[13] = 'm'; hdr[14] = 't'; hdr[15] = ' ';
        putIntLE(hdr, 16, 16);
        putShortLE(hdr, 20, formatTag); // 1=PCM, 3=IEEE Float
        putShortLE(hdr, 22, channels);
        putIntLE(hdr, 24, sampleRate);
        putIntLE(hdr, 28, byteRate);
        putShortLE(hdr, 32, blockAlign);
        putShortLE(hdr, 34, bitsPerSample);
        hdr[36] = 'd'; hdr[37] = 'a'; hdr[38] = 't'; hdr[39] = 'a';
        putIntLE(hdr, 40, (int) clampedData);
        out.write(hdr);
    }

    private static void putShortLE(byte[] buf, int off, int v) {
        buf[off] = (byte) (v & 0xFF);
        buf[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static void putIntLE(byte[] buf, int off, int v) {
        buf[off] = (byte) (v & 0xFF);
        buf[off + 1] = (byte) ((v >>> 8) & 0xFF);
        buf[off + 2] = (byte) ((v >>> 16) & 0xFF);
        buf[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }
}
