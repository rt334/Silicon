import silicon.audio.MusicLibraryUtils;
import silicon.audio.MusicLyrics;
import silicon.audio.MusicTrack;
import silicon.ui.LocalAudioFiles;

import java.io.File;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 独立测试：验证 LRC 同步歌词解析与查找、曲库排序与筛选、下一首插队、
 * 最近播放历史、平滑淡入淡出曲线、定时停止时间格式化与整目录递归收集。
 */
public class MusicPlayerFeaturesTest {
    public static void main(String[] args) throws Exception {
        testLyricsParsingAndLookup();
        testLibrarySortAndFilter();
        testPlayNextAndRecent();
        testFadeAndSleepFormatting();
        testFolderAudioCollection();
        System.out.println("MusicPlayerFeaturesTest OK");
    }

    private static void testLyricsParsingAndLookup() throws Exception {
        String lrc = "\uFEFF[ti:Demo]\n"
                + "[offset:500]\n"
                + "[00:02.50]First line\n"
                + "[00:10.00][01:05.250]Chorus <00:10.50>line\n"
                + "[00:05:50]Second line\n";
        List<MusicLyrics.Line> lines = MusicLyrics.parse(lrc);
        checkEquals(4, lines.size(), "parsed 4 timestamped lyric entries");
        // offset=500ms -> timestamps shifted earlier by 0.5s
        checkClose(2.0f, lines.get(0).timeSec, 0.01f, "line 0 shifted by offset");
        checkEquals("First line", lines.get(0).text, "line 0 text");
        checkClose(5.0f, lines.get(1).timeSec, 0.01f, "line 1 sorted before 00:10");
        checkEquals("Second line", lines.get(1).text, "line 1 text");
        checkClose(9.5f, lines.get(2).timeSec, 0.01f, "multi-tag first occurrence");
        checkEquals("Chorus line", lines.get(2).text, "enhanced word tags stripped");
        checkClose(64.75f, lines.get(3).timeSec, 0.01f, "multi-tag millisecond second occurrence");

        checkEquals(-1, MusicLyrics.indexAt(lines, 1.0f), "before first line returns -1");
        checkEquals(0, MusicLyrics.indexAt(lines, 2.0f), "at first line");
        checkEquals(1, MusicLyrics.indexAt(lines, 7.2f), "between second and third");
        checkEquals("Chorus line", MusicLyrics.lineAt(lines, 65.0f), "at last line");

        // GBK fallback decoding
        if (Charset.isSupported("GBK")) {
            byte[] gbkBytes = "[00:01.00]中文歌词测试".getBytes(Charset.forName("GBK"));
            String decoded = MusicLyrics.decodeText(gbkBytes);
            check(decoded.contains("中文歌词测试"), "GBK fallback decodes Chinese lyrics cleanly");
        }

        // Sibling .lrc lookup & parseFile
        Path tmp = Files.createTempDirectory("silicon-lrc-test");
        try {
            File audio = tmp.resolve("Theme Song.mp3").toFile();
            Files.write(audio.toPath(), new byte[]{1, 2, 3});
            File lrcFile = tmp.resolve("Theme Song.lrc").toFile();
            Files.write(lrcFile.toPath(), "[00:03.00]Hello Mindustry\n".getBytes(StandardCharsets.UTF_8));
            File found = MusicLyrics.findSiblingLrc(audio);
            check(found != null && found.getName().equals("Theme Song.lrc"), "sibling lrc found");
            List<MusicLyrics.Line> parsed = MusicLyrics.parseFile(found);
            checkEquals(1, parsed.size(), "parseFile reads sibling lrc");
            checkEquals("Hello Mindustry", parsed.get(0).text, "parseFile text matches");
        } finally {
            deleteRecursively(tmp.toFile());
        }
    }

    private static void testLibrarySortAndFilter() {
        List<MusicLibraryUtils.TrackMeta> metas = Arrays.asList(
                new MusicLibraryUtils.TrackMeta(0, "Zeta", 120f, 5000L),
                new MusicLibraryUtils.TrackMeta(1, "alpha", -1f, 20000L),
                new MusicLibraryUtils.TrackMeta(2, "Beta", 300f, -1L)
        );
        checkEquals(Arrays.asList(0, 1, 2), MusicLibraryUtils.sortIndices(metas, MusicLibraryUtils.SORT_DEFAULT), "default order");
        checkEquals(Arrays.asList(1, 2, 0), MusicLibraryUtils.sortIndices(metas, MusicLibraryUtils.SORT_NAME_ASC), "name A-Z");
        checkEquals(Arrays.asList(0, 2, 1), MusicLibraryUtils.sortIndices(metas, MusicLibraryUtils.SORT_NAME_DESC), "name Z-A");
        checkEquals(Arrays.asList(2, 0, 1), MusicLibraryUtils.sortIndices(metas, MusicLibraryUtils.SORT_DURATION), "duration desc, unknown last");
        checkEquals(Arrays.asList(1, 0, 2), MusicLibraryUtils.sortIndices(metas, MusicLibraryUtils.SORT_SIZE), "size desc, unknown last");

        check(MusicLibraryUtils.matchesFilter(MusicTrack.INTERNAL, true, MusicLibraryUtils.FILTER_ALL), "filter all");
        check(MusicLibraryUtils.matchesFilter(MusicTrack.INTERNAL, true, MusicLibraryUtils.FILTER_INTERNAL), "filter internal");
        check(!MusicLibraryUtils.matchesFilter(MusicTrack.LOCAL, true, MusicLibraryUtils.FILTER_INTERNAL), "filter internal excludes local");
        check(MusicLibraryUtils.matchesFilter(MusicTrack.LOCAL, false, MusicLibraryUtils.FILTER_LOCAL), "filter local");
        check(MusicLibraryUtils.matchesFilter(MusicTrack.URL, true, MusicLibraryUtils.FILTER_URL), "filter url");
        check(MusicLibraryUtils.matchesFilter(MusicTrack.LOCAL, true, MusicLibraryUtils.FILTER_AVAILABLE), "filter available");
        check(!MusicLibraryUtils.matchesFilter(MusicTrack.LOCAL, false, MusicLibraryUtils.FILTER_AVAILABLE), "filter available excludes missing");
        check(MusicLibraryUtils.matchesFilter(MusicTrack.LOCAL, false, MusicLibraryUtils.FILTER_MISSING), "filter missing");
    }

