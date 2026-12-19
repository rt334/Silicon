package silicon.audio.decode;

import javazoom.jl.decoder.Bitstream;
import javazoom.jl.decoder.Header;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;

/**
 * 轻量纯 Java 元数据探测：时长（秒）。
 * 支持 FLAC / Ogg(Vorbis/Opus) / MP4(M4A) / ADTS(AAC) / MP3（含 VBR Xing/VBRI 头与多帧均值估算）。
 */
public class TrackProbe {
    /** 逐帧扫描的体积上限：超过则用 VBR 头 / 多帧码率均值估算 */
    private static final long SCAN_SIZE_LIMIT = 4L * 1024 * 1024;

    private TrackProbe() {}

    public static float durationSeconds(File f) {
        if (f == null || !f.isFile()) return -1f;
        byte[] head = InternalDecoders.readHead(f, 36);
        if (head == null) return -1f;
        String name = f.getName().toLowerCase();
        // 优先识别明确魔数容器（FLAC / 含前置 ID3v2 的 FLAC / Ogg / MP4 / WAV），避免被宽泛 MPEG 同步抢走
        if (name.endsWith(".flac") || startsWith(head, "fLaC")
                || (startsWith(head, "ID3") && hasMagicAt(f, id3v2Size(head), "fLaC"))) {
            return flacDuration(f);
        }
        if (startsWith(head, "OggS")) {
            float d = oggDuration(f);
            if (d > 0) return d;
        }
        if (isMp4(head) || name.endsWith(".m4a") || name.endsWith(".mp4")) {
            float d = Mp4Demuxer.durationSeconds(f);
            if (d > 0) return d;
        }
        if (startsWith(head, "RIFF") && head.length >= 12
                && head[8] == 'W' && head[9] == 'A' && head[10] == 'V' && head[11] == 'E') {
            return -1f; // WAV 由 WavDownsampler.durationSeconds 处理
        }
        // ADTS 同步字满足 0xFFF，先于 MP3 判定
        if (name.endsWith(".aac") || name.endsWith(".adts") || AdtsDemuxer.looksLike(head)) {
            float d = AdtsDemuxer.durationSeconds(f);
            if (d > 0) return d;
            return -1f;
        }
        if (name.endsWith(".mp3") || startsWith(head, "ID3") || mpegSync(head) >= 0) {
            return mp3Duration(f, head);
        }
        return -1f;
    }

    /** Ogg（vorbis/opus）时长：读尾部最后一个同 serial_number OggS 页的 granulePosition */
    static float oggDuration(File f) {
        byte[] head = InternalDecoders.readHead(f, 64);
        if (head == null || head.length < 44 || !startsWith(head, "OggS")) return -1f;
        int rate;
        long preSkip = 0;
        if (head[28] == 'O' && head[29] == 'p' && head[30] == 'u' && head[31] == 's') {
            rate = 48000;
            preSkip = (head[38] & 0xFF) | ((head[39] & 0xFF) << 8);
        } else if (head[28] == 1 && head[29] == 'v' && head[30] == 'o' && head[31] == 'r') {
            rate = (head[40] & 0xFF) | ((head[41] & 0xFF) << 8) | ((head[42] & 0xFF) << 16) | ((head[43] & 0xFF) << 24);
        } else {
            return -1f;
        }
        if (rate <= 0) return -1f;
        // BOS 页的 4 字节 bitstream serial number（偏移 14..17）
        byte s0 = head[14], s1 = head[15], s2 = head[16], s3 = head[17];
        long granule = lastGranule(f, s0, s1, s2, s3);
        if (granule <= 0) return -1f;
        long samples = granule - preSkip;
        if (samples <= 0) return -1f;
        return samples / (float) rate;
    }

