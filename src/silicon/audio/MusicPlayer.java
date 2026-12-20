package silicon.audio;

import arc.Core;
import arc.Events;
import arc.audio.Sound;
import arc.files.Fi;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.Strings;
import arc.util.Time;
import arc.util.io.Streams;
import arc.util.serialization.Json;
import mindustry.game.EventType;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.regex.Pattern;

import static mindustry.Vars.player;

/**
 * 音乐播放器核心（本机播放 + 曲目库 + 本地缓存 + 启用开关 + 持久化）。
 * <p>
 * - 曲目库：内置原版音乐（INTERNAL）/ 网络 URL / 本地磁盘路径（LOCAL）
 * - 曲目统一解析为本地弧音频 {@link arc.files.Fi} 后经 {@link Sound#createStream} 流式播放（3D 定位）；
 *   flac 例外：流式 seek 原生损坏，短曲改走全量解码（{@code wavLoadBytes}）保证拖动/倒放精确（见 beginPlayback）
 *   从而支持 {@code Sound.at} 的 3D 定位（声源随播放者移动、听者按距离远近衰减）。
 * - 「本地缓存优先复用」：URL / 二进制共享写入 cache/music/，同 cacheHash 直接复用不再走网络。
 * - 「是否启用」总开关（双生效：本机不能播 + 不接收/不听别人）。
 * <p>
 * 本机作为 owner 时，声源原点取玩家自身位置；多人远程声源见 {@link MusicNetwork}，可叠加多个。
 */
public class MusicPlayer {
    /**
     * 循环模式（共 3 档，保留原数值编号以与旧配置平滑兼容）：
     * 1=顺序（列表/专辑顺序循环）、2=单曲循环、3=随机（队列打乱不重播）。
     * 旧配置值兼容映射见 {@link #normalizeLoopMode(int)}（0/4→1 顺序，5→3 随机）。
     */
    public static final int LOOP_LIST = 1, LOOP_ONE = 2, LOOP_SHUFFLE = 3;

    private static final String CFG_TRACKS = "musicplayer.tracks";
    private static final String CFG_VOLUME = "musicplayer.volume";
    private static final String CFG_PITCH = "musicplayer.pitch";
    private static final String CFG_LOOP = "musicplayer.loopmode";
    private static final String CFG_ENABLED = "musicplayer.enabled";
    private static final String CFG_SHARE = "musicplayer.share";
    private static final String CFG_LAST = "musicplayer.lastIndex";
    private static final String CFG_ALBUMS = "musicplayer.albums";
    private static final String CFG_ALBUM = "musicplayer.album";
    private static final String CFG_PLAYLIST = "musicplayer.playlist";
    private static final String CFG_FAVORITES = "musicplayer.favorites";
    private static final String CFG_RECENT = "musicplayer.recent";
    private static final String CFG_SPEED = "musicplayer.speed";
    private static final String CFG_AB_A = "musicplayer.ab.a";
    private static final String CFG_AB_B = "musicplayer.ab.b";
    private static final String CFG_REVERSE = "musicplayer.reverse";
    private static final String CFG_MUTED = "musicplayer.muted";
    private static final String CFG_RESUME_POS = "musicplayer.resumePosEnabled";
    private static final String CFG_LAST_POS = "musicplayer.lastPos";
    private static final String CFG_FADE = "musicplayer.fadeEnabled";
    private static final String CFG_DUCK_NATIVE = "musicplayer.duckNative";
    private static final String CFG_HOTKEYS = "musicplayer.hotkeysEnabled";
    private static final String CFG_LYRICS = "musicplayer.lyricsEnabled";
    private static final String CFG_REMOTE_VOL = "musicplayer.remoteVolume";
    private static final String CFG_MUTED_OWNERS = "musicplayer.mutedOwners";

    /** 特殊作用域标识：播放列表 / 收藏 / 最近播放（与自建专辑名隔离） */
    public static final String PLAYLIST_SCOPE = "__silicon_playlist__";
    public static final String FAVORITES_SCOPE = "__silicon_favorites__";
    public static final String RECENT_SCOPE = "__silicon_recent__";

    private static final String[] INTERNAL_KEYS = {
        "game1","game2","game3","game4","game5","game6","game7","game8","game9",
        "boss1","boss2","fine","editor","menu","land","launch"
    };

    private static final Pattern EXT_WHITELIST = Pattern.compile("(?i)\\.(ogg|mp3|wav|flac|m4a|mp4|wma|aac|opus)$");
    /** Soloud 内置解码器可解码的格式（stb_vorbis=ogg / dr_mp3=mp3 / stb_wav=wav）。flac/m4a/wma/aac/opus 只能做字节共享，不能在本机解码播放（会原生崩溃） */
    private static final Pattern DECODABLE_EXT = Pattern.compile("(?i)\\.(ogg|mp3|wav|flac)$");
    /** 时长探测的文件大小上限（字节）：超过则跳过 Music.create 解码读取，避免大文件解码卡顿/占用过多内存 */
    private static final long LENGTH_PROBE_SIZE_LIMIT = 64L * 1024 * 1024;
    /** 读时长而不拷贝时允许的文件大小上限：Music.create(f) 只解 header 求长度、不整文件解码，
     *  故可放宽到 512MB（30–60 分钟常见码率音频常超 64MB，旧上限会误判成「不显示长度」）。
     *  真正的整文件磁盘拷贝（localAsciiCopy）仍受 LENGTH_PROBE_SIZE_LIMIT 限制。 */
    private static final long LENGTH_READ_SIZE_LIMIT = 512L * 1024 * 1024;
    /** 倍速最小值（对数滑杆 1/16–16x） */
    public static final float MIN_SPEED = 1f / 16f;
    /** 格式嗅探探测窗口（字节）：要能覆盖带大 ID3v2 tag（含封面，可达数百 KB）的 mp3，把帧同步找到 */
    private static final int PROBE_WINDOW = 1 * 1024 * 1024;
    private static final String CACHE_DIR = "music/";

    /**
     * 歌曲缓存根目录：一律放在游戏数据目录下的 cache 子目录（绝对定位），
     * 绝不用 Core.files.cache —— 后者 base 跟随进程 CWD，从 System32/C:\Windows 启动时
     * 会解析为 C:\Windows\cache\music\（不可写）导致「缓存写失败、内置曲提取失败、任何歌曲都无法播放」。
     */
    private static Fi cacheRoot() {
        Fi base = null;
        try { base = Core.settings.getDataDirectory(); } catch (Exception ignored) {}
        if (base == null) try { base = Core.files.local(""); } catch (Exception ignored) {}
        Fi dir = base == null ? Core.files.cache(CACHE_DIR) : base.child("cache").child(CACHE_DIR);
        try { dir.mkdirs(); } catch (Exception ignored) { }
        return dir;
    }

