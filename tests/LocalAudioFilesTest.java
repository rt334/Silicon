import silicon.ui.LocalAudioFiles;

import java.io.File;
import java.nio.file.Files;
import java.util.List;

/**
 * 独立测试：验证桌面端游戏内音频文件浏览器的筛选、排序、路径解析与初始目录回退逻辑。
 */
public class LocalAudioFilesTest {
    public static void main(String[] args) throws Exception {
        // 1. 音频扩展名判断（大小写无关，拒绝无扩展名/非音频）
        check(LocalAudioFiles.isSupportedAudioName("song.mp3"), "mp3 supported");
        check(LocalAudioFiles.isSupportedAudioName("TRACK.FLAC"), "FLAC uppercase supported");
        check(LocalAudioFiles.isSupportedAudioName("a.b.c.opus"), "multi-dot opus supported");
        check(LocalAudioFiles.isSupportedAudioName("music.MP4"), "mp4 audio container supported");
        check(!LocalAudioFiles.isSupportedAudioName("readme.txt"), "txt rejected");
        check(!LocalAudioFiles.isSupportedAudioName(".mp3"), "dotfile without basename rejected");
        check(!LocalAudioFiles.isSupportedAudioName("noext"), "no extension rejected");
        check(!LocalAudioFiles.isSupportedAudioName(null), "null rejected");

        // 2. 路径清理（兼容资源管理器“复制文件地址”带的引号）
        checkEquals("C:\\Music\\a.mp3", LocalAudioFiles.cleanPathInput("  \"C:\\Music\\a.mp3\"  "), "strip quotes");
        checkEquals("/tmp/song.ogg", LocalAudioFiles.cleanPathInput("'/tmp/song.ogg'"), "strip single quotes");

        // 3. 目录列举：子目录在前、音频文件在后、按名称忽略大小写排序、过滤非音频与关键词
        File root = Files.createTempDirectory("silicon-audio-browser-test").toFile();
        try {
            File subB = new File(root, "Beta");
            File subA = new File(root, "alpha");
            check(subB.mkdir() && subA.mkdir(), "mkdirs");
            File f2 = new File(root, "Zeta.mp3");
            File f1 = new File(root, "ambient.OGG");
            File fSkip = new File(root, "notes.txt");
            check(f2.createNewFile() && f1.createNewFile() && fSkip.createNewFile(), "create files");

            List<File> all = LocalAudioFiles.listEntries(root, "");
            checkEquals(4, all.size(), "2 dirs + 2 audio files");
            checkEquals("alpha", all.get(0).getName(), "dir sorted 0");
            checkEquals("Beta", all.get(1).getName(), "dir sorted 1");
            checkEquals("ambient.OGG", all.get(2).getName(), "audio sorted 0");
            checkEquals("Zeta.mp3", all.get(3).getName(), "audio sorted 1");

            List<File> filtered = LocalAudioFiles.listEntries(root, "ZET");
            checkEquals(1, filtered.size(), "case-insensitive filter");
            checkEquals("Zeta.mp3", filtered.get(0).getName(), "filtered match");

            // 4. 路径解析（引号绝对路径 + 相对路径 + 不存在返回 null）
            File rAbs = LocalAudioFiles.resolvePathInput("\"" + f1.getAbsolutePath() + "\"", root);
            check(rAbs != null && rAbs.getAbsolutePath().equals(f1.getAbsolutePath()), "quoted abs file");
            File rRel = LocalAudioFiles.resolvePathInput("Beta", root);
            check(rRel != null && rRel.isDirectory(), "relative subdir");
            check(LocalAudioFiles.resolvePathInput("does-not-exist-xyz", root) == null, "missing returns null");

            // 5. 初始目录回退：优先 savedPath → home/Music → home
            File fakeHome = new File(root, "home");
            File fakeMusic = new File(fakeHome, "Music");
            check(fakeMusic.mkdirs(), "fake home/Music");
            checkEquals(subA.getAbsolutePath(),
                    LocalAudioFiles.resolveInitialDir(subA.getAbsolutePath(), fakeHome.getAbsolutePath()).getAbsolutePath(),
                    "prefer saved dir");
            checkEquals(fakeMusic.getAbsolutePath(),
                    LocalAudioFiles.resolveInitialDir(new File(root, "gone").getAbsolutePath(), fakeHome.getAbsolutePath()).getAbsolutePath(),
                    "fallback to Music");
        } finally {
            deleteRec(root);
        }

        // 6. 体积格式化
        checkEquals("--", LocalAudioFiles.formatFileSize(0L), "zero size");
        checkEquals("512B", LocalAudioFiles.formatFileSize(512L), "bytes");
        checkEquals("2K", LocalAudioFiles.formatFileSize(2048L), "kilobytes");
        checkEquals("2.0M", LocalAudioFiles.formatFileSize(2L * 1024L * 1024L), "megabytes");

        System.out.println("LocalAudioFilesTest PASSED");
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRec(c);
        }
        f.delete();
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAILED: " + msg);
    }

    private static void checkEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAILED (" + msg + "): expected=" + expected + " actual=" + actual);
        }
    }
}
