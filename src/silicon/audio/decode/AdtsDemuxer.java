package silicon.audio.decode;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 裸 ADTS 流（.aac）解封装：逐帧读 7/9 字节头，收集裸 AAC 帧的偏移/长度，
 * 并从第一帧头拼出 2 字节 AudioSpecificConfig 交给 jaad。
 */
public final class AdtsDemuxer {

    /** ISO 14496-3 采样率表（索引 0..12；13..15 保留/非法） */
    private static final int[] RATES = {
            96000, 88200, 64000, 48000, 44100, 32000,
            24000, 22050, 16000, 12000, 11025, 8000, 7350
    };
    /** 时长探测的扫描上限：超过就只扫这一段并按音频字节占比外推 */
    private static final long TIME_SCAN_BYTES = 8L * 1024 * 1024;

    private AdtsDemuxer() {}

    /**
     * 快速魔数判定：同步字 0xFFF（高 12 位全 1）且 layer 位（第 2 字节 bit2..1）必须为 00，
     * 不会误判 MP3（layer 01/10/11）。
     */
    public static boolean looksLike(byte[] head) {
        if (head == null || head.length < 7) return false;
        int off = 0;
        if (head.length >= 10 && head[0] == 'I' && head[1] == 'D' && head[2] == '3') {
            int size = ((head[6] & 0x7F) << 21) | ((head[7] & 0x7F) << 14) | ((head[8] & 0x7F) << 7) | (head[9] & 0x7F);
            int footer = ((head[5] & 0x10) != 0) ? 10 : 0;
            off = 10 + size + footer;
            if (off + 7 > head.length) return false;
        }
        int b0 = head[off] & 0xFF;
        int b1 = head[off + 1] & 0xFF;
        if (b0 != 0xFF || (b1 & 0xF6) != 0xF0) return false;
        int freqIdx = (head[off + 2] >> 2) & 0x0F;
        int frameLen = ((head[off + 3] & 0x03) << 11) | ((head[off + 4] & 0xFF) << 3) | ((head[off + 5] & 0xE0) >> 5);
        int hdrLen = ((b1 & 0x01) != 0) ? 7 : 9;
        return freqIdx < RATES.length && frameLen > hdrLen;
    }

    public static Mp4Demuxer.Audio parse(File f) throws IOException {
        List<Long> offs = new ArrayList<>();
        List<Integer> sizes = new ArrayList<>();
        long[] meta = new long[6]; // [sampleRate, channels, ascHi, ascLo, id3Bytes, audioScannedBytes]
        int frames = scan(f, offs, sizes, meta, Long.MAX_VALUE);
        if (frames <= 0 || meta[0] <= 0) throw new IOException("no ADTS frames found");
        Mp4Demuxer.Audio out = new Mp4Demuxer.Audio();
        out.sampleRate = (int) meta[0];
        out.channels = (int) meta[1];
        out.asc = new byte[]{(byte) meta[2], (byte) meta[3]};
        out.frameOffsets = new long[offs.size()];
        out.frameSizes = new int[sizes.size()];
        for (int i = 0; i < offs.size(); i++) {
            out.frameOffsets[i] = offs.get(i);
            out.frameSizes[i] = sizes.get(i);
        }
        return out;
    }

    /** 探测 ADTS 时长（秒）：每 AAC-LC 帧固定 1024 采样；超过 TIME_SCAN_BYTES 真正截断扫描并按音频字节比例外推 */
    public static float durationSeconds(File f) {
        if (f == null || !f.isFile()) return -1f;
        long[] meta = new long[6];
        int frames;
        long fileLen = f.length();
        try {
            long maxScan = Math.min(fileLen, TIME_SCAN_BYTES);
            frames = scan(f, null, null, meta, maxScan);
        } catch (Exception e) {
            return -1f;
        }
        if (frames <= 0 || meta[0] <= 0) return -1f;
        long id3Bytes = meta[4];
        long audioScanned = meta[5];
        long totalAudioBytes = Math.max(0L, fileLen - id3Bytes);
        double totalFrames = frames;
        if (audioScanned > 0L && totalAudioBytes > audioScanned) {
            totalFrames = frames * (double) totalAudioBytes / (double) audioScanned;
        }
        return (float) (totalFrames * 1024.0 / meta[0]);
    }

