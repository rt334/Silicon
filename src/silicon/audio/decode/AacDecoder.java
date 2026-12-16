package silicon.audio.decode;

import net.sourceforge.jaad.aac.Decoder;
import net.sourceforge.jaad.aac.SampleBuffer;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.function.IntConsumer;

/**
 * m4a / mp4 / aac 解码：自写 MP4/ADTS 解封装 + jaad 的 AAC 解码核心。
 */
public class AacDecoder implements PcmDecoder {
    /** 单帧 AAC 合理上限（防恶意 stsz 导致 OOM） */
    private static final int MAX_AAC_FRAME_BYTES = 1024 * 1024;

    @Override
    public boolean accepts(String fileName, byte[] head) {
        String n = fileName == null ? "" : fileName.toLowerCase();
        if (Mp4Demuxer.looksLikeMp4(head)) return true;
        if (n.endsWith(".m4a") || n.endsWith(".mp4")) return true;
        if (AdtsDemuxer.looksLike(head)) return true;
        return n.endsWith(".aac") || n.endsWith(".adts");
    }

    @Override
    public long decodeToWav(File src, File outWav, IntConsumer onPercent) throws Exception {
        byte[] head = InternalDecoders.readHead(src, 16);
        String lower = src.getName().toLowerCase();
        boolean useMp4 = Mp4Demuxer.looksLikeMp4(head) || lower.endsWith(".m4a") || lower.endsWith(".mp4");
        Mp4Demuxer.Audio a;
        if (useMp4) {
            try {
                a = Mp4Demuxer.parse(src);
            } catch (IOException mp4Err) {
                if (AdtsDemuxer.looksLike(head)) {
                    a = AdtsDemuxer.parse(src);
                } else {
                    throw mp4Err;
                }
            }
        } else {
            a = AdtsDemuxer.parse(src);
        }
        if (a == null || a.asc == null || a.frameOffsets == null || a.frameOffsets.length == 0) {
            throw new IOException("no AAC track/ASC found");
        }

        Decoder decoder = new Decoder(a.asc);
        SampleBuffer sb = new SampleBuffer();
        sb.setBigEndian(false);

        WavWriter wav = null;
        long frames = 0;
        int lastPercent = -1;
        int total = a.frameOffsets.length;
        Throwable primary = null;
        try (RandomAccessFile raf = new RandomAccessFile(src, "r")) {
            long fileLen = raf.length();
            for (int i = 0; i < total; i++) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new IOException("interrupted");
                }
                int size = a.frameSizes[i];
                long off = a.frameOffsets[i];
                if (size <= 0 || size > MAX_AAC_FRAME_BYTES || off < 0L || off + size > fileLen) continue;
                // 每次传精确长度数组给 JAAD（JAAD 内部按 frame.length 读位流，复用大数组会把上一帧残留字节喂进解码器）
                byte[] frame = new byte[size];
                raf.seek(off);
                raf.readFully(frame);
                decoder.decodeFrame(frame, sb);
                byte[] pcm = sb.getData();
                // 延迟到首帧产出非空 PCM 后再建 WavWriter，避免 HE-AAC SBR/PS 预热帧锁定错误的半速采样率/声道数
                if (pcm != null && pcm.length > 0) {
                    int rate = sb.getSampleRate() > 0 ? sb.getSampleRate() : a.sampleRate;
                    int ch = sb.getChannels() > 0 ? sb.getChannels() : a.channels;
                    if (wav == null) {
                        if (rate <= 0 || ch <= 0) throw new IOException("bad AAC stream info");
                        wav = new WavWriter(outWav, rate, ch);
                    }
                    wav.writeBytes(pcm, 0, pcm.length);
                    frames += pcm.length / (2L * Math.max(1, wav.channels()));
                }
                if (onPercent != null) {
                    int p = (int) ((i + 1L) * 100L / total);
                    if (p != lastPercent) {
                        lastPercent = p;
                        onPercent.accept(p);
                    }
                }
            }
        } catch (Throwable t) {
            primary = t;
            throw t;
        } finally {
            if (wav != null) {
                try {
                    wav.close();
                } catch (Throwable ce) {
                    if (primary != null) primary.addSuppressed(ce);
                    else throw ce;
                }
            }
        }
        if (frames <= 0) throw new IOException("no AAC frames decoded");
        return frames;
    }
}
