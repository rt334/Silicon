package silicon.audio;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 专辑分享与播放列表通用纯 Java 工具：
 * <ul>
 *   <li>将专辑编码为可复制到剪贴板的分享码（{@code SILICON-ALBUM-V1:...}）或网络二进制载荷；</li>
 *   <li>本地曲目绝不外泄发送者的本机磁盘目录路径，仅附带文件名与 hash 供接收端匹配本机曲库；</li>
 *   <li>接收端反序列化时对曲目数、字段长度、类型与 URL scheme 做严格上限与白名单校验。</li>
 * </ul>
 */
public final class MusicAlbumShare {
    public static final String CODE_PREFIX = "SILICON-ALBUM-V1:";
    public static final byte WIRE_VERSION = 1;
    public static final int MAX_SHARED_TRACKS = 128;
    public static final int MAX_BINARY_BYTES = 24 * 1024;
    public static final int MAX_CODE_CHARS = 36 * 1024;
    public static final int MAX_ALBUM_NAME = 24;
    public static final int MAX_TRACK_NAME = 64;
    public static final int MAX_SOURCE_LEN = 2048;
    public static final int MAX_FILE_NAME = 128;
    public static final int MAX_HASH_LEN = 32;

    private MusicAlbumShare() {}

    /** 专辑内单首曲目的可共享元数据（也用于持久化记录「本地暂无音频」的灰色占位条目） */
    public static class TrackRef {
        public int type;
        public String name;
        public String hash;
        /** INTERNAL 存内置 key，URL 存 http(s) 地址，LOCAL 恒为空串（不泄漏本机目录） */
        public String source;
        /** LOCAL 曲目的纯文件名（不含目录），用于跨机器匹配本机已有音频 */
        public String fileName;

        public TrackRef() {}

        public TrackRef(int type, String name, String hash, String source, String fileName) {
            this.type = type;
            this.name = name;
            this.hash = hash;
            this.source = source;
            this.fileName = fileName;
        }

        public static TrackRef fromTrack(MusicTrack t) {
            if (t == null) return null;
            String safeName = sanitizeText(t.name, MAX_TRACK_NAME);
            String safeHash = sanitizeHash(t.type, t.cacheHash);
            if (safeHash == null) return null;
            if (t.type == MusicTrack.INTERNAL) {
                String key = sanitizeText(t.source, 64);
                if (key.isEmpty()) return null;
                return new TrackRef(MusicTrack.INTERNAL, safeName.isEmpty() ? key : safeName, safeHash, key, "");
            }
            if (t.type == MusicTrack.URL) {
                String url = t.source == null ? "" : t.source.trim();
                if (!isHttpUrl(url) || url.length() > MAX_SOURCE_LEN) return null;
                return new TrackRef(MusicTrack.URL, safeName.isEmpty() ? extractFileName(url) : safeName, safeHash, url, "");
            }
            if (t.type == MusicTrack.LOCAL) {
                String fn = extractFileName(t.source);
                if (fn.isEmpty()) fn = safeName;
                if (safeName.isEmpty()) safeName = fn;
                return new TrackRef(MusicTrack.LOCAL, safeName, safeHash, "", fn);
            }
            return null;
        }
    }

    /** 分享/接收的专辑快照 */
    public static class SharedAlbum {
        public String name;
        public String sender;
        public long receivedAtMs;
        public List<TrackRef> tracks = new ArrayList<>();

        public SharedAlbum() {}

        public SharedAlbum(String name, List<TrackRef> tracks) {
            this.name = name;
            if (tracks != null) this.tracks = tracks;
        }
    }

