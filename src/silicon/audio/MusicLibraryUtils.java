package silicon.audio;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 曲库排序/筛选、插队播放（下一首播放）、最近播放历史、淡入淡出与定时器等纯 Java 工具逻辑
 * （无 Arc/Mindustry 依赖，便于独立单测）。
 */
public final class MusicLibraryUtils {
    // 排序模式
    public static final int SORT_DEFAULT = 0;
    public static final int SORT_NAME_ASC = 1;
    public static final int SORT_NAME_DESC = 2;
    public static final int SORT_DURATION = 3;
    public static final int SORT_SIZE = 4;
    public static final int SORT_COUNT = 5;

    // 来源/状态筛选模式
    public static final int FILTER_ALL = 0;
    public static final int FILTER_INTERNAL = 1;
    public static final int FILTER_LOCAL = 2;
    public static final int FILTER_URL = 3;
    public static final int FILTER_AVAILABLE = 4;
    public static final int FILTER_MISSING = 5;
    public static final int FILTER_COUNT = 6;

    public static final int MAX_RECENT_HISTORY = 50;

    private MusicLibraryUtils() {}

    /** 用于排序的轻量曲目元数据快照 */
    public static final class TrackMeta {
        public final int index;
        public final String name;
        public final float durationSec;
        public final long sizeBytes;

        public TrackMeta(int index, String name, float durationSec, long sizeBytes) {
            this.index = index;
            this.name = name == null ? "" : name;
            this.durationSec = durationSec;
            this.sizeBytes = sizeBytes;
        }
    }

    /** 判断曲目是否满足来源/可用性筛选条件 */
    public static boolean matchesFilter(int trackType, boolean available, int filterMode) {
        switch (filterMode) {
            case FILTER_INTERNAL: return trackType == MusicTrack.INTERNAL;
            case FILTER_LOCAL: return trackType == MusicTrack.LOCAL;
            case FILTER_URL: return trackType == MusicTrack.URL;
            case FILTER_AVAILABLE: return available;
            case FILTER_MISSING: return !available;
            case FILTER_ALL:
            default:
                return true;
        }
    }

    /** 按指定排序模式返回排序后的原始索引列表（稳定排序，未知时长/大小排在末尾） */
    public static List<Integer> sortIndices(List<TrackMeta> items, int sortMode) {
        if (items == null || items.isEmpty()) return new ArrayList<>();
        List<TrackMeta> copy = new ArrayList<>(items);
        switch (sortMode) {
            case SORT_NAME_ASC:
                copy.sort((a, b) -> {
                    int c = a.name.compareToIgnoreCase(b.name);
                    return c != 0 ? c : Integer.compare(a.index, b.index);
                });
                break;
            case SORT_NAME_DESC:
                copy.sort((a, b) -> {
                    int c = b.name.compareToIgnoreCase(a.name);
                    return c != 0 ? c : Integer.compare(a.index, b.index);
                });
                break;
            case SORT_DURATION:
                copy.sort((a, b) -> {
                    boolean ha = a.durationSec > 0f && !Float.isNaN(a.durationSec);
                    boolean hb = b.durationSec > 0f && !Float.isNaN(b.durationSec);
                    if (ha != hb) return ha ? -1 : 1;
                    if (ha) {
                        int c = Float.compare(b.durationSec, a.durationSec);
                        if (c != 0) return c;
                    }
                    return Integer.compare(a.index, b.index);
                });
                break;
            case SORT_SIZE:
                copy.sort((a, b) -> {
                    boolean ha = a.sizeBytes > 0L;
                    boolean hb = b.sizeBytes > 0L;
                    if (ha != hb) return ha ? -1 : 1;
                    if (ha) {
                        int c = Long.compare(b.sizeBytes, a.sizeBytes);
                        if (c != 0) return c;
                    }
                    return Integer.compare(a.index, b.index);
                });
                break;
            case SORT_DEFAULT:
            default:
                copy.sort(Comparator.comparingInt(a -> a.index));
                break;
        }
        List<Integer> out = new ArrayList<>(copy.size());
        for (TrackMeta m : copy) out.add(m.index);
        return out;
    }

    /**
     * 插队「下一首播放」：将 {@code insertHash} 插入播放列表中 {@code currentHash} 紧邻的下一位。
     * <ul>
     *   <li>若 {@code insertHash} 已在列表其它位置，先移出再去重插入，确保紧接在当前曲后播放；</li>
     *   <li>若 {@code insertHash} 与 {@code currentHash} 相同，保留不动并返回当前位置；</li>
     *   <li>若 {@code currentHash} 不在列表中（或为 null），插入列表首位（索引 0）。</li>
     * </ul>
     *
     * @return 插入后的索引位置，参数非法返回 -1
     */
    public static int insertPlayNext(List<String> playlist, String currentHash, String insertHash) {
        if (playlist == null || insertHash == null || insertHash.isEmpty()) return -1;
        if (insertHash.equals(currentHash)) {
            int curIdx = playlist.indexOf(currentHash);
            if (curIdx >= 0) return curIdx;
            playlist.add(0, insertHash);
            return 0;
        }
        playlist.removeIf(insertHash::equals);
        int curIdx = (currentHash == null || currentHash.isEmpty()) ? -1 : playlist.indexOf(currentHash);
        int target = curIdx >= 0 ? Math.min(curIdx + 1, playlist.size()) : 0;
        playlist.add(target, insertHash);
        return target;
    }

    /** 记录一条最近播放历史（置顶、去重、限制上限） */
    public static void recordRecent(List<String> recent, String hash, int maxSize) {
        if (recent == null || hash == null || hash.isEmpty() || maxSize <= 0) return;
        recent.removeIf(hash::equals);
        recent.add(0, hash);
        while (recent.size() > maxSize) {
            recent.remove(recent.size() - 1);
        }
    }

    /**
     * 计算淡入或淡出的平滑音量倍率（0.0..1.0）。
     * 采用轻微 S 曲线（smoothstep），听感比纯线性突变更顺滑。
     */
    public static float computeFadeMultiplier(long startMs, long nowMs, long durationMs, boolean fadeIn) {
        if (durationMs <= 0L) return fadeIn ? 1f : 0f;
        long elapsed = nowMs - startMs;
        if (elapsed <= 0L) return fadeIn ? 0f : 1f;
        if (elapsed >= durationMs) return fadeIn ? 1f : 0f;
        float t = elapsed / (float) durationMs;
        float smooth = t * t * (3f - 2f * t);
        return fadeIn ? smooth : (1f - smooth);
    }

    /** 格式化定时停止剩余时间（mm:ss 或 h:mm:ss） */
    public static String formatRemainingTime(long remainingMs) {
        if (remainingMs <= 0L) return "0:00";
        long totalSec = (remainingMs + 999L) / 1000L;
        long h = totalSec / 3600L;
        long m = (totalSec % 3600L) / 60L;
        long s = totalSec % 60L;
        if (h > 0L) {
            return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        }
        return String.format(Locale.US, "%d:%02d", m, s);
    }
}