    /** 尾部最后一个合法 OggS 页（version==0 且 serial_number 匹配音频流）的 granulePosition */
    static long lastGranule(File f, byte s0, byte s1, byte s2, byte s3) {
        int window = (int) Math.min(f.length(), 64 * 1024);
        if (window < 27) return -1;
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            long base = f.length() - window;
            byte[] buf = new byte[window];
            raf.seek(base);
            raf.readFully(buf);
            for (int i = window - 27; i >= 0; i--) {
                if (buf[i] == 'O' && buf[i + 1] == 'g' && buf[i + 2] == 'g' && buf[i + 3] == 'S'
                        && buf[i + 4] == 0
                        && buf[i + 14] == s0 && buf[i + 15] == s1 && buf[i + 16] == s2 && buf[i + 17] == s3) {
                    long g = 0;
                    for (int k = 7; k >= 0; k--) g = (g << 8) | (buf[i + 6 + k] & 0xFFL);
                    if (g > 0) return g;
                }
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    /** 是否为 ISO-BMFF（MP4/M4A） */
    static boolean isMp4(byte[] head) {
        return Mp4Demuxer.looksLikeMp4(head);
    }

    /** FLAC：跳过可能存在的前置 ID3v2 标签后读 STREAMINFO */
    static float flacDuration(File f) {
        try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(f), 1 << 16)) {
            skipId3v2(in);
            org.jflac.metadata.StreamInfo info = new org.jflac.FLACDecoder(in).readStreamInfo();
            long total = info.getTotalSamples();
            int rate = info.getSampleRate();
            if (total > 0 && rate > 0) return total / (float) rate;
        } catch (Exception ignored) {
        }
        return -1f;
    }

    /** 按 MPEG 版本与 Layer 返回精确每帧采样数（Layer I=384, MPEG1 L2/L3=1152, MPEG2/2.5 L2=1152, L3=576） */
    private static int mp3SamplesPerFrame(Header h) {
        int layer = h.layer(); // JLayer: 1=Layer I, 2=Layer II, 3=Layer III
        if (layer == 1) return 384;
        if (layer == 2) return 1152;
        return h.version() == Header.MPEG1 ? 1152 : 576;
    }

    /** MP3：小文件逐帧精确统计；大文件优先用 Xing/VBRI VBR 头，否则用前 32 帧平均码率估算 */
    static float mp3Duration(File f, byte[] head) {
        long size = f.length();
        long skip = id3v2Size(head);
        long audioBytes = Math.max(0L, size - skip);
        if (audioBytes > SCAN_SIZE_LIMIT) return mp3Estimate(f, audioBytes);
        try (InputStream in = new BufferedInputStream(new FileInputStream(f), 1 << 16)) {
            Bitstream bs = new Bitstream(in);
            long samples = 0;
            int rate = 0;
            Header h;
            while ((h = bs.readFrame()) != null) {
                rate = h.frequency();
                samples += mp3SamplesPerFrame(h);
                bs.closeFrame();
            }
            try {
                bs.close();
            } catch (Exception ignored) {
            }
            if (rate > 0 && samples > 0) return samples / (float) rate;
        } catch (Exception ignored) {
        }
        return -1f;
    }