    /** 编码为可复制的分享码（SILICON-ALBUM-V1:...），失败返回 null */
    public static String encodeCode(SharedAlbum album) {
        byte[] bin = encodeBinary(album);
        if (bin == null) return null;
        return CODE_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bin);
    }

    /** 解析剪贴板分享码（自动容忍首尾空白或换行），非法返回 null */
    public static SharedAlbum decodeCode(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_CODE_CHARS) return null;
        int idx = trimmed.indexOf(CODE_PREFIX);
        if (idx < 0) return null;
        String body = trimmed.substring(idx + CODE_PREFIX.length()).replaceAll("\\s+", "");
        if (body.isEmpty() || body.length() > MAX_CODE_CHARS) return null;
        try {
            byte[] bin = Base64.getUrlDecoder().decode(body);
            return decodeBinary(bin);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 将共享专辑编码为紧凑二进制载荷（不含本地磁盘路径），超限返回 null */
    public static byte[] encodeBinary(SharedAlbum album) {
        if (album == null) return null;
        String albumName = sanitizeText(album.name, MAX_ALBUM_NAME);
        if (albumName.isEmpty()) return null;

        List<TrackRef> clean = new ArrayList<>();
        LinkedHashSet<String> seenHashes = new LinkedHashSet<>();
        if (album.tracks != null) {
            for (TrackRef ref : album.tracks) {
                if (clean.size() >= MAX_SHARED_TRACKS) break;
                TrackRef valid = validateRef(ref);
                if (valid == null) continue;
                if (seenHashes.add(valid.hash)) {
                    clean.add(valid);
                }
            }
        }

        ByteArrayOutputStream bos = new ByteArrayOutputStream(256);
        try (DataOutputStream dos = new DataOutputStream(bos)) {
            dos.writeByte(WIRE_VERSION);
            dos.writeUTF(albumName);
            dos.writeInt(clean.size());
            for (TrackRef r : clean) {
                dos.writeByte(r.type);
                dos.writeUTF(r.name);
                dos.writeUTF(r.hash);
                dos.writeUTF(r.source);
                dos.writeUTF(r.fileName);
            }
            dos.flush();
        } catch (IOException e) {
            return null;
        }
        byte[] bytes = bos.toByteArray();
        return bytes.length <= MAX_BINARY_BYTES ? bytes : null;
    }

    /** 反序列化并校验共享专辑二进制载荷，任何字段非法则返回 null */
    public static SharedAlbum decodeBinary(byte[] bytes) {
        if (bytes == null || bytes.length < 4 || bytes.length > MAX_BINARY_BYTES) return null;
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(bytes))) {
            byte ver = dis.readByte();
            if (ver != WIRE_VERSION) return null;
            String albumName = sanitizeText(dis.readUTF(), MAX_ALBUM_NAME);
            if (albumName.isEmpty()) return null;
            int count = dis.readInt();
            if (count < 0 || count > MAX_SHARED_TRACKS) return null;

            SharedAlbum out = new SharedAlbum();
            out.name = albumName;
            LinkedHashSet<String> seen = new LinkedHashSet<>();
            for (int i = 0; i < count; i++) {
                int type = dis.readByte();
                String name = dis.readUTF();
                String hash = dis.readUTF();
                String source = dis.readUTF();
                String fileName = dis.readUTF();
                TrackRef valid = validateRef(new TrackRef(type, name, hash, source, fileName));
                if (valid != null && seen.add(valid.hash)) {
                    out.tracks.add(valid);
                }
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /** 校验并清洗单条 TrackRef（LOCAL 强制清零 source，URL 强制 http/https，hash 强制合法形态） */
    public static TrackRef validateRef(TrackRef ref) {
        if (ref == null) return null;
        if (ref.type != MusicTrack.INTERNAL && ref.type != MusicTrack.URL && ref.type != MusicTrack.LOCAL) {
            return null;
        }
        String hash = sanitizeHash(ref.type, ref.hash);
        if (hash == null) return null;
        String name = sanitizeText(ref.name, MAX_TRACK_NAME);
        if (ref.type == MusicTrack.INTERNAL) {
            String key = sanitizeText(ref.source, 64);
            if (key.isEmpty() || !key.matches("[A-Za-z0-9._-]+")) return null;
            if (!hash.equals("int-" + key)) hash = "int-" + key;
            return new TrackRef(MusicTrack.INTERNAL, name.isEmpty() ? key : name, hash, key, "");
        }
        if (ref.type == MusicTrack.URL) {
            String url = ref.source == null ? "" : ref.source.trim();
            if (!isHttpUrl(url) || url.length() > MAX_SOURCE_LEN) return null;
            if (name.isEmpty()) name = extractFileName(url);
            if (name.isEmpty()) name = "URL";
            return new TrackRef(MusicTrack.URL, name, hash, url, "");
        }
        // LOCAL: never carry sender disk path
        String fn = extractFileName(ref.fileName);
        if (fn.isEmpty()) fn = extractFileName(name);
        if (name.isEmpty()) name = fn.isEmpty() ? hash : fn;
        return new TrackRef(MusicTrack.LOCAL, name, hash, "", fn);
    }

    /** 跨设备匹配本地曲目：比较共享条目的文件名与本地曲目路径/名称（忽略大小写） */
    public static boolean matchesLocalFileName(TrackRef ref, String candidateSource, String candidateName) {
        if (ref == null || ref.type != MusicTrack.LOCAL) return false;
        String wantFile = extractFileName(ref.fileName);
        if (wantFile.isEmpty()) wantFile = extractFileName(ref.name);
        if (wantFile.isEmpty()) return false;
        String candFile = extractFileName(candidateSource);
        if (!candFile.isEmpty() && wantFile.equalsIgnoreCase(candFile)) return true;
        String candName = extractFileName(candidateName);
        return !candName.isEmpty() && wantFile.equalsIgnoreCase(candName);
    }

    /** 提取纯文件名（剥离目录、query/fragment 与路径穿越），限制长度 */
    public static String extractFileName(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        int h = s.indexOf('#');
        if (h >= 0) s = s.substring(0, h);
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        if (slash >= 0) s = s.substring(slash + 1);
        s = sanitizeText(s, MAX_FILE_NAME);
        if (s.equals(".") || s.equals("..")) return "";
        return s;
    }

    /** 清洗文本：去除控制字符、修剪空白并截断到最大长度 */
    public static String sanitizeText(String s, int maxLen) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(Math.min(s.length(), maxLen));
        for (int i = 0; i < s.length() && sb.length() < maxLen; i++) {
            char c = s.charAt(i);
            if (c == '\r' || c == '\n' || c == '\t') {
                sb.append(' ');
            } else if (c >= 0x20) {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    /** 校验曲目 hash 形态：INTERNAL 为 int-<key>，URL/LOCAL 为 16 位十六进制 */
    public static String sanitizeHash(int type, String hash) {
        if (hash == null) return null;
        String h = hash.trim();
        if (h.isEmpty() || h.length() > MAX_HASH_LEN) return null;
        if (type == MusicTrack.INTERNAL) {
            return h.matches("^int-[A-Za-z0-9._-]+$") ? h : null;
        }
        return h.matches("^[0-9a-fA-F]{16}$") ? h : null;
    }

    public static boolean isHttpUrl(String url) {
        if (url == null) return false;
        String u = url.trim().toLowerCase();
        return u.startsWith("http://") || u.startsWith("https://");
    }

    /** 按顺序批量去重并入列表（用于多选歌曲加入播放列表 / 专辑一键加入播放列表），返回新增条数 */
    public static int mergeUnique(List<String> target, List<String> additions) {
        if (target == null || additions == null || additions.isEmpty()) return 0;
        LinkedHashSet<String> existing = new LinkedHashSet<>(target);
        int added = 0;
        for (String h : additions) {
            if (h == null || h.isEmpty()) continue;
            if (existing.add(h)) {
                target.add(h);
                added++;
            }
        }
        return added;
    }

    /** 列表元素移位（用于播放列表上移/下移），越界返回 false */
    public static boolean moveItem(List<String> list, int from, int to) {
        if (list == null || from < 0 || to < 0 || from >= list.size() || to >= list.size() || from == to) {
            return false;
        }
        String item = list.remove(from);
        list.add(to, item);
        return true;
    }
}