    /** 缓存目录下指定名称的文件（自动确保父目录存在）。
     * <p>
     * 传入的名字由「曲目 hash / 内置 key + 扩展名」拼成，而 hash 与 ext 都可能来自联机对端
     * 或被手工编辑过的设置文件，因此这里做两道防护：
     * 1) 只保留 [A-Za-z0-9._-]，并抹掉上跳序列——路径穿越 / 任意扩展名写入到此为止；
     * 2) 解析出的绝对路径必须仍在缓存根目录内（双保险）。
     * 不做抛异常处理：宁可让该曲目「找不到缓存」，也不要让被篡改的配置把游戏崩在启动阶段。 */
    public static Fi cacheFile(String name) {
        Fi dir = cacheRoot();
        String safe = name == null ? "invalid" : name;
        safe = safe.replace("..", "_").replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.isEmpty() || safe.equals(".") || safe.equals("_")) safe = "invalid";
        Fi f = dir.child(safe);
        try {
            String base = dir.absolutePath();
            String path = f.absolutePath();
            if (base != null && path != null && !path.startsWith(base)) {
                SiliconLog.log("unsafe music cache name rejected: " + name);
                f = dir.child("invalid");
            }
        } catch (Exception ignored) {
        }
        return f;
    }
    /** 声场衰减参考半径（格）：>1200 基本听不见 */
    static final float FALLOFF_RADIUS = 1200f;

    /** 转码产物路径：{@code cache/music/wav/<name>}。
     *  放在独立子目录，避免被「扫 &lt;hash&gt;.* 找源缓存」的逻辑误当成源文件，
     *  也避免 evictHashVariants 把源文件当同 hash 变体删掉。 */
    public static Fi wavCacheFile(String name) {
        Fi dir = cacheRoot().child("wav");
        try {
            dir.mkdirs();
        } catch (Exception ignored) {
        }
        String safe = name == null ? "invalid" : name.replace("..", "_").replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.isEmpty()) safe = "invalid";
        Fi f = dir.child(safe);
        try {
            String base = dir.absolutePath();
            String path = f.absolutePath();
            if (base != null && path != null && !path.startsWith(base)) f = dir.child("invalid");
        } catch (Exception ignored) {
        }
        return f;
    }

    /** 已存在的转码 WAV（可播放且 seek 精确）；没有则返回 null */
    public static Fi transcodedWav(String hash) {
        if (hash == null || !MusicNetwork.isValidHash(hash)) return null;
        try {
            Fi f = wavCacheFile(hash + ".wav");
            return (f != null && f.exists() && f.length() > 44) ? f : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 已存在的帧级倒序 WAV（{@code cache/music/wav/<hash>.rev.wav}，供零卡顿真倒放）；没有则返回 null */
    public static Fi reversedWav(String hash) {
        if (!AudioTranscoder.isValidCacheKey(hash)) return null;
        try {
            Fi f = wavCacheFile(hash + ".rev.wav");
            return (f != null && f.exists() && f.length() > 44) ? f : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 当前曲目正在解码（转码）时返回本地化进度文本，否则 null。UI（悬浮条/弹窗）用它替代时间显示。 */
    public static String decodeProgressText() {
        MusicTrack t = currentTrack();
        if (t == null || t.cacheHash == null) return null;
        if (!AudioTranscoder.isTranscoding(t.cacheHash)) return null;
        float p = AudioTranscoder.transcodeProgress(t.cacheHash);
        return p >= 0f
                ? Core.bundle.format("musicplayer.decodingPercent", (int) (p * 100f))
                : Core.bundle.get("musicplayer.decoding");
    }

    /** 按 hash 查曲目时长（秒）；未知返回 -1。转码进度换算用。 */
    public static float trackLengthSeconds(String hash) {
        if (hash == null) return -1f;
        for (MusicTrack t : tracks) {
            if (t != null && hash.equals(t.cacheHash)) {
                try {
                    Fi f = resolveToPlayableFile(t);
                    if (f != null && f.exists()) return readLengthFrom(f);
                } catch (Exception ignored) {
                }
                return -1f;
            }
        }
        return -1f;
    }

    /** 该文件是否需要先转码才能「播放 + 拖动精确」。
     *  wav 本身即采样级可 seek；ogg（仅 Vorbis）在 SoLoud 里流式 seek 表现正常，二者直接播。
     *  .ogg 封装的 Opus（头含 "OpusHead"）SoLoud 的 stb_vorbis 无法解码，必须走内置 Opus 解码器转码。
     *  其余（mp3/flac/m4a/mp4/aac/wma/opus…）统一转 WAV。 */
    public static boolean needsTranscode(Fi file) {
        if (file == null) return false;
        String p = file.absolutePath();
        if (p == null) return false;
        String low = p.toLowerCase();
        if (low.endsWith(".wav")) return false;
        if (low.endsWith(".ogg")) return isOggOpus(file);
        return true;
    }

    /** 检查 .ogg 容器内封装的是否为 Opus 码流（文件头含 "OpusHead" 标记） */
    private static boolean isOggOpus(Fi file) {
        if (file == null || !file.exists()) return false;
        try (InputStream in = file.read()) {
            byte[] head = new byte[64];
            int n = in.read(head);
            if (n < 36 || !startsWith(head, "OggS")) return false;
            if (startsWith(head, 28, "OpusHead")) return true;
            for (int i = 4; i + 8 <= n; i++) {
                if (startsWith(head, i, "OpusHead")) return true;
            }
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** 缓存池上限：超过即按最后修改时间淘汰「未被任何曲目引用」的文件（原先只增不减） */
    private static final long CACHE_MAX_BYTES = 512L * 1024 * 1024;
    private static final int CACHE_MAX_FILES = 512;

    /** 清理缓存：先删最旧且未被引用的文件，直到回到预算内；.part 暂存不在此处处理 */
    public static void enforceCacheBudget() {
        try {
            Fi dir = cacheRoot();
            if (dir == null || !dir.isDirectory()) return;
            Seq<Fi> files = new Seq<>();
            long total = 0;
            // 源缓存（cache/music/*.ext）与转码产物（cache/music/wav/*.wav）都纳入预算
            Seq<Fi> scan = new Seq<>();
            scan.add(dir);
            Fi wavDir = dir.child("wav");
            if (wavDir.isDirectory()) scan.add(wavDir);
            for (Fi d : scan) {
                for (Fi f : d.list()) {
                    if (f == null || f.isDirectory()) continue;
                    String ext = f.extension();
                    if ("part".equalsIgnoreCase(ext) || "sig".equalsIgnoreCase(ext)) continue;
                    files.add(f);
                    total += f.length();
                }
            }
            if (files.size <= CACHE_MAX_FILES && total <= CACHE_MAX_BYTES) return;
            files.sort((a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            int removed = 0;
            for (Fi f : files) {
                if (files.size - removed <= CACHE_MAX_FILES && total <= CACHE_MAX_BYTES) break;
                String baseHash = f.nameWithoutExtension();
                if (baseHash != null && baseHash.endsWith(".rev")) {
                    baseHash = baseHash.substring(0, baseHash.length() - 4);
                }
                if (isHashInUse(baseHash)) continue;
                // 源缓存：仍被曲目引用的不动；转码产物（wav/）是派生文件，按 LRU 删（代价只是重新解码）
                boolean isTranscode = "wav".equalsIgnoreCase(f.parent() == null ? "" : f.parent().name());
                if (!isTranscode && isReferenced(baseHash)) continue;
                long len = f.length();
                if (f.delete()) {
                    total -= len;
                    removed++;
                }
            }
            if (removed > 0) SiliconLog.log("music cache pruned " + removed + " file(s), now " + total + " bytes");
        } catch (Exception ignored) {
        }
    }

    /** 该 hash 是否仍被曲目引用 */
    private static boolean isReferenced(String hash) {
        if (hash == null) return false;
        for (MusicTrack t : tracks) {
            if (t != null && hash.equals(t.cacheHash)) return true;
        }
        return false;
    }

    private static final Seq<MusicTrack> tracks = new Seq<>();
    private static final Seq<Voice> voices = new Seq<>();
    private static final Json json = new Json();

    private static int current = -1;
    /** 「启用」总开关：控制网络（收发）。关时本地仍可播放，但不接收别人、也不广播给他人 */
    private static boolean enabled = true;
    /** 「播放给他人」独立开关：仅控制是否广播本机曲目给其他玩家；关时仍可收听别人（前提 enabled） */
    private static boolean shareEnabled = true;
    private static float volume = 1f;
    private static float pitch = 1f;
    /** 倍速（相对播放速率 0.1–16x）；与音高叠加为实际 Soloud 速率 pitch*speed */
    private static float speed = 1f;
    private static int loopMode = LOOP_LIST;

    /** A-B 区间两点（秒）；<0 表示未设置。两点按 min/max 取区间，可实现区间重复 */
    private static float abA = -1f;
    private static float abB = -1f;
    /** 倒放开关：开启时播放进度持续回退（每帧按 时间*速率 反向 seek），近似倒着听；到达开头自动停止 */
    private static boolean reverse = false;

    /** 专辑：一组曲目（存放曲目 cacheHash 引用），可按专辑整体播放 */
    public static final int MAX_ALBUM_NAME_LENGTH = 24;
    public static final int MAX_TRACK_NAME_LENGTH = 64;
    /** 曲目库容量上限（防远程对端通过 mp-sync 无界往设置里塞曲目） */
    public static final int MAX_TRACKS = 512;
    /** 单个来源字符串（URL/路径）长度上限 */
    public static final int MAX_SOURCE_LENGTH = 2048;
    public static class Album {
        public String name;
        public Seq<String> hashes = new Seq<>();
        /** 分享专辑中本地暂无对应音频文件的曲目元数据（列表里显示灰色；本地一旦拥有匹配音频即自动关联点亮） */
        public Seq<MusicAlbumShare.TrackRef> refs = new Seq<>();
        /** 分享来源（如分享者玩家名）；本地自建专辑为 null */
        public String sharedBy;

        public Album() {}
        public Album(String name) { this.name = name.length() > MAX_ALBUM_NAME_LENGTH ? name.substring(0, MAX_ALBUM_NAME_LENGTH) : name; }

        public MusicAlbumShare.TrackRef findRef(String hash) {
            if (hash == null || refs == null) return null;
            for (MusicAlbumShare.TrackRef r : refs) {
                if (r != null && hash.equals(r.hash)) return r;
            }
            return null;
        }

        public void putRef(MusicAlbumShare.TrackRef ref) {
            if (ref == null || ref.hash == null) return;
            if (refs == null) refs = new Seq<>();
            removeRef(ref.hash);
            refs.add(ref);
        }

        public void removeRef(String hash) {
            if (hash == null || refs == null) return;
            for (int i = refs.size - 1; i >= 0; i--) {
                MusicAlbumShare.TrackRef r = refs.get(i);
                if (r == null || hash.equals(r.hash)) refs.remove(i);
            }
        }
    }

    /** 专辑一键加入播放列表结果 */
    public static class EnqueueResult {
        public final int added;
        public final int alreadyInPlaylist;
        public final int missing;

        public EnqueueResult(int added, int alreadyInPlaylist, int missing) {
            this.added = added;
            this.alreadyInPlaylist = alreadyInPlaylist;
            this.missing = missing;
        }
    }

    /** 导入分享专辑结果 */
    public static class ImportAlbumResult {
        public final String albumName;
        public final int available;
        public final int missing;

        public ImportAlbumResult(String albumName, int available, int missing) {
            this.albumName = albumName;
            this.available = available;
            this.missing = missing;
        }
    }

    private static final Seq<Album> albums = new Seq<>();
    /** 播放列表队列（按加入顺序存曲目 cacheHash） */
    private static final Seq<String> playlist = new Seq<>();
    /** 当前激活的作用域（null = 全部曲目，PLAYLIST_SCOPE = 播放列表，其它 = 专辑名） */
    private static String activeAlbum = null;
    /** 本地可用性短 TTL 缓存，避免列表高频渲染反复 stat 磁盘 */
    private static final ObjectMap<String, long[]> localAvailCache = new ObjectMap<>();
    private static final long LOCAL_AVAIL_TTL_MS = 3000L;

    private static long nowMs() {
        return System.currentTimeMillis();
    }

    private static boolean playing = false;
    private static int localVoiceId = -1;
    private static long lastBlipMs = 0L;
    /** 用户主动暂停中（可恢复）。与 pausedPosition 区分：后者 seek() 也会写，不能用来判定「暂停中」 */
    private static boolean pausedByUser = false;
    /** 暂停时保存的进度（秒）；恢复播放时 seek 回该位置 */
    private static float pausedPosition = 0f;
    /** 异步起播（下载/转码）期间保留的恢复进度（秒），避免 resume() 走异步时丢弃 pausedPosition */
    private static float pendingAsyncResumePos = -1f;
    /** 暂停时保存的声源时长（秒）；暂停后声源被停止、trackLength() 无法再从 voice 读取 */
    private static float pausedLength = -1f;
    /** 当前曲目时长热路径缓存（避免渲染线程每帧调 trackLength() 触发多次磁盘/反射/正则） */
    private static String cachedTrackLenKey = null;
    private static float cachedTrackLen = -1f;
    private static long cachedTrackLenAtMs = 0L;
    /** 已解析文件绝对路径 → 时长（秒）缓存，避免反复用 Music.create 读取耗时 */
    private static final ObjectMap<String, Float> lengthCache = new ObjectMap<>();
    /** 曲目 hash → 本地文件大小（字节）缓存，供 UI 列表非阻塞渲染 */
    private static final ObjectMap<String, Long> sizeCache = new ObjectMap<>();
    /** 正在后台探测文件大小的曲目 hash 集合（避免重复排队） */
    private static final arc.struct.ObjectSet<String> sizePending = new arc.struct.ObjectSet<>();
    /** 正在后台准备 ASCII 缓存副本的曲目 hash 集合（用于 isStarting 显示与去重） */
    private static final arc.struct.ObjectSet<String> copyPending = new arc.struct.ObjectSet<>();
    /** 播放代际编号：每次切歌/停播/暂停/切换倒放自增，防止过期异步任务回调劫持当前播放 */
    private static int playbackGen = 0;
    /** 转码失败的曲目 hash：避免每次播放都重试（直接退回原生播放或提示） */
    private static final arc.struct.ObjectSet<String> transcodeFailed = new arc.struct.ObjectSet<>();
    /** 倒序 WAV 生成失败的曲目 hash：该曲回退到低频 seek 倒放，不反复重试 */
    private static final arc.struct.ObjectSet<String> reverseFailed = new arc.struct.ObjectSet<>();

    /** SoLoud 在**当前游戏版本**确实能播的格式。
     *  注意 flac 不在其中：SoLoud 20260903 已无 flac 解码器（实测 Music.create 直接失败），
     *  flac 必须走内置 jFLAC 解码。 */
    private static boolean isNativePlayable(String path) {
        if (path == null) return false;
        String p = path.toLowerCase();
        return p.endsWith(".mp3") || p.endsWith(".ogg") || p.endsWith(".wav");
    }
    private static boolean autoAdvancing = false;
    /** 最近一次 seek 的墙钟时刻（毫秒）；seek 后给 Soloud 1 秒恢复期，防止流式声源跳转瞬间被误判为「已播完」 */
    private static long lastSeekAtMs = 0L;
    /** 上一次 A-B 回跳 seek 时刻（毫秒），防止连续多帧重复触发 idSeek */
    private static long lastAbSeekAtMs = 0L;
    /** 上一帧本地位置（秒），用于识别 LOOP_ONE 原生循环在曲末回绕到 0 的进度回退 */
    private static float lastPos = 0f;
    private static boolean initialized = false;
    /** 待应用的恢复进度（秒，始终为逻辑正向时间）；<0 表示无。需等声源存活且距建源 ≥300ms 才应用 idSeek */
    private static float pendingResumeSeek = -1f;
    /** 恢复播放（pause→resume）给慢速加载流式声源延长的确认窗口截止时刻（毫秒） */
    private static long resumeGraceUntilMs = 0L;
    /** 恢复播放的额外加载确认窗口时长（毫秒） */
    private static final long RESUME_GRACE_MS = 3000L;
    /** 建源后允许首次 idSeek 的最小等待时长（毫秒，防 arc64.dll 原生崩溃） */
    private static final long VOICE_SEEK_GUARD_MS = 300L;
    /** 暂停发生前是否确实在播放（记录给 resume 决定是否延长加载确认窗口） */
    private static boolean wasPlayingBeforePause = false;
    /** 当前声源是否为帧级倒序 WAV（true 时由 SoLoud 原生顺播，零逐帧 seek 卡顿） */
    private static boolean playingReversedStream = false;
    /** 当前倒序 WAV 的总时长（秒），用于把声源原始位置映射回歌曲逻辑时间 */
    private static float reversedStreamLen = -1f;
    /** 降级倒放（无倒序 WAV 时，如无 FFmpeg 的 .ogg）累积回退的目标位置（秒） */
    private static float lastReversePos = 0f;
    /** 上次降级倒放实际执行 idSeek 的时刻（毫秒） */
    private static long lastReverseSeekAtMs = 0L;
    /** 降级倒放 seek 最小间隔（毫秒）：仅在无法生成倒序 WAV 时兜底使用 */
    private static final long FALLBACK_REVERSE_SEEK_MS = 120L;

    /** 把倒序 WAV 声源原始进度 rawPos 映射为歌曲正向逻辑时间（len → 0） */
    public static float reverseToLogical(float rawPos, float len) {
        return reverseToLogical(rawPos, len, false);
    }

    /** 把倒序 WAV 声源原始进度 rawPos 映射为歌曲正向逻辑时间；单曲循环且 rawPos > len 时按 len 取模回绕 */
    public static float reverseToLogical(float rawPos, float len, boolean looping) {
        if (Float.isNaN(rawPos) || Float.isInfinite(rawPos)) return 0f;
        if (Float.isNaN(len) || Float.isInfinite(len) || len <= 0f) return Math.max(0f, rawPos);
        float p = rawPos;
        if (looping && p > len) {
            p = p % len;
            if (p < 0f) p += len;
        }
        return clamp(len - p, 0f, len);
    }

    /** 把歌曲正向逻辑时间 logicalPos 映射为倒序 WAV 声源原始 seek 位置（0 → len-0.05） */
    public static float logicalToReverse(float logicalPos, float len) {
        return logicalToReverse(logicalPos, len, 1f);
    }

    /** 把歌曲正向逻辑时间映射为倒序 WAV 声源原始 seek 位置，按播放倍速留出安全尾部余量避免高速直接触发 EOF */
    public static float logicalToReverse(float logicalPos, float len, float rate) {
        if (Float.isNaN(logicalPos) || Float.isInfinite(logicalPos)) return 0f;
        if (Float.isNaN(len) || Float.isInfinite(len) || len <= 0f) return Math.max(0f, logicalPos);
        float effRate = (Float.isNaN(rate) || Float.isInfinite(rate) || rate < 1f) ? 1f : rate;
        float margin = clamp(0.05f * effRate, 0.05f, Math.min(0.5f, len * 0.25f));
        return clamp(len - logicalPos, 0f, Math.max(0f, len - margin));
    }

    /** 当前倒序流的有效总时长（秒） */
    private static float effectiveReversedLen() {
        if (reversedStreamLen > 0f && !Float.isNaN(reversedStreamLen) && !Float.isInfinite(reversedStreamLen)) {
            return reversedStreamLen;
        }
        float l = trackLength();
        return l > 0f ? l : 0f;
    }

    /** seek 结果校验：目标位置（秒） */
    private static float seekVerifyTarget = -1f;
    /** 下次 seek 校验检查时刻（毫秒）；<=0 表示无待校验 seek */
    private static long seekVerifyAtMs = 0L;
    /** seek 校验连续不匹配次数（≥2 判失败） */
    private static int seekVerifyFails = 0;
    /** 当前声源 seek 已被判定不可靠（校验失败置位）：该曲禁用拖动/±10s，resume 不再尝试 seek，播完不再推进 */
    private static boolean seekUnreliable = false;
    /** 超长 flac 走流式播放时的预置标记 */
    private static boolean streamSeekBroken = false;

    /** 当前本机声源是否曾确认进入播放态 */
    private static boolean voiceEverPlayed = false;
    /** 随机循环（LOOP_SHUFFLE）的播放顺序（tracks 索引） */
    private static final Seq<Integer> shuffleOrder = new Seq<>();
    private static boolean shuffleDirty = true;

    /** 声源结束检测的静默阈值（毫秒）：自然播完/建源确认等待 500ms */
    private static final long ADVANCE_DELAY_MS = 500L;

    /** 单个活跃声源句柄（本机 owner 或远程，可叠加）。远程按 ownerUuid 区分归属 */
    static class Voice {
        String ownerUuid;      // 远程播放者 uuid；本机本地播放时为 null
        String hash;
        boolean isLocalOwner;
        int voiceId;
        float lastX, lastY;
        long createdAtMs;      // 创建时刻（毫秒），用于判断远程声源是否已足够久可安全清理
        boolean paused;
        Sound sound;           // 对应 createStream 的 Sound，停止/清理时需 dispose 释放原生 Soloud 源
    }

    /** 停止并释放一个声源的播放与原生 Sound 句柄 */
    private static void disposeVoice(Voice v) {
        if (v == null) return;
        if (v.voiceId >= 0) {
            try {
                Core.audio.stop(v.voiceId);
            } catch (Exception ignored) {
            }
            v.voiceId = -1;
        }
        if (v.sound != null) {
            try {
                v.sound.dispose();
            } catch (Exception ignored) {
            }
            v.sound = null;
        }
    }

    /** 远程播放者 owner → 其当前播放曲目 hash（mp-pos 到达时定位声源用） */
    private static final ObjectMap<String, String> ownerHash = new ObjectMap<>();

    /** 收藏（我喜欢的音乐）与最近播放历史（存曲目 cacheHash） */
    private static final Seq<String> favorites = new Seq<>();
    private static final Seq<String> recent = new Seq<>();
    /** 被屏蔽的联机玩家 key（uuid 或 id:N） */
    private static final java.util.LinkedHashSet<String> mutedOwners = new java.util.LinkedHashSet<>();

    /** 静音、断点续播、淡入淡出、原版 BGM 避让、快捷键、同步歌词、联机独立音量、睡眠定时器状态 */
    private static boolean muted = false;
    private static boolean resumePositionEnabled = true;
    private static long lastPosPersistMs = 0L;
    private static boolean fadeEnabled = true;
    private static final long FADE_IN_MS = 320L;
    private static final long FADE_OUT_MS = 180L;
    private static long fadeStartMs = 0L;
    private static boolean fadeActive = false;
    private static boolean fadeInDir = true;
    private static Runnable pendingAfterFade = null;
    private static boolean duckNativeBgm = true;
    private static boolean hotkeysEnabled = true;
    private static boolean lyricsEnabled = true;
    private static float remoteVolume = 1f;
    private static long sleepEndMs = 0L;
    private static boolean stopAfterCurrent = false;

    /** 当前曲目的 .lrc 歌词缓存 */
    private static String loadedLyricsHash = null;
    private static java.util.List<MusicLyrics.Line> loadedLyrics = java.util.Collections.emptyList();

    /** 缓存占用统计快照 */
    public static final class CacheStats {
        public final int fileCount;
        public final long totalBytes;
        public final int wavCount;
        public final long wavBytes;

        public CacheStats(int fileCount, long totalBytes, int wavCount, long wavBytes) {
            this.fileCount = fileCount;
            this.totalBytes = totalBytes;
            this.wavCount = wavCount;
            this.wavBytes = wavBytes;
        }
    }

    static String ownerPlayingHash(String ownerUuid) {
        return ownerHash.get(ownerUuid);
    }

    private MusicPlayer() {}

    // ------------------------------------------------------------------
    // 初始化 / 持久化
    // ------------------------------------------------------------------

    public static void init() {
        if (initialized) return;
        initialized = true;

        enabled = Core.settings.getBool(CFG_ENABLED, true);
        shareEnabled = Core.settings.getBool(CFG_SHARE, true);
        volume = clamp(Core.settings.getFloat(CFG_VOLUME, 1f), 0f, MAX_VOLUME);
        Core.settings.put(CFG_VOLUME, volume);
        // pitch 已无 UI 入口（旧的 0.1–10x 音高功能已移除，只保留倍速 speed）。
        // 历史版本曾把 pitch 持久化为 10（与旧 0.1-10x 范围上限一致），会让实际速率 pitch*speed 变成 10x
        // →「播放速度过快，0.13x 才是正常」。此处统一把 pitch 复位为 1（实际速率只由 speed 决定）。
        float savedPitch = Core.settings.getFloat(CFG_PITCH, 1f);
        pitch = 1f;
        Core.settings.put(CFG_PITCH, 1f);
        speed = clamp(Core.settings.getFloat(CFG_SPEED, 1f), MIN_SPEED, 16f);
        // 若持久化 pitch 是非 1 的异常值（旧音高残留，如 10x），说明 speed 很可能也被用户调成了补偿值
        // （speed≈0.13 来抵消 pitch=10）。修复 pitch 后把 speed 一并复位为 1，恢复「1x=正常速度」。
        if (savedPitch > 2f || savedPitch < 0.25f) speed = 1f;
        Core.settings.put(CFG_SPEED, speed);
        loopMode = normalizeLoopMode(Core.settings.getInt(CFG_LOOP, LOOP_LIST));
        Core.settings.put(CFG_LOOP, loopMode);
        current = Core.settings.getInt(CFG_LAST, -1);
        abA = Core.settings.getFloat(CFG_AB_A, -1f);
        abB = Core.settings.getFloat(CFG_AB_B, -1f);
        // 异常 A-B 值（>12h 或 NaN）视为未设置，避免区间逻辑误触发
        if (abA < -0.5f || abA > 12f * 3600f || Float.isNaN(abA) || Float.isInfinite(abA)) abA = -1f;
        if (abB < -0.5f || abB > 12f * 3600f || Float.isNaN(abB) || Float.isInfinite(abB)) abB = -1f;
        Core.settings.put(CFG_AB_A, abA);
        Core.settings.put(CFG_AB_B, abB);
        reverse = Core.settings.getBool(CFG_REVERSE, false);
        muted = Core.settings.getBool(CFG_MUTED, false);
        resumePositionEnabled = Core.settings.getBool(CFG_RESUME_POS, true);
        fadeEnabled = Core.settings.getBool(CFG_FADE, true);
        duckNativeBgm = Core.settings.getBool(CFG_DUCK_NATIVE, true);
        hotkeysEnabled = Core.settings.getBool(CFG_HOTKEYS, true);
        lyricsEnabled = Core.settings.getBool(CFG_LYRICS, true);
        remoteVolume = clamp(Core.settings.getFloat(CFG_REMOTE_VOL, 1f), 0f, MAX_VOLUME);
        loadTracks();
        loadAlbums();
        loadPlaylist();
        loadFavorites();
        loadRecent();
        loadMutedOwners();
        String alb = Core.settings.getString(CFG_ALBUM, "");
        activeAlbum = (alb == null || alb.isEmpty()) ? null : alb;
        // 持久化专辑若已被删除则回退到全部，避免悬浮条显示幽灵专辑名且 next/prev 失效
        if (activeAlbum != null && !isSpecialScope(activeAlbum) && !existsAlbum(activeAlbum)) activeAlbum = null;
        if (PLAYLIST_SCOPE.equals(activeAlbum) && playlist.size == 0) activeAlbum = null;
        if (FAVORITES_SCOPE.equals(activeAlbum) && favorites.size == 0) activeAlbum = null;
        if (RECENT_SCOPE.equals(activeAlbum) && recent.size == 0) activeAlbum = null;
        // current 越界（含空库 tracks.size==0）时回退到 -1，避免 currentTrack/trackLength/resume 越界崩溃
        if (current < -1 || current >= tracks.size) {
            current = -1;
            Core.settings.put(CFG_LAST, current);
            Core.settings.put(CFG_LAST_POS, 0f);
        } else if (resumePositionEnabled && current >= 0) {
            float savedPos = Core.settings.getFloat(CFG_LAST_POS, 0f);
            if (!Float.isNaN(savedPos) && !Float.isInfinite(savedPos) && savedPos > 1f && savedPos < 12f * 3600f) {
                pausedPosition = savedPos;
            }
        }

        Events.run(EventType.Trigger.update, MusicPlayer::update);
        // 退出地图（回到主菜单/进地图编辑器）时先保存断点再立刻停止播放（含 0:00 暂停态与转码中）
        Events.on(EventType.StateChangeEvent.class, e -> {
            if (e.to == mindustry.core.GameState.State.menu && (isAudioActive() || pausedPosition > 0f)) {
                Log.info("[Music] leaving map, stopping playback");
                float savePos = playing ? currentTime() : pausedPosition;
                if (resumePositionEnabled && savePos > 1f) {
                    Core.settings.put(CFG_LAST_POS, savePos);
                }
                stopImmediate(false);
            }
        });
    }

    public static boolean isSpecialScope(String scope) {
        return PLAYLIST_SCOPE.equals(scope) || FAVORITES_SCOPE.equals(scope) || RECENT_SCOPE.equals(scope);
    }

    private static void loadAlbums() {
        albums.clear();
        String raw = Core.settings.getString(CFG_ALBUMS, "");
        if (raw != null && !raw.isEmpty()) {
            try {
                Album[] arr = json.fromJson(Album[].class, raw);
                if (arr != null) {
                    for (Album a : arr) if (a != null && a.name != null && !a.name.trim().isEmpty()) {
                        if (a.hashes == null) a.hashes = new Seq<>();
                        // 清理空 hash
                        Seq<String> clean = new Seq<>();
                        for (String h : a.hashes) if (h != null && !h.isEmpty()) clean.add(h);
                        a.hashes = clean;
                        Seq<MusicAlbumShare.TrackRef> cleanRefs = new Seq<>();
                        if (a.refs != null) {
                            for (MusicAlbumShare.TrackRef r : a.refs) {
                                MusicAlbumShare.TrackRef valid = MusicAlbumShare.validateRef(r);
                                if (valid != null) cleanRefs.add(valid);
                            }
                        }
                        a.refs = cleanRefs;
                        albums.add(a);
                    }
                }
            } catch (Exception e) {
                albums.clear();
            }
        }
    }

    private static void saveAlbums() {
        Core.settings.put(CFG_ALBUMS, json.toJson(albums, Album[].class, Album.class));
    }

    private static void loadPlaylist() {
        playlist.clear();
        String raw = Core.settings.getString(CFG_PLAYLIST, "");
        if (raw != null && !raw.isEmpty()) {
            try {
                String[] arr = json.fromJson(String[].class, raw);
                if (arr != null) {
                    for (String h : arr) {
                        if (h != null && !h.isEmpty() && !playlist.contains(h) && indexOfHash(h) >= 0) {
                            playlist.add(h);
                        }
                    }
                }
            } catch (Exception e) {
                playlist.clear();
            }
        }
    }

    private static void savePlaylist() {
        Core.settings.put(CFG_PLAYLIST, json.toJson(playlist, String[].class, String.class));
    }

    private static void loadFavorites() {
        favorites.clear();
        String raw = Core.settings.getString(CFG_FAVORITES, "");
        if (raw != null && !raw.isEmpty()) {
            try {
                String[] arr = json.fromJson(String[].class, raw);
                if (arr != null) {
                    for (String h : arr) {
                        if (h != null && !h.isEmpty() && !favorites.contains(h) && indexOfHash(h) >= 0) {
                            favorites.add(h);
                        }
                    }
                }
            } catch (Exception e) {
                favorites.clear();
            }
        }
    }

    private static void saveFavorites() {
        Core.settings.put(CFG_FAVORITES, json.toJson(favorites, String[].class, String.class));
    }

    private static void loadRecent() {
        recent.clear();
        String raw = Core.settings.getString(CFG_RECENT, "");
        if (raw != null && !raw.isEmpty()) {
            try {
                String[] arr = json.fromJson(String[].class, raw);
                if (arr != null) {
                    for (String h : arr) {
                        if (h != null && !h.isEmpty() && !recent.contains(h) && indexOfHash(h) >= 0) {
                            recent.add(h);
                            if (recent.size >= MusicLibraryUtils.MAX_RECENT_HISTORY) break;
                        }
                    }
                }
            } catch (Exception e) {
                recent.clear();
            }
        }
    }

    private static void saveRecent() {
        Core.settings.put(CFG_RECENT, json.toJson(recent, String[].class, String.class));
    }

    private static void loadMutedOwners() {
        mutedOwners.clear();
        String raw = Core.settings.getString(CFG_MUTED_OWNERS, "");
        if (raw != null && !raw.isEmpty()) {
            try {
                String[] arr = json.fromJson(String[].class, raw);
                if (arr != null) {
                    for (String o : arr) {
                        if (o != null && !o.isEmpty()) mutedOwners.add(o);
                    }
                }
            } catch (Exception e) {
                mutedOwners.clear();
            }
        }
    }

    private static void saveMutedOwners() {
        String[] arr = mutedOwners.toArray(new String[0]);
        Core.settings.put(CFG_MUTED_OWNERS, json.toJson(arr, String[].class, String.class));
    }

    private static void loadTracks() {
        tracks.clear();
        String raw = Core.settings.getString(CFG_TRACKS, "");
        if (raw != null && !raw.isEmpty()) {
            try {
                MusicTrack[] arr = json.fromJson(MusicTrack[].class, raw);
                if (arr != null) {
                    for (MusicTrack t : arr) if (t != null && t.cacheHash != null) tracks.add(t);
                }
            } catch (Exception e) {
                // 解析失败**绝不能**让「空列表」覆盖掉用户曲库：ensureInternalTracks() 紧接着就会 saveTracks()，
                // 一旦这里只 clear()，用户整个曲目库（含本地曲目与专辑归属）就被静默清空且无法恢复。
                // 这里把原始值备份到单独键并记日志，留给用户/后续版本手工恢复。
                tracks.clear();
                try {
                    Core.settings.put("musicplayer.tracks.broken", raw);
                } catch (Exception ignored) {
                }
                SiliconLog.log("Track list parse failed, raw value backed up to musicplayer.tracks.broken: " + e.getMessage());
            }
        }
    }

    private static void saveTracks() {
        Core.settings.put(CFG_TRACKS, json.toJson(tracks, MusicTrack[].class, MusicTrack.class));
    }

    // ------------------------------------------------------------------
    // 专辑（曲目分组）
    // ------------------------------------------------------------------

    /** 全部专辑（含未命名曲目的默认组返回 null → 表示全部曲目） */
    public static Seq<Album> albums() {
        return albums;
    }

    public static Album album(int index) {
        return (index >= 0 && index < albums.size) ? albums.get(index) : null;
    }

    public static void addAlbum(String name) {
        if (name == null || name.trim().isEmpty()) return;
        String n = name.trim();
        if (n.length() > MAX_ALBUM_NAME_LENGTH) n = n.substring(0, MAX_ALBUM_NAME_LENGTH);
        for (Album a : albums) if (a.name.equalsIgnoreCase(n)) return;
        albums.add(new Album(n));
        saveAlbums();
        shuffleDirty = true;
    }

    public static void removeAlbum(int index) {
        if (index < 0 || index >= albums.size) return;
        albums.remove(index);
        saveAlbums();
        if (activeAlbum != null && !existsAlbum(activeAlbum)) {
            activeAlbum = null;
            Core.settings.put(CFG_ALBUM, "");
        }
        shuffleDirty = true;
    }

    private static boolean existsAlbum(String name) {
        for (Album a : albums) if (name.equals(a.name)) return true;
        return false;
    }

    public static void addToAlbum(int albumIndex, int trackIndex) {
        Album a = album(albumIndex);
        if (a == null || trackIndex < 0 || trackIndex >= tracks.size) return;
        if (a.hashes == null) a.hashes = new Seq<>();
        String h = tracks.get(trackIndex).cacheHash;
        if (h == null || h.isEmpty() || a.hashes.contains(h)) return;
        a.hashes.add(h);
        saveAlbums();
        shuffleDirty = true;
    }

    /** 按专辑名把某曲目 hash 加入专辑（不存在该专辑名则创建）。用于「当前筛选下导入新曲自动归入当前专辑」 */
    public static void addTrackHashToAlbum(String albumName, String hash) {
        if (albumName == null || albumName.trim().isEmpty() || hash == null || hash.isEmpty()) return;
        Album target = null;
        for (Album a : albums) {
            if (albumName.equals(a.name)) { target = a; break; }
        }
        if (target == null) {
            target = new Album(albumName.trim());
            albums.add(target);
        }
        if (target.hashes == null) target.hashes = new Seq<>();
        if (!target.hashes.contains(hash)) {
            target.hashes.add(hash);
            saveAlbums();
            shuffleDirty = true;
        }
    }

    /** 按专辑名查找专辑对象 */
    public static Album findAlbum(String name) {
        if (name == null) return null;
        for (Album a : albums) {
            if (a != null && name.equals(a.name)) return a;
        }
        return null;
    }

    /** 创建自建专辑并一次性写入初始曲目（去重、不重复刷盘），返回专辑对象（非法或重名时返回已有专辑或 null） */
    public static Album createAlbumWithTracks(String name, Iterable<String> initialHashes) {
        if (name == null || name.trim().isEmpty()) return null;
        String n = MusicAlbumShare.sanitizeText(name, MAX_ALBUM_NAME_LENGTH);
        if (n.isEmpty() || PLAYLIST_SCOPE.equals(n)) return null;
        Album target = null;
        for (Album a : albums) {
            if (a != null && a.name != null && a.name.equalsIgnoreCase(n)) {
                target = a;
                break;
            }
        }
        if (target == null) {
            target = new Album(n);
            albums.add(target);
        }
        if (target.hashes == null) target.hashes = new Seq<>();
        if (initialHashes != null) {
            for (String h : initialHashes) {
                if (h != null && !h.isEmpty() && !target.hashes.contains(h)) {
                    target.hashes.add(h);
                }
            }
        }
        saveAlbums();
        shuffleDirty = true;
        return target;
    }

    /** 按专辑名把某曲目 hash 移出专辑（含同步清理灰色占位 ref） */
    public static void removeTrackHashFromAlbum(String albumName, String hash) {
        if (albumName == null || albumName.trim().isEmpty() || hash == null || hash.isEmpty()) return;
        boolean changed = false;
        for (Album a : albums) {
            if (a == null || !albumName.equals(a.name) || a.hashes == null) continue;
            while (a.hashes.remove(hash)) changed = true;
            if (a.findRef(hash) != null) {
                a.removeRef(hash);
                changed = true;
            }
        }
        if (changed) {
            saveAlbums();
            shuffleDirty = true;
        }
    }

    public static void removeFromAlbum(int albumIndex, int trackIndex) {
        Album a = album(albumIndex);
        if (a == null || trackIndex < 0 || trackIndex >= tracks.size || a.hashes == null) return;
        String h = tracks.get(trackIndex).cacheHash;
        boolean changed = false;
        while (a.hashes.remove(h)) changed = true;
        if (a.findRef(h) != null) {
            a.removeRef(h);
            changed = true;
        }
        if (changed) {
            saveAlbums();
            shuffleDirty = true;
        }
    }

    // ------------------------------------------------------------------
    // 播放列表（独立队列：支持多选加入、专辑一键加入、排序与移除）
    // ------------------------------------------------------------------

    /** 当前播放列表中的所有曲目 hash（按加入顺序） */
    public static Seq<String> playlist() {
        return playlist;
    }

    /** 当前播放作用域是否为「播放列表」 */
    public static boolean isPlaylistScope() {
        return PLAYLIST_SCOPE.equals(activeAlbum);
    }

    public static boolean isInPlaylist(String hash) {
        return hash != null && !hash.isEmpty() && playlist.contains(hash);
    }

    /** 单曲加入播放列表（去重），返回是否新增 */
    public static boolean addToPlaylist(String hash) {
        if (hash == null || hash.isEmpty()) return false;
        java.util.List<String> one = java.util.Collections.singletonList(hash);
        return addToPlaylist(one).added > 0;
    }

    /** 多选歌曲批量加入播放列表（保持顺序、自动去重、跳过曲库中不存在或本地缺失的条目），返回加入统计 */
    public static EnqueueResult addToPlaylist(Iterable<String> hashes) {
        if (hashes == null) return new EnqueueResult(0, 0, 0);
        java.util.List<String> toAdd = new java.util.ArrayList<>();
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        int already = 0;
        int missing = 0;
        for (String h : hashes) {
            if (h == null || h.isEmpty() || !seen.add(h)) continue;
            MusicTrack t = trackByHash(h);
            if (t == null || !isTrackAvailableLocally(t)) {
                missing++;
                continue;
            }
            if (playlist.contains(h)) {
                already++;
            } else {
                toAdd.add(h);
            }
        }
        int added = 0;
        if (!toAdd.isEmpty()) {
            java.util.ArrayList<String> cur = new java.util.ArrayList<>(playlist.size + toAdd.size());
            for (int i = 0; i < playlist.size; i++) cur.add(playlist.get(i));
            added = MusicAlbumShare.mergeUnique(cur, toAdd);
            if (added > 0) {
                playlist.clear();
                for (String h : cur) playlist.add(h);
                savePlaylist();
                shuffleDirty = true;
            }
        }
        return new EnqueueResult(added, already, missing);
    }

    /** 从播放列表移除指定曲目（不影响曲库与专辑） */
    public static boolean removeFromPlaylist(String hash) {
        if (hash == null || hash.isEmpty()) return false;
        boolean changed = false;
        while (playlist.remove(hash)) changed = true;
        if (changed) {
            savePlaylist();
            if (playlist.size == 0 && PLAYLIST_SCOPE.equals(activeAlbum)) {
                activeAlbum = null;
                Core.settings.put(CFG_ALBUM, "");
            }
            shuffleDirty = true;
        }
        return changed;
    }

    /** 按播放列表位置移除一项 */
    public static void removeFromPlaylistAt(int idx) {
        if (idx < 0 || idx >= playlist.size) return;
        playlist.remove(idx);
        savePlaylist();
        if (playlist.size == 0 && PLAYLIST_SCOPE.equals(activeAlbum)) {
            activeAlbum = null;
            Core.settings.put(CFG_ALBUM, "");
        }
        shuffleDirty = true;
    }

    /** 调整播放列表中曲目顺序（上移/下移） */
    public static boolean movePlaylistItem(int from, int to) {
        if (from < 0 || to < 0 || from >= playlist.size || to >= playlist.size || from == to) return false;
        String item = playlist.remove(from);
        playlist.insert(to, item);
        savePlaylist();
        shuffleDirty = true;
        return true;
    }

    /** 清空播放列表 */
    public static void clearPlaylist() {
        if (playlist.size == 0) return;
        playlist.clear();
        savePlaylist();
        if (PLAYLIST_SCOPE.equals(activeAlbum)) {
            activeAlbum = null;
            Core.settings.put(CFG_ALBUM, "");
        }
        shuffleDirty = true;
    }

    /** 切换到播放列表作用域（正在播放时不打断当前曲目；若当前未播且 startIfIdle 为 true，自动起播列表首曲）。
     *  若列表为空或无本地可播曲目返回 false。 */
    public static boolean activatePlaylist(boolean startIfIdle) {
        if (playlist.size == 0) return false;
        int first = firstTrackOfAlbum(PLAYLIST_SCOPE);
        if (first < 0) return false;
        activeAlbum = PLAYLIST_SCOPE;
        Core.settings.put(CFG_ALBUM, PLAYLIST_SCOPE);
        shuffleDirty = true;
        if (startIfIdle && !playing && !isStarting()) {
            play(first);
        }
        return true;
    }

    /** 一键将整个专辑内本地可用的曲目按顺序加入播放列表，并激活播放列表作用域 */
    public static EnqueueResult addAlbumToPlaylist(String albumName, boolean startIfIdle) {
        Album a = findAlbum(albumName);
        if (a == null || a.hashes == null || a.hashes.size == 0) {
            return new EnqueueResult(0, 0, 0);
        }
        reconcileAlbumRefs(a);
        java.util.List<String> ordered = new java.util.ArrayList<>(a.hashes.size);
        for (int i = 0; i < a.hashes.size; i++) {
            ordered.add(a.hashes.get(i));
        }
        EnqueueResult res = addToPlaylist(ordered);
        if (res.added > 0 || res.alreadyInPlaylist > 0) {
            activatePlaylist(startIfIdle);
        }
        return res;
    }

    // ------------------------------------------------------------------
    // 下一首播放（插队）、收藏、最近播放、重命名与缺失文件重新定位
    // ------------------------------------------------------------------

    /** 插队「下一首播放」：将指定曲目插入播放列表当前播放曲目的紧邻下一位，不打断正在播放的歌曲 */
    public static boolean playNext(String hash) {
        if (hash == null || hash.isEmpty()) return false;
        MusicTrack t = trackByHash(hash);
        if (t == null || !isTrackAvailableLocally(t)) return false;

        MusicTrack cur = currentTrack();
        String curHash = (cur != null && (playing || isStarting() || pausedByUser)) ? cur.cacheHash : null;

        java.util.ArrayList<String> list = new java.util.ArrayList<>(playlist.size + 2);
        for (int i = 0; i < playlist.size; i++) list.add(playlist.get(i));

        // 若正在播的曲目尚未在播放列表中，先把它放在队首，保证播完本曲后下一首恰好是插队曲
        if (curHash != null && !curHash.equals(hash) && !list.contains(curHash)) {
            list.add(0, curHash);
        }
        int pos = MusicLibraryUtils.insertPlayNext(list, curHash, hash);
        if (pos < 0) return false;

        playlist.clear();
        for (String h : list) playlist.add(h);
        savePlaylist();
        activeAlbum = PLAYLIST_SCOPE;
        Core.settings.put(CFG_ALBUM, PLAYLIST_SCOPE);
        shuffleDirty = true;
        if (!playing && !isStarting() && !pausedByUser) {
            int idx = indexOfHash(hash);
            if (idx >= 0) play(idx);
        }
        return true;
    }

    /** 收藏曲目列表（按添加顺序） */
    public static Seq<String> favorites() {
        return favorites;
    }

    public static boolean isFavoritesScope() {
        return FAVORITES_SCOPE.equals(activeAlbum);
    }

    public static boolean isFavorite(String hash) {
        return hash != null && !hash.isEmpty() && favorites.contains(hash);
    }

    /** 切换曲目收藏状态，返回切换后是否已收藏 */
    public static boolean toggleFavorite(String hash) {
        if (hash == null || hash.isEmpty()) return false;
        if (favorites.contains(hash)) {
            while (favorites.remove(hash)) {}
            saveFavorites();
            if (favorites.size == 0 && FAVORITES_SCOPE.equals(activeAlbum)) {
                activeAlbum = null;
                Core.settings.put(CFG_ALBUM, "");
            }
            shuffleDirty = true;
            return false;
        }
        if (indexOfHash(hash) < 0) return false;
        favorites.add(hash);
        saveFavorites();
        shuffleDirty = true;
        return true;
    }

    /** 一键将全部收藏曲目加入播放列表 */
    public static EnqueueResult addFavoritesToPlaylist(boolean startIfIdle) {
        java.util.List<String> list = new java.util.ArrayList<>(favorites.size);
        for (int i = 0; i < favorites.size; i++) list.add(favorites.get(i));
        EnqueueResult res = addToPlaylist(list);
        if (res.added > 0 || res.alreadyInPlaylist > 0) activatePlaylist(startIfIdle);
        return res;
    }

    /** 最近播放历史（最近优先，上限 50 首） */
    public static Seq<String> recentTracks() {
        return recent;
    }

    public static boolean isRecentScope() {
        return RECENT_SCOPE.equals(activeAlbum);
    }

    private static void recordRecentTrack(String hash) {
        if (hash == null || hash.isEmpty()) return;
        java.util.ArrayList<String> list = new java.util.ArrayList<>(recent.size + 1);
        for (int i = 0; i < recent.size; i++) list.add(recent.get(i));
        MusicLibraryUtils.recordRecent(list, hash, MusicLibraryUtils.MAX_RECENT_HISTORY);
        recent.clear();
        for (String h : list) recent.add(h);
        saveRecent();
    }

    public static void clearRecentTracks() {
        if (recent.size == 0) return;
        recent.clear();
        saveRecent();
        if (RECENT_SCOPE.equals(activeAlbum)) {
            activeAlbum = null;
            Core.settings.put(CFG_ALBUM, "");
        }
        shuffleDirty = true;
    }

    /** 一键将最近播放曲目加入播放列表 */
    public static EnqueueResult addRecentToPlaylist(boolean startIfIdle) {
        java.util.List<String> list = new java.util.ArrayList<>(recent.size);
        for (int i = 0; i < recent.size; i++) list.add(recent.get(i));
        EnqueueResult res = addToPlaylist(list);
        if (res.added > 0 || res.alreadyInPlaylist > 0) activatePlaylist(startIfIdle);
        return res;
    }

    /** 重命名曲库中的曲目显示名 */
    public static boolean renameTrack(String hash, String newName) {
        if (hash == null || hash.isEmpty()) return false;
        String clean = MusicAlbumShare.sanitizeText(newName, MAX_TRACK_NAME_LENGTH);
        if (clean.isEmpty()) return false;
        MusicTrack t = trackByHash(hash);
        if (t == null) return false;
        t.name = clean;
        saveTracks();
        boolean albumDirty = false;
        for (Album a : albums) {
            if (a == null) continue;
            MusicAlbumShare.TrackRef ref = a.findRef(hash);
            if (ref != null) {
                ref.name = clean;
                albumDirty = true;
            }
        }
        if (albumDirty) saveAlbums();
        return true;
    }

    /** 重命名已有自定义专辑（不允许重名或为空） */
    public static boolean renameAlbum(String oldName, String newName) {
        if (oldName == null || isSpecialScope(oldName)) return false;
        String clean = MusicAlbumShare.sanitizeText(newName, MAX_ALBUM_NAME_LENGTH);
        if (clean.isEmpty() || isSpecialScope(clean)) return false;
        if (oldName.equals(clean)) return true;
        if (findAlbum(clean) != null) return false;
        Album a = findAlbum(oldName);
        if (a == null) return false;
        a.name = clean;
        saveAlbums();
        if (oldName.equals(activeAlbum)) {
            activeAlbum = clean;
            Core.settings.put(CFG_ALBUM, clean);
        }
        return true;
    }

    /**
     * 为本地缺失（灰显）的曲目或分享专辑缺失条目重新指定本机音频文件。
     * 自动迁移所有专辑、播放列表、收藏与最近播放历史中的旧 hash 引用，保留原有排序位置。
     */
    public static MusicTrack relinkLocalTrack(String oldHash, String newAbsolutePath) {
        if (oldHash == null || oldHash.isEmpty() || newAbsolutePath == null || newAbsolutePath.trim().isEmpty()) {
            return null;
        }
        String src = newAbsolutePath.trim();
        if (src.length() > MAX_SOURCE_LENGTH || !EXT_WHITELIST.matcher(src).find()) return null;
        Fi file;
        try {
            file = Core.files.absolute(src);
        } catch (Exception e) {
            return null;
        }
        if (file == null || !file.exists() || file.isDirectory()) return null;

        String newHash = hashOf(src);
        MusicTrack oldTrack = trackByHash(oldHash);
        MusicTrack targetTrack = trackByHash(newHash);

        if (oldTrack != null && oldTrack.isLocal()) {
            if (targetTrack != null && targetTrack != oldTrack) {
                // 目标新文件已在曲库中：迁移所有引用后移除失效旧条目
                replaceHashReferences(oldHash, newHash);
                int oldIdx = tracks.indexOf(oldTrack);
                if (oldIdx >= 0) removeTrack(oldIdx);
            } else {
                // 原地更新旧 LOCAL 曲目的路径与 hash，保留用户自定义曲名
                oldTrack.source = src;
                oldTrack.cacheHash = newHash;
                if (oldTrack.name == null || oldTrack.name.trim().isEmpty()) {
                    oldTrack.name = file.name();
                }
                saveTracks();
                targetTrack = oldTrack;
                replaceHashReferences(oldHash, newHash);
            }
        } else {
            // 分享专辑里的纯缺失 TrackRef（曲库中无对应条目）：导入新文件并替换专辑里的旧 hash
            if (targetTrack == null) {
                targetTrack = addTrack(MusicTrack.LOCAL, src, file.name());
            }
            if (targetTrack == null) return null;
            replaceHashReferences(oldHash, targetTrack.cacheHash);
        }

        invalidateAvailabilityCache(oldHash);
        invalidateAvailabilityCache(targetTrack.cacheHash);
        sizeCache.remove(oldHash);
        sizeCache.remove(targetTrack.cacheHash);
        lengthCache.remove(oldHash);
        lengthCache.remove(targetTrack.cacheHash);
        transcodeFailed.remove(oldHash);
        transcodeFailed.remove(targetTrack.cacheHash);
        reverseFailed.remove(oldHash);
        reverseFailed.remove(targetTrack.cacheHash);
        reconcileAllAlbumRefs();
        shuffleDirty = true;
        return targetTrack;
    }

    /** 将所有专辑、播放列表、收藏与最近播放历史中的 oldHash 原位替换为 newHash（并自动去重） */
    private static void replaceHashReferences(String oldHash, String newHash) {
        if (oldHash == null || newHash == null || oldHash.isEmpty() || newHash.isEmpty()) return;
        boolean albumsChanged = false;
        for (Album a : albums) {
            if (a == null || a.hashes == null) continue;
            if (replaceHashInSeq(a.hashes, oldHash, newHash)) {
                albumsChanged = true;
            }
            if (a.findRef(oldHash) != null) {
                a.removeRef(oldHash);
                albumsChanged = true;
            }
        }
        if (albumsChanged) saveAlbums();
        if (replaceHashInSeq(playlist, oldHash, newHash)) savePlaylist();
        if (replaceHashInSeq(favorites, oldHash, newHash)) saveFavorites();
        if (replaceHashInSeq(recent, oldHash, newHash)) saveRecent();
    }

    private static boolean replaceHashInSeq(Seq<String> seq, String oldHash, String newHash) {
        if (seq == null || !seq.contains(oldHash)) return false;
        Seq<String> out = new Seq<>(seq.size);
        for (int i = 0; i < seq.size; i++) {
            String h = seq.get(i);
            String mapped = oldHash.equals(h) ? newHash : h;
            if (!out.contains(mapped)) out.add(mapped);
        }
        seq.clear();
        seq.addAll(out);
        return true;
    }

    // ------------------------------------------------------------------
    // 静音、断点续播、淡入淡出、原版 BGM 避让、快捷键、睡眠定时器、歌词、缓存、联机控制
    // ------------------------------------------------------------------

    public static boolean isMuted() {
        return muted;
    }

    public static void setMuted(boolean m) {
        if (muted == m) return;
        muted = m;
        Core.settings.put(CFG_MUTED, muted);
        refreshVolumes();
    }

    public static boolean toggleMute() {
        setMuted(!muted);
        return muted;
    }

    public static boolean isResumePositionEnabled() {
        return resumePositionEnabled;
    }

    public static void setResumePositionEnabled(boolean v) {
        resumePositionEnabled = v;
        Core.settings.put(CFG_RESUME_POS, v);
        if (!v) Core.settings.put(CFG_LAST_POS, 0f);
    }

    public static boolean isFadeEnabled() {
        return fadeEnabled;
    }

    public static void setFadeEnabled(boolean v) {
        fadeEnabled = v;
        Core.settings.put(CFG_FADE, v);
        if (!v && fadeActive) {
            fadeActive = false;
            Runnable after = pendingAfterFade;
            pendingAfterFade = null;
            if (after != null) after.run();
            refreshVolumes();
        }
    }

    public static boolean isDuckNativeBgm() {
        return duckNativeBgm;
    }

    public static void setDuckNativeBgm(boolean v) {
        duckNativeBgm = v;
        Core.settings.put(CFG_DUCK_NATIVE, v);
    }

    public static boolean isHotkeysEnabled() {
        return hotkeysEnabled;
    }

    public static void setHotkeysEnabled(boolean v) {
        hotkeysEnabled = v;
        Core.settings.put(CFG_HOTKEYS, v);
    }

    public static boolean isLyricsEnabled() {
        return lyricsEnabled;
    }

    public static void setLyricsEnabled(boolean v) {
        lyricsEnabled = v;
        Core.settings.put(CFG_LYRICS, v);
    }

    /** 睡眠定时器：设定多少分钟后自动停止（<=0 关闭定时） */
    public static void setSleepTimerMinutes(int minutes) {
        if (minutes <= 0) {
            sleepEndMs = 0L;
        } else {
            int clamped = Math.min(minutes, 24 * 60);
            sleepEndMs = nowMs() + clamped * 60_000L;
            stopAfterCurrent = false;
        }
    }

    public static void setStopAfterCurrent(boolean v) {
        stopAfterCurrent = v;
        if (v) sleepEndMs = 0L;
    }

    public static boolean isStopAfterCurrent() {
        return stopAfterCurrent;
    }

    public static long sleepTimerRemainingMs() {
        if (sleepEndMs <= 0L) return 0L;
        return Math.max(0L, sleepEndMs - nowMs());
    }

    public static boolean isSleepTimerActive() {
        return stopAfterCurrent || sleepEndMs > 0L;
    }

    public static void clearSleepTimer() {
        sleepEndMs = 0L;
        stopAfterCurrent = false;
    }

    /** 读取并缓存当前曲目对应的本地 .lrc 歌词（同目录同名 .lrc 或缓存目录 <hash>.lrc） */
    private static void ensureLyricsLoaded(MusicTrack t) {
        if (t == null || t.cacheHash == null) {
            loadedLyricsHash = null;
            loadedLyrics = java.util.Collections.emptyList();
            return;
        }
        if (t.cacheHash.equals(loadedLyricsHash)) return;
        loadedLyricsHash = t.cacheHash;
        java.io.File lrc = null;
        if (t.isLocal()) {
            Fi orig = originalLocalFile(t);
            if (orig != null) {
                try { lrc = MusicLyrics.findSiblingLrc(orig.file()); } catch (Exception ignored) {}
            }
        }
        if (lrc == null) {
            try {
                Fi cachedLrc = cacheFile(t.cacheHash + ".lrc");
                if (cachedLrc != null && cachedLrc.exists()) lrc = cachedLrc.file();
            } catch (Exception ignored) {}
        }
        loadedLyrics = (lrc != null) ? MusicLyrics.parseFile(lrc) : java.util.Collections.emptyList();
    }

    /** 返回当前曲目的全部解析歌词行（无歌词时为空列表） */
    public static java.util.List<MusicLyrics.Line> currentLyrics() {
        MusicTrack t = currentTrack();
        ensureLyricsLoaded(t);
        return loadedLyrics;
    }

    public static int currentLyricIndex() {
        if (!lyricsEnabled) return -1;
        java.util.List<MusicLyrics.Line> lines = currentLyrics();
        if (lines.isEmpty()) return -1;
        return MusicLyrics.indexAt(lines, currentTime());
    }

    /** 返回当前播放时间对应的单句歌词（关闭歌词或无 .lrc 时返回空串） */
    public static String currentLyricLine() {
        if (!lyricsEnabled) return "";
        if (!playing && !pausedByUser) return "";
        java.util.List<MusicLyrics.Line> lines = currentLyrics();
        if (lines.isEmpty()) return "";
        return MusicLyrics.lineAt(lines, currentTime());
    }

    /** 联机远端音源独立音量（0.0..2.0，1.0 = 100% 标准） */
    public static float remoteVolume() {
        return remoteVolume;
    }

    public static void setRemoteVolume(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) v = 1f;
        remoteVolume = clamp(v, 0f, MAX_VOLUME);
        Core.settings.put(CFG_REMOTE_VOL, remoteVolume);
        refreshVolumes();
    }

    public static boolean isOwnerMuted(String owner) {
        return owner != null && mutedOwners.contains(owner);
    }

    public static void setOwnerMuted(String owner, boolean mute) {
        if (owner == null || owner.isEmpty()) return;
        boolean changed = mute ? mutedOwners.add(owner) : mutedOwners.remove(owner);
        if (changed) {
            saveMutedOwners();
            refreshVolumes();
        }
    }

    public static Seq<String> mutedOwners() {
        Seq<String> out = new Seq<>(mutedOwners.size());
        for (String o : mutedOwners) out.add(o);
        return out;
    }

    public static void clearMutedOwners() {
        if (mutedOwners.isEmpty()) return;
        mutedOwners.clear();
        saveMutedOwners();
        refreshVolumes();
    }

    /** 当前活跃的联机远程声源发送者 key 列表 */
    public static Seq<String> activeRemoteOwners() {
        Seq<String> out = new Seq<>();
        for (Voice v : voices) {
            if (!v.isLocalOwner && v.ownerUuid != null && !out.contains(v.ownerUuid)) {
                out.add(v.ownerUuid);
            }
        }
        return out;
    }

    /** 统计当前缓存目录（含 wav 转码子目录）的文件数量与占用字节 */
    public static CacheStats cacheStats() {
        int files = 0;
        long total = 0L;
        int wavFiles = 0;
        long wavTotal = 0L;
        try {
            Fi root = cacheRoot();
            if (root != null && root.isDirectory()) {
                for (Fi f : root.list()) {
                    if (f == null || f.isDirectory()) continue;
                    files++;
                    total += Math.max(0L, f.length());
                }
                Fi wavDir = root.child("wav");
                if (wavDir.isDirectory()) {
                    for (Fi f : wavDir.list()) {
                        if (f == null || f.isDirectory()) continue;
                        wavFiles++;
                        long len = Math.max(0L, f.length());
                        wavTotal += len;
                        files++;
                        total += len;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return new CacheStats(files, total, wavFiles, wavTotal);
    }

    /** 清理全部非当前在播曲目的缓存与转码 WAV 文件，返回释放字节数 */
    public static long clearCache() {
        long freed = 0L;
        String keepHash = (playing || isStarting()) && currentTrack() != null ? currentTrack().cacheHash : null;
        try {
            Fi root = cacheRoot();
            if (root != null && root.isDirectory()) {
                for (Fi f : root.list()) {
                    if (f == null || f.isDirectory()) continue;
                    if (keepHash != null && f.name().startsWith(keepHash)) continue;
                    long len = Math.max(0L, f.length());
                    if (f.delete()) freed += len;
                }
                Fi wavDir = root.child("wav");
                if (wavDir.isDirectory()) {
                    for (Fi f : wavDir.list()) {
                        if (f == null || f.isDirectory()) continue;
                        if (keepHash != null && f.name().startsWith(keepHash)) continue;
                        long len = Math.max(0L, f.length());
                        if (f.delete()) freed += len;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        sizeCache.clear();
        lengthCache.clear();
        localAvailCache.clear();
        loadedLyricsHash = null;
        return freed;
    }

    /** 淡入淡出当前音量倍率（0..1）；未激活淡入淡出时恒为 1 */
    private static float currentFadeMultiplier() {
        if (!fadeEnabled || !fadeActive) return 1f;
        long dur = fadeInDir ? FADE_IN_MS : FADE_OUT_MS;
        return MusicLibraryUtils.computeFadeMultiplier(fadeStartMs, nowMs(), dur, fadeInDir);
    }

    private static boolean isFadingOut() {
        return fadeActive && !fadeInDir && pendingAfterFade != null;
    }

    private static void startFadeIn() {
        pendingAfterFade = null;
        if (!fadeEnabled) {
            fadeActive = false;
            return;
        }
        fadeInDir = true;
        fadeStartMs = nowMs();
        fadeActive = true;
    }

    private static void cancelFade() {
        fadeActive = false;
        pendingAfterFade = null;
    }

    private static void tickFadeAndSleep() {
        long now = nowMs();
        if (fadeActive) {
            long dur = fadeInDir ? FADE_IN_MS : FADE_OUT_MS;
            if (now - fadeStartMs >= dur) {
                fadeActive = false;
                Runnable after = pendingAfterFade;
                pendingAfterFade = null;
                if (after != null) {
                    after.run();
                }
            }
        }
        if (sleepEndMs > 0L && now >= sleepEndMs) {
            sleepEndMs = 0L;
            if (playing || isStarting() || pausedByUser) {
                stop();
                toast("musicplayer.sleepTimerTriggered", null);
            }
        }
    }

    // ------------------------------------------------------------------
    // 本地可用性判定、跨机匹配与分享专辑导入/导出
    // ------------------------------------------------------------------

    /** 刷新指定 hash 的本地可用性缓存（新增曲目/缓存落盘后调用） */
    public static void invalidateAvailabilityCache(String hash) {
        if (hash == null) localAvailCache.clear();
        else localAvailCache.remove(hash);
    }

    /** 判断某曲目在当前设备本地是否可用（LOCAL 缺失文件或无缓存返回 false，UI 显示为灰色） */
    public static boolean isTrackAvailableLocally(MusicTrack t) {
        if (t == null) return false;
        if (t.isInternal()) {
            return internalExists(t.source);
        }
        if (t.isUrl()) {
            return (t.source != null && MusicAlbumShare.isHttpUrl(t.source)) || hasCache(t.cacheHash);
        }
        if (t.isLocal()) {
            String key = t.cacheHash != null ? t.cacheHash : t.source;
            long now = nowMs();
            if (key != null) {
                long[] cached = localAvailCache.get(key);
                if (cached != null && now - cached[1] < LOCAL_AVAIL_TTL_MS) {
                    return cached[0] != 0L;
                }
            }
            boolean ok = false;
            try {
                Fi orig = originalLocalFile(t);
                if (orig != null && orig.exists() && !orig.isDirectory()) {
                    ok = true;
                } else if (hasCache(t.cacheHash)) {
                    ok = true;
                }
            } catch (Exception ignored) {
                ok = false;
            }
            if (key != null) {
                if (localAvailCache.size > 512) localAvailCache.clear();
                localAvailCache.put(key, new long[]{ok ? 1L : 0L, now});
            }
            return ok;
        }
        return false;
    }

    /** 判断分享专辑里的某条 TrackRef 在本机是否已有对应可用音频（用于预览/灰显） */
    public static boolean isRefAvailableLocally(MusicAlbumShare.TrackRef ref) {
        if (ref == null) return false;
        if (ref.type == MusicTrack.INTERNAL) return internalExists(ref.source);
        if (ref.type == MusicTrack.URL) {
            return MusicAlbumShare.isHttpUrl(ref.source) || hasCache(ref.hash);
        }
        if (ref.type == MusicTrack.LOCAL) {
            return matchLocalTrack(ref) != null || hasCache(ref.hash);
        }
        return false;
    }

    /** 尝试将一条分享曲目元数据匹配到本机曲库中的可用曲目（支持同 hash 或本地同名文件匹配） */
    public static MusicTrack matchLocalTrack(MusicAlbumShare.TrackRef ref) {
        if (ref == null) return null;
        if (ref.type == MusicTrack.INTERNAL) {
            if (!internalExists(ref.source)) return null;
            return trackByHash("int-" + ref.source);
        }
        if (ref.type == MusicTrack.URL) {
            MusicTrack byHash = trackByHash(ref.hash);
            if (byHash != null) return byHash;
            String expected = hashOf(ref.source);
            return expected == null ? null : trackByHash(expected);
        }
        if (ref.type == MusicTrack.LOCAL) {
            MusicTrack byHash = trackByHash(ref.hash);
            if (byHash != null && isTrackAvailableLocally(byHash)) return byHash;
            for (int i = 0; i < tracks.size; i++) {
                MusicTrack cand = tracks.get(i);
                if (cand == null || !cand.isLocal()) continue;
                if (!isTrackAvailableLocally(cand)) continue;
                if (MusicAlbumShare.matchesLocalFileName(ref, cand.source, cand.name)) {
                    return cand;
                }
            }
        }
        return null;
    }

    /** 对单个专辑内的缺失引用尝试重新匹配本机曲库：一旦本地导入或缓存了匹配文件，自动转亮可播 */
    public static boolean reconcileAlbumRefs(Album a) {
        if (a == null || a.refs == null || a.refs.size == 0) return false;
        boolean changed = false;
        for (int i = a.refs.size - 1; i >= 0; i--) {
            MusicAlbumShare.TrackRef ref = a.refs.get(i);
            if (ref == null) {
                a.refs.remove(i);
                changed = true;
                continue;
            }
            MusicTrack matched = matchLocalTrack(ref);
            if (matched == null && ref.type == MusicTrack.LOCAL && hasCache(ref.hash)) {
                matched = registerCachedLocalTrack(ref);
            }
            if (matched != null) {
                int idx = a.hashes.indexOf(ref.hash);
                if (idx >= 0) {
                    if (a.hashes.contains(matched.cacheHash) && !matched.cacheHash.equals(ref.hash)) {
                        a.hashes.remove(idx);
                    } else {
                        a.hashes.set(idx, matched.cacheHash);
                    }
                } else if (!a.hashes.contains(matched.cacheHash)) {
                    a.hashes.add(matched.cacheHash);
                }
                a.refs.remove(i);
                changed = true;
            }
        }
        if (changed) {
            saveAlbums();
            shuffleDirty = true;
        }
        return changed;
    }

    /** 对全部专辑执行一次缺失引用自动匹配（导入本地新歌/缓存收齐时触发） */
    public static void reconcileAllAlbumRefs() {
        for (int i = 0; i < albums.size; i++) {
            reconcileAlbumRefs(albums.get(i));
        }
    }

    /** 若共享的本地曲目恰好在本地 cache/music/ 中已有完整缓存（例如曾联机听过），为其建立可播曲库条目 */
    private static MusicTrack registerCachedLocalTrack(MusicAlbumShare.TrackRef ref) {
        if (ref == null || !hasCache(ref.hash)) return null;
        MusicTrack existed = trackByHash(ref.hash);
        if (existed != null) return existed;
        if (tracks.size >= MAX_TRACKS) return null;
        String displayName = (ref.name != null && !ref.name.isEmpty()) ? ref.name : ref.fileName;
        if (displayName == null || displayName.isEmpty()) displayName = ref.hash;
        if (displayName.length() > MAX_TRACK_NAME_LENGTH) displayName = displayName.substring(0, MAX_TRACK_NAME_LENGTH);
        MusicTrack t = new MusicTrack(MusicTrack.LOCAL, displayName, ref.fileName == null ? "" : ref.fileName,
                ref.hash, "musicplayer.type.local");
        tracks.add(t);
        saveTracks();
        invalidateAvailabilityCache(ref.hash);
        shuffleDirty = true;
        return t;
    }

    /** 将指定专辑打包为可分享的 SharedAlbum 快照（不含发送者本地目录路径） */
    public static MusicAlbumShare.SharedAlbum buildSharedAlbum(String albumName) {
        Album a = findAlbum(albumName);
        if (a == null) return null;
        java.util.List<MusicAlbumShare.TrackRef> list = new java.util.ArrayList<>();
        if (a.hashes != null) {
            for (int i = 0; i < a.hashes.size; i++) {
                String h = a.hashes.get(i);
                MusicTrack t = trackByHash(h);
                MusicAlbumShare.TrackRef ref = t != null ? MusicAlbumShare.TrackRef.fromTrack(t) : a.findRef(h);
                if (ref != null) list.add(ref);
            }
        }
        MusicAlbumShare.SharedAlbum sa = new MusicAlbumShare.SharedAlbum(a.name, list);
        if (player != null && player.name != null && !player.name.isEmpty()) {
            sa.sender = MusicAlbumShare.sanitizeText(Strings.stripColors(player.name), 32);
        }
        return sa;
    }

    /** 将指定专辑编码为剪贴板分享码 */
    public static String encodeAlbumShareCode(String albumName) {
        MusicAlbumShare.SharedAlbum sa = buildSharedAlbum(albumName);
        return sa == null ? null : MusicAlbumShare.encodeCode(sa);
    }

    /** 生成不与现有专辑冲突的唯一专辑名（超出上限自动截断） */
    public static String uniqueAlbumName(String desired) {
        String base = MusicAlbumShare.sanitizeText(desired, MAX_ALBUM_NAME_LENGTH);
        if (base.isEmpty() || PLAYLIST_SCOPE.equals(base)) base = "Album";
        if (!existsAlbumIgnoreCase(base)) return base;
        for (int n = 2; n <= 99; n++) {
            String suffix = " (" + n + ")";
            int maxBase = Math.max(1, MAX_ALBUM_NAME_LENGTH - suffix.length());
            String cand = (base.length() > maxBase ? base.substring(0, maxBase) : base) + suffix;
            if (!existsAlbumIgnoreCase(cand)) return cand;
        }
        return base;
    }

    private static boolean existsAlbumIgnoreCase(String name) {
        if (name == null) return false;
        for (Album a : albums) {
            if (a != null && a.name != null && a.name.equalsIgnoreCase(name)) return true;
        }
        return false;
    }

    /**
     * 导入他人分享的专辑到本地专辑列表：
     * - 内置曲目若当前游戏存在即关联；
     * - URL 曲目校验 hash 绑定后加入曲库（点击播放时按需下载）；
     * - 本地曲目优先匹配本机已有同名/同 hash 文件或本地缓存；本机无此音频时保留为灰色缺失条目（放入 album.refs）。
     */
    public static ImportAlbumResult importSharedAlbum(MusicAlbumShare.SharedAlbum shared, String customName) {
        if (shared == null) return null;
        String finalName = uniqueAlbumName(customName != null && !customName.trim().isEmpty() ? customName : shared.name);
        Album album = new Album(finalName);
        album.sharedBy = shared.sender;
        int avail = 0;
        int missing = 0;
        if (shared.tracks != null) {
            for (MusicAlbumShare.TrackRef rawRef : shared.tracks) {
                MusicAlbumShare.TrackRef ref = MusicAlbumShare.validateRef(rawRef);
                if (ref == null) continue;
                if (ref.type == MusicTrack.INTERNAL) {
                    if (internalExists(ref.source)) {
                        String h = "int-" + ref.source;
                        if (indexOfHash(h) < 0 && tracks.size < MAX_TRACKS) {
                            tracks.add(new MusicTrack(MusicTrack.INTERNAL, ref.source, ref.source, h, "musicplayer.type.internal"));
                            saveTracks();
                        }
                        if (!album.hashes.contains(h)) album.hashes.add(h);
                        avail++;
                    } else {
                        if (!album.hashes.contains(ref.hash)) album.hashes.add(ref.hash);
                        album.putRef(ref);
                        missing++;
                    }
                } else if (ref.type == MusicTrack.URL) {
                    String expected = hashOf(ref.source);
                    if (expected != null && expected.equalsIgnoreCase(ref.hash)) {
                        MusicTrack added = addTrack(MusicTrack.URL, ref.source, ref.name);
                        if (added != null) {
                            if (!album.hashes.contains(added.cacheHash)) album.hashes.add(added.cacheHash);
                            avail++;
                            continue;
                        }
                    }
                    if (!album.hashes.contains(ref.hash)) album.hashes.add(ref.hash);
                    album.putRef(ref);
                    missing++;
                } else if (ref.type == MusicTrack.LOCAL) {
                    MusicTrack matched = matchLocalTrack(ref);
                    if (matched == null && hasCache(ref.hash)) {
                        matched = registerCachedLocalTrack(ref);
                    }
                    if (matched != null) {
                        if (!album.hashes.contains(matched.cacheHash)) album.hashes.add(matched.cacheHash);
                        avail++;
                    } else {
                        if (!album.hashes.contains(ref.hash)) album.hashes.add(ref.hash);
                        album.putRef(ref);
                        missing++;
                    }
                }
            }
        }
        albums.add(album);
        saveAlbums();
        shuffleDirty = true;
        return new ImportAlbumResult(finalName, avail, missing);
    }

    /** 当前激活作用域（null = 全部曲目，PLAYLIST_SCOPE = 播放列表，其它 = 专辑名） */
    public static String activeAlbum() {
        return activeAlbum;
    }

    public static void setActiveAlbum(String name) {
        activeAlbum = (name == null || name.isEmpty()) ? null : name;
        Core.settings.put(CFG_ALBUM, activeAlbum == null ? "" : activeAlbum);
        shuffleDirty = true; // 作用域变化 → 随机播放顺序需重建
        // 当前曲目不再属于激活作用域 → 跳到该作用域第一首可用曲（若有），否则停止
        MusicTrack cur = currentTrack();
        if (activeAlbum != null && cur != null && !scopeContainsHash(activeAlbum, cur.cacheHash)) {
            int first = firstTrackOfAlbum(activeAlbum);
            if (first >= 0) play(first);
            else stop();
        }
    }

    /** 指定作用域内**本地可用**曲目的索引列表：播放列表与专辑均严格保持其内部排列顺序，自动跳过本地缺失曲目 */
    public static int[] albumTrackIndices(String albumName) {
        Seq<Integer> out = new Seq<>();
        if (albumName == null) {
            for (int i = 0; i < tracks.size; i++) {
                if (isTrackAvailableLocally(tracks.get(i))) out.add(i);
            }
        } else if (PLAYLIST_SCOPE.equals(albumName)) {
            for (int i = 0; i < playlist.size; i++) {
                int idx = indexOfHash(playlist.get(i));
                if (idx >= 0 && isTrackAvailableLocally(tracks.get(idx))) out.add(idx);
            }
        } else if (FAVORITES_SCOPE.equals(albumName)) {
            for (int i = 0; i < favorites.size; i++) {
                int idx = indexOfHash(favorites.get(i));
                if (idx >= 0 && isTrackAvailableLocally(tracks.get(idx))) out.add(idx);
            }
        } else if (RECENT_SCOPE.equals(albumName)) {
            for (int i = 0; i < recent.size; i++) {
                int idx = indexOfHash(recent.get(i));
                if (idx >= 0 && isTrackAvailableLocally(tracks.get(idx))) out.add(idx);
            }
        } else {
            Album a = findAlbum(albumName);
            if (a != null && a.hashes != null) {
                for (int i = 0; i < a.hashes.size; i++) {
                    int idx = indexOfHash(a.hashes.get(i));
                    if (idx >= 0 && isTrackAvailableLocally(tracks.get(idx))) out.add(idx);
                }
            }
        }
        int[] res = new int[out.size];
        for (int i = 0; i < out.size; i++) res[i] = out.get(i);
        return res;
    }

    private static int firstTrackOfAlbum(String albumName) {
        int[] ind = albumTrackIndices(albumName);
        return ind.length > 0 ? ind[0] : -1;
    }

    private static boolean scopeContainsHash(String scopeName, String hash) {
        if (scopeName == null || hash == null) return true;
        if (PLAYLIST_SCOPE.equals(scopeName)) return playlist.contains(hash);
        if (FAVORITES_SCOPE.equals(scopeName)) return favorites.contains(hash);
        if (RECENT_SCOPE.equals(scopeName)) return recent.contains(hash);
        return albumContainsByName(scopeName, hash);
    }

    private static boolean albumContainsByName(String albumName, String hash) {
        for (Album a : albums) {
            if (!albumName.equals(a.name)) continue;
            if (a.hashes.contains(hash)) return true;
        }
        return false;
    }

    /** 激活作用域的曲目索引列表；null（全部曲目）返回 null（仍按全库切换） */
    private static int[] currentScope() {
        if (activeAlbum == null) return null;
        return albumTrackIndices(activeAlbum);
    }

    // ------------------------------------------------------------------
    // 启用开关（双生效）
    // ------------------------------------------------------------------

    public static boolean isEnabled() {
        return enabled;
    }

    /**
     * 设置「启用」总开关。语义（2026-09）：
     * 关闭时本地仍可正常播放自己的曲目，但不接收别人（听不到别人）、也不广播给他人（别人听不到你）；
     * 开启时恢复收听与（受 shareEnabled 约束的）广播。
     */
    public static void setEnabled(boolean value) {
        if (enabled == value) return;
        // 先记录「此刻正共享」再翻转开关——翻转后 canShare() 会因 enabled 变化而变 false，
        // 若翻转后再取 willSharing 就永远是 false，导致「关总开关却未广播 stop」
        boolean shutOffSharing = enabled && playing && canShare();
        enabled = value;
        Core.settings.put(CFG_ENABLED, enabled);
        if (!enabled) {
            // 关闭：停止收听所有远程声源，并通知其他玩家停止播放本机曲目；
            // 本机本地播放不停止（enabled 关时仍可本地播）。
            clearRemoteVoices();
            if (shutOffSharing) bcast("stop");
        }
    }

    /** 网络接收侧入口：关闭时调用方可直接丢弃（enabled 关 → 听不到别人） */
    public static boolean canReceive() {
        return enabled;
    }

    /** 是否开启了「播放给他人」（独立于 enabled 的广播开关） */
    public static boolean isShareEnabled() {
        return shareEnabled;
    }

    /** 设置「播放给他人」开关：关时不广播本机曲目给其他玩家，但（enabled 时）仍可收听别人 */
    public static void setShareEnabled(boolean value) {
        if (shareEnabled == value) return;
        shareEnabled = value;
        Core.settings.put(CFG_SHARE, shareEnabled);
        // 关闭共享 → 通知其他玩家停止播放本机曲目（否则对方仍按旧声源播我上一条）
        if (!shareEnabled && playing) bcast("stop");
    }

    /** 是否可广播本机曲目给他人（enabled 且 shareEnabled 同时为真） */
    public static boolean canShare() {
        return enabled && shareEnabled;
    }

    /**
     * 该 hash 的音频是否正被声源读取（本地播放中，或任一远程声源）。
     * <p>
     * 用途：转码器要原地替换 {@code cache/music/wav/<hash>.wav}（超长曲目降采样）时，必须先确认没有
     * 声源正在流式读这个文件——Windows 下删除被占用的文件会失败（于是降采样失败但不会损坏），
     * 提前判断可以少走一次失败路径，也避免把正在播给别人的文件换掉。
     */
    public static boolean isHashInUse(String hash) {
        if (hash == null) return false;
        MusicTrack t = currentTrack();
        if (playing && t != null && hash.equalsIgnoreCase(t.cacheHash)) return true;
        for (Voice v : voices) {
            if (v.hash != null && hash.equalsIgnoreCase(v.hash)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 周期更新
    // ------------------------------------------------------------------

    private static void update() {
        if (!initialized) return;
        // 原生音乐压制要在 player==null（主菜单）时也生效：本模组音乐在主菜单里同样能播
        tickNativeMusic();
        // 播放/暂停按钮的实时刷新：直接由播放器每帧推送。
        // 不走元素自身的 update —— arc 的 Element.update(Runnable) 只是把 Runnable 存进一个字段
        // （bytecode: putfield update）并在 act() 里执行，一旦被覆盖或 act 未跑到，按钮就会停在旧图标上
        // （用户实测「展开态按钮不实时更新暂停/播放」）。这里由 Trigger.update 驱动的本方法直接刷 UI。
        try {
            silicon.ui.MusicBar.syncNow();
            silicon.ui.MusicPlayerDialog.syncPlayButtonNow();
        } catch (Throwable ignored) {
        }
        // 主菜单（player == null）时本模组同样支持本地播放：tickLocal 与 refreshVolumes 均已安全处理 player==null，
        // 不得因 player==null 提前返回，否则主菜单下无法自动切歌、无法应用延迟 seek、A-B 循环与音量更新也会失效。
        // 注意：不再用 enabled 门控整个 update —— enabled 关时本地仍可正常播放（见 setEnabled 注释），
        // 本机声源推进/暂停/倒放/音量刷新必须始终运行；enabled 只影响网络的收发（canReceive/canShare）。
        // 音乐独立于游戏暂停（Fix 9）：声源已挂 musicBus，ESC 暂停仅暂停 soundBus 不影响音乐，
        // 故不再做 pausedByGame 冻结 —— 进度实时跟随，游戏暂停时音乐照常播放与推进。
        tickFadeAndSleep();
        tickLocal();
        refreshVolumes();
    }

    // ------------------------------------------------------------------
    // 游戏自带音乐（原生音乐）压制
    // ------------------------------------------------------------------

    /** 原生淡出时长（tick，SoundControl.foutTime 单位为 tick，默认 120 tick = 2s；90 tick = 1.5s） */
    private static final float NATIVE_FADE_TIME = 90f;
    /** 0=未压制 1=正在淡出（保留当前曲、让游戏自己淡出） 2=已静音（后续新曲立即停） */
    private static int nativeState = 0;
    private static float nativeSavedFoutTime = -1f;
    private static long nativeLastStopMs = 0L;
    /** 压制开始时刻（毫秒）：状态 1 超时兜底用 */
    private static long nativeSuppressStartMs = 0L;

    /**
     * 本模组音乐的「活跃」判定：正在播放 / 正在起播（转码） / **用户主动暂停中**。
     * 暂停也算活跃——用户只是暂停，没停播，此时不该把游戏自带音乐放回来。
     * <p>
     * 注意不能用 {@code pausedPosition > 0} 代替 {@link #pausedByUser}：{@code seek()} 也会写
     * pausedPosition（拖动进度条记录恢复点），那样「只是拖了下进度条」就会误判成活跃、
     * 把游戏自带音乐压掉。
     */
    public static boolean isAudioActive() {
        return playing || isStarting() || pausedByUser;
    }

    /**
     * 播放本模组音乐期间，让游戏自带音乐**淡出并保持静音**；本模组停播后停止压制但不主动恢复，
     * 相当于把原生音乐「打断」——由它自己的间隔+概率判定决定何时再响（不保存/恢复其进度）。
     * <p>
     * 实现要点（v160 的 {@code mindustry.audio.SoundControl}）：
     * <ul>
     *   <li>它没有公开的「淡出」入口（{@code silence()} 是 protected），而 {@code stop()} 是硬停；
     *       但游戏内 {@code update()} 每帧都会调 {@code silence()}，所以只要把它公开的
     *       {@code foutTime}（淡出时长）从 120 秒临时压到 1.5 秒，游戏自己就会在 1.5 秒内淡出并停。</li>
     *   <li>淡出完成后 {@code getCurrent()==null} 且内部 {@code silenced=true}；此后它仍可能按
     *       间隔/概率 {@code playRandom()} 挑新曲（{@code playOnce} 不检查 silenced），所以进入
     *       「已静音」态后定期补 {@code stop()}。新曲的淡入时长同样是 120 秒（音量≈0），
     *       所以这里的定期停不会产生可听到的断续。</li>
     *   <li>放开时只恢复 {@code foutTime} 并停止压制，**不主动把原生音乐叫回来**：等同把它当前曲「打断」，
     *       之后交给游戏自己的 {@code musicInterval}（3 分钟）+ {@code musicChance} 判定挑下一首
     *       （从头播，不保存/不恢复进度）。</li>
     * </ul>
     */
    private static void tickNativeMusic() {
        try {
            mindustry.audio.SoundControl sc = mindustry.Vars.control == null ? null : mindustry.Vars.control.sound;
            if (sc == null) return;
            boolean active = duckNativeBgm && isAudioActive();

            if (!active) {
                if (nativeState != 0) {
                    nativeState = 0;
                    if (nativeSavedFoutTime > 0f) {
                        sc.foutTime = nativeSavedFoutTime;
                        nativeSavedFoutTime = -1f;
                    }
                    // 只恢复「淡出时长」并停止压制，**不主动叫回原生音乐**：
                    // 效果等同于把它的当前曲「打断」，之后由游戏自己的 musicInterval(3 分钟) + musicChance
                    // 判定决定何时再挑一首（从头播，不恢复进度）。这样也不会出现「我们刚停、原生音乐立刻插进来」。
                    Log.info("[Music] native music suppressed off (wait for game's own interval/chance)");
                }
                return;
            }

            if (nativeState == 0) {
                nativeState = sc.getCurrent() == null ? 2 : 1;
                nativeSuppressStartMs = nowMs();
                nativeSavedFoutTime = sc.foutTime;
                sc.foutTime = NATIVE_FADE_TIME;
                Log.info("[Music] native music suppressed (fout=" + nativeSavedFoutTime + " -> " + NATIVE_FADE_TIME
                        + ", current=" + (sc.getCurrent() == null ? "none" : "playing") + ")");
            } else if (nativeState == 1) {
                if (sc.getCurrent() == null) {
                    nativeState = 2;
                } else if (nowMs() - nativeSuppressStartMs > 3500L) {
                    Log.warn("[SiliconMusic] native music fade timeout (silenced internally), hard stop");
                    sc.stop();
                    nativeState = 2;
                }
            } else if (sc.getCurrent() != null) {
                long gapMs = (mindustry.Vars.state != null && mindustry.Vars.state.isMenu()) ? 5000L : 0L;
                long now = nowMs();
                if (now - nativeLastStopMs >= gapMs) {
                    nativeLastStopMs = now;
                    sc.stop();
                }
            }
        } catch (Throwable t) {
            // 压制失败绝不能影响本模组播放
            if (nativeState != 0) Log.warn("[SiliconMusic] native music suppress failed: " + t);
            nativeState = 0;
        }
    }

    private static void tickLocal() {
        if (!playing || localVoiceId < 0) return;
        long now = nowMs();
        // 恢复播放的延迟 seek：新声源确认存活（isPlaying 且距建源 ≥300ms）才应用 seek
        if (pendingResumeSeek >= 0f && Core.audio.isPlaying(localVoiceId) && now - lastBlipMs >= VOICE_SEEK_GUARD_MS) {
            float s = pendingResumeSeek;
            pendingResumeSeek = -1f;
            seek(s);
        }
        // seek 结果校验（350ms 后首查，不匹配再等 500ms 复查，两次不匹配判不可靠并停播）
        if (seekVerifyAtMs > 0L && now >= seekVerifyAtMs && localVoiceId >= 0 && !reverse) {
            if (Core.audio.isPlaying(localVoiceId)) {
                float pos = SoloudBridge.getPosition(localVoiceId);
                float tol = 3f + Math.abs(seekVerifyTarget) * 0.05f;
                if (!Float.isNaN(pos) && !Float.isInfinite(pos) && Math.abs(pos - seekVerifyTarget) <= tol) {
                    seekVerifyAtMs = 0L;
                    seekVerifyTarget = -1f;
                } else {
                    seekVerifyFails++;
                    if (seekVerifyFails >= 2) {
                        Log.warn("[SiliconMusic] seek verify failed (target=" + seekVerifyTarget + "s, pos=" + pos + "s) - stream seek unreliable, stopping");
                        seekUnreliable = true;
                        seekVerifyAtMs = 0L;
                        seekVerifyTarget = -1f;
                        pendingResumeSeek = -1f;
                        stopLocal();
                        bcast("stop");
                        toast("musicplayer.seekFail", null);
                    } else {
                        seekVerifyAtMs = now + 500L;
                    }
                }
            } else {
                seekVerifyAtMs = now + 500L;
            }
        }
        // 降级倒放（仅在无法生成帧级倒序 WAV 时，如无 FFmpeg 的 .ogg）：按 120ms 间隔平滑回退
        if (reverse && !playingReversedStream) {
            if (localVoiceId < 0) return;
            if (!Core.audio.isPlaying(localVoiceId) && !voiceEverPlayed) {
                if (now - lastBlipMs < ADVANCE_DELAY_MS) return;
                stopLocal();
                return;
            }
            if (Core.audio.isPlaying(localVoiceId)) voiceEverPlayed = true;
            if (lastReversePos <= 0f) {
                float cur = currentTime();
                if (cur <= 0.05f) {
                    float len = trackLength();
                    lastReversePos = len > 1f ? Math.max(0f, len - 0.5f) : cur;
                } else {
                    lastReversePos = cur;
                }
            }
            float effRate = Math.max(0.05f, pitch * speed);
            float step = Math.max(1f / 120f, (Time.delta / 60f) * effRate);
            float target = lastReversePos - step;
            lastReversePos = target;
            lastSeekAtMs = now;
            if (now - lastReverseSeekAtMs >= FALLBACK_REVERSE_SEEK_MS) {
                lastReverseSeekAtMs = now;
                if (target <= 0f) {
                    stopLocal();
                    bcast("stop");
                } else if (localVoiceId >= 0 && Core.audio.isPlaying(localVoiceId) && now - lastBlipMs >= VOICE_SEEK_GUARD_MS) {
                    SoloudBridge.seek(localVoiceId, Math.max(0f, target));
                }
            }
            return;
        }
        // A-B 区间循环：增加 250ms 冷却避免连续多帧重复 seek（真倒放时由 hi 向 lo 播放，到 lo 回跳 hi）
        if (hasAb()) {
            float pos = currentTime();
            float lo = Math.min(abA, abB);
            float hi = Math.max(abA, abB);
            if (playingReversedStream) {
                if (pos <= lo && now - lastAbSeekAtMs >= 250L) {
                    lastAbSeekAtMs = now;
                    seek(hi);
                } else if (now - lastSeekAtMs >= 1000L && now - lastAbSeekAtMs >= 250L && pos - lastPos > 0.5f) {
                    lastAbSeekAtMs = now;
                    seek(hi);
                }
            } else {
                if (pos >= hi && now - lastAbSeekAtMs >= 250L) {
                    lastAbSeekAtMs = now;
                    seek(lo);
                } else if (now - lastSeekAtMs >= 1000L && now - lastAbSeekAtMs >= 250L && lastPos - pos > 0.5f) {
                    lastAbSeekAtMs = now;
                    seek(lo);
                }
            }
            lastPos = currentTime();
        }
        if (Core.audio.isPlaying(localVoiceId)) {
            autoAdvancing = false;
            voiceEverPlayed = true;
            if (resumePositionEnabled && now - lastPosPersistMs >= 3000L) {
                lastPosPersistMs = now;
                float cp = currentTime();
                if (!Float.isNaN(cp) && !Float.isInfinite(cp) && cp >= 0f) {
                    Core.settings.put(CFG_LAST_POS, cp);
                }
            }
            return;
        }
        if (autoAdvancing) return;
        if (now - lastSeekAtMs < 1000L) return;
        if (seekVerifyAtMs > 0L && now - lastSeekAtMs < 2500L) {
            Log.warn("[SiliconMusic] voice ended right after seek with verify pending - stream seek unreliable, stopped without advance");
            seekUnreliable = true;
            seekVerifyAtMs = 0L;
            seekVerifyTarget = -1f;
            stopLocal();
            toast("musicplayer.seekFail", null);
            return;
        }
        if (now - lastBlipMs < ADVANCE_DELAY_MS) return;
        if (resumeGraceUntilMs > now) return;
        if (!voiceEverPlayed) {
            MusicTrack cur = currentTrack();
            Log.warn("Playback failed to start, stopped without auto-skip: " + (cur == null ? "?" : cur.name));
            resumeGraceUntilMs = 0L;
            stopLocal();
            return;
        }
        autoAdvancing = true;
        lastBlipMs = now;
        autoAdvance();
    }

    private static void autoAdvance() {
        Core.settings.put(CFG_LAST_POS, 0f);
        if (stopAfterCurrent) {
            stopAfterCurrent = false;
            stopImmediate(true);
            toast("musicplayer.stoppedAfterCurrent", null);
            return;
        }
        if (loopMode == LOOP_ONE) {
            stopLocal();
            beginPlayback(current);
            if (playing) bcast("play");
        } else {
            // LOOP_LIST（顺序）/ LOOP_SHUFFLE（随机）：自然播完自动推进下一首；作用域为空时停播
            if (advanceSafely(1)) {
                bcast("next");
            } else if (playing) {
                stopLocal();
                bcast("stop");
            }
        }
    }

    private static boolean advanceSafely(int delta) {
        // 激活专辑时只在专辑内切换；否则全曲目库切换
        int[] scope = currentScope();
        int size = (scope == null) ? tracks.size : scope.length;
        if (size == 0) return false;
        // 当前曲目在当前作用域内的位置；若不在（如新增曲目/换专辑）则视为 -1，由下式统一处理
        int pos = -1;
        if (current >= 0) {
            if (scope == null) pos = current;
            else {
                for (int i = 0; i < scope.length; i++) if (scope[i] == current) { pos = i; break; }
            }
        }
        pausedPosition = 0f;
        pausedLength = -1f;
        clearAb();
        playbackGen++;
        AudioTranscoder.cancelAll();
        stopLocal();
        int nextPos;
        if (loopMode == LOOP_SHUFFLE) {
            int[] order = ensureShuffleOrder();
            size = order.length;
            if (size == 0) return false;
            int cur = -1;
            for (int i = 0; i < order.length; i++) if (order[i] == current) { cur = i; break; }
            int nxt = cur < 0 ? (delta > 0 ? 0 : order.length - 1) : ((cur + delta) % size + size) % size;
            nextPos = order[nxt];
        } else {
            int nxt = pos < 0 ? (delta > 0 ? 0 : size - 1) : ((pos + delta) % size + size) % size;
            nextPos = (scope == null) ? nxt : scope[nxt];
        }
        MusicTrack from = currentTrack();
        current = nextPos;
        Core.settings.put(CFG_LAST, current);
        beginPlayback(current);
        MusicTrack to = currentTrack();
        if (from != to) {
            Log.info("Track transition: " + (from == null ? "?" : from.name) + " -\u003e " + (to == null ? "?" : to.name));
        }
        return playing;
    }

    /** 随机播放顺序（当前作用域内索引）；dirty 或尺寸不符时重建（打乱）。返回数组便于遍历 */
    private static int[] ensureShuffleOrder() {
        int[] scope = currentScope();
        int size = (scope == null) ? tracks.size : scope.length;
        if (shuffleDirty || shuffleOrder.size != size) {
            java.util.ArrayList<Integer> tmp = new java.util.ArrayList<>();
            for (int i = 0; i < size; i++) tmp.add(scope == null ? i : scope[i]);
            java.util.Collections.shuffle(tmp);
            shuffleOrder.clear();
            shuffleOrder.addAll(tmp);
            shuffleDirty = false;
        }
        int[] out = new int[shuffleOrder.size];
        for (int i = 0; i < out.length; i++) out[i] = shuffleOrder.get(i);
        return out;
    }

    /** 各声源按播放者当前位置刷新音量（距离衰减），并清理已自然播完的远程声源 */
    private static void refreshVolumes() {
        for (int i = voices.size - 1; i >= 0; i--) {
            Voice v = voices.get(i);
            if (v.voiceId < 0) { disposeVoice(v); voices.remove(i); continue; }
            // 远程非循环声源自然播完后 Soloud 会释放 id → 清理（含释放原生 Sound），防止 voices 无限累积。
            // 注意：主动暂停的远程声源（v.paused）isPlaying 也为 false，但不得在此清理——否则
            // owner 暂停后恢复（仅 setPaused(false)）声源已被销毁，恢复无声。故用 v.paused 区分「自然播完」与「被暂停」；
            // 暂停态超过 5 分钟仍未恢复则视为僵死清理，避免无限常驻。
            long now = nowMs();
            if (!v.isLocalOwner && !Core.audio.isPlaying(v.voiceId) && now - v.createdAtMs > 2000L
                    && (!v.paused || now - v.createdAtMs > 300_000L)) {
                disposeVoice(v);
                voices.remove(i);
                continue;
            }
            if (v.isLocalOwner) {
                v.lastX = player == null ? 0f : player.x;
                v.lastY = player == null ? 0f : player.y;
            }
            float vol = v.isLocalOwner
                    ? effectiveVolume()
                    : calcRemoteVoiceVolume(v.ownerUuid, v.lastX, v.lastY);
            float pan = calcListenPan(v.lastX);
            // set(voiceId, pan, volume) 同时更新左右声像与音量（arc 中第2参为 pan、第3参为 volume；
            // 反向传入会把 pan 当 volume，声源在屏幕中央(pan≈0)时音量≈0 → 听不到声音）
            Core.audio.set(v.voiceId, pan, vol);
        }
    }

    /** 远程声源综合音量（结合本机静音、远端独立音量、单玩家屏蔽与 3D 距离衰减） */
    static float calcRemoteVoiceVolume(String ownerUuid, float ownerX, float ownerY) {
        if (muted || isOwnerMuted(ownerUuid)) return 0f;
        float remoteScale = volumeToGain(remoteVolume) * 2f; // 100% -> 1.0x, 0% -> 0.0x, 200% -> 2.0x
        if (remoteScale <= 0f) return 0f;
        float base = (player == null) ? volumeToGain(volume) : calcListenVolume(ownerX - player.x, ownerY - player.y);
        return clamp(base * remoteScale, 0f, MAX_EFF_VOL);
    }

    /** 监听者在 (dx,dy) 相对播放者位移处应听到的音量。远程在 0 距离时与本机同响度（effectiveVolume），随距离线性衰减；
     *  修复：此前 `volume*BASE_VOLUME(0.12)*factor` 使远程在贴脸时也只有本机 12% 音量，1000%(10x) 最高仅 1.2，远达不到界面承诺的“真的千倍”。 */
    static float calcListenVolume(float dx, float dy) {
        if (Float.isNaN(dx) || Float.isInfinite(dx) || Float.isNaN(dy) || Float.isInfinite(dy)) return 0f;
        float dist = (float) Math.sqrt(dx * dx + dy * dy);
        if (Float.isNaN(dist) || Float.isInfinite(dist)) return 0f;
        float factor = clamp(1f - dist / FALLOFF_RADIUS, 0f, 1f);
        return clamp(effectiveVolume() * factor, 0f, MAX_EFF_VOL);
    }

    /** 按声源在世界 x 相对监听视角（相机）的水平偏移计算左右声像（-0.9 左 … 0.9 右） */
    static float calcListenPan(float wx) {
        if (Core.camera == null) return 0f;
        float half = Core.camera.width / 2f;
        if (half <= 0f) return 0f;
        return clamp((wx - Core.camera.position.x) / half, -0.9f, 0.9f);
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }

    // ------------------------------------------------------------------
    // 曲目库
    // ------------------------------------------------------------------

    public static Seq<MusicTrack> tracks() {
        return tracks;
    }

    /** 内置曲目 key 列表（供 UI 内置曲目选择器使用） */
    public static String[] internalKeys() {
        // 只返回**当前游戏版本里真的存在**的内置曲目：INTERNAL_KEYS 是硬编码名单，
        // 换游戏版本后可能多/少（例如某首被删掉），不过滤就会出现「点了没反应」的空条目。
        Seq<String> ok = new Seq<>();
        for (String k : INTERNAL_KEYS) {
            if (internalExists(k)) ok.add(k);
        }
        return ok.toArray(String.class);
    }

    /** 该内置曲目在当前游戏里是否真的存在：Musics 里有这个字段，且资源能取到（不是 null） */
    public static boolean internalExists(String key) {
        if (key == null || key.isEmpty()) return false;
        try {
            java.lang.reflect.Field f = Class.forName("mindustry.gen.Musics").getField(key);
            Object v = f.get(null);
            if (v == null) return false;
            try {
                java.lang.reflect.Method m = v.getClass().getMethod("get");
                return m.invoke(v) != null; // MusicContainer.get() → arc.audio.Music
            } catch (NoSuchMethodException e) {
                return true; // 该版本里直接就是 Music 对象：字段存在即视为存在
            }
        } catch (Throwable t) {
            return false;
        }
    }

    public static int currentIndex() {
        return current;
    }

    public static MusicTrack currentTrack() {
        return (current >= 0 && current < tracks.size) ? tracks.get(current) : null;
    }

    public static MusicTrack trackAt(int index) {
        return (index >= 0 && index < tracks.size) ? tracks.get(index) : null;
    }

    /** 确保内置曲目存在（ClientLoadEvent 时调用，保证 Musics.* 已 load）；逐 key 补齐，删除单首内置后也能恢复 */
    public static void ensureInternalTracks() {
        boolean changed = false;
        // 1) 补齐当前版本存在的内置曲目
        for (String key : internalKeys()) {
            String h = "int-" + key;
            if (indexOfHash(h) < 0) {
                tracks.add(new MusicTrack(MusicTrack.INTERNAL, key, key, h, "musicplayer.type.internal"));
                changed = true;
            }
        }
        // 2) 清掉**当前游戏里已不存在**的内置曲目（换版本/某些曲目被移除时，旧条目会一直挂在
        //    「全部曲目」里，点了没声音）；同时把专辑里指向它们的 hash 一起清掉，避免专辑出现死项。
        //    安全阀：只有「至少能确认一首存在」时才清理——万一将来游戏改了 Musics 的类名/结构，
        //    反射会全部判 false，那时若照常清理就会把用户的内置条目全部删掉（灾难性且难恢复）。
        boolean anyExists = internalKeys().length > 0;
        for (int i = tracks.size - 1; anyExists && i >= 0; i--) {
            MusicTrack t = tracks.get(i);
            if (t == null || !t.isInternal()) continue;
            String key = t.source != null ? t.source : t.name;
            if (internalExists(key)) continue;
            String h = t.cacheHash;
            tracks.remove(i);
            changed = true;
            if (h != null) {
                for (Album a : albums) {
                    if (a != null && a.hashes != null) {
                        while (a.hashes.remove(h)) {}
                    }
                }
            }
            if (current == i) {
                stopLocal();
                clearAb();
                pausedPosition = 0f;
                pausedLength = -1f;
                current = -1;
                Core.settings.put(CFG_LAST, current);
                bcast("stop");
            } else if (current > i) {
                current--;
                Core.settings.put(CFG_LAST, current);
            }
            SiliconLog.log("pruned missing internal track: " + key);
        }
        if (changed) {
            saveTracks();
            saveAlbums();
            shuffleDirty = true;
        }
    }

    public static int indexOfHash(String hash) {
        for (int i = 0; i < tracks.size; i++) {
            if (hash != null && hash.equals(tracks.get(i).cacheHash)) return i;
        }
        return -1;
    }

    public static MusicTrack trackByHash(String hash) {
        int i = indexOfHash(hash);
        return i >= 0 ? tracks.get(i) : null;
    }

    /** 添加自定义曲目（URL 或本地路径）；成功返回曲目，失败/重复返回对应曲目或 null */
    public static MusicTrack addTrack(int type, String source, String name) {
        if (source == null || source.trim().isEmpty()) return null;
        if (type != MusicTrack.URL && type != MusicTrack.LOCAL) return null;
        String src = source.trim();
        // 修复（2026-09-03 rev9）：EXT_WHITELIST 只在「本地文件路径」上强制要求音频扩展名。
        // 此前对所有来源无条件 `EXT_WHITELIST.find(src)`，导致无扩展名/带 query 的 http(s) 直播直链
        // （如 https://host/stream?token=...）连添加都被拒，整套 sniffExt/resolveExt 内容嗅探形同虚设。
        // URL 的真实容器格式本就在下载后按文件头嗅探（sniffExt），故 URL 仅校验 scheme，不再要求扩展名。
        if (type == MusicTrack.LOCAL) {
            if (!EXT_WHITELIST.matcher(src).find()) return null;
        } else if (!(src.startsWith("http://") || src.startsWith("https://"))) {
            return null;
        }
        String hash = Strings.bytesToHex(sha256(src)).substring(0, 16);
        // 曲库容量/来源长度上限：曲目库是持久化设置项，且远程对端可以（经 mp-sync）触发 addTrack，
        // 不封顶时刷不同 URL 就能无界增长每个客户端的设置（并拖慢每次列表重建）。
        if (tracks.size >= MAX_TRACKS) {
            SiliconLog.log("Track library full (" + MAX_TRACKS + "), reject: " + src);
            return null;
        }
        if (src.length() > MAX_SOURCE_LENGTH) {
            SiliconLog.log("Track source too long (" + src.length() + "), reject");
            return null;
        }
        int dup = indexOfHash(hash);
        if (dup >= 0) {
            MusicTrack existed = tracks.get(dup);
            // 重复添加同一源但提供新显示名时，更新名称并持久化，避免“改名不生效”误导
            if (name != null && !name.isEmpty() && !name.equals(existed.name)) {
                existed.name = name;
                saveTracks();
                // 弹窗若开着，刷新列表以显示新名称
                try { silicon.ui.MusicPlayerDialog.refreshIfOpen(); } catch (Exception ignored) {}
            }
            return existed;
        }
        String clean = src;
        int qq = clean.indexOf('?'); if (qq >= 0) clean = clean.substring(0, qq);
        int hh = clean.indexOf('#'); if (hh >= 0) clean = clean.substring(0, hh);
        String displayName = (name != null && !name.isEmpty()) ? name
                : (clean.contains("/") || clean.contains("\\") ? clean.substring(Math.max(clean.lastIndexOf('/'), clean.lastIndexOf('\\')) + 1) : clean);
        if (displayName.length() > MAX_TRACK_NAME_LENGTH) displayName = displayName.substring(0, MAX_TRACK_NAME_LENGTH);
        MusicTrack t = new MusicTrack(type, displayName, src, hash,
                type == MusicTrack.URL ? "musicplayer.type.url" : "musicplayer.type.local");
        tracks.add(t);
        saveTracks();
        invalidateAvailabilityCache(hash);
        if (type == MusicTrack.LOCAL) {
            reconcileAllAlbumRefs();
        }
        shuffleDirty = true; // 曲目库变化 → 随机播放顺序需重建
        return t;
    }

    /** 来源字符串（URL/路径）对应的缓存 hash：SHA-256 前 16 位十六进制。
     *  对端分享 URL 曲目时用它做绑定校验（防缓存投毒）。 */
    public static String hashOf(String source) {
        if (source == null || source.isEmpty()) return null;
        return Strings.bytesToHex(sha256(source)).substring(0, 16);
    }

    /** 下载失败时给用户一个可见提示（主线程调用）。此前失败路径只清队列、不通知，表现为「点播放没反应」。 */
    public static void notifyDownloadFailed(String name, String reason) {
        Log.warn("[SiliconMusic] download failed for " + name + ": " + reason);
        toast("musicplayer.transcodeFail", name == null ? "?" : name);
    }

    /** SHA-256 摘要（16 字节 → 32 hex 字符）供缓存 hash 使用 */
    private static byte[] sha256(String src) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            return md.digest(src.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new byte[16];
        }
    }

    public static void removeTrack(int index) {
        if (index < 0 || index >= tracks.size) return;
        String hash = tracks.get(index).cacheHash;
        if (current == index) {
            stopLocal();
            clearAb();
            pausedPosition = 0f;
            pausedLength = -1f;
            current = -1;
            Core.settings.put(CFG_LAST, current);
            bcast("stop");
        }
        if (current > index) current--;
        tracks.remove(index);
        if (current >= tracks.size) current = -1;
        Core.settings.put(CFG_LAST, current);
        saveTracks();
        invalidateAvailabilityCache(hash);
        // 同步清理专辑与播放列表中对该曲目的全部引用，避免重复残留或孤悬 hash
        for (Album a : albums) {
            if (a != null && a.hashes != null) {
                while (a.hashes.remove(hash)) {}
                a.removeRef(hash);
            }
        }
        saveAlbums();
        boolean plChanged = false;
        while (playlist.remove(hash)) plChanged = true;
        if (plChanged) {
            savePlaylist();
            if (playlist.size == 0 && PLAYLIST_SCOPE.equals(activeAlbum)) {
                activeAlbum = null;
                Core.settings.put(CFG_ALBUM, "");
            }
        }
        boolean favChanged = false;
        while (favorites.remove(hash)) favChanged = true;
        if (favChanged) {
            saveFavorites();
            if (favorites.size == 0 && FAVORITES_SCOPE.equals(activeAlbum)) {
                activeAlbum = null;
                Core.settings.put(CFG_ALBUM, "");
            }
        }
        boolean recChanged = false;
        while (recent.remove(hash)) recChanged = true;
        if (recChanged) {
            saveRecent();
            if (recent.size == 0 && RECENT_SCOPE.equals(activeAlbum)) {
                activeAlbum = null;
                Core.settings.put(CFG_ALBUM, "");
            }
        }
        shuffleDirty = true; // 曲目库变化 → 随机播放顺序需重建
    }

    // ------------------------------------------------------------------
    // 本地播放（播放器控制按钮针对本机 owner 声源）
    // ------------------------------------------------------------------

    public static boolean isPlaying() {
        return playing && !isFadingOut();
    }

    /**
     * 已请求播放、但声源还没就绪（正在转码/解封装/降采样）。
     * <p>
     * 为什么需要：{@code playing} 只在声源真正建好后才置 true，长曲解码要几秒甚至几十秒，
     * 这段时间 UI 若只按 isPlaying 判断，用户点了播放按钮会看到图标毫无变化（以为没反应）。
     * 因此用「未在播放 + 当前曲目正在转码」推出「启动中」，UI 据此把按钮切到暂停图标并压暗。
     */
    public static boolean isStarting() {
        if (playing) return false;
        // 用户在起播阶段按过暂停 → 不再算「启动中」：UI 据此立刻把按钮从「暂停（压暗）」切回「播放」，
        // 点击语义也随之在 pause/resume 之间正确翻转。
        if (pausedByUser) return false;
        MusicTrack t = currentTrack();
        return t != null && (AudioTranscoder.isTranscoding(t.cacheHash) || copyPending.contains(t.cacheHash));
    }

    public static int currentVoiceId() {
        return localVoiceId;
    }

    public static void play(int index) {
        if (index < 0 || index >= tracks.size) return;
        // 不再 gated by enabled：enabled 只控制网络收发（见 setEnabled），本地播放随时可用
        cancelFade();
        pausedPosition = 0f;
        pausedLength = -1f;
        Core.settings.put(CFG_LAST_POS, 0f);
        clearAb();
        // 修复：先设 current 再 stopLocal——stopLocal 可能触发 autoAdvance，若 current 仍是旧值
        // 会跳到「旧current+1」即下一首（如点外部歌曲却跳到 game2）。提前设新 current 防止错跳。
        current = index;
        Core.settings.put(CFG_LAST, current);
        // 用户显式点播 → 清掉该曲的转码失败记录，给它一次重试机会
        // （transcodeFailed 原先只增不减：一次瞬时失败会让这首曲整局都播不了，只能重启游戏）
        MusicTrack re = tracks.get(index);
        if (re != null) {
            transcodeFailed.remove(re.cacheHash);
            reverseFailed.remove(re.cacheHash);
        }
        playbackGen++;
        AudioTranscoder.cancelAll();
        stopLocal();
        wasPlayingBeforePause = false;
        resumeGraceUntilMs = 0L;
        pendingAsyncResumePos = -1f;
        autoAdvancing = false; // 清除推进守卫，防止残留状态影响新曲播放
        beginPlayback(current);
        if (playing) bcast("play");
    }

    public static void play() {
        if (current >= 0) play(current);
    }

    /** 异步回调（下载/转码/降采样/拷贝完成）统一重入起播：按 hash 与代际编号校验当前曲目未被切走或取消 */
    private static void resumeAsyncPlaybackByHash(String hash, int expectedGen) {
        if (expectedGen != playbackGen) return;
        MusicTrack cur = currentTrack();
        if (cur == null || !hash.equals(cur.cacheHash) || playing || pausedByUser) return;
        int idx = indexOfHash(hash);
        if (idx < 0) return;
        float seekTo = pendingAsyncResumePos;
        pendingAsyncResumePos = -1f;
        beginPlayback(idx);
        if (playing) {
            if (seekTo > 0.05f && !isSeekUnreliable()) {
                deferSeek(seekTo);
            }
            setAllRemotePaused(false);
            bcast(seekTo > 0.05f ? "resume" : "play");
        }
    }

    private static void beginPlayback(int index) {
        if (index < 0 || index >= tracks.size) return;
        MusicTrack t = tracks.get(index);
        if (t == null) return;
        final int gen = playbackGen;
        // 新声源重置 seek 可靠性判定、倒序流标记与当前时长热缓存
        seekUnreliable = false;
        streamSeekBroken = false;
        playingReversedStream = false;
        reversedStreamLen = -1f;
        seekVerifyAtMs = 0L;
        seekVerifyTarget = -1f;
        seekVerifyFails = 0;
        cachedTrackLenKey = null;
        if (t.isLocal()) {
            invalidateStaleLocalCache(t);
        }
        Fi file = resolveToPlayableFile(t);
        if ((file == null || !file.exists()) && t.isLocal()) {
            Fi orig = originalLocalFile(t);
            if (orig != null && orig.exists()) file = orig;
        }
        if (file == null || !file.exists()) {
            if (t.isUrl()) {
                final String hash = t.cacheHash;
                MusicNetwork.fetchLocalThenPlay(t, () -> resumeAsyncPlaybackByHash(hash, gen));
                return;
            }
            SiliconLog.log("Cannot resolve " + t.name + " to a local file");
            toast("musicplayer.cannotPlay", t.name);
            return;
        }
        // 内置曲目是 jar 打包资源，无真实磁盘路径，Soloud 与转码器无法直接流式读取 → 先提取为真实缓存文件
        if (t.isInternal()) {
            file = extractInternalToRealFile(file, t.source);
            if (file == null) {
                SiliconLog.log("Cannot extract internal track " + t.name);
                return;
            }
        }
        // 倒放开启时优先使用采样帧级倒序 WAV，由 SoLoud 原生顺播，彻底消除逐帧反向 seek 的卡顿/跳帧
        if (reverse && !reverseFailed.contains(t.cacheHash)) {
            Fi revWav = reversedWav(t.cacheHash);
            if (revWav != null) {
                file = revWav;
                playingReversedStream = true;
                reversedStreamLen = WavDownsampler.durationSeconds(revWav.file());
            } else {
                Fi decodeSrc = transcodedWav(t.cacheHash);
                if (decodeSrc == null) {
                    decodeSrc = file;
                    if (t.isLocal()) {
                        Fi orig = originalLocalFile(t);
                        if (orig != null && orig.exists() && orig.length() > 0) decodeSrc = orig;
                    }
                }
                if (AudioTranscoder.canProduceReverseWav(decodeSrc)) {
                    final String hash = t.cacheHash;
                    Log.info("[Music] reverse wav request hash=" + hash + " from=" + decodeSrc.absolutePath());
                    toast("musicplayer.transcoding", t.name);
                    AudioTranscoder.requestReverse(decodeSrc, hash, () -> {
                        Log.info("[Music] reverse wav ready hash=" + hash);
                        if (reversedWav(hash) == null) {
                            reverseFailed.add(hash);
                        }
                        resumeAsyncPlaybackByHash(hash, gen);
                    }, msg -> {
                        Log.warn("[Music] reverse wav failed hash=" + hash + " : " + msg);
                        reverseFailed.add(hash);
                        resumeAsyncPlaybackByHash(hash, gen);
                    });
                    return;
                }
            }
        }
        if (!playingReversedStream && (t.isUrl() || t.isLocal())) {
            if (needsTranscode(file) && !transcodeFailed.contains(t.cacheHash)) {
                Fi wav = transcodedWav(t.cacheHash);
                Log.info("[Music] play idx=" + index + " name=" + t.name + " hash=" + t.cacheHash
                        + " src=" + file.name() + " cachedWav=" + (wav != null));
                if (wav != null) {
                    long budget = AudioTranscoder.maxWavBytes();
                    if (wav.length() > budget && !isHashInUse(t.cacheHash)
                            && AudioTranscoder.shouldTryShrink(t.cacheHash, budget)) {
                        Log.info("[Music] cached wav over limit, shrinking before playback: " + wav.name());
                        final String hash = t.cacheHash;
                        AudioTranscoder.request(file, hash, () -> resumeAsyncPlaybackByHash(hash, gen), null);
                        return;
                    }
                    file = wav;
                } else if (AudioTranscoder.canHandle(file)) {
                    final String hash = t.cacheHash;
                    final Fi srcFile = file;
                    Fi decodeSrc = file;
                    if (t.isLocal()) {
                        Fi orig = originalLocalFile(t);
                        if (orig != null && orig.exists() && orig.length() > 0) decodeSrc = orig;
                    }
                    final Fi src = decodeSrc;
                    Log.info("[Music] transcode request hash=" + hash + " from=" + src.absolutePath());
                    toast("musicplayer.transcoding", t.name);
                    AudioTranscoder.request(src, hash, () -> {
                        Log.info("[Music] transcode ready hash=" + hash);
                        if (transcodedWav(hash) == null) {
                            Log.warn("[Music] transcode reported ready but wav missing: " + hash);
                            transcodeFailed.add(hash);
                            toast("musicplayer.transcodeFail", t.name);
                            return;
                        }
                        resumeAsyncPlaybackByHash(hash, gen);
                    }, msg -> {
                        Log.warn("[Music] transcode failed hash=" + hash + " : " + msg);
                        transcodeFailed.add(hash);
                        if (isNativePlayable(srcFile.absolutePath()) && isAsciiPath(srcFile.absolutePath())) {
                            Log.info("[Music] fallback to native playback for " + srcFile.name());
                            resumeAsyncPlaybackByHash(hash, gen);
                        } else {
                            toast("musicplayer.transcodeFail", t.name);
                        }
                    });
                    return;
                } else {
                    Log.warn("[Music] no decoder available for " + file.name());
                }
            }
            // 本地原生直播（如 wav/ogg）若原始路径含非 ASCII 字符，在后台线程准备 ASCII 缓存副本，避免阻塞渲染线程
            if (t.isLocal() && !isAsciiPath(file.absolutePath())) {
                Fi cached = cacheFileOf(t);
                if (cached != null && cached.exists() && isAsciiPath(cached.absolutePath())) {
                    file = cached;
                } else {
                    scheduleLocalAsciiCopy(t, file, () -> resumeAsyncPlaybackByHash(t.cacheHash, gen));
                    return;
                }
            }
            // 转码已确认失败：对 flac 这类 SoLoud 根本不能播的格式，别再掉进全量加载（会白读整个文件再报错）
            if (transcodeFailed.contains(t.cacheHash) && !isNativePlayable(file.absolutePath())) {
                Log.warn("[Music] transcode failed earlier, skip Soloud playback for " + file.name());
                playing = false;
                localVoiceId = -1;
                toast("musicplayer.transcodeFail", t.name);
                return;
            }
            if (!isDecodablePath(file.absolutePath())) {
                Log.warn("Blocked play of undecodable " + t.name + " (Soloud decodes ogg/mp3/wav/flac; configure FFmpeg for more)");
                playing = false;
                localVoiceId = -1;
                // UI 反馈：不可解码格式此前静默无反应（问题15「不能播放」无任何提示）
                toast(AudioTranscoder.canHandle(file) ? "musicplayer.transcodeFail" : "musicplayer.needFfmpeg", t.name);
                return;
            }
        }
        Sound snd = null;
        try {
            if (!isAsciiPath(file.absolutePath())) {
                SiliconLog.log("Block playback of non-ASCII path: " + file.name());
                return;
            }
            // flac 实测（2026-09-04，独立进程用游戏同款 arc64.dll natives 验证）：
            // 流式加载可解码/可播放，但 idSeek 后位置归 0（流式 seek 原生损坏，与部分 mp3 流同症）；
            // 全量解码（wavLoadBytes，同步、整曲 PCM 进内存）seek 精确，倒放/A-B 完全可用。
            // 策略：探测时长 ≤600s（PCM 约 210MB 内存上限）走全量加载；超长或探测失败的 flac
            // 退回流式播放并预置 streamSeekBroken（滑杆/±10s 禁用、恢复不回位，也不触发校验停播）。
            boolean fullLoad = file.absolutePath().toLowerCase().endsWith(".flac");
            if (fullLoad) {
                float plen = readLengthFrom(file);
                if (plen <= 0f || plen > 600f) {
                    fullLoad = false;
                    streamSeekBroken = true;
                }
            }
            if (fullLoad) {
                snd = new Sound();
                snd.load(file.readBytes(), false); // false=全量解码（wavLoadBytes），同步完成
                if (snd.getLength() <= 0f) throw new Exception("flac full-load failed (length<=0)");
            } else {
                snd = Sound.createStream(file);
            }
            if (snd == null) {
                SiliconLog.log("createSound returned null for " + file.name());
                toast("musicplayer.playFail", t == null ? "?" : t.name);
                return;
            }
            if (playingReversedStream && reversedStreamLen <= 0f) {
                float sl = snd.getLength();
                if (sl > 0f && !Float.isNaN(sl) && !Float.isInfinite(sl)) reversedStreamLen = sl;
            }
            // 修复（2026-09-03）：把音乐声源挂到 musicBus 而非默认 soundBus——游戏 ESC 暂停时
            // SoundControl 只 setPaused(soundBus)，音乐挂 musicBus 即可在暂停菜单下继续发声，
            // 实现「音乐完全独立于游戏暂停」（需求 Fix 9）。
            float initVol = fadeEnabled ? 0f : effectiveVolume();
            int id = snd.play(initVol, pitch * speed, 0f, false, false, Core.audio.musicBus);
            // soloud 建源失败会返回 -1：此前照样置 playing=true + localVoiceId=-1，UI 显示「正在播放」
            // 而实际没有声音（要等 tick 里 isPlaying(-1) 判否、走完静默窗口才纠正）。这里直接当失败处理。
            if (id < 0) {
                Log.warn("[Music] soloud play() returned -1 for " + file.name());
                try {
                    snd.dispose();
                } catch (Exception ignored) {
                }
                playing = false;
                localVoiceId = -1;
                playingReversedStream = false;
                reversedStreamLen = -1f;
                toast("musicplayer.playFail", t == null ? "?" : t.name);
                return;
            }
            int musicVol = Core.settings.getInt("musicvol", -1);
            Log.info("[Music] voice started id=" + id + " len=" + snd.getLength() + "s file=" + file.name()
                    + " reversed=" + playingReversedStream
                    + " volume=" + effectiveVolume() + " bus=music musicvol=" + musicVol + "%"
                    + (musicVol == 0 ? "  <== game music volume is 0, nothing audible!" : ""));
            Core.audio.setLooping(id, loopMode == LOOP_ONE);
            localVoiceId = id;
            playing = true;
            voiceEverPlayed = false; // 新声源尚未确认进入播放态前不推进
            lastBlipMs = nowMs();
            lastPos = playingReversedStream ? effectiveReversedLen() : 0f; // 新播放初始化 A-B 回绕基线
            lastReversePos = 0f; // 新播放重置降级倒放累积位置
            lastReverseSeekAtMs = 0L;
            startFadeIn();
            recordRecentTrack(t.cacheHash);
            ensureLyricsLoaded(t);
            unregisterLocalVoice();
            Voice v = new Voice();
            v.hash = t.cacheHash;
            v.isLocalOwner = true;
            v.voiceId = id;
            v.sound = snd;
            v.lastX = player == null ? 0f : player.x;
            v.lastY = player == null ? 0f : player.y;
            v.createdAtMs = nowMs();
            voices.add(v);
        } catch (Exception e) {
            // 播放失败时释放刚创建的原生 Sound，避免泄漏
            if (snd != null) {
                try {
                    snd.dispose();
                } catch (Exception ignored) {
                }
            }
            SiliconLog.log("Failed to play " + t.name + ": " + e.getMessage());
            playing = false;
            localVoiceId = -1;
            toast("musicplayer.playFail", t.name);
        }
    }

    private static void unregisterLocalVoice() {
        for (int i = voices.size - 1; i >= 0; i--) {
            if (voices.get(i).isLocalOwner) {
                disposeVoice(voices.get(i));
                voices.remove(i);
            }
        }
    }

    public static void toggle() {
        if (isPlaying() || isStarting()) pause();
        else resume();
    }

    public static void pause() {
        // 起播阶段（转码/解封装中）UI 已经把按钮画成暂停，此时也必须能「暂停」：
        // 原先直接 return，而点击方是 if (isPlaying()) pause(); else resume(); —— 结果是这一下反而又触发 resume()。
        if (!playing) {
            if (isStarting()) {
                playbackGen++;
                pausedByUser = true;
                wasPlayingBeforePause = true;
                Log.info("[Music] pause requested during start (will not auto-play when ready)");
            }
            return;
        }
        // 开启淡入淡出且声源存活时：UI 即刻切为暂停态，音量在 180ms 内平滑淡出至 0 后正式停源
        if (fadeEnabled && localVoiceId >= 0 && !isFadingOut()) {
            fadeInDir = false;
            fadeStartMs = nowMs();
            fadeActive = true;
            pendingAfterFade = MusicPlayer::finishPauseImmediate;
            return;
        }
        cancelFade();
        finishPauseImmediate();
    }

    private static void finishPauseImmediate() {
        if (!playing) return;
        playbackGen++;
        // 记录「暂停前确实在播放」，供 resume 延长慢速外部声源的加载确认窗口
        wasPlayingBeforePause = true;
        if (localVoiceId >= 0) pausedPosition = currentTime();
        if (resumePositionEnabled && pausedPosition > 0.5f) {
            Core.settings.put(CFG_LAST_POS, pausedPosition);
        }
        // 缓存暂停时声源长度：暂停后声源被 stop，trackLength() 无法再从 voice 读取，
        // 对「仅声源可知长度、曲目探测失败」的外部歌曲会回退 -1 → 暂停时进度显示变 0
        float cl = trackLength();
        pausedLength = cl > 0f ? cl : -1f;
        // 暂停本地声源（同时暂停所有远程声源：暂停=全部静音，避免「暂停了还在播别人的」）
        stopLocal();
        // stopLocal 会清 pausedByUser（它是「声源已停」的通用清理），所以这里在它之后重新置位
        pausedByUser = true;
        setAllRemotePaused(true);
        bcast("pause");
    }

    public static void resume() {
        // 若正在淡出暂停中再次点击播放：直接取消淡出并平滑淡回
        if (playing && isFadingOut()) {
            startFadeIn();
            refreshVolumes();
            return;
        }
        if (playing) return;
        cancelFade();
        playbackGen++;
        pausedByUser = false;
        // 从未选曲时优先从当前激活专辑首曲开始，无激活专辑则从全部第 0 首开始
        if (current < 0 && tracks.size > 0) {
            int first = activeAlbum != null ? firstTrackOfAlbum(activeAlbum) : 0;
            current = first >= 0 ? first : 0;
            Core.settings.put(CFG_LAST, current);
        }
        if (current >= 0 && current < tracks.size) {
            float seekTo = pausedPosition;
            pausedPosition = 0f;
            pausedLength = -1f;
            pendingAsyncResumePos = seekTo > 0.05f ? seekTo : -1f;
            if (wasPlayingBeforePause) resumeGraceUntilMs = nowMs() + RESUME_GRACE_MS;
            beginPlayback(current);
            if (playing) {
                pendingAsyncResumePos = -1f;
                if (seekTo > 0.05f && !isSeekUnreliable()) {
                    deferSeek(seekTo);
                }
                setAllRemotePaused(false);
                bcast(seekTo > 0.05f ? "resume" : "play");
            }
            wasPlayingBeforePause = false;
        }
    }

    /** 暂停/恢复所有远程声源（本地静音切换，用于「暂停=全部不响」） */
    private static void setAllRemotePaused(boolean paused) {
        for (Voice v : voices) {
            if (!v.isLocalOwner && v.voiceId >= 0) {
                v.paused = paused;
                try {
                    Core.audio.setPaused(v.voiceId, paused);
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** 记录待应用的恢复进度并夹取在曲末前 0.5s 内（秒）；由 tickLocal 在声源确认存活后应用。
     *  统一通道：resume() 与游戏暂停恢复都用它，避免对"刚建/可能重建"的新声源同步 idSeek 触发原生崩溃 */
    private static void deferSeek(float seconds) {
        float len = trackLength();
        pendingResumeSeek = Math.min(seconds, len > 0f ? Math.max(0f, len - 0.5f) : seconds);
    }

    public static void stopLocal() {
        cancelFade();
        pendingResumeSeek = -1f;
        resumeGraceUntilMs = 0L;
        voiceEverPlayed = false;
        autoAdvancing = false;
        playingReversedStream = false;
        reversedStreamLen = -1f;
        lastReversePos = 0f;
        lastReverseSeekAtMs = 0L;
        // 清理 seek 校验状态（停播后无需再校验旧 seek）
        seekVerifyAtMs = 0L;
        seekVerifyTarget = -1f;
        seekVerifyFails = 0;
        if (localVoiceId >= 0) {
            Core.audio.stop(localVoiceId);
            localVoiceId = -1;
        }
        playing = false;
        // 声源已停 → 不再算「用户暂停中」（pause() 会在本调用之后重新置位）
        pausedByUser = false;
        unregisterLocalVoice();
    }

    /** 公开停止：支持短暂淡出后停止本地、取消在途转码并广播给其他玩家 */
    public static void stop() {
        if (fadeEnabled && playing && localVoiceId >= 0 && !isFadingOut()) {
            fadeInDir = false;
            fadeStartMs = nowMs();
            fadeActive = true;
            pendingAfterFade = () -> stopImmediate(true);
            return;
        }
        stopImmediate(true);
    }

    private static void stopImmediate(boolean clearSavedPos) {
        cancelFade();
        playbackGen++;
        pausedPosition = 0f;
        pausedLength = -1f;
        pendingAsyncResumePos = -1f;
        if (clearSavedPos) Core.settings.put(CFG_LAST_POS, 0f);
        AudioTranscoder.cancelAll();
        stopLocal();
        bcast("stop");
    }

    /** 用户可调音量上限：2.0 表示 200%（100% 为标准档，100–200% 提供 +6 dB 无削波真实增益） */
    public static final float MAX_VOLUME = 2.0f;
    /** 应用到 SoLoud 的数字增益上限（0 dBFS = 1.0）：超过 1.0 会触发 SoLoud CLIP_ROUNDOFF 削波压缩，导致声音变糊且不再变响 */
    private static final float MAX_EFF_VOL = 1.0f;

    public static void setVolume(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) v = 1f;
        volume = clamp(v, 0f, MAX_VOLUME);
        if (volume > 0f && muted) {
            muted = false;
            Core.settings.put(CFG_MUTED, false);
        }
        Core.settings.put(CFG_VOLUME, volume);
        // 统一交给 refreshVolumes 按本地/远程口径应用（含 pan），避免重复 native 调用
        refreshVolumes();
    }

    public static float volume() {
        return volume;
    }

    /**
     * 将用户音量（0..2.0，对应 0%..200%）映射为无削波的 SoLoud 线性增益（0..1.0）：
     * - 0%..100%（0..1.0）：感知平方曲线 {@code 0.5 * v^2}，100% 落在 0.5（-6 dBFS），为 >100% 预留 +6 dB 动态余量；
     * - 100%..200%（1.0..2.0）：指数平滑提升 {@code 0.5 * 2^(v - 1)}，150% ≈ 0.707（+3 dB），200% = 1.0（+6 dB 满幅无失真）。
     * 增益永不超过 1.0（0 dBFS），因此拉高 >100% 会真实增大响度而不会触发削波发糊。
     */
    public static float volumeToGain(float userVol) {
        if (Float.isNaN(userVol) || Float.isInfinite(userVol)) return 0.5f;
        float v = clamp(userVol, 0f, MAX_VOLUME);
        if (v <= 1f) {
            return 0.5f * v * v;
        }
        return clamp(0.5f * (float) Math.pow(2.0, v - 1.0), 0f, MAX_EFF_VOL);
    }

    /** 应用到 Soloud 的实际音量增益（0..1.0，0 dBFS 无削波上限；静音时恒为 0，淡入淡出时平滑缩放） */
    static float effectiveVolume() {
        if (muted) return 0f;
        return clamp(volumeToGain(volume) * currentFadeMultiplier(), 0f, MAX_EFF_VOL);
    }

    public static void setPitch(float p) {
        if (Float.isNaN(p) || Float.isInfinite(p)) p = 1f;
        pitch = clamp(p, 0.1f, 10f);
        Core.settings.put(CFG_PITCH, pitch);
        applyRate();
    }

    public static float pitch() {
        return pitch;
    }

    /** 当前倍速 */
    public static float speed() {
        return speed;
    }

    /** 设置倍速（1/16–16x）；与音高叠加，实际速率 = pitch * speed */
    public static void setSpeed(float s) {
        if (Float.isNaN(s) || Float.isInfinite(s)) s = 1f;
        speed = clamp(s, MIN_SPEED, 16f);
        Core.settings.put(CFG_SPEED, speed);
        applyRate();
    }

    /** 把「音高 * 倍速」的实际速率应用到本机声源；远程声源保持原速，不随本机倍速联动（否则调本机倍速会让别人的音乐也变速） */
    private static void applyRate() {
        float eff = pitch * speed;
        if (localVoiceId >= 0) Core.audio.setPitch(localVoiceId, eff);
        for (Voice v : voices) {
            if (v.isLocalOwner && v.voiceId >= 0) Core.audio.setPitch(v.voiceId, eff);
        }
    }

    // ------------------------------------------------------------------
    // A-B 区间（区间重复）
    // ------------------------------------------------------------------

    public static float abA() {
        return abA;
    }

    public static float abB() {
        return abB;
    }

    /** 是否已设置有效 A-B 区间（两点均已设且相距 > 0.3s） */
    public static boolean hasAb() {
        return abA >= 0f && abB >= 0f && Math.abs(abB - abA) > 0.3f;
    }

    /** 设 A 点（秒）；B 已设为更早位置时不强制顺序，由 hasAb 用 min/max 处理 */
    public static void setAbA(float seconds) {
        abA = seconds < 0f ? -1f : seconds;
        Core.settings.put(CFG_AB_A, abA);
    }

    /** 设 B 点（秒） */
    public static void setAbB(float seconds) {
        abB = seconds < 0f ? -1f : seconds;
        Core.settings.put(CFG_AB_B, abB);
    }

    /** 清除 A-B 区间 */
    public static void clearAb() {
        abA = -1f;
        abB = -1f;
        Core.settings.put(CFG_AB_A, -1f);
        Core.settings.put(CFG_AB_B, -1f);
    }

    /** 切换 A-B 区间：无区间则设置，有则清除（悬浮条/设置按钮快捷开关） */
    public static void toggleAb() {
        if (hasAb()) clearAb();
        else {
            if (!playing || localVoiceId < 0) return;
            float pos = currentTime();
            // 已设 A 未设 B → 设 B
            if (abA >= 0f && abB < 0f) setAbB(pos);
            else setAbA(pos); // 未设或已设 B 未设 A → 重新设 A
        }
    }

    // ------------------------------------------------------------------
    // 播放进度 / 拖动选进度
    // ------------------------------------------------------------------

    /** 当前播放进度（秒）；本地未播放返回 0。音乐独立于游戏暂停（Fix 9）：声源挂 musicBus，
     *  游戏暂停不再冻结进度，直接读声源实时位置 */
    public static float currentTime() {
        // 恢复播放时 pending seek 尚未应用到声源（新流式源需确认存活后才 idSeek）：
        // 此刻 raw 位置还是 0，直接返回会让人看到「进度条先跳到开头再跳回来」。
        // 在 seek 应用前这段时间，按「将要定位到的位置」上报，避免进度条瞬间归零。
        if (pendingResumeSeek >= 0f) return Math.max(0f, pendingResumeSeek);
        if (localVoiceId >= 0) {
            float p = SoloudBridge.getPosition(localVoiceId);
            if (Float.isNaN(p) || Float.isInfinite(p)) return pausedPosition > 0f ? pausedPosition : 0f;
            if (playingReversedStream) return reverseToLogical(p, effectiveReversedLen(), loopMode == LOOP_ONE);
            return Math.max(0f, p);
        }
        // 播放器暂停后 localVoiceId=-1，返回保存的进度
        return pausedPosition > 0f ? pausedPosition : 0f;
    }

    /** 秒 → m:ss 格式化（供悬浮条/时长显示复用） */
    public static String formatTimeSimple(float sec) {
        if (Float.isNaN(sec) || Float.isInfinite(sec) || sec < 0f) sec = 0f;
        int total = (int) sec;
        return (total / 60) + ":" + (total % 60 < 10 ? "0" : "") + (total % 60);
    }

    /** 当前本地曲目总时长（秒）；未知/未播放返回 -1 */
    public static float trackLength() {
        // 渲染线程每帧会被悬浮条/弹窗调用多次：对当前曲目按 hash + 500ms TTL 缓存结果，
        // 避免每帧执行文件存在检查、正则、mkdirs 与反射。
        if (current >= 0 && current < tracks.size) {
            MusicTrack cur = tracks.get(current);
            if (cur != null) {
                String k = cur.cacheHash + "#" + localVoiceId;
                long now = nowMs();
                if (k.equals(cachedTrackLenKey) && (cachedTrackLen > 0f || now - cachedTrackLenAtMs < 500L)) {
                    if (cachedTrackLen > 0f) return cachedTrackLen;
                } else {
                    float len = trackLengthOf(cur);
                    cachedTrackLenKey = k;
                    cachedTrackLen = len;
                    cachedTrackLenAtMs = now;
                    if (len > 0f) return len;
                }
            }
        }
        if (localVoiceId >= 0) {
            for (Voice v : voices) {
                if (v.isLocalOwner && v.sound != null) {
                    float l = v.sound.getLength();
                    if (l > 0f && l < 12f * 3600f && !Float.isInfinite(l) && !Float.isNaN(l)) {
                        cachedTrackLen = l;
                        return l;
                    }
                }
            }
        }
        if (!Float.isNaN(pausedLength) && !Float.isInfinite(pausedLength) && pausedLength > 0f) return pausedLength;
        return -1f;
    }

    /** 列表用：只取已缓存的时长，绝不做 I/O；未缓存则返回 -1 并转后台探测（探测完刷新列表）。 */
    public static float trackLengthCached(MusicTrack t) {
        if (t == null) return -1f;
        try {
            Fi f = t.isInternal() ? cacheFileOf(t) : (t.isUrl() ? cacheFileOf(t) : originalLocalFile(t));
            if (f == null || !f.exists()) return -1f;
            Float c = lengthCache.get(f.absolutePath());
            if (c != null) return c;
            scheduleLengthProbe(t);
        } catch (Exception ignored) {
        }
        return -1f;
    }

    /** 正在后台探测时长的路径集合（避免重复排队） */
    private static final arc.struct.ObjectSet<String> lengthPending = new arc.struct.ObjectSet<>();
    private static final java.util.concurrent.ExecutorService probePool =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread th = new Thread(r, "silicon-music-probe");
                th.setDaemon(true);
                return th;
            });

    /** 纯 Java 时长探测（线程安全：不触碰 lengthCache，不调原生 SoLoud Music.create） */
    private static float probeLengthPureJava(java.io.File file) {
        if (file == null || !file.isFile()) return -1f;
        float probed = silicon.audio.decode.TrackProbe.durationSeconds(file);
        if (probed > 0f) return probed;
        return WavDownsampler.durationSeconds(file);
    }

    /** 后台探测时长（仅跑纯 Java 探测，严禁在后台线程读写 lengthCache 或调用原生 Music.create） */
    private static void scheduleLengthProbe(MusicTrack t) {
        if (t == null) return;
        final Fi f = t.isInternal() ? cacheFileOf(t) : (t.isUrl() ? cacheFileOf(t) : originalLocalFile(t));
        if (f == null || !f.exists()) return;
        final String key = f.absolutePath();
        if (lengthCache.containsKey(key) || lengthPending.contains(key)) return;
        final java.io.File rawFile = f.file();
        lengthPending.add(key);
        probePool.submit(() -> {
            float len = -1f;
            try {
                len = probeLengthPureJava(rawFile);
            } catch (Throwable ignored) {
            } finally {
                final float finalLen = len;
                Core.app.post(() -> {
                    lengthPending.remove(key);
                    try {
                        if (lengthCache.size > 256) lengthCache.clear();
                        lengthCache.put(key, finalLen);
                        if (finalLen > 0f) {
                            cachedTrackLenKey = null;
                            silicon.ui.MusicPlayerDialog.refreshIfOpen();
                        }
                    } catch (Throwable ignored) {
                    }
                });
            }
        });
    }

    public static float trackLengthOf(MusicTrack t) {
        if (t == null) return -1f;
        // 内部曲目：必须提取为真实磁盘文件才能读取时长
        if (t.isInternal()) {
            Fi f = extractInternalToRealFile(resolveToPlayableFile(t), t.source);
            return f == null ? -1f : readLengthFrom(f);
        }
        if (t.isUrl()) {
            Fi f = resolveToPlayableFile(t);
            return f == null ? -1f : readLengthFrom(f);
        }
        // 本地曲目：优先读原始文件（读时长不需要拷贝，ASCII 与否都能读）。
        // 注意：这里**不再**为「显示时长」做整文件 ASCII 拷贝——旧实现会对非 ASCII 路径
        // （如中文名 mp3）当场拷贝整个文件，而列表每次重建（打开面板、切歌、播放/暂停都会重建）
        // 都逐首执行，是面板卡顿的主因。播放时本就会解码/转码到 ASCII 缓存，时长稍后自然可得。
        Fi orig = originalLocalFile(t);
        float len = orig == null ? -1f : readLengthFrom(orig);
        if (len <= 0f) {
            Fi cached = cacheFileOf(t);
            if (cached != null && cached.exists()) {
                len = readLengthFrom(cached);
            }
        }
        return len;
    }

    /** 从指定文件读取时长（秒）；失败返回 -1，结果按文件路径缓存。
     *  注意：Soloud 的 Music.create 对含非 ASCII（如中文）路径会原生 fopen 失败并可能使音频内部锁不一致 → 直接跳过，避免崩溃 */
    private static float readLengthFrom(Fi f) {
        if (f == null || !f.exists()) return -1f;
        String key = f.absolutePath();
        Float cached = lengthCache.get(key);
        if (cached != null) return cached;
        float probed = probeLengthPureJava(f.file());
        if (probed > 0f) {
            if (lengthCache.size > 256) lengthCache.clear();
            lengthCache.put(key, probed);
            return probed;
        }
        if (!isAsciiPath(key) || !isDecodablePath(key)) {
            // 负结果也缓存，避免每帧反复打开同一个不可探测文件读盘
            if (lengthCache.size > 256) lengthCache.clear();
            lengthCache.put(key, -1f);
            return -1f;
        }
        if (f.length() > LENGTH_READ_SIZE_LIMIT) {
            Log.warn("[SiliconMusic] file too large for length probe: " + f.name() + " (" + f.length() + " bytes)");
            if (lengthCache.size > 256) lengthCache.clear();
            lengthCache.put(key, -1f);
            return -1f;
        }
        float len = -1f;
        try {
            arc.audio.Music m = arc.audio.Music.create(f);
            try {
                len = m.getLength();
            } finally {
                m.dispose();
            }
        } catch (Exception e) {
            Log.warn("[SiliconMusic] length probe failed for " + f.name() + ": " + e.getMessage());
        }
        if (len <= 0f) {
            Log.warn("[SiliconMusic] length probe returned invalid value for " + f.name() + ": " + len);
        }
        if (lengthCache.size > 256) lengthCache.clear();
        lengthCache.put(key, len);
        return len;
    }

    /** 路径扩展名是否可由 Soloud 内置解码器解码（ogg/mp3/wav） */
    private static boolean isDecodablePath(String path) {
        if (path == null) return false;
        path = path.trim();
        return DECODABLE_EXT.matcher(path).find();
    }

    /** 路径是否全为 ASCII（可安全交给 Soloud 原生 fopen） */
    private static boolean isAsciiPath(String path) {
        if (path == null) return false;
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c > 0x7f) return false;
        }
        return true;
    }

    /** 列表用：只取已缓存的文件大小，绝不在渲染线程做磁盘 I/O 或解压内置音频；未命中时异步探测并刷新列表 */
    public static long trackSizeCached(MusicTrack t) {
        if (t == null) return -1L;
        String key = t.cacheHash != null ? t.cacheHash : t.source;
        if (key == null || key.isEmpty()) return -1L;
        Long cached = sizeCache.get(key);
        if (cached != null) return cached;
        scheduleSizeProbe(t, key);
        return -1L;
    }

    private static void scheduleSizeProbe(MusicTrack t, String key) {
        if (sizePending.contains(key)) return;
        sizePending.add(key);
        probePool.submit(() -> {
            long sz = -1L;
            try {
                sz = trackSizeOf(t);
            } catch (Throwable ignored) {
            } finally {
                final long finalSize = sz;
                Core.app.post(() -> {
                    sizePending.remove(key);
                    try {
                        if (finalSize > 0L) {
                            if (sizeCache.size > 512) sizeCache.clear();
                            sizeCache.put(key, finalSize);
                            silicon.ui.MusicPlayerDialog.refreshIfOpen();
                        }
                    } catch (Throwable ignored) {
                    }
                });
            }
        });
    }

    /** 指定曲目本地文件大小（字节）；不可用时返回 -1。本地曲目直接读原始文件，不触发缓存拷贝 */
    public static long trackSizeOf(MusicTrack t) {
        if (t == null) return -1L;
        if (t.isInternal()) {
            Fi f = extractInternalToRealFile(resolveToPlayableFile(t), t.source);
            return f != null && f.exists() ? f.length() : -1L;
        }
        if (t.isLocal()) {
            Fi orig = originalLocalFile(t);
            if (orig != null && orig.exists()) return orig.length();
            Fi c = cacheFileOf(t);
            return c != null && c.exists() ? c.length() : -1L;
        }
        Fi f = resolveToPlayableFile(t);
        return f != null && f.exists() ? f.length() : -1L;
    }

    /** 解析本地曲目的原始源文件（不做任何缓存拷贝）；不存在或为目录返回 null */
    public static Fi originalLocalFile(MusicTrack t) {
        if (t == null || !t.isLocal() || t.source == null) return null;
        try {
            Fi abs = Core.files.absolute(t.source);
            if (abs != null && abs.exists() && !abs.isDirectory()) return abs;
            Fi loc = Core.files.local(t.source);
            if (loc != null && loc.exists() && !loc.isDirectory()) return loc;
        } catch (Exception ignored) {}
        return null;
    }

    /** 相对当前进度增减（秒）：暂停态/游戏暂停态改保存进度，播放态 seek 并夹取在范围内 */
    public static void seekRelative(float delta) {
        if (Float.isNaN(delta) || Float.isInfinite(delta)) return;
        float len = trackLength();
        float pos = currentTime() + delta;
        if (len > 0f && len < 12f * 3600f) {
            pos = arc.math.Mathf.clamp(pos, 0f, Math.max(0f, len - 0.5f));
        } else {
            pos = Math.max(0f, pos);
        }
        seek(pos);
    }

    /** 拖动到指定进度（秒）：播放中直接 seek 流式声源；播放器暂停时只改保存进度（恢复后从该处继续） */
    public static void seek(float seconds) {
        if (Float.isNaN(seconds) || Float.isInfinite(seconds)) seconds = 0f;
        if (seconds < 0f) seconds = 0f;
        // 该声源 seek 已被判不可靠（此前校验失败或超长 flac 流式预置）：忽略一切拖动/快进快退，避免反复落入错误位置
        if (isSeekUnreliable()) return;
        // 夹取在轨道末尾前 0.5 秒内，防止 seek 到末尾导致流立即结束触发跳歌
        float len = trackLength();
        // 修复：对「真实时长未知(-1)」或「异常大值(>12h)」的外部歌曲，不按假长度夹取，
        // 仅限 0..当前进度+30s（保守上限），防止 seek 到天文数字进度
        if (len > 0f && len < 12f * 3600f) {
            seconds = Math.min(seconds, Math.max(0f, len - 0.5f));
        } else {
            // 未知/不可靠长度：保守限制，只允许向后最多 30 秒
            float cur = currentTime();
            seconds = Math.min(seconds, Math.max(0f, cur + 30f));
        }
        pausedPosition = seconds;
        lastSeekAtMs = nowMs();
        if (reverse) lastReversePos = Math.max(0f, seconds);
        if (localVoiceId >= 0) {
            if (Core.audio.isPlaying(localVoiceId) && nowMs() - lastBlipMs >= VOICE_SEEK_GUARD_MS) {
                float rawTarget = playingReversedStream ? logicalToReverse(seconds, effectiveReversedLen(), pitch * speed) : seconds;
                SoloudBridge.seek(localVoiceId, rawTarget);
                if (!reverse) scheduleSeekVerify(seconds);
            } else {
                deferSeek(seconds);
            }
        }
    }

    /** 记录待校验的 seek：350ms 后由 tickLocal 读回真实位置比对（两次不匹配判不可靠） */
    private static void scheduleSeekVerify(float target) {
        if (!SoloudBridge.available()) return;
        seekVerifyTarget = target;
        seekVerifyAtMs = nowMs() + 350L;
        seekVerifyFails = 0;
    }

    /** 当前声源的进度定位（seek）是否已被判定不可靠（UI 据此禁用拖动/快进快退） */
    public static boolean isSeekUnreliable() {
        return seekUnreliable || streamSeekBroken;
    }

    /** 游戏内 UI 提示（音频层无场景依赖，仅在客户端且 UI 就绪时弹出；失败静默） */
    private static void toast(String bundleKey, String arg) {
        try {
            if (mindustry.Vars.ui == null) return;
            String msg;
            if (arg != null) msg = Core.bundle.format(bundleKey, arg);
            else {
                msg = Core.bundle.get(bundleKey);
                if (msg == null || msg.contains("??")) msg = bundleKey;
            }
            mindustry.Vars.ui.hudfrag.showToast(msg);
        } catch (Exception ignored) {
        }
    }

    /**
     * 将旧版/任意循环模式配置值平滑映射到当前 3 档：
     * 旧 0（关闭）/ 1（列表）/ 4（单停）及越界脏值 → {@link #LOOP_LIST}（顺序）；
     * 旧 2（单曲） → {@link #LOOP_ONE}（单曲循环）；
     * 旧 3（乱序）/ 5（真随机） → {@link #LOOP_SHUFFLE}（随机）。
     */
    public static int normalizeLoopMode(int raw) {
        switch (raw) {
            case LOOP_ONE:
                return LOOP_ONE;
            case LOOP_SHUFFLE:
            case 5: // 旧 LOOP_RANDOM（真随机）→ 随机
                return LOOP_SHUFFLE;
            default: // 旧 0(关闭) / 1(列表) / 4(单停) 及越界值 → 顺序
                return LOOP_LIST;
        }
    }

    /** 3 档切换顺序：顺序(1) → 随机(3) → 单曲循环(2) → 顺序(1) */
    public static int nextLoopMode(int mode) {
        switch (normalizeLoopMode(mode)) {
            case LOOP_LIST:
                return LOOP_SHUFFLE;
            case LOOP_SHUFFLE:
                return LOOP_ONE;
            default:
                return LOOP_LIST;
        }
    }

    public static void setLoopMode(int mode) {
        loopMode = normalizeLoopMode(mode);
        Core.settings.put(CFG_LOOP, loopMode);
        if (localVoiceId >= 0) Core.audio.setLooping(localVoiceId, loopMode == LOOP_ONE);
        if (loopMode == LOOP_SHUFFLE) {
            shuffleDirty = true; // 进入随机模式时重建顺序（含当前曲目首次进入的起点）
        } else {
            shuffleOrder.clear();
        }
    }

    public static int loopMode() {
        return loopMode;
    }

    public static void cycleLoopMode() {
        setLoopMode(nextLoopMode(loopMode));
    }

    public static boolean isReverse() {
        return reverse;
    }

    /** 切换倒放：正在播放时无缝切换到倒序/正向流并保持当前逻辑进度，避免逐帧 seek 卡顿 */
    public static void toggleReverse() {
        float curLogical = (playing || pausedByUser) ? currentTime() : -1f;
        boolean wasActive = playing || isStarting();
        reverse = !reverse;
        Core.settings.put(CFG_REVERSE, reverse);
        if (wasActive && current >= 0 && current < tracks.size) {
            playbackGen++;
            AudioTranscoder.cancelAll();
            pendingAsyncResumePos = curLogical > 0.05f ? curLogical : -1f;
            stopLocal();
            beginPlayback(current);
            if (playing) {
                pendingAsyncResumePos = -1f;
                if (curLogical > 0.05f && !isSeekUnreliable()) {
                    deferSeek(curLogical);
                }
            }
        } else if (reverse) {
            lastReversePos = Math.max(0f, curLogical);
            lastReverseSeekAtMs = 0L;
        }
    }

    public static void next() {
        // 不再被 enabled 门控：总开关只管网络收发，本地切歌应当照常可用（与 play/resume 语义一致）
        if (tracks.size == 0) return;
        if (advanceSafely(1)) bcast("next");
    }

    public static void prev() {
        if (tracks.size == 0) return;
        if (advanceSafely(-1)) bcast("next");
    }

    /** 广播本机播放状态变化给其他玩家（经 MusicNetwork） */
    private static void bcast(String op) {
        if (!initialized) return;
        MusicNetwork.notifyLocalChanged(op);
    }

    /** 地图切换后若本机仍在播放，重广播当前曲目给新地图玩家（供 MusicNetwork.reset 调用），防远端失去声源 */
    static void reBroadcastIfPlaying() {
        if (playing && canShare() && current >= 0) {
            bcast("play");
        }
    }

    // ------------------------------------------------------------------
    // 曲目解析为可播放 Fi（本地缓存优先复用）
    // ------------------------------------------------------------------

    /** 解析为可播放的本地 Fi：内置→jar 内 music/；URL/LOCAL→优先已缓存文件，本地曲目无缓存时直接返回原始源文件（不做渲染线程整文件拷贝） */
    public static Fi resolveToPlayableFile(MusicTrack t) {
        if (t == null) return null;
        if (t.isInternal()) {
            arc.audio.Music m = internalMusic(t.source);
            return m == null ? null : m.file;
        }
        Fi cached = cacheFileOf(t);
        if (cached != null && cached.exists()) return cached;
        if (t.isLocal()) {
            return originalLocalFile(t);
        }
        return null; // URL 未缓存由网络层下载
    }

    /** 校验本地源文件指纹（大小 + 修改时间）：同路径被用户覆盖更新时自动失效旧的缓存副本与转码/倒序 WAV */
    private static void invalidateStaleLocalCache(MusicTrack t) {
        if (t == null || !t.isLocal() || t.cacheHash == null || t.cacheHash.isEmpty()) return;
        Fi orig = originalLocalFile(t);
        if (orig == null || !orig.exists()) return;
        try {
            String sig = orig.length() + ":" + orig.lastModified();
            Fi sigFile = wavCacheFile(t.cacheHash + ".sig");
            boolean stale = false;
            if (sigFile.exists()) {
                String oldSig = sigFile.readString().trim();
                if (!sig.equals(oldSig)) stale = true;
            } else {
                Fi cached = cacheFileOf(t);
                if (cached != null && cached.exists() && cached.length() != orig.length()) {
                    stale = true;
                }
            }
            if (stale) {
                Log.info("[Music] local file modified, invalidating stale cache for " + t.name + " (" + t.cacheHash + ")");
                try { wavCacheFile(t.cacheHash + ".wav").delete(); } catch (Exception ignored) {}
                try { wavCacheFile(t.cacheHash + ".rev.wav").delete(); } catch (Exception ignored) {}
                evictHashVariants(t.cacheHash, null);
                hashExt.remove(t.cacheHash);
                lengthCache.remove(orig.absolutePath());
                sizeCache.remove(t.cacheHash);
                transcodeFailed.remove(t.cacheHash);
                reverseFailed.remove(t.cacheHash);
            }
            if (stale || !sigFile.exists()) {
                sigFile.parent().mkdirs();
                sigFile.writeString(sig, false);
            }
        } catch (Exception ignored) {
        }
    }

    /** 后台线程将非 ASCII 本地文件复制到 ASCII 缓存路径，完成后在主线程回调 onReady */
    private static void scheduleLocalAsciiCopy(MusicTrack t, Fi src, Runnable onReady) {
        if (t == null || src == null || t.cacheHash == null) return;
        final String hash = t.cacheHash;
        if (copyPending.contains(hash)) return;
        copyPending.add(hash);
        probePool.submit(() -> {
            Fi copied = null;
            try {
                copied = localAsciiCopy(t, src);
            } catch (Throwable ignored) {
            } finally {
                final Fi result = copied;
                Core.app.post(() -> {
                    copyPending.remove(hash);
                    if (result != null && result.exists()) {
                        sizeCache.remove(hash);
                        if (onReady != null) onReady.run();
                    } else {
                        SiliconLog.log("Cannot prepare ASCII cache copy for " + t.name);
                        toast("musicplayer.cannotPlay", t.name);
                    }
                });
            }
        });
    }

    /** 把本地文件内容复制到 ASCII 安全的缓存路径（<hash>.<真实ext>），供 Soloud 流式读取；失败返回 null */
    private static Fi localAsciiCopy(MusicTrack t, Fi src) {
        try {
            // 读文件头嗅探真实容器格式（本地文件扩展名可能与内容不符 → 按内容落盘才能被 Soloud 识别解码）
            String ext = extensionFrom(t.source);
            try (java.io.InputStream in = src.read()) {
                // 探测窗口放大到 1MB，覆盖带大 ID3v2 tag（封面等可达数百 KB）的 mp3 —— 之前只读 16/4096 字节，tag 内找不到帧同步会误 null
                byte[] probe = new byte[PROBE_WINDOW];
                int n = in.read(probe);
                if (n > 8) {
                    byte[] h = new byte[n];
                    System.arraycopy(probe, 0, h, 0, n);
                    String sn = sniffExt(h);
                    if (sn != null) ext = sn;
                }
            }
            String e = ext == null ? ".ogg" : ext;
            evictHashVariants(t.cacheHash, e);
            Fi out = cacheFileForHash(t.cacheHash, e);
            // 本地副本也受体积上限约束：本源超限时不再整份拷进缓存（否则几 GB 的本地文件会把缓存盘占满，
            // 而且拷贝期间播放路径一直阻塞）；这类文件走「解码/流式」路径即可。
            try {
                if (src.length() > LENGTH_PROBE_SIZE_LIMIT) {
                    SiliconLog.log("skip ascii cache copy (source too large: " + src.length() + "B) " + src.name());
                    return null;
                }
            } catch (Exception ignored) {
            }
            if (out.exists()) {
                // 本地文件内容可能已更新但路径 hash 不变（hash 取路径字符串），若源文件大小与缓存不一致则视为过期，删旧后重拷
                try { if (src.length() == out.length()) return out; else out.delete(); } catch (Exception ignored) { return out; }
            }
            out.parent().mkdirs();
            // 修复：改流式拷贝，不再 `out.write(src.read(), false)` 把整文件读入内存——
            // 大本地文件（≥50MB）在播放路径经 resolveToPlayableFile→localAsciiCopy 时整读会 OOM。
            // Streams.copy 内部用复用缓冲逐块写入，稳占内存且大文件也能放。
            try (InputStream in = src.read(); OutputStream os = out.write(false)) {
                Streams.copy(in, os);
            }
            // 拷贝也会撑大缓存：抄完立刻按预算淘汰（此前只有分块收齐/URL 写入两条路径会淘汰）
            enforceCacheBudget();
            hashExt.put(t.cacheHash, e);
            return out.exists() ? out : null;
        } catch (Exception e) {
            SiliconLog.log("Local ascii-copy fail " + t.name + ": " + e.getMessage());
            return null;
        }
    }

    private static arc.audio.Music internalMusic(String key) {
        try {
            java.lang.reflect.Field f = mindustry.gen.Musics.class.getField(key);
            return (arc.audio.Music) f.get(null);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 将 jar 打包的内置音频资源提取为真实磁盘缓存文件（Soloud 只能按磁盘路径流式读取）。
     * 以 source 键缓存，仅首次提取一次；返回可直接 createStream 的真实 Fi，失败返回 null。
     */
    private static Fi extractInternalToRealFile(Fi jarFile, String key) {
        if (jarFile == null) return null;
        try {
            String name = jarFile.name();
            String ext = (name != null && name.contains("."))
                    ? name.substring(name.lastIndexOf('.')) : ".ogg";
            Fi out = cacheFile("int-" + key + ext);
            if (!out.exists()) {
                byte[] data = jarFile.readBytes();
                if (data == null || data.length == 0) return null;
                out.writeBytes(data, false);
            }
            return out.exists() ? out : null;
        } catch (Exception e) {
            SiliconLog.log("Extract internal " + key + " fail: " + e.getMessage());
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 本地缓存（文件名统一 `<hash>.<真实扩展名>`，扩展名从源/协议得出，
    // 避免 mp3/wav 被 Soloud 按 .ogg 错误解码）
    // ------------------------------------------------------------------

    /** hash → 真实扩展名（供网络接收侧在分块落盘/查询时还原文件名） */
    private static final ObjectMap<String, String> hashExt = new ObjectMap<>();

    public static Fi cacheFileOf(MusicTrack t) {
        // 优先按已登记/已扫描出的真实扩展名找缓存：URL 无扩展名或下载内容是另种格式时，
        // 落盘文件扩展名可能与 t.source 推导的不同（如 URL 无扩展名、内容实为 mp3），必须用 resolveExt 对齐
        String e = resolveExt(t.cacheHash);
        return cacheFile(t.cacheHash + (e != null ? e : extensionFrom(t.source)));
    }

    /** 登记某 hash 的真实扩展名（网络接收侧写/查缓存前调用） */
    public static void registerHashExt(String hash, String ext) {
        if (hash == null || hash.isEmpty()) return;
        hashExt.put(hash, normalizeExt(ext));
    }

    public static boolean hasCache(String hash) {
        String ext = resolveExt(hash);
        return ext != null && cacheFile(hash + ext).exists();
    }

    public static boolean hasCache(String hash, String ext) {
        String e = normalizeExt(ext);
        return cacheFile(hash + e).exists();
    }

    public static Fi cacheFileForHash(String hash) {
        String ext = resolveExt(hash);
        if (ext == null) return null;
        return cacheFile(hash + ext);
    }

    public static Fi cacheFileForHash(String hash, String ext) {
        return cacheFile(hash + normalizeExt(ext));
    }

    /** 分块接收暂存文件（未收齐前不视为正式缓存，防止半截文件被当作有效缓存） */
    public static Fi stagingFile(String hash) {
        return cacheFile(hash + ".part");
    }

    /** 分块全部收齐后：把暂存文件重命名为正式缓存 `<hash>.<ext>` 并登记扩展名（先按内容头修正扩展名） */
    public static boolean finalizeCache(String hash, String ext) {
        try {
            String e = (ext == null || ext.isEmpty()) ? resolveExt(hash) : normalizeExt(ext);
            Fi staging = stagingFile(hash);
            if (staging == null || !staging.exists()) return false;
            // 嗅探收集到的文件内容头，与实际容器格式不一致则落到正确扩展名（如 owner 广播的 ext 与真实格式不符）
            String sn = sniffFileExt(staging);
            if (sn != null) e = sn;
            evictHashVariants(hash, e);
            Fi finalFile = cacheFileForHash(hash, e);
            staging.moveTo(finalFile);
            hashExt.put(hash, e);
            sizeCache.remove(hash);
            invalidateAvailabilityCache(hash);
            reconcileAllAlbumRefs();
            enforceCacheBudget(); // 收下一个文件后按预算淘汰旧缓存，避免无限占盘
            return finalFile.exists();
        } catch (Exception ex) {
            SiliconLog.log("Cache finalize fail " + hash + ": " + ex.getMessage());
            return false;
        }
    }

    /** 读取文件头嗅探扩展名（供暂存收齐/本地复制用），失败返回 null */
    private static String sniffFileExt(Fi f) {
        try (java.io.InputStream in = f.read()) {
            byte[] head = new byte[PROBE_WINDOW];
            int n = in.read(head);
            if (n < 12) return null;
            byte[] h = new byte[n];
            System.arraycopy(head, 0, h, 0, n);
            return sniffExt(h);
        } catch (Exception e) {
            return null;
        }
    }

    /** 清理残留的未完成分块暂存与转码/降采样临时文件 */
    public static void cleanupStagingFiles() {
        try {
            Fi dir = cacheRoot();
            if (dir != null && dir.isDirectory()) {
                for (Fi f : dir.list()) {
                    if (f != null && "part".equalsIgnoreCase(f.extension())) f.delete();
                }
                Fi wavDir = dir.child("wav");
                if (wavDir.isDirectory()) {
                    for (Fi f : wavDir.list()) {
                        if (f == null) continue;
                        String ext = f.extension();
                        if ("part".equalsIgnoreCase(ext) || "shrink".equalsIgnoreCase(ext)) f.delete();
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    /** 解析 hash 对应缓存文件的真实扩展名：命中登记表直接返回，否则扫描磁盘 `<hash>.*`；磁盘无文件时返回 null（不污染登记表为 .ogg） */
    private static String resolveExt(String hash) {
        if (hash == null || hash.isEmpty()) return null;
        String known = hashExt.get(hash);
        if (known != null) return known;
        try {
            Fi dir = cacheRoot();
            if (dir != null && dir.isDirectory()) {
                for (Fi f : dir.list()) {
                    if (f != null && "part".equalsIgnoreCase(f.extension())) continue;
                    if (f != null && f.nameWithoutExtension().equals(hash)) {
                        String e = f.extension();
                        String ext = (e == null || e.isEmpty()) ? ".ogg" : ("." + e.toLowerCase());
                        hashExt.put(hash, ext);
                        return ext;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String normalizeExt(String ext) {
        if (ext == null || ext.isEmpty()) return ".ogg";
        return ext.charAt(0) == '.' ? ext.toLowerCase() : "." + ext.toLowerCase();
    }

    public static String extensionFrom(String source) {
        source = source == null ? "" : source;
        int q = source.indexOf('?');
        if (q >= 0) source = source.substring(0, q);
        int h = source.indexOf('#');
        if (h >= 0) source = source.substring(0, h);
        int dot = source.lastIndexOf('.');
        if (dot >= 0) {
            String e = source.substring(dot).toLowerCase();
            if (e.equals(".mp3")) return ".mp3";
            if (e.equals(".wav")) return ".wav";
            if (e.equals(".flac")) return ".flac";
            if (e.equals(".m4a")) return ".m4a";
            if (e.equals(".mp4")) return ".mp4";
            if (e.equals(".wma")) return ".wma";
            if (e.equals(".aac")) return ".aac";
            if (e.equals(".opus")) return ".opus";
        }
        return ".ogg";
    }

    /** 写缓存（URL 下载 / 二进制共享落地统一走这里）；先嗅探真实格式修正扩展名，再按真实扩展名命名 */
    static boolean writeCacheBytes(String hash, byte[] data) {
        String ext = hashExt.get(hash, ".ogg");
        return writeCacheBytes(hash, ext, data);
    }

    static boolean writeCacheBytes(String hash, String ext, byte[] data) {
        if (hash == null || hash.isEmpty() || data == null || data.length == 0) return false;
        try {
            // 按文件内容轮廓嗅探真实格式：URL/流式链接缺少扩展名或内容与后缀不符时，落到正确扩展名才能被 Soloud 解码
            String detected = sniffExt(data);
            if (detected != null) ext = detected;
            String e = ext == null ? ".ogg" : ext;
            evictHashVariants(hash, e);
            Fi file = cacheFileForHash(hash, e);
            try (OutputStream out = file.write(false)) {
                out.write(data);
            }
            hashExt.put(hash, e);
            sizeCache.remove(hash);
            invalidateAvailabilityCache(hash);
            reconcileAllAlbumRefs();
            // 写完立即按预算淘汰：此前 enforceCacheBudget() 只在「分块收齐」路径调用，
            // URL 下载这条主要的增长来源完全不受 512MB/512 文件预算约束（对端可控 → 磁盘可被刷满）。
            enforceCacheBudget();
            return true;
        } catch (Exception e) {
            SiliconLog.log("Cache write fail " + hash + ": " + e.getMessage());
            return false;
        }
    }

    /** 删除该 hash 下除 keepExt 以外的旧缓存变体（<hash>.mp3/.ogg 并存会令扫描取到过期文件） */
    private static void evictHashVariants(String hash, String keepExt) {
        try {
            Fi dir = cacheRoot();
            if (dir == null || !dir.isDirectory()) return;
            for (Fi f : dir.list()) {
                if (f == null || !hash.equals(f.nameWithoutExtension())) continue;
                if ("part".equalsIgnoreCase(f.extension())) continue;
                if (keepExt != null && keepExt.equalsIgnoreCase("." + f.extension())) continue;
                f.delete();
            }
        } catch (Exception ignored) {
        }
    }

    /** 按文件头嗅探真实容器格式：先识别强魔数（Ogg/Opus/FLAC/MP4/WAV/ASF-WMA/ADTS-AAC），再严格校验 MPEG 帧头 */
    private static String sniffExt(byte[] head) {
        if (head == null || head.length < 12) return null;
        if (startsWith(head, "OggS")) {
            if (head.length >= 36 && startsWith(head, 28, "OpusHead")) return ".opus";
            return ".ogg";
        }
        if (startsWith(head, "fLaC")) return ".flac";
        if (startsWith(head, 4, "ftyp")) return ".m4a";
        if (startsWith(head, "RIFF") && head[8] == 'W' && head[9] == 'A' && head[10] == 'V' && head[11] == 'E') {
            return ".wav";
        }
        // ASF / WMA GUID: 30 26 B2 75 8E 66 CF 11
        if ((head[0] & 0xFF) == 0x30 && (head[1] & 0xFF) == 0x26 && (head[2] & 0xFF) == 0xB2 && (head[3] & 0xFF) == 0x75
                && (head[4] & 0xFF) == 0x8E && (head[5] & 0xFF) == 0x66 && (head[6] & 0xFF) == 0xCF && (head[7] & 0xFF) == 0x11) {
            return ".wma";
        }
        // ID3v2：跳过整段 tag（含 v2.4 footer 10B）后再判断 ADTS / MPEG
        int audioOff = 0;
        if (startsWith(head, "ID3") && head.length >= 10) {
            int size = ((head[6] & 0x7F) << 21) | ((head[7] & 0x7F) << 14) | ((head[8] & 0x7F) << 7) | (head[9] & 0x7F);
            int footer = ((head[5] & 0x10) != 0) ? 10 : 0;
            audioOff = 10 + size + footer;
            if (audioOff >= head.length) return null;
        }
        if (startsWith(head, audioOff, "fLaC")) return ".flac";
        if (isAdtsFrameAt(head, audioOff)) return ".aac";
        if (findMpegFrame(head, audioOff)) return ".mp3";
        return null;
    }

    /** 检查 head[off..] 是否为合法 ADTS AAC 帧头（0xFFF 同步字 + layer==00 + 合法采样率与帧长） */
    private static boolean isAdtsFrameAt(byte[] head, int off) {
        if (off < 0 || off + 7 > head.length) return false;
        int b0 = head[off] & 0xFF;
        int b1 = head[off + 1] & 0xFF;
        if (b0 != 0xFF || (b1 & 0xF6) != 0xF0) return false; // 12-bit sync + layer == 00
        int freqIdx = (head[off + 2] >> 2) & 0x0F;
        int frameLen = ((head[off + 3] & 0x03) << 11) | ((head[off + 4] & 0xFF) << 3) | ((head[off + 5] & 0xE0) >> 5);
        int hdrLen = (b1 & 0x01) != 0 ? 7 : 9;
        return freqIdx < 13 && frameLen > hdrLen;
    }

    /** 严格校验 MPEG 音频帧头（拒绝 ADTS layer=00、非法 version/bitrate/sampleRate，并在缓冲区允许时校验下一帧同步） */
    private static boolean findMpegFrame(byte[] head, int start) {
        int n = Math.min(head.length, PROBE_WINDOW);
        int scanEnd = Math.min(n, start + 16384); // 仅在音频起始 16KB 窗口找同步，防 1MB 随机二进制误命中
        for (int i = start; i + 4 <= scanEnd; i++) {
            int frameLen = mpegFrameLength(head, i);
            if (frameLen <= 0) continue;
            int next = i + frameLen;
            if (next + 4 <= n) {
                if (mpegFrameLength(head, next) > 0) return true;
            } else {
                return true;
            }
        }
        return false;
    }

    private static int mpegFrameLength(byte[] b, int i) {
        if ((b[i] & 0xFF) != 0xFF) return -1;
        int b1 = b[i + 1] & 0xFF;
        if ((b1 & 0xE0) != 0xE0) return -1;
        int ver = (b1 >> 3) & 0x03;     // 0=MPEG2.5, 1=reserved, 2=MPEG2, 3=MPEG1
        int layer = (b1 >> 1) & 0x03;   // 0=reserved(ADTS), 1=L3, 2=L2, 3=L1
        if (ver == 1 || layer == 0) return -1;
        int b2 = b[i + 2] & 0xFF;
        int brIdx = (b2 >> 4) & 0x0F;
        int srIdx = (b2 >> 2) & 0x03;
        int pad = (b2 >> 1) & 0x01;
        if (brIdx == 0 || brIdx == 15 || srIdx == 3) return -1;
        int[] srTbl = ver == 3 ? new int[]{44100, 48000, 32000}
                : (ver == 2 ? new int[]{22050, 24000, 16000} : new int[]{11025, 12000, 8000});
        int sr = srTbl[srIdx];
        int kbps;
        if (ver == 3) {
            if (layer == 3) kbps = new int[]{0,32,64,96,128,160,192,224,256,288,320,352,384,416,448}[brIdx];
            else if (layer == 2) kbps = new int[]{0,32,48,56,64,80,96,112,128,160,192,224,256,320,384}[brIdx];
            else kbps = new int[]{0,32,40,48,56,64,80,96,112,128,160,192,224,256,320}[brIdx];
        } else {
            if (layer == 3) kbps = new int[]{0,32,48,56,64,80,96,112,128,144,160,176,192,224,256}[brIdx];
            else kbps = new int[]{0,8,16,24,32,40,48,56,64,80,96,112,128,144,160}[brIdx];
        }
        int len = layer == 3
                ? ((12 * kbps * 1000 / sr + pad) * 4)
                : (((layer == 1 && ver != 3 ? 72 : 144) * kbps * 1000 / sr) + pad);
        return len >= 24 ? len : -1;
    }

    private static boolean startsWith(byte[] b, String s) {
        if (b.length < s.length()) return false;
        for (int i = 0; i < s.length(); i++) {
            if ((char) (b[i] & 0xFF) != s.charAt(i)) return false;
        }
        return true;
    }

    private static boolean startsWith(byte[] b, int off, String s) {
        if (b.length < off + s.length()) return false;
        for (int i = 0; i < s.length(); i++) {
            if ((char) (b[off + i] & 0xFF) != s.charAt(i)) return false;
        }
        return true;
    }

    // ------------------------------------------------------------------
    // 远程声源（由 MusicNetwork 调用，可叠加多个；按 ownerUuid 区分归属）
    // ------------------------------------------------------------------

    /** 播一个远程声源。调用方需保证本地已可解析（内置/已缓存/已下载）。 */
    static void playRemoteVoice(String ownerUuid, String hash, float ownerX, float ownerY) {
        if (!enabled) return;
        // 同 owner 已在播则仅刷新位置
        for (Voice v : voices) {
            if (!v.isLocalOwner && ownerUuid.equals(v.ownerUuid)) {
                v.lastX = ownerX;
                v.lastY = ownerY;
                v.paused = false;
                float vv = (player == null) ? effectiveVolume() : calcListenVolume(ownerX - player.x, ownerY - player.y);
                Core.audio.setVolume(v.voiceId, vv);
                Core.audio.setPaused(v.voiceId, false);
                return;
            }
        }
        MusicTrack t = trackByHash(hash);
        Fi file = null;
        if (t != null) {
            file = resolveToPlayableFile(t);
        }
        // 接收端可能没有对应曲目记录（如本地文件二进制共享），但缓存已存在 → 直接按缓存播
        if ((t == null || file == null || !file.exists()) && hasCache(hash)) {
            file = cacheFileForHash(hash);
        }
        if (file == null || !file.exists()) {
            SiliconLog.log("Remote play: no local file for " + hash);
            return; // 尚未下载/尚未拿到二进制，等下载完成后由网络层再次调用
        }
        if (t != null && t.isInternal()) {
            file = extractInternalToRealFile(file, t.source);
            if (file == null) {
                SiliconLog.log("Remote play: cannot extract internal " + hash);
                return;
            }
        }
        Sound snd = null;
        try {
            // 若该 hash 正在转码/降采样中，不得抢先打开正在被覆盖的 WAV 文件，挂回调等待完成
            if (AudioTranscoder.isTranscoding(hash)) {
                final String rh = hash;
                final float ox = ownerX;
                final float oy = ownerY;
                AudioTranscoder.request(file, hash,
                        () -> { if (MusicNetwork.isOwnerPlayingHash(ownerUuid, rh)) playRemoteVoice(ownerUuid, rh, ox, oy); },
                        msg -> transcodeFailed.add(rh));
                return;
            }
            Fi wav = transcodedWav(hash);
            if (wav != null) {
                file = wav;
            } else if (needsTranscode(file) && AudioTranscoder.canHandle(file)
                    && !transcodeFailed.contains(hash)) {
                final String rh = hash;
                final float ox = ownerX;
                final float oy = ownerY;
                AudioTranscoder.request(file, hash,
                        () -> { if (MusicNetwork.isOwnerPlayingHash(ownerUuid, rh)) playRemoteVoice(ownerUuid, rh, ox, oy); },
                        msg -> transcodeFailed.add(rh));
                return;
            }
            if (!isAsciiPath(file.absolutePath())) {
                if (t != null && t.isLocal()) {
                    final String rh = hash;
                    final float ox = ownerX;
                    final float oy = ownerY;
                    scheduleLocalAsciiCopy(t, file, () -> {
                        if (MusicNetwork.isOwnerPlayingHash(ownerUuid, rh)) playRemoteVoice(ownerUuid, rh, ox, oy);
                    });
                    return;
                }
                SiliconLog.log("Block remote play of non-ASCII path: " + file.name());
                return;
            }
            // 转码已确认失败：对 flac 这类 SoLoud 根本不能播的格式，别再掉进全量加载（会白读整个文件再报错）。
            // 注意这条路径上 t（本地曲目记录）**合法地为 null**（上面注释就写了「无本地记录，用缓存放」），
            // 所以判断必须用 hash 而不是 t.cacheHash，并且**绝不能**动本地播放状态
            // （原先照抄本地分支的 playing=false/localVoiceId=-1，会把正在播的本地声源变成无法停止的孤儿）。
            if (transcodeFailed.contains(hash) && !isNativePlayable(file.absolutePath())) {
                Log.warn("[Music] remote: transcode failed earlier, skip Soloud playback for " + file.name());
                return;
            }
            if (!isDecodablePath(file.absolutePath())) {
                SiliconLog.log("Block remote play of undecodable " + file.name());
                return;
            }
            snd = Sound.createStream(file);
            Voice v = new Voice();
            v.ownerUuid = ownerUuid;
            v.hash = hash;
            v.isLocalOwner = false;
            v.sound = snd;
            float vol = calcRemoteVoiceVolume(ownerUuid, ownerX, ownerY);
            int id = snd.play(vol, 1f, 0f, false, false, Core.audio.musicBus);
            // 与本地路径一致：soloud 建源失败返回 -1 时不能再把 -1 交给后续 setLooping/setVolume
            // （arc 的 Audio.set* 不校验 id，直接透传给 native），也不能留下 voiceId=-1 的僵尸 Voice
            if (id < 0) {
                SiliconLog.log("Remote soloud play returned -1: " + file.name());
                try {
                    snd.dispose();
                } catch (Exception ignored) {
                }
                return;
            }
            v.voiceId = id;
            Core.audio.setLooping(id, false);
            v.lastX = ownerX;
            v.lastY = ownerY;
            v.createdAtMs = nowMs();
            voices.add(v);
            ownerHash.put(ownerUuid, hash);
        } catch (Exception e) {
            // play/createStream 失败时释放刚创建的原生 Sound，避免泄漏
            if (snd != null) {
                try {
                    snd.dispose();
                } catch (Exception ignored) {
                }
            }
            SiliconLog.log("Remote play fail: " + e.getMessage());
        }
    }

    /** 刷新某远程声源位置（收到 mp-pos 时调用） */
    static void updateRemotePosition(String ownerUuid, float x, float y) {
        for (Voice v : voices) {
            if (!v.isLocalOwner && ownerUuid.equals(v.ownerUuid) && v.voiceId >= 0) {
                v.lastX = x;
                v.lastY = y;
                float vv = calcRemoteVoiceVolume(ownerUuid, x, y);
                Core.audio.set(v.voiceId, calcListenPan(x), vv);
                return;
            }
        }
    }

    /** 暂停某远程声源（收到 mp-sync pause 时调用） */
    static void pauseRemoteVoice(String ownerUuid) {
        for (Voice v : voices) {
            if (!v.isLocalOwner && ownerUuid.equals(v.ownerUuid) && v.voiceId >= 0) {
                v.paused = true;
                Core.audio.setPaused(v.voiceId, true);
            }
        }
    }

    /** 继续某远程声源（收到 mp-sync resume 时调用） */
    static void resumeRemoteVoice(String ownerUuid) {
        for (Voice v : voices) {
            if (!v.isLocalOwner && ownerUuid.equals(v.ownerUuid) && v.voiceId >= 0) {
                v.paused = false;
                Core.audio.setPaused(v.voiceId, false);
            }
        }
    }

    /** 停止某远程声源（收到 mp-sync stop/next 时调用） */
    static void stopRemoteVoice(String ownerUuid) {
        for (int i = voices.size - 1; i >= 0; i--) {
            Voice v = voices.get(i);
            if (!v.isLocalOwner && ownerUuid.equals(v.ownerUuid)) {
                disposeVoice(v);
                voices.remove(i);
            }
        }
        ownerHash.remove(ownerUuid);
    }

    public static void clearRemoteVoices() {
        for (int i = voices.size - 1; i >= 0; i--) {
            Voice v = voices.get(i);
            if (!v.isLocalOwner) {
                disposeVoice(v);
                voices.remove(i);
            }
        }
        ownerHash.clear();
    }

    private static final class SiliconLog {
        static void log(String msg) {
            Log.info("[SiliconMusic] " + msg);
        }
    }

    /**
     * 通过反射调用 arc.audio.Soloud 的包私有 native 方法读取/定位流式播放进度。
     * arc 未对 Sound.createStream 暴露 seek/position 公共 API，而 arc.audio.Music 提供；
     * 这里保留 Sound 流式播放（与远程 mp-pos 广播的 voiceId 模型一致）的前提下，
     * 仅读取/写入本地 voice 的进度，避免为 seek 重构整套播放模型。
     */
    private static final class SoloudBridge {
        private static final java.lang.reflect.Method GET_POS;
        private static final java.lang.reflect.Method SEEK;

        static {
            java.lang.reflect.Method gp = null, sk = null;
            try {
                Class<?> c = Class.forName("arc.audio.Soloud");
                gp = c.getDeclaredMethod("idPosition", int.class);
                gp.setAccessible(true);
                sk = c.getDeclaredMethod("idSeek", int.class, float.class);
                sk.setAccessible(true);
            } catch (Throwable ignored) {
            }
            GET_POS = gp;
            SEEK = sk;
        }

        static float getPosition(int voiceId) {
            try {
                if (GET_POS != null) return (Float) GET_POS.invoke(null, voiceId);
            } catch (Throwable ignored) {
            }
            return 0f;
        }

        /** 反射桥是否可用：用于决定要不要做 seek 校验（不可用时校验必然误判为「seek 不可靠」） */
        static boolean available() {
            return GET_POS != null && SEEK != null;
        }

        static void seek(int voiceId, float seconds) {
            try {
                if (SEEK != null) SEEK.invoke(null, voiceId, seconds);
            } catch (Throwable ignored) {
            }
        }
    }
}