    /**
     * 扫描 ADTS 帧。
     *
     * @param maxBytes 最多扫描的文件字节数（用于时长探测，避免大文件整扫）
     */
    private static int scan(File f, List<Long> offs, List<Integer> sizes, long[] meta, long maxBytes) throws IOException {
        int frames = 0;
        try (PushbackInputStream in = new PushbackInputStream(
                new BufferedInputStream(new FileInputStream(f), 1 << 16), 16)) {
            long id3Bytes = skipId3(in);
            long pos = id3Bytes;
            if (meta != null && meta.length >= 5) meta[4] = id3Bytes;
            byte[] h = new byte[7];
            while (pos < maxBytes) {
                int b0 = in.read();
                if (b0 < 0) break;
                pos++;
                if (b0 != 0xFF) continue;
                int b1 = in.read();
                if (b1 < 0) break;
                pos++;
                // ADTS 同步字 0xFFF 且 layer 位必须为 00：(b1 & 0xF6) == 0xF0
                if ((b1 & 0xF6) != 0xF0) {
                    in.unread(b1);
                    pos--;
                    continue;
                }
                if (!readFully(in, h, 2, 5)) break;
                pos += 5;
                int profile = (h[2] >> 6) & 0x03;
                int freqIdx = (h[2] >> 2) & 0x0F;
                int channels = ((h[2] & 0x01) << 2) | ((h[3] >> 6) & 0x03);
                int frameLen = ((h[3] & 0x03) << 11) | ((h[4] & 0xFF) << 3) | ((h[5] & 0xE0) >> 5);
                int headerLen = ((b1 & 0x01) != 0) ? 7 : 9;
                if (freqIdx >= RATES.length || frameLen <= headerLen) {
                    // 非法候选帧头：退回 b1 和 h[2..6]，避免吞掉其中真正合法的同步字
                    in.unread(h, 2, 5);
                    in.unread(b1);
                    pos -= 6;
                    continue;
                }
                int payload = frameLen - headerLen;
                long payloadOffset = pos + (headerLen - 7);
                long skip = (long) payload + (headerLen - 7);
                // 先确认完整载荷存在再登记该帧，防止文件尾截断帧导致 AacDecoder 抛 EOFException
                if (!skipFully(in, skip)) {
                    break;
                }
                pos += skip;
                if (meta != null && frames == 0) {
                    int ch = channels > 0 ? channels : 2;
                    meta[0] = RATES[freqIdx];
                    meta[1] = ch;
                    int objType = profile + 1; // ADTS profile 0=Main,1=LC,2=SSR,3=LTP
                    meta[2] = ((objType << 3) | (freqIdx >> 1)) & 0xFF;
                    meta[3] = (((freqIdx & 0x01) << 7) | (ch << 3)) & 0xFF;
                }
                if (offs != null) {
                    offs.add(payloadOffset);
                    sizes.add(payload);
                }
                frames++;
            }
            if (meta != null && meta.length >= 6) {
                meta[5] = Math.max(0L, pos - id3Bytes);
            }
        }
        return frames;
    }

    /** 跳过文件头的 ID3v2 标签（含 v2.4 footer），返回跳过的字节数 */
    private static long skipId3(PushbackInputStream in) throws IOException {
        byte[] h = new byte[10];
        if (!readFully(in, h, 0, 10)) return 0;
        if (h[0] == 'I' && h[1] == 'D' && h[2] == '3') {
            long size = ((h[6] & 0x7FL) << 21) | ((h[7] & 0x7FL) << 14) | ((h[8] & 0x7FL) << 7) | (h[9] & 0x7FL);
            long footer = ((h[5] & 0x10) != 0) ? 10L : 0L;
            long totalSkip = size + footer;
            skipFully(in, totalSkip);
            return 10L + totalSkip;
        }
        in.unread(h);
        return 0;
    }

    private static boolean readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int got = 0;
        while (got < len) {
            int r = in.read(buf, off + got, len - got);
            if (r < 0) return false;
            got += r;
        }
        return true;
    }

    /** 精确读取并丢弃 n 字节（不用 InputStream.skip，因为 FileInputStream.skip 允许 seek 越过 EOF 并返回 n） */
    private static boolean skipFully(InputStream in, long n) throws IOException {
        byte[] buf = new byte[(int) Math.min(4096L, Math.max(1L, n))];
        while (n > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, n));
            if (r < 0) return false;
            n -= r;
        }
        return true;
    }
}
