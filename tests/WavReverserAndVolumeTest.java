import silicon.audio.MusicPlayer;
import silicon.audio.WavDownsampler;
import silicon.audio.WavReverser;
import silicon.audio.decode.TrackProbe;
import silicon.world.blocks.sandbox.MessageTest;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 独立测试：验证 PCM WAV 帧级倒序生成器、倒放时间映射以及 0-200% 无削波音量曲线。
 */
public class WavReverserAndVolumeTest {
    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("silicon-wav-rev-test").toFile();
        try {
            // 1. 立体声 16-bit PCM WAV 帧级倒序：验证帧顺序反转、左右声道不互换、小端字节序不损坏
            File stereoSrc = new File(dir, "stereo.wav");
            File stereoRev = new File(dir, "stereo.rev.wav");
            File stereoRound = new File(dir, "stereo.round.wav");
            byte[] stereoPcm = new byte[4 * 4]; // 4 帧，每帧 4 字节（L16 + R16）
            // Frame 0: L=0x0102, R=0x0304
            putShortLE(stereoPcm, 0, 0x0102); putShortLE(stereoPcm, 2, 0x0304);
            // Frame 1: L=0x1112, R=0x1314
            putShortLE(stereoPcm, 4, 0x1112); putShortLE(stereoPcm, 6, 0x1314);
            // Frame 2: L=0x2122, R=0x2324
            putShortLE(stereoPcm, 8, 0x2122); putShortLE(stereoPcm, 10, 0x2324);
            // Frame 3: L=0x3132, R=0x3334
            putShortLE(stereoPcm, 12, 0x3132); putShortLE(stereoPcm, 14, 0x3334);
            writeWav(stereoSrc, 44100, 2, 16, stereoPcm);

            AtomicInteger lastPct = new AtomicInteger(-1);
            check(WavReverser.reverseWav(stereoSrc, stereoRev, lastPct::set), "stereo reverse ok");
            check(lastPct.get() == 100, "progress reaches 100");
            check(stereoRev.length() == 44 + stereoPcm.length, "stereo reversed file length matches");

            byte[] revAll = Files.readAllBytes(stereoRev.toPath());
            byte[] revPcm = Arrays.copyOfRange(revAll, 44, revAll.length);
            // 倒序后第 0 帧应为原第 3 帧（L=0x3132, R=0x3334）
            check(getShortLE(revPcm, 0) == 0x3132 && getShortLE(revPcm, 2) == 0x3334, "frame 0 matches orig frame 3");
            check(getShortLE(revPcm, 4) == 0x2122 && getShortLE(revPcm, 6) == 0x2324, "frame 1 matches orig frame 2");
            check(getShortLE(revPcm, 8) == 0x1112 && getShortLE(revPcm, 10) == 0x1314, "frame 2 matches orig frame 1");
            check(getShortLE(revPcm, 12) == 0x0102 && getShortLE(revPcm, 14) == 0x0304, "frame 3 matches orig frame 0");

            // 二次倒序应逐字节还原原文件
            check(WavReverser.reverseWav(stereoRev, stereoRound, null), "stereo round-trip ok");
            check(Arrays.equals(Files.readAllBytes(stereoSrc.toPath()), Files.readAllBytes(stereoRound.toPath())),
                    "double reverse restores original wav exactly");
            check(Math.abs(WavDownsampler.durationSeconds(stereoSrc) - WavDownsampler.durationSeconds(stereoRev)) < 1e-5f,
                    "duration preserved");

            // 2. 单声道 16-bit PCM WAV 帧级倒序
            File monoSrc = new File(dir, "mono.wav");
            File monoRev = new File(dir, "mono.rev.wav");
            byte[] monoPcm = new byte[2 * 3];
            putShortLE(monoPcm, 0, 100);
            putShortLE(monoPcm, 2, -200);
            putShortLE(monoPcm, 4, 300);
            writeWav(monoSrc, 22050, 1, 16, monoPcm);
            check(WavReverser.reverseWav(monoSrc, monoRev, null), "mono reverse ok");
            byte[] monoOut = Arrays.copyOfRange(Files.readAllBytes(monoRev.toPath()), 44, (int) monoRev.length());
            check((short) getShortLE(monoOut, 0) == 300, "mono frame 0");
            check((short) getShortLE(monoOut, 2) == -200, "mono frame 1");
            check((short) getShortLE(monoOut, 4) == 100, "mono frame 2");

            // 2b. 32-bit IEEE float WAV：保留 formatTag=3，倒序不产生噪声，shrinkToCopy 不修改原文件且降采样为 16-bit PCM
            File f32Src = new File(dir, "float32.wav");
            File f32Rev = new File(dir, "float32.rev.wav");
            File f32Small = new File(dir, "float32.small.wav");
            byte[] f32Pcm = new byte[4 * 4]; // 4 frames mono float32
            putIntLE(f32Pcm, 0, Float.floatToIntBits(0.25f));
            putIntLE(f32Pcm, 4, Float.floatToIntBits(-0.5f));
            putIntLE(f32Pcm, 8, Float.floatToIntBits(0.75f));
            putIntLE(f32Pcm, 12, Float.floatToIntBits(-1.0f));
            writeFloatWav(f32Src, 48000, 1, f32Pcm);
            check(WavReverser.reverseWav(f32Src, f32Rev, null), "float32 reverse ok");
            byte[] f32RevBytes = Files.readAllBytes(f32Rev.toPath());
            check(getShortLE(f32RevBytes, 20) == 3, "float32 reverse keeps IEEE float formatTag=3");
            checkNear(-1.0f, Float.intBitsToFloat(getIntLE(f32RevBytes, 44)), 1e-6f, "float32 frame 0 reversed");
            checkNear(0.25f, Float.intBitsToFloat(getIntLE(f32RevBytes, 56)), 1e-6f, "float32 frame 3 reversed");
            long origLen = f32Src.length();
            WavDownsampler.Result f32Shrink = WavDownsampler.shrinkToCopy(f32Src, f32Small, 52L);
            check(f32Shrink.changed, "shrinkToCopy runs on float32");
            check(f32Src.length() == origLen, "shrinkToCopy never mutates source file");
            check(f32Small.exists() && getShortLE(Files.readAllBytes(f32Small.toPath()), 20) == 1,
                    "shrinkToCopy outputs 16-bit PCM");

            // 2c. 含零长度 JUNK chunk + WAVE_FORMAT_EXTENSIBLE 的 WAV 解析与倒序
            File extSrc = new File(dir, "extensible.wav");
            File extRev = new File(dir, "extensible.rev.wav");
            writeExtensibleWavWithZeroJunk(extSrc, 44100, 1, 16, monoPcm);
            check(WavDownsampler.durationSeconds(extSrc) > 0f, "extensible + zero JUNK parsed");
            check(WavReverser.reverseWav(extSrc, extRev, null), "extensible + zero JUNK reverse ok");
        } finally {
            deleteRec(dir);
        }

