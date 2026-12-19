import silicon.audio.MusicAlbumShare;
import silicon.audio.MusicTrack;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 独立测试：验证播放列表去重/排序、自建专辑分享码/二进制编解码、隐私路径脱敏与跨机器本地文件名匹配。
 */
public class MusicPlaylistAndAlbumShareTest {
    public static void main(String[] args) {
        // 1. TrackRef 构建与隐私保护：LOCAL 曲目绝不携带发送者磁盘目录路径
        MusicTrack internal = new MusicTrack(MusicTrack.INTERNAL, "Game 1", "game1", "int-game1", "musicplayer.typeInternal");
        MusicTrack url = new MusicTrack(MusicTrack.URL, "BGM Stream", "https://example.com/audio/theme.ogg?v=1", "0123456789abcdef", "musicplayer.typeUrl");
        MusicTrack local = new MusicTrack(MusicTrack.LOCAL, "Boss Theme", "C:\\Users\\Alice\\Music\\Boss_Theme.MP3", "fedcba9876543210", "musicplayer.typeLocal");

        MusicAlbumShare.TrackRef refInt = MusicAlbumShare.TrackRef.fromTrack(internal);
        MusicAlbumShare.TrackRef refUrl = MusicAlbumShare.TrackRef.fromTrack(url);
        MusicAlbumShare.TrackRef refLocal = MusicAlbumShare.TrackRef.fromTrack(local);

        check(refInt != null && refInt.type == MusicTrack.INTERNAL && "game1".equals(refInt.source), "internal ref");
        check(refUrl != null && refUrl.type == MusicTrack.URL && "https://example.com/audio/theme.ogg?v=1".equals(refUrl.source), "url ref");
        check(refLocal != null && refLocal.type == MusicTrack.LOCAL, "local ref");
        checkEquals("", refLocal.source, "local ref must strip sender disk path");
        checkEquals("Boss_Theme.MP3", refLocal.fileName, "local ref keeps bare filename only");

        // 2. 分享码编码与解码往返（包含空白/换行容错 + 重复 hash 去重）
        List<MusicAlbumShare.TrackRef> refs = new ArrayList<>();
        refs.add(refInt);
        refs.add(refUrl);
        refs.add(refLocal);
        refs.add(refLocal); // duplicate hash should be deduped
        MusicAlbumShare.SharedAlbum original = new MusicAlbumShare.SharedAlbum("My Battle Mix", refs);

        String code = MusicAlbumShare.encodeCode(original);
        check(code != null && code.startsWith(MusicAlbumShare.CODE_PREFIX), "share code prefix");
        check(!code.contains("Alice") && !code.contains("Users"), "share code leaks no local directory");

        MusicAlbumShare.SharedAlbum decoded = MusicAlbumShare.decodeCode("  \n" + code + "\r\n  ");
        check(decoded != null, "decodeCode succeeds");
        checkEquals("My Battle Mix", decoded.name, "album name round-trip");
        checkEquals(3, decoded.tracks.size(), "duplicate track hash deduped");
        checkEquals("int-game1", decoded.tracks.get(0).hash, "track 0 hash");
        checkEquals("0123456789abcdef", decoded.tracks.get(1).hash, "track 1 hash");
        checkEquals("fedcba9876543210", decoded.tracks.get(2).hash, "track 2 hash");
        checkEquals("", decoded.tracks.get(2).source, "decoded local track source stays empty");
        checkEquals("Boss_Theme.MP3", decoded.tracks.get(2).fileName, "decoded local track filename preserved");

        // 3. 二进制编解码往返与安全拒绝测试
        byte[] bin = MusicAlbumShare.encodeBinary(original);
        check(bin != null && bin.length > 4 && bin.length <= MusicAlbumShare.MAX_BINARY_BYTES, "binary payload valid");
        MusicAlbumShare.SharedAlbum fromBin = MusicAlbumShare.decodeBinary(bin);
        check(fromBin != null && fromBin.tracks.size() == 3, "decodeBinary round-trip");

        byte[] badVer = bin.clone();
        badVer[0] = 99;
        check(MusicAlbumShare.decodeBinary(badVer) == null, "reject unsupported wire version");
        check(MusicAlbumShare.decodeCode("INVALID-PREFIX:AAAA") == null, "reject invalid prefix");
        check(MusicAlbumShare.decodeCode(MusicAlbumShare.CODE_PREFIX + "!!!not-base64!!!") == null, "reject malformed base64");

        // 非法 URL scheme（file://）和非法 hash 必须被过滤
        MusicAlbumShare.TrackRef evilUrl = new MusicAlbumShare.TrackRef(MusicTrack.URL, "Evil", "0123456789abcdef", "file:///etc/passwd", "");
        check(MusicAlbumShare.validateRef(evilUrl) == null, "reject non-http URL");
        MusicAlbumShare.TrackRef badHash = new MusicAlbumShare.TrackRef(MusicTrack.LOCAL, "Bad", "../escape", "", "a.mp3");
        check(MusicAlbumShare.validateRef(badHash) == null, "reject invalid hash");

        // 4. 跨设备本地文件名匹配（Windows 反斜杠 vs Linux 斜杠，大小写无关）
        check(MusicAlbumShare.matchesLocalFileName(refLocal, "/home/bob/audio/boss_theme.mp3", "Whatever"),
                "match local file by bare filename across OS and case");
        check(MusicAlbumShare.matchesLocalFileName(refLocal, "/home/bob/audio/other.mp3", "boss_theme.mp3"),
                "match local file by track display name");
        check(!MusicAlbumShare.matchesLocalFileName(refLocal, "/home/bob/audio/different.mp3", "Different"),
                "non-matching file returns false (will render gray)");

        // 5. 播放列表多选合并（保序去重）与上下移位边界检查
        List<String> playlist = new ArrayList<>(Arrays.asList("h1", "h2"));
        int added = MusicAlbumShare.mergeUnique(playlist, Arrays.asList("h2", "h3", "", null, "h4", "h3"));
        checkEquals(2, added, "only new unique hashes counted");
        checkEquals(Arrays.asList("h1", "h2", "h3", "h4"), playlist, "playlist order preserved without duplicates");

        check(MusicAlbumShare.moveItem(playlist, 2, 1), "move up h3 -> idx 1");
        checkEquals(Arrays.asList("h1", "h3", "h2", "h4"), playlist, "after move up");
        check(MusicAlbumShare.moveItem(playlist, 0, 3), "move h1 -> end");
        checkEquals(Arrays.asList("h3", "h2", "h4", "h1"), playlist, "after move to end");
        check(!MusicAlbumShare.moveItem(playlist, -1, 1), "out of bounds from rejected");
        check(!MusicAlbumShare.moveItem(playlist, 0, 4), "out of bounds to rejected");
        check(!MusicAlbumShare.moveItem(playlist, 1, 1), "no-op move returns false");

        System.out.println("MusicPlaylistAndAlbumShareTest PASSED");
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
