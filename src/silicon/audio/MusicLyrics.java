package silicon.audio;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 纯 Java 本地 .lrc 同步歌词解析与查询工具（无 Arc/Mindustry 依赖，便于独立单测）。
 * <p>
 * 支持：
 * - 标准与毫秒级时间戳：{@code [mm:ss]} / {@code [mm:ss.xx]} / {@code [mm:ss.xxx]} / {@code [mm:ss:xx]}；
 * - 单行多时间戳复用：{@code [00:12.00][01:24.50]副歌歌词}；
 * - {@code [offset:+/-ms]} 全局时间偏移；
 * - UTF-8（含 BOM）与中文 GB18030/GBK 自动编码回退；
 * - 同目录同名 .lrc 文件查找（兼容大小写后缀）。
 */
public final class MusicLyrics {
    public static final int MAX_LRC_BYTES = 512 * 1024;
    public static final int MAX_LINES = 4000;

    private static final Pattern TIME_TAG = Pattern.compile("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]");
    private static final Pattern OFFSET_TAG = Pattern.compile("(?i)\\[offset\\s*:\\s*([+-]?\\d+)\\s*]");

    private MusicLyrics() {}

    public static final class Line {
        public final float timeSec;
        public final String text;

        public Line(float timeSec, String text) {
            this.timeSec = timeSec;
            this.text = text == null ? "" : text;
        }
    }

    /** 查找音频文件同目录下的同名 .lrc 歌词文件，找不到返回 null */
    public static File findSiblingLrc(File audioFile) {
        if (audioFile == null) return null;
        File parent = audioFile.getParentFile();
        if (parent == null || !parent.isDirectory()) return null;
        String name = audioFile.getName();
        if (name == null || name.isEmpty()) return null;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        File direct = new File(parent, base + ".lrc");
        if (direct.isFile() && direct.canRead()) return direct;
        // 大小写不敏感回退（Linux 下 .LRC 等）
        String want = (base + ".lrc").toLowerCase(Locale.ROOT);
        File[] children = parent.listFiles();
        if (children != null) {
            for (File c : children) {
                if (c != null && c.isFile() && c.getName().toLowerCase(Locale.ROOT).equals(want) && c.canRead()) {
                    return c;
                }
            }
        }
        return null;
    }

    /** 从 .lrc 文件读取并解析歌词（超长或读取失败返回空列表） */
    public static List<Line> parseFile(File file) {
        if (file == null || !file.isFile() || !file.canRead()) return Collections.emptyList();
        try {
            long len = file.length();
            if (len <= 0L || len > MAX_LRC_BYTES) return Collections.emptyList();
            byte[] bytes = Files.readAllBytes(file.toPath());
            return parse(decodeText(bytes));
        } catch (IOException | SecurityException e) {
            return Collections.emptyList();
        }
    }

    /** UTF-8 优先解码，遇到非法 UTF-8 字节自动回退到 GB18030/GBK（兼容中文老旧 .lrc） */
    public static String decodeText(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        int off = 0;
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            off = 3;
        }
        try {
            CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            return dec.decode(ByteBuffer.wrap(bytes, off, bytes.length - off)).toString();
        } catch (CharacterCodingException e) {
            for (String csName : new String[]{"GB18030", "GBK"}) {
                if (Charset.isSupported(csName)) {
                    return new String(bytes, off, bytes.length - off, Charset.forName(csName));
                }
            }
            return new String(bytes, off, bytes.length - off, StandardCharsets.UTF_8);
        }
    }

    /** 解析 LRC 文本内容，按时间戳升序返回 */
    public static List<Line> parse(String content) {
        if (content == null || content.isEmpty()) return Collections.emptyList();
        String s = content;
        if (s.charAt(0) == '\uFEFF') s = s.substring(1);

        // 先扫 [offset:xxx]（单位毫秒：正值表示歌词提前，即实际显示时间减 offset）
        float offsetSec = 0f;
        Matcher om = OFFSET_TAG.matcher(s);
        if (om.find()) {
            try {
                int ms = Integer.parseInt(om.group(1));
                offsetSec = ms / 1000f;
            } catch (NumberFormatException ignored) {
            }
        }

        List<Line> out = new ArrayList<>();
        String[] rawLines = s.split("\\r?\\n");
        for (String raw : rawLines) {
            if (out.size() >= MAX_LINES) break;
            if (raw == null || raw.isEmpty()) continue;
            Matcher m = TIME_TAG.matcher(raw);
            List<Float> times = new ArrayList<>(2);
            int lastEnd = 0;
            while (m.find()) {
                int min = parseIntSafe(m.group(1), -1);
                int sec = parseIntSafe(m.group(2), -1);
                if (min < 0 || sec < 0 || sec >= 60) continue;
                float frac = 0f;
                String fStr = m.group(3);
                if (fStr != null && !fStr.isEmpty()) {
                    int fVal = parseIntSafe(fStr, 0);
                    if (fStr.length() == 1) frac = fVal / 10f;
                    else if (fStr.length() == 2) frac = fVal / 100f;
                    else frac = fVal / 1000f;
                }
                float t = min * 60f + sec + frac - offsetSec;
                if (t < 0f) t = 0f;
                times.add(t);
                lastEnd = m.end();
            }
            if (times.isEmpty()) continue;
            // 剥除行尾剩余的逐字时间戳（兼容增强 LRC <mm:ss.xx>）
            String text = raw.substring(lastEnd).replaceAll("<\\d{1,3}:\\d{1,2}(?:[.:]\\d{1,3})?>", "").trim();
            // 清理控制字符
            text = MusicAlbumShare.sanitizeText(text, 160);
            for (float t : times) {
                if (out.size() >= MAX_LINES) break;
                out.add(new Line(t, text));
            }
        }
        out.sort(Comparator.comparingDouble(l -> l.timeSec));
        return out;
    }

    /** 二分查找给定播放秒数对应的歌词行索引（尚未到第一句时返回 -1） */
    public static int indexAt(List<Line> lines, float timeSec) {
        if (lines == null || lines.isEmpty() || Float.isNaN(timeSec) || Float.isInfinite(timeSec)) return -1;
        int lo = 0;
        int hi = lines.size() - 1;
        int ans = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (lines.get(mid).timeSec <= timeSec + 0.05f) {
                ans = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return ans;
    }

    /** 获取给定播放秒数对应的当前歌词文本，无歌词时返回 "" */
    public static String lineAt(List<Line> lines, float timeSec) {
        int idx = indexAt(lines, timeSec);
        if (idx < 0 || idx >= lines.size()) return "";
        return lines.get(idx).text;
    }

    private static int parseIntSafe(String s, int def) {
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return def;
        }
    }
}
