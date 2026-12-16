package silicon.audio.decode;

import org.gagravarr.opus.OpusAudioData;
import org.gagravarr.opus.OpusFile;
import org.gagravarr.opus.OpusInfo;

import java.io.File;
import java.io.IOException;
import java.util.function.IntConsumer;

/**
 * Ogg Opus 解码：vorbis-java 解 Ogg 容器 + Concentus 解 Opus 帧 → 16bit PCM WAV（48kHz）。
 */
public class OggOpusDecoder implements PcmDecoder {
    private static final int OPUS_RATE = 48000;
    /** Opus 单包最大时长 120ms = 5760 样本/声道 */
    private static final int MAX_FRAME_SAMPLES_PER_CH = 5760;

    @Override
    public boolean accepts(String fileName, byte[] head) {
        String n = fileName == null ? "" : fileName.toLowerCase();
        if (n.endsWith(".opus")) return true;
        // OggS 页头 + 偏移 28 处的 "OpusHead" 魔数
        return head != null && head.length >= 36
                && head[0] == 'O' && head[1] == 'g' && head[2] == 'g' && head[3] == 'S'
                && head[28] == 'O' && head[29] == 'p' && head[30] == 'u' && head[31] == 's';
    }

    @Override
    public long decodeToWav(File src, File outWav, IntConsumer onPercent) throws Exception {
        float estDuration = onPercent != null ? TrackProbe.oggDuration(src) : -1f;
        long totalEstFrames = estDuration > 0f ? (long) (estDuration * OPUS_RATE) : 0L;
        int lastPercent = -1;

        try (OpusFile file = new OpusFile(src)) {
            OpusInfo info = file.getInfo();
            int channels = Math.max(1, info == null ? 2 : info.getNumChannels());
            if (channels > 2) {
                throw new IOException("unsupported multichannel opus (" + channels + "ch)");
            }
            int preSkip = info == null ? 0 : Math.max(0, info.getPreSkip());
            int outputGainQ8 = info == null ? 0 : info.getOutputGain();
            double gainScale = outputGainQ8 == 0 ? 1.0 : Math.pow(10.0, outputGainQ8 / (20.0 * 256.0));

            io.github.jaredmdobson.concentus.OpusDecoder decoder =
                    new io.github.jaredmdobson.concentus.OpusDecoder(OPUS_RATE, channels);

            short[] pcm = new short[MAX_FRAME_SAMPLES_PER_CH * channels];
            long frames = 0;
            long skipped = 0;
            try (WavWriter wav = new WavWriter(outWav, OPUS_RATE, channels)) {
                OpusAudioData packet;
                while ((packet = file.getNextAudioPacket()) != null) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IOException("interrupted");
                    }
                    byte[] data = packet.getData();
                    if (data == null || data.length == 0) continue;
                    // Concentus frame_size 定义为「每声道最大样本数」，不是 pcm.length
                    int n = decoder.decode(data, 0, data.length, pcm, 0, MAX_FRAME_SAMPLES_PER_CH, false);
                    int start = 0;
                    if (skipped < preSkip) {
                        int sk = (int) Math.min(preSkip - skipped, n);
                        start = sk;
                        skipped += sk;
                        n -= sk;
                    }
                    if (n > 0) {
                        int sampleOff = start * channels;
                        int sampleLen = n * channels;
                        if (outputGainQ8 != 0) {
                            for (int i = sampleOff, end = sampleOff + sampleLen; i < end; i++) {
                                long scaled = Math.round(pcm[i] * gainScale);
                                if (scaled > Short.MAX_VALUE) scaled = Short.MAX_VALUE;
                                else if (scaled < Short.MIN_VALUE) scaled = Short.MIN_VALUE;
                                pcm[i] = (short) scaled;
                            }
                        }
                        wav.writeSamples(pcm, sampleOff, sampleLen);
                        frames += n;
                        if (onPercent != null && totalEstFrames > 0L) {
                            int p = (int) Math.min(100L, frames * 100L / totalEstFrames);
                            if (p != lastPercent) {
                                lastPercent = p;
                                onPercent.accept(p);
                            }
                        }
                    }
                }
            }
            if (frames <= 0) throw new IOException("no opus frames decoded");
            return frames;
        }
    }
}
