package silicon.ui;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 桌面端游戏内本地音频文件浏览器的纯 Java 辅助逻辑（无 Arc/Mindustry 依赖，便于独立单测）。
 * <p>
 * 用于替代会加载 Windows 原生外壳扩展（comdlg32 / IFileOpenDialog）的系统文件选择框，
 * 避免在系统文件框内右键弹出外壳菜单时导致 SDL2 游戏窗口因 DPI 上下文变化缩小、
 * 以及 COM / MiniAudio(WASAPI) 音频状态损坏导致后续无法播放音乐。
 */
public final class LocalAudioFiles {
    public static final String[] AUDIO_EXTENSIONS = {
        "ogg", "mp3", "wav", "flac", "m4a", "mp4", "wma", "aac", "opus"
    };

    private LocalAudioFiles() {}

    /** 判断文件名是否为支持的音频扩展名（大小写无关） */
    public static boolean isSupportedAudioName(String fileName) {
        if (fileName == null) return false;
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0 || dot >= fileName.length() - 1) return false;
        String ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        for (String allowed : AUDIO_EXTENSIONS) {
            if (allowed.equals(ext)) return true;
        }
        return false;
    }

    /** 清理用户输入/粘贴的路径（去首尾空白与成对引号，兼容资源管理器「复制文件地址」） */
    public static String cleanPathInput(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))) {
            s = s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    /**
     * 解析路径输入框内容：支持绝对路径、相对当前目录路径，以及直接指向音频文件的路径。
     * 不存在时返回 null。
     */
    public static File resolvePathInput(String raw, File currentDir) {
        String cleaned = cleanPathInput(raw);
        if (cleaned.isEmpty()) return null;
        File f = new File(cleaned);
        if (!f.isAbsolute() && currentDir != null) {
            f = new File(currentDir, cleaned);
        }
        if (f.exists()) return f;
        return null;
    }

    /** 选择初始浏览目录：优先上次记忆目录 → 用户 Music → Desktop → Home → 首个盘符 / 当前目录 */
    public static File resolveInitialDir(String savedPath, String userHome) {
        if (savedPath != null && !savedPath.trim().isEmpty()) {
            File saved = new File(savedPath.trim());
            if (saved.isDirectory() && saved.canRead()) return saved;
        }
        if (userHome != null && !userHome.trim().isEmpty()) {
            File home = new File(userHome);
            File music = new File(home, "Music");
            if (music.isDirectory() && music.canRead()) return music;
            File desktop = new File(home, "Desktop");
            if (desktop.isDirectory() && desktop.canRead()) return desktop;
            if (home.isDirectory() && home.canRead()) return home;
        }
        File[] roots = File.listRoots();
        if (roots != null) {
            for (File r : roots) {
                if (r != null && r.isDirectory() && r.canRead()) return r;
            }
        }
        return new File(".").getAbsoluteFile();
    }

    /**
     * 列出目录内可显示的条目：子目录在前、支持的音频文件在后，均按名称不区分大小写排序。
     * 隐藏系统目录/文件（如 Windows 的 $Recycle.Bin / System Volume Information）默认跳过。
     */
    public static List<File> listEntries(File dir, String filter) {
        List<File> dirs = new ArrayList<>();
        List<File> files = new ArrayList<>();
        if (dir == null || !dir.isDirectory()) return dirs;
        File[] children;
        try {
            children = dir.listFiles();
        } catch (SecurityException ignored) {
            return dirs;
        }
        if (children == null) return dirs;

        String q = filter == null ? "" : filter.trim().toLowerCase(Locale.ROOT);
        for (File f : children) {
            if (f == null) continue;
            String name = f.getName();
            if (name == null || name.isEmpty()) continue;
            try {
                if (f.isHidden()) continue;
                if (f.isDirectory()) {
                    if (q.isEmpty() || name.toLowerCase(Locale.ROOT).contains(q)) {
                        dirs.add(f);
                    }
                } else if (f.isFile() && isSupportedAudioName(name)) {
                    if (q.isEmpty() || name.toLowerCase(Locale.ROOT).contains(q)) {
                        files.add(f);
                    }
                }
            } catch (SecurityException ignored) {
            }
        }

        Comparator<File> byName = (a, b) -> a.getName().compareToIgnoreCase(b.getName());
        dirs.sort(byName);
        files.sort(byName);

        List<File> out = new ArrayList<>(dirs.size() + files.size());
        out.addAll(dirs);
        out.addAll(files);
        return out;
    }

    /** 常用快捷入口（主目录 / 音乐 / 桌面 / 下载 + 全部可读盘符），按绝对路径去重 */
    public static List<QuickLocation> quickLocations(String userHome) {
        Map<String, QuickLocation> seen = new LinkedHashMap<>();
        if (userHome != null && !userHome.trim().isEmpty()) {
            File home = new File(userHome);
            addIfDir(seen, "home", home);
            addIfDir(seen, "music", new File(home, "Music"));
            addIfDir(seen, "desktop", new File(home, "Desktop"));
            addIfDir(seen, "downloads", new File(home, "Downloads"));
        }
        File[] roots = File.listRoots();
        if (roots != null) {
            Arrays.sort(roots, Comparator.comparing(File::getAbsolutePath, String.CASE_INSENSITIVE_ORDER));
            for (File r : roots) {
                if (r != null && r.isDirectory()) {
                    String label = r.getAbsolutePath();
                    if (label.length() > 1 && (label.endsWith("\\") || label.endsWith("/"))) {
                        label = label.substring(0, label.length() - 1);
                    }
                    addIfDir(seen, "root:" + label, r);
                }
            }
        }
        return new ArrayList<>(seen.values());
    }

    private static void addIfDir(Map<String, QuickLocation> map, String kind, File dir) {
        if (dir == null || !dir.isDirectory()) return;
        String key = dir.getAbsolutePath();
        if (!map.containsKey(key)) {
            map.put(key, new QuickLocation(kind, dir));
        }
    }

    /**
     * 扫描指定目录内全部支持的音频文件（用于「整文件夹一键导入」）。
     *
     * @param dir       目标目录
     * @param recursive 是否递归扫描子目录（自动防符号链接死循环、限制最大深度 12）
     * @param maxFiles  单次最多收集文件数上限（防止误选根目录卡死）
     */
    public static List<File> collectAudioFiles(File dir, boolean recursive, int maxFiles) {
        List<File> out = new ArrayList<>();
        if (dir == null || !dir.isDirectory() || maxFiles <= 0) return out;
        java.util.HashSet<String> visitedDirs = new java.util.HashSet<>();
        collectRec(dir, recursive, maxFiles, 0, visitedDirs, out);
        return out;
    }

    private static void collectRec(File dir, boolean recursive, int maxFiles, int depth,
                                   java.util.HashSet<String> visitedDirs, List<File> out) {
        if (depth > 12 || out.size() >= maxFiles) return;
        String canon;
        try {
            canon = dir.getCanonicalPath();
        } catch (Exception e) {
            canon = dir.getAbsolutePath();
        }
        if (!visitedDirs.add(canon)) return;

        File[] children;
        try {
            children = dir.listFiles();
        } catch (SecurityException ignored) {
            return;
        }
        if (children == null) return;

        List<File> dirs = new ArrayList<>();
        List<File> files = new ArrayList<>();
        for (File f : children) {
            if (f == null) continue;
            String name = f.getName();
            if (name == null || name.isEmpty()) continue;
            try {
                if (f.isHidden()) continue;
                if (f.isFile() && isSupportedAudioName(name)) {
                    files.add(f);
                } else if (recursive && f.isDirectory()) {
                    dirs.add(f);
                }
            } catch (SecurityException ignored) {
            }
        }
        Comparator<File> byName = (a, b) -> a.getName().compareToIgnoreCase(b.getName());
        files.sort(byName);
        for (File f : files) {
            if (out.size() >= maxFiles) return;
            out.add(f);
        }
        if (recursive) {
            dirs.sort(byName);
            for (File d : dirs) {
                if (out.size() >= maxFiles) return;
                collectRec(d, true, maxFiles, depth + 1, visitedDirs, out);
            }
        }
    }

    /** 格式化文件体积（与曲目列表口径一致） */
    public static String formatFileSize(long bytes) {
        if (bytes <= 0L) return "--";
        if (bytes > 1048576L) return String.format(Locale.US, "%.1fM", bytes / 1048576.0);
        if (bytes > 1024L) return String.format(Locale.US, "%.0fK", bytes / 1024.0);
        return bytes + "B";
    }

    public static final class QuickLocation {
        public final String kind;
        public final File dir;

        public QuickLocation(String kind, File dir) {
            this.kind = kind;
            this.dir = dir;
        }
    }
}
