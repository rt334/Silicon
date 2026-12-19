import silicon.audio.MusicPlayer;
import silicon.audio.WavDownsampler;
import silicon.audio.WavReverser;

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
        } finally {
            deleteRec(dir);
        }

        // 3. 倒放逻辑时间 <-> 倒序流原始位置映射
        checkNear(180f, MusicPlayer.reverseToLogical(0f, 180f), 1e-4f, "raw 0 -> logical end");
        checkNear(135f, MusicPlayer.reverseToLogical(45f, 180f), 1e-4f, "raw 45 -> logical 135");
        checkNear(0f, MusicPlayer.reverseToLogical(180f, 180f), 1e-4f, "raw end -> logical 0");
        checkNear(0f, MusicPlayer.reverseToLogical(200f, 180f), 1e-4f, "raw > len clamped to 0");
        checkNear(135f, MusicPlayer.logicalToReverse(45f, 180f), 1e-4f, "logical 45 -> raw 135");
        checkNear(0f, MusicPlayer.logicalToReverse(180f, 180f), 1e-4f, "logical end -> raw 0");
        checkNear(179.95f, MusicPlayer.logicalToReverse(0f, 180f), 1e-3f, "logical 0 -> raw len-0.05");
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

        System.out.println("WavReverserAndVolumeTest PASSED");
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