    /** VBR 优先使用 JLayer 解析的 Xing/VBRI total_ms；否则采样最多 32 帧平均码率避免首帧 32kbps 静默头把时长放大 8 倍 */
    private static float mp3Estimate(File f, long audioBytes) {
        try (InputStream in = new BufferedInputStream(new FileInputStream(f), 1 << 16)) {
            Bitstream bs = new Bitstream(in);
            try {
                Header first = bs.readFrame();
                if (first == null) return -1f;
                if (first.vbr()) {
                    float ms = first.total_ms((int) Math.min(audioBytes, Integer.MAX_VALUE));
                    bs.closeFrame();
                    if (ms > 0f) return ms / 1000f;
                }
                long brSum = 0L;
                int brCount = 0;
                int rate = first.frequency();
                int b0 = first.bitrate();
                if (b0 > 0) {
                    brSum += b0;
                    brCount++;
                }
                bs.closeFrame();
                // 多读若干后续帧，避开首帧低码率静音/信息帧
                for (int i = 0; i < 31; i++) {
                    Header h = bs.readFrame();
                    if (h == null) break;
                    int br = h.bitrate();
                    if (br > 0) {
                        brSum += br;
                        brCount++;
                    }
                    if (rate <= 0) rate = h.frequency();
                    bs.closeFrame();
                }
                if (brCount > 0 && rate > 0 && audioBytes > 0) {
                    double avgBps = brSum / (double) brCount;
                    return (float) ((audioBytes * 8.0) / avgBps);
                }
            } finally {
                try { bs.close(); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {
        }
        return -1f;
    }

    /** ID3v2 头声明的 tag 总长度（syncsafe 整数，含 v2.4 footer 10B），无则 0 */
    public static long id3v2Size(byte[] head) {
        if (head == null || head.length < 10 || !startsWith(head, "ID3")) return 0;
        long size = ((head[6] & 0x7FL) << 21) | ((head[7] & 0x7FL) << 14) | ((head[8] & 0x7FL) << 7) | (head[9] & 0x7FL);
        long footer = ((head[5] & 0x10) != 0) ? 10L : 0L;
        return 10L + size + footer;
    }

    /** 检查缓冲区中 ID3v2 标签紧接其后的字节是否匹配指定魔数（如 "fLaC"） */
    public static boolean hasMagicAfterId3(byte[] head, String magic) {
        if (head == null || magic == null || !startsWith(head, "ID3")) return false;
        long off = id3v2Size(head);
        if (off < 10L || off + magic.length() > head.length) return false;
        int start = (int) off;
        for (int i = 0; i < magic.length(); i++) {
            if ((head[start + i] & 0xFF) != magic.charAt(i)) return false;
        }
        return true;
    }

    /** 检查文件指定偏移处是否为给定 ASCII 魔数（用于超过 36B 探测窗口的大 ID3v2 后识别 fLaC） */
    static boolean hasMagicAt(File f, long offset, String magic) {
        if (f == null || !f.isFile() || magic == null || offset < 0L || offset + magic.length() > f.length()) {
            return false;
        }
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            raf.seek(offset);
            byte[] buf = new byte[magic.length()];
            raf.readFully(buf);
            return startsWith(buf, magic);
        } catch (Exception ignored) {
            return false;
        }
    }

    /** 若 BufferedInputStream 开头为 ID3v2 标签则跳过整段标签；否则回退到原位 */
    public static void skipId3v2(BufferedInputStream in) throws java.io.IOException {
        if (in == null) return;
        in.mark(16);
        byte[] hdr = new byte[10];
        int got = 0;
        while (got < 10) {
            int r = in.read(hdr, got, 10 - got);
            if (r < 0) break;
            got += r;
        }
        if (got < 10 || !startsWith(hdr, "ID3")) {
            in.reset();
            return;
        }
        long total = id3v2Size(hdr);
        long remain = total - 10L;
        while (remain > 0L) {
            long skipped = in.skip(remain);
            if (skipped <= 0L) {
                if (in.read() < 0) break;
                skipped = 1L;
            }
            remain -= skipped;
        }
    }

    static boolean startsWith(byte[] b, String s) {
        if (b == null || b.length < s.length()) return false;
        for (int i = 0; i < s.length(); i++) {
            if ((b[i] & 0xFF) != s.charAt(i)) return false;
        }
        return true;
    }

    /** 严格 4 字节 MPEG 帧同步位置（排除 ADTS layer==00、保留 version/bitrate/sampleRate），找不到返回 -1 */
    static int mpegSync(byte[] head) {
        if (head == null || head.length < 4) return -1;
        for (int i = 0; i + 4 <= head.length; i++) {
            if ((head[i] & 0xFF) != 0xFF) continue;
            int b1 = head[i + 1] & 0xFF;
            if ((b1 & 0xE0) != 0xE0) continue;
            int ver = (b1 >> 3) & 0x03;
            int layer = (b1 >> 1) & 0x03;
            if (ver == 1 || layer == 0) continue; // 排除 reserved version 与 ADTS (layer=0)
            int b2 = head[i + 2] & 0xFF;
            int brIdx = (b2 >> 4) & 0x0F;
            int srIdx = (b2 >> 2) & 0x03;
            if (brIdx == 0 || brIdx == 15 || srIdx == 3) continue;
            return i;
        }
        return -1;
    }
}
