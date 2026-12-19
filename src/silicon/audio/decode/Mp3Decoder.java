package silicon.audio.decode;

import javazoom.jl.decoder.Bitstream;
import javazoom.jl.decoder.Decoder;
import javazoom.jl.decoder.Header;
import javazoom.jl.decoder.Obuffer;
import javazoom.jl.decoder.SampleBuffer;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * MP3 解码（JLayer，LGPL-2.1）。
 */
public class Mp3Decoder implements PcmDecoder {

    @Override
    public boolean accepts(String fileName, byte[] head) {
        String n = fileName == null ? "" : fileName.toLowerCase();
        if (n.endsWith(".mp3")) return true;
        if (head == null || head.length < 4) return false;
        // 避免误吞常见非 MP3 容器
        if (TrackProbe.startsWith(head, "OggS") || TrackProbe.startsWith(head, "fLaC")
                || TrackProbe.startsWith(head, "RIFF") || TrackProbe.isMp4(head)) {
            return false;
        }
        // ID3v2 头（排除前置 ID3v2 的 FLAC，防止误吞）
        if (head[0] == 'I' && head[1] == 'D' && head[2] == '3') {
            if (TrackProbe.hasMagicAfterId3(head, "fLaC")) return false;
            return true;
        }
        // 严格 4 字节 MPEG 帧头校验（排除 ADTS layer==00 与非法 version/bitrate/rate）
        return TrackProbe.mpegSync(head) >= 0;
    }

    @Override
    public long decodeToWav(File src, File outWav, java.util.function.IntConsumer onPercent) throws Exception {
        Bitstream bitstream = null;
        WavWriter wav = null;
        long frames = 0;
        long fileLen = Math.max(1L, src.length());
        int lastPercent = -1;
        Throwable primary = null;
        try (CountingInputStream cin = new CountingInputStream(new BufferedInputStream(new FileInputStream(src), 1 << 16))) {
            bitstream = new Bitstream(cin);
            Decoder decoder = new Decoder();
            final int maxConsecutiveErrors = 32;
            int consecutiveErrors = 0;
            while (true) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new IOException("interrupted");
                }
                Header header;
                try {
                    header = bitstream.readFrame();
                } catch (javazoom.jl.decoder.BitstreamException bse) {
                    consecutiveErrors++;
                    try { bitstream.closeFrame(); } catch (Exception ignored) {}
                    if (consecutiveErrors > maxConsecutiveErrors) throw bse;
                    continue;
                }
                if (header == null) break;
                try {
                    Obuffer ob = decoder.decodeFrame(header, bitstream);
                    if (ob instanceof SampleBuffer sb) {
                        if (wav == null) {
                            int rate = sb.getSampleFrequency();
                            int ch = sb.getChannelCount();
                            if (rate <= 0 || ch <= 0) throw new IOException("bad mp3 stream info");
                            wav = new WavWriter(outWav, rate, ch);
                        }
                        short[] pcm = sb.getBuffer();
                        int len = sb.getBufferLength();
                        if (pcm != null && len > 0) {
                            wav.writeSamples(pcm, 0, len);
                            frames += len / Math.max(1, wav.channels());
                        }
                    }
                    consecutiveErrors = 0;
                } catch (javazoom.jl.decoder.DecoderException | javazoom.jl.decoder.BitstreamException fe) {
                    consecutiveErrors++;
                    if (consecutiveErrors > maxConsecutiveErrors) throw fe;
                } finally {
                    try { bitstream.closeFrame(); } catch (Exception ignored) {}
                }
                if (onPercent != null) {
                    int p = (int) Math.min(100L, Math.max(0L, cin.bytesRead) * 100L / fileLen);
                    if (p != lastPercent) {
                        lastPercent = p;
                        onPercent.accept(p);
                    }
                }
            }
            if (wav == null) throw new IOException("no mp3 frames decoded");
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
            if (bitstream != null) {
                try {
                    bitstream.close();
                } catch (Exception ignored) {
                }
            }
        }
        return frames;
    }

    /** 统计底层已读字节数，替代 JLayer 恒返回首帧偏移的 bitstream.header_pos() */
    private static final class CountingInputStream extends FilterInputStream {
        long bytesRead;

        CountingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) bytesRead++;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) bytesRead += n;
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long s = super.skip(n);
            if (s > 0) bytesRead += s;
            return s;
        }
    }
}