        // 3. 倒放逻辑时间 <-> 倒序流原始位置映射（含 LOOP_ONE 回绕与倍速尾余量）
        checkNear(180f, MusicPlayer.reverseToLogical(0f, 180f), 1e-4f, "raw 0 -> logical end");
        checkNear(135f, MusicPlayer.reverseToLogical(45f, 180f), 1e-4f, "raw 45 -> logical 135");
        checkNear(0f, MusicPlayer.reverseToLogical(180f, 180f), 1e-4f, "raw end -> logical 0");
        checkNear(0f, MusicPlayer.reverseToLogical(200f, 180f), 1e-4f, "raw > len clamped to 0");
        checkNear(160f, MusicPlayer.reverseToLogical(200f, 180f, true), 1e-4f, "LOOP_ONE raw > len wraps");
        checkNear(135f, MusicPlayer.logicalToReverse(45f, 180f), 1e-4f, "logical 45 -> raw 135");
        checkNear(0f, MusicPlayer.logicalToReverse(180f, 180f), 1e-4f, "logical end -> raw 0");
        checkNear(179.95f, MusicPlayer.logicalToReverse(0f, 180f), 1e-3f, "logical 0 -> raw len-0.05");
        check(MusicPlayer.logicalToReverse(0f, 180f, 4.0f) < 179.90f, "high rate increases tail margin");
        checkNear(0f, MusicPlayer.reverseToLogical(Float.NaN, 180f), 1e-4f, "NaN raw safe");