    private static void testPlayNextAndRecent() {
        List<String> pl = new ArrayList<>(Arrays.asList("a", "b", "c"));
        int pos = MusicLibraryUtils.insertPlayNext(pl, "a", "d");
        checkEquals(1, pos, "insertPlayNext places new track right after current");
        checkEquals(Arrays.asList("a", "d", "b", "c"), pl, "playlist order after insertPlayNext");

        // Moving an existing track right after current
        int pos2 = MusicLibraryUtils.insertPlayNext(pl, "a", "c");
        checkEquals(1, pos2, "existing track moved right after current");
        checkEquals(Arrays.asList("a", "c", "d", "b"), pl, "deduped move order");

        // Inserting when current not in playlist inserts at head
        int pos3 = MusicLibraryUtils.insertPlayNext(pl, "missing", "x");
        checkEquals(0, pos3, "insert at head when current absent");
        checkEquals("x", pl.get(0), "head is x");

        // Recent history prepend, dedupe, and cap
        List<String> recent = new ArrayList<>();
        MusicLibraryUtils.recordRecent(recent, "h1", 3);
        MusicLibraryUtils.recordRecent(recent, "h2", 3);
        MusicLibraryUtils.recordRecent(recent, "h3", 3);
        MusicLibraryUtils.recordRecent(recent, "h4", 3);
        checkEquals(Arrays.asList("h4", "h3", "h2"), recent, "recent capped at maxSize");
        MusicLibraryUtils.recordRecent(recent, "h2", 3);
        checkEquals(Arrays.asList("h2", "h4", "h3"), recent, "recent dedupes and promotes to top");
    }

    private static void testFadeAndSleepFormatting() {
        checkClose(0f, MusicLibraryUtils.computeFadeMultiplier(1000L, 1000L, 400L, true), 0.001f, "fade-in start");
        checkClose(0.5f, MusicLibraryUtils.computeFadeMultiplier(1000L, 1200L, 400L, true), 0.001f, "fade-in midpoint");
        checkClose(1f, MusicLibraryUtils.computeFadeMultiplier(1000L, 1500L, 400L, true), 0.001f, "fade-in end");
        checkClose(1f, MusicLibraryUtils.computeFadeMultiplier(1000L, 1000L, 400L, false), 0.001f, "fade-out start");
        checkClose(0.5f, MusicLibraryUtils.computeFadeMultiplier(1000L, 1200L, 400L, false), 0.001f, "fade-out midpoint");
        checkClose(0f, MusicLibraryUtils.computeFadeMultiplier(1000L, 1500L, 400L, false), 0.001f, "fade-out end");

        checkEquals("0:00", MusicLibraryUtils.formatRemainingTime(0L), "0ms");
        checkEquals("0:01", MusicLibraryUtils.formatRemainingTime(1L), "1ms rounds up to 0:01");
        checkEquals("15:00", MusicLibraryUtils.formatRemainingTime(15L * 60_000L), "15 min");
        checkEquals("1:05:09", MusicLibraryUtils.formatRemainingTime((3600L + 5L * 60L + 9L) * 1000L), "1h 5m 9s");
    }

    private static void testFolderAudioCollection() throws Exception {
        Path root = Files.createTempDirectory("silicon-folder-import-test");
        try {
            Files.write(root.resolve("b.mp3"), new byte[]{1});
            Files.write(root.resolve("a.ogg"), new byte[]{1});
            Files.write(root.resolve("notes.txt"), new byte[]{1});
            Path sub = Files.createDirectory(root.resolve("sub"));
            Files.write(sub.resolve("c.flac"), new byte[]{1});
            Files.write(sub.resolve("d.wav"), new byte[]{1});

            List<File> flat = LocalAudioFiles.collectAudioFiles(root.toFile(), false, 100);
            checkEquals(2, flat.size(), "flat collects only top-level audio files");
            checkEquals("a.ogg", flat.get(0).getName(), "sorted a.ogg first");
            checkEquals("b.mp3", flat.get(1).getName(), "sorted b.mp3 second");

            List<File> rec = LocalAudioFiles.collectAudioFiles(root.toFile(), true, 100);
            checkEquals(4, rec.size(), "recursive collects top-level and subfolder audio files");

            List<File> capped = LocalAudioFiles.collectAudioFiles(root.toFile(), true, 3);
            checkEquals(3, capped.size(), "maxFiles cap enforced");
        } finally {
            deleteRecursively(root.toFile());
        }
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursively(c);
        }
        f.delete();
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAILED: " + msg);
    }

    private static void checkEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAILED: " + msg + " | expected=" + expected + " actual=" + actual);
        }
    }

    private static void checkClose(float expected, float actual, float eps, String msg) {
        if (Math.abs(expected - actual) > eps) {
            throw new AssertionError("FAILED: " + msg + " | expected=" + expected + " actual=" + actual);
        }
    }
}
