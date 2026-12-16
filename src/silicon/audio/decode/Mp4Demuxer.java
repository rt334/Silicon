package silicon.audio.decode;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 最小 ISO-BMFF（MP4/M4A）解封装：只为取出「AAC 帧 + ASC」。
 * <p>
 * 结构化支持 32/64 位盒长（含 largesize / size==0）、多 stsd 条目、QuickTime v0/v1/v2 AudioSampleEntry、
 * esds 之后的兄弟盒（btrt/chan 等）与 wave 包裹盒，以及 O(N) 线性帧表构建。
 */
public final class Mp4Demuxer {
    private static final int MAX_SAMPLES = 4_000_000;
    private static final int MAX_STSC_ENTRIES = 200_000;
    private static final int MAX_ASC_BYTES = 1024;
    private static final long MAX_FRAME_BYTES = 1024L * 1024L;

    /** 解析结果：ASC + 帧表（帧在文件中的偏移与长度） */
    public static final class Audio {
        public byte[] asc;
        public int sampleRate;
        public int channels;
        public long[] frameOffsets;
        public int[] frameSizes;
    }

    /** 盒子区间（内容起点与盒结束偏移）——直接由 findBoxes 返回，杜绝 box-8 反推在 largesize 盒上的错位 */
    private static final class Box {
        final long contentStart;
        final long end;

        Box(long contentStart, long end) {
            this.contentStart = contentStart;
            this.end = end;
        }
    }

    private Mp4Demuxer() {}

    /** 快速判断文件头是否以常见顶层 MP4/QuickTime 盒子开头 */
    public static boolean looksLikeMp4(byte[] head) {
        if (head == null || head.length < 8) return false;
        String t = new String(head, 4, 4, StandardCharsets.US_ASCII);
        return "ftyp".equals(t) || "moov".equals(t) || "wide".equals(t) || "free".equals(t) || "mdat".equals(t);
    }