        // 4. 音量曲线：0-200% 单调递增、100%=0.5(-6 dBFS)、200%=1.0(0 dBFS 无削波)、永不超过 1.0
        checkNear(0f, MusicPlayer.volumeToGain(0f), 1e-5f, "0% -> 0.0");
        checkNear(0.125f, MusicPlayer.volumeToGain(0.5f), 1e-5f, "50% -> 0.125");
        checkNear(0.5f, MusicPlayer.volumeToGain(1.0f), 1e-5f, "100% -> 0.5 (-6 dBFS)");
        checkNear(0.70710678f, MusicPlayer.volumeToGain(1.5f), 1e-4f, "150% -> ~0.707 (+3 dB)");
        checkNear(1.0f, MusicPlayer.volumeToGain(2.0f), 1e-5f, "200% -> 1.0 (+6 dB full clean)");
        checkNear(1.0f, MusicPlayer.volumeToGain(10.0f), 1e-5f, "legacy >200% clamped to 1.0");
        checkNear(0f, MusicPlayer.volumeToGain(-1.0f), 1e-5f, "negative clamped to 0.0");
        checkNear(0.5f, MusicPlayer.volumeToGain(Float.NaN), 1e-5f, "NaN fallback to 0.5");

        float prev = -1f;
        for (int pct = 0; pct <= 200; pct++) {
            float g = MusicPlayer.volumeToGain(pct / 100f);
            check(g > prev, "strictly monotonic at " + pct + "%");
            check(g >= 0f && g <= 1.0f, "within [0, 1.0] at " + pct + "%");
            prev = g;
        }

        // 5. ID3v2 前缀 FLAC 探测与跳过
        byte[] id3Flac = new byte[10 + 4 + 4];
        id3Flac[0] = 'I'; id3Flac[1] = 'D'; id3Flac[2] = '3';
        id3Flac[3] = 3; // v2.3
        id3Flac[9] = 4; // 4 bytes payload
        id3Flac[14] = 'f'; id3Flac[15] = 'L'; id3Flac[16] = 'a'; id3Flac[17] = 'C';
        check(TrackProbe.id3v2Size(id3Flac) == 14L, "id3v2Size=14");
        check(TrackProbe.hasMagicAfterId3(id3Flac, "fLaC"), "hasMagicAfterId3 detects FLAC");
        BufferedInputStream id3In = new BufferedInputStream(new ByteArrayInputStream(id3Flac));
        TrackProbe.skipId3v2(id3In);
        byte[] afterId3 = id3In.readNBytes(4);
        check("fLaC".equals(new String(afterId3)), "skipId3v2 lands on fLaC");

        // 6. MessageTest HEX 颜色严格校验（拒绝非十六进制 6/8 位字符，避免 Color.valueOf 崩溃）
        check(MessageTest.isValidHex("ffd138"), "6-char hex valid");
        check(MessageTest.isValidHex("#ffd1388c"), "8-char #hex valid");
        check(!MessageTest.isValidHex("zzzzzz"), "non-hex 6-char rejected");
        check(!MessageTest.isValidHex("#1234567g"), "non-hex 8-char rejected");
        check(!MessageTest.isValidHex("#12345"), "short hex rejected");
        check(!MessageTest.isValidHex(null), "null hex rejected");