    /** 只读 {@code moov→mvhd} 的时长（毫秒级）；未知/哨兵值返回 -1 */
    public static float durationSeconds(File f) {
        if (f == null || !f.isFile()) return -1f;
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long fileLen = raf.length();
            Box moov = findFirstBox(raf, 0L, fileLen, "moov");
            if (moov == null) return -1f;
            Box mvhd = findFirstBox(raf, moov.contentStart, moov.end, "mvhd");
            if (mvhd == null || mvhd.end - mvhd.contentStart < 20) return -1f;
            raf.seek(mvhd.contentStart);
            int version = raf.readUnsignedByte();
            raf.skipBytes(3); // flags
            long timescale;
            long duration;
            if (version == 1) {
                if (mvhd.end - mvhd.contentStart < 32) return -1f;
                raf.skipBytes(16); // creation + modification (64 位)
                timescale = raf.readInt() & 0xFFFFFFFFL;
                duration = raf.readLong();
                if (duration == -1L) return -1f; // ISO 14496-12 unknown sentinel
            } else {
                raf.skipBytes(8); // creation + modification (32 位)
                timescale = raf.readInt() & 0xFFFFFFFFL;
                duration = raf.readInt() & 0xFFFFFFFFL;
                if (duration == 0xFFFFFFFFL) return -1f; // ISO 14496-12 v0 unknown sentinel
            }
            if (timescale > 0 && duration > 0) return duration / (float) timescale;
        } catch (Exception ignored) {
        }
        return -1f;
    }

    public static Audio parse(File f) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long fileLen = raf.length();
            Box moov = findFirstBox(raf, 0L, fileLen, "moov");
            if (moov == null) throw new IOException("no moov box");

            List<Box> traks = findBoxes(raf, moov.contentStart, moov.end, "trak");
            for (Box trak : traks) {
                Box hdlr = findPath(raf, trak, "mdia", "hdlr");
                if (hdlr == null || hdlr.end - hdlr.contentStart < 12) continue;
                if (!"soun".equals(readType(raf, hdlr.contentStart + 8))) continue;

                Box stbl = findPath(raf, trak, "mdia", "minf", "stbl");
                if (stbl == null) continue;

                Audio a = new Audio();
                if (!readSampleEntry(raf, stbl, a)) continue;
                long[] sizes = readStsz(raf, stbl);
                int[][] stsc = readStsc(raf, stbl);
                long[] chunkOffsets = readChunkOffsets(raf, stbl);
                if (sizes == null || stsc == null || chunkOffsets == null || sizes.length == 0) continue;
                buildFrameTable(a, sizes, stsc, chunkOffsets);
                if (a.frameOffsets.length > 0) return a;
            }
            throw new IOException("no AAC audio track found");
        }
    }

    /** stsd → 遍历各采样条目找 mp4a 并解析 esds（兼容 btrt/chan 兄弟盒与 QuickTime v1/v2/wave） */
    private static boolean readSampleEntry(RandomAccessFile raf, Box stbl, Audio out) throws IOException {
        Box stsd = findFirstBox(raf, stbl.contentStart, stbl.end, "stsd");
        if (stsd == null || stsd.end - stsd.contentStart < 8) return false;
        raf.seek(stsd.contentStart + 4);
        int entryCount = raf.readInt();
        if (entryCount <= 0 || entryCount > 64) return false;

        long pos = stsd.contentStart + 8;
        for (int idx = 0; idx < entryCount && pos + 8 <= stsd.end; idx++) {
            Box entry = readBoxAt(raf, pos, stsd.end);
            if (entry == null) break;
            String type = readType(raf, pos + 4);
            pos = entry.end;
            if (!"mp4a".equals(type)) continue;

            // AudioSampleEntry 至少 28 字节内容（总盒长 >= 36）
            long body = entry.contentStart;
            if (entry.end - body < 28) continue;
            raf.seek(body + 8);
            int qtVersion = raf.readUnsignedShort();
            raf.seek(body + 16);
            out.channels = raf.readUnsignedShort();
            raf.skipBytes(6); // sampleSize(2) + preDefined/compressionId(2) + reserved/packetSize(2)
            long rateFixed = raf.readInt() & 0xFFFFFFFFL;
            out.sampleRate = (int) (rateFixed >>> 16);

            // 按 AudioSampleEntry 版本计算子盒起点（v0=+28, v1=+44, v2=+64）
            long childStart = body + 28;
            if (qtVersion == 1 && body + 44 <= entry.end) childStart = body + 44;
            else if (qtVersion == 2 && body + 64 <= entry.end) childStart = body + 64;

            Box esds = findEsdsBox(raf, childStart, entry.end);
            if (esds == null && childStart != body + 28) {
                esds = findEsdsBox(raf, body + 28, entry.end);
            }
            if (esds == null) {
                // 兜底扫描：允许 esds 之后存在 btrt/chan 等兄弟盒，不再要求贴近 entryEnd
                esds = scanEsdsFallback(raf, body + 8, entry.end);
            }
            if (esds == null || esds.end - esds.contentStart <= 4) continue;

            out.asc = extractAsc(raf, esds.contentStart + 4, esds.end); // 跳过 version/flags(4)
            if (out.asc != null && out.asc.length > 0) return true;
        }
        return false;
    }

    /** 结构化遍历 mp4a 子盒寻找 esds（同时下钻 QuickTime 的 wave 盒） */
    private static Box findEsdsBox(RandomAccessFile raf, long start, long end) throws IOException {
        Box direct = findFirstBox(raf, start, end, "esds");
        if (direct != null) return direct;
        Box wave = findFirstBox(raf, start, end, "wave");
        if (wave != null) {
            return findFirstBox(raf, wave.contentStart, wave.end, "esds");
        }
        return null;
    }

    /** 兜底扫描 esds（仅检查盒大小落在 entryEnd 之内，不假设 esds 是最后一个子盒） */
    private static Box scanEsdsFallback(RandomAccessFile raf, long start, long end) throws IOException {
        for (long pos = start + 4; pos + 4 <= end; pos++) {
            raf.seek(pos);
            if (raf.read() == 'e' && raf.read() == 's' && raf.read() == 'd' && raf.read() == 's') {
                long bs = pos - 4;
                if (bs < start) continue;
                raf.seek(bs);
                long size = raf.readInt() & 0xFFFFFFFFL;
                if (size >= 16 && size <= end - bs) {
                    return new Box(bs + 8, bs + size);
                }
            }
        }
        return null;
    }

    /** 在 esds 的描述符链里找 AAC 的 DecoderSpecificInfo（tag 0x05），同时校验 objectTypeIndication */
    private static byte[] extractAsc(RandomAccessFile raf, long pos, long end) throws IOException {
        while (pos < end) {
            raf.seek(pos);
            int tag = raf.readUnsignedByte();
            int len = 0;
            for (int i = 0; i < 4 && raf.getFilePointer() < end; i++) {
                int b = raf.readUnsignedByte();
                len = (len << 7) | (b & 0x7F);
                if ((b & 0x80) == 0) break;
            }
            long body = raf.getFilePointer();
            if (len < 0 || len > end - body) return null;

            if (tag == 0x03) { // ES_Descriptor
                if (end - body < 3) return null;
                raf.seek(body + 2);
                int flags = raf.readUnsignedByte();
                if ((flags & 0x80) != 0) {
                    if (end - raf.getFilePointer() < 2) return null;
                    raf.skipBytes(2);
                }
                if ((flags & 0x40) != 0) {
                    if (raf.getFilePointer() >= end) return null;
                    int urlLen = raf.readUnsignedByte();
                    if (end - raf.getFilePointer() < urlLen) return null;
                    raf.skipBytes(urlLen);
                }
                if ((flags & 0x20) != 0) {
                    if (end - raf.getFilePointer() < 2) return null;
                    raf.skipBytes(2);
                }
                pos = raf.getFilePointer();
                continue;
            }
            if (tag == 0x04) { // DecoderConfigDescriptor：objectTypeIndication(1) + 12 字节固定字段
                if (end - body < 13) return null;
                raf.seek(body);
                int objType = raf.readUnsignedByte();
                // 0x40 = MPEG-4 Audio (AAC), 0x66/0x67/0x68 = MPEG-2 AAC；拒绝 0x69/0x6B (MP3-in-MP4) 等非 AAC
                if (objType != 0x40 && objType != 0x66 && objType != 0x67 && objType != 0x68) {
                    return null;
                }
                pos = body + 13;
                continue;
            }
            if (tag == 0x05) { // AudioSpecificConfig
                if (len <= 0 || len > MAX_ASC_BYTES) return null;
                byte[] asc = new byte[len];
                raf.readFully(asc);
                return asc;
            }
            pos = body + len;
        }
        return null;
    }

    private static long[] readStsz(RandomAccessFile raf, Box stbl) throws IOException {
        Box stsz = findFirstBox(raf, stbl.contentStart, stbl.end, "stsz");
        if (stsz == null || stsz.end - stsz.contentStart < 12) return null;
        raf.seek(stsz.contentStart + 4);
        long constant = raf.readInt() & 0xFFFFFFFFL;
        int count = raf.readInt();
        if (count <= 0 || count > MAX_SAMPLES) return null;
        if (constant == 0 && (stsz.end - (stsz.contentStart + 12)) < (long) count * 4L) return null;
        long[] sizes = new long[count];
        if (constant > 0) {
            Arrays.fill(sizes, constant);
        } else {
            for (int i = 0; i < count; i++) sizes[i] = raf.readInt() & 0xFFFFFFFFL;
        }
        return sizes;
    }

    private static int[][] readStsc(RandomAccessFile raf, Box stbl) throws IOException {
        Box stsc = findFirstBox(raf, stbl.contentStart, stbl.end, "stsc");
        if (stsc == null || stsc.end - stsc.contentStart < 8) return null;
        raf.seek(stsc.contentStart + 4);
        int entries = raf.readInt();
        if (entries <= 0 || entries > MAX_STSC_ENTRIES) return null;
        if ((stsc.end - (stsc.contentStart + 8)) < (long) entries * 12L) return null;
        int[][] table = new int[entries][3];
        for (int i = 0; i < entries; i++) {
            table[i][0] = raf.readInt();
            table[i][1] = raf.readInt();
            table[i][2] = raf.readInt();
        }
        return table;
    }

    private static long[] readChunkOffsets(RandomAccessFile raf, Box stbl) throws IOException {
        Box box = findFirstBox(raf, stbl.contentStart, stbl.end, "stco");
        boolean wide = false;
        if (box == null) {
            box = findFirstBox(raf, stbl.contentStart, stbl.end, "co64");
            wide = true;
        }
        if (box == null || box.end - box.contentStart < 8) return null;
        raf.seek(box.contentStart + 4);
        int count = raf.readInt();
        if (count <= 0 || count > MAX_SAMPLES) return null;
        long elemBytes = wide ? 8L : 4L;
        if ((box.end - (box.contentStart + 8)) < (long) count * elemBytes) return null;
        long[] offsets = new long[count];
        for (int i = 0; i < count; i++) {
            offsets[i] = wide ? raf.readLong() : (raf.readInt() & 0xFFFFFFFFL);
        }
        return offsets;
    }

    /** O(N) 线性推进 stsc 直接填充原始数组（无装箱、无 O(chunks × stsc) 退化） */
    private static void buildFrameTable(Audio a, long[] sizes, int[][] stsc, long[] chunkOffsets) {
        long[] offs = new long[sizes.length];
        int[] lens = new int[sizes.length];
        int outIdx = 0;
        int sample = 0;
        int stscIdx = 0;
        for (int ci = 0; ci < chunkOffsets.length && sample < sizes.length; ci++) {
            int chunkNumber = ci + 1;
            while (stscIdx + 1 < stsc.length && chunkNumber >= stsc[stscIdx + 1][0]) {
                stscIdx++;
            }
            int perChunk = chunkNumber >= stsc[stscIdx][0] ? stsc[stscIdx][1] : 0;
            if (perChunk <= 0) continue;
            long offset = chunkOffsets[ci];
            for (int k = 0; k < perChunk && sample < sizes.length; k++, sample++) {
                long sz = sizes[sample];
                if (sz > 0L && sz <= MAX_FRAME_BYTES && offset >= 0L) {
                    offs[outIdx] = offset;
                    lens[outIdx] = (int) sz;
                    outIdx++;
                }
                offset += sz;
            }
        }
        a.frameOffsets = outIdx == offs.length ? offs : Arrays.copyOf(offs, outIdx);
        a.frameSizes = outIdx == lens.length ? lens : Arrays.copyOf(lens, outIdx);
    }

    // ---------------------------------------------------------------- 盒子工具

    private static Box readBoxAt(RandomAccessFile raf, long pos, long limit) throws IOException {
        if (pos < 0 || limit - pos < 8) return null;
        raf.seek(pos);
        long size = raf.readInt() & 0xFFFFFFFFL;
        int header = 8;
        if (size == 1L) {
            if (limit - pos < 16) return null;
            raf.seek(pos + 8); // 跳过 4 字节 box type，再读 8 字节 largesize
            size = raf.readLong();
            header = 16;
        } else if (size == 0L) {
            size = limit - pos;
        }
        if (size < header || size > limit - pos) return null;
        return new Box(pos + header, pos + size);
    }

    private static List<Box> findBoxes(RandomAccessFile raf, long start, long end, String type) throws IOException {
        List<Box> found = new ArrayList<>();
        long pos = start;
        while (pos >= 0 && end - pos >= 8) {
            Box b = readBoxAt(raf, pos, end);
            if (b == null) break;
            if (type.equals(readType(raf, pos + 4))) found.add(b);
            pos = b.end;
        }
        return found;
    }

    private static Box findFirstBox(RandomAccessFile raf, long start, long end, String type) throws IOException {
        long pos = start;
        while (pos >= 0 && end - pos >= 8) {
            Box b = readBoxAt(raf, pos, end);
            if (b == null) break;
            if (type.equals(readType(raf, pos + 4))) return b;
            pos = b.end;
        }
        return null;
    }

    private static Box findPath(RandomAccessFile raf, Box container, String... types) throws IOException {
        Box cur = container;
        for (String type : types) {
            cur = findFirstBox(raf, cur.contentStart, cur.end, type);
            if (cur == null) return null;
        }
        return cur;
    }

    private static String readType(RandomAccessFile raf, long pos) throws IOException {
        byte[] b = new byte[4];
        raf.seek(pos);
        raf.readFully(b);
        return new String(b, StandardCharsets.US_ASCII);
    }
}