        System.out.println("WavReverserAndVolumeTest PASSED");
    }

    private static void writeFloatWav(File file, int rate, int ch, byte[] pcm) throws Exception {
        byte[] hdr = new byte[44];
        int blockAlign = ch * 4;
        int byteRate = rate * blockAlign;
        hdr[0] = 'R'; hdr[1] = 'I'; hdr[2] = 'F'; hdr[3] = 'F';
        putIntLE(hdr, 4, 36 + pcm.length);
        hdr[8] = 'W'; hdr[9] = 'A'; hdr[10] = 'V'; hdr[11] = 'E';
        hdr[12] = 'f'; hdr[13] = 'm'; hdr[14] = 't'; hdr[15] = ' ';
        putIntLE(hdr, 16, 16);
        putShortLE(hdr, 20, 3); // IEEE float
        putShortLE(hdr, 22, ch);
        putIntLE(hdr, 24, rate);
        putIntLE(hdr, 28, byteRate);
        putShortLE(hdr, 32, blockAlign);
        putShortLE(hdr, 34, 32);
        hdr[36] = 'd'; hdr[37] = 'a'; hdr[38] = 't'; hdr[39] = 'a';
        putIntLE(hdr, 40, pcm.length);
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(hdr);
            fos.write(pcm);
        }
    }

    private static void writeExtensibleWavWithZeroJunk(File file, int rate, int ch, int bits, byte[] pcm) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int blockAlign = ch * (bits / 8);
        int byteRate = rate * blockAlign;
        // 40-byte fmt chunk (WAVE_FORMAT_EXTENSIBLE) + 8-byte zero-size JUNK chunk + data chunk
        int riffSize = 4 + (8 + 40) + 8 + (8 + pcm.length);
        byte[] hdr = new byte[12];
        hdr[0] = 'R'; hdr[1] = 'I'; hdr[2] = 'F'; hdr[3] = 'F';
        putIntLE(hdr, 4, riffSize);
        hdr[8] = 'W'; hdr[9] = 'A'; hdr[10] = 'V'; hdr[11] = 'E';
        out.write(hdr);

        byte[] fmt = new byte[48];
        fmt[0] = 'f'; fmt[1] = 'm'; fmt[2] = 't'; fmt[3] = ' ';
        putIntLE(fmt, 4, 40);
        putShortLE(fmt, 8, 0xFFFE); // WAVE_FORMAT_EXTENSIBLE
        putShortLE(fmt, 10, ch);
        putIntLE(fmt, 12, rate);
        putIntLE(fmt, 16, byteRate);
        putShortLE(fmt, 20, blockAlign);
        putShortLE(fmt, 22, bits);
        putShortLE(fmt, 24, 22); // cbSize
        putShortLE(fmt, 26, bits); // validBitsPerSample
        putIntLE(fmt, 28, 0); // channelMask
        putShortLE(fmt, 32, 1); // KSDATAFORMAT_SUBTYPE_PCM subformat tag = 1
        out.write(fmt);

        // Zero-length JUNK chunk
        byte[] junk = new byte[]{'J', 'U', 'N', 'K', 0, 0, 0, 0};
        out.write(junk);

        byte[] dataHdr = new byte[8];
        dataHdr[0] = 'd'; dataHdr[1] = 'a'; dataHdr[2] = 't'; dataHdr[3] = 'a';
        putIntLE(dataHdr, 4, pcm.length);
        out.write(dataHdr);
        out.write(pcm);

        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(out.toByteArray());
        }
    }

    private static int getIntLE(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    private static void writeWav(File file, int rate, int ch, int bits, byte[] pcm) throws Exception {
        byte[] hdr = new byte[44];
        int blockAlign = ch * (bits / 8);
        int byteRate = rate * blockAlign;
        hdr[0] = 'R'; hdr[1] = 'I'; hdr[2] = 'F'; hdr[3] = 'F';
        putIntLE(hdr, 4, 36 + pcm.length);
        hdr[8] = 'W'; hdr[9] = 'A'; hdr[10] = 'V'; hdr[11] = 'E';
        hdr[12] = 'f'; hdr[13] = 'm'; hdr[14] = 't'; hdr[15] = ' ';
        putIntLE(hdr, 16, 16);
        putShortLE(hdr, 20, 1);
        putShortLE(hdr, 22, ch);
        putIntLE(hdr, 24, rate);
        putIntLE(hdr, 28, byteRate);
        putShortLE(hdr, 32, blockAlign);
        putShortLE(hdr, 34, bits);
        hdr[36] = 'd'; hdr[37] = 'a'; hdr[38] = 't'; hdr[39] = 'a';
        putIntLE(hdr, 40, pcm.length);
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(hdr);
            fos.write(pcm);
        }
    }

    private static void putShortLE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static int getShortLE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static void putIntLE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteRec(c);
        f.delete();
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAILED: " + msg);
    }

    private static void checkNear(float expected, float actual, float eps, String msg) {
        if (Math.abs(expected - actual) > eps) {
            throw new AssertionError("FAILED (" + msg + "): expected=" + expected + " actual=" + actual);
        }
    }
}
