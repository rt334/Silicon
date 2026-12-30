package silicon.util;

import arc.Core;
import arc.Events;
import arc.scene.Element;
import arc.scene.event.InputEvent;
import arc.scene.event.InputListener;
import arc.scene.ui.TextButton;
import arc.scene.ui.layout.Table;
import arc.util.Http;
import arc.util.OS;
import mindustry.game.EventType;
import mindustry.gen.Tex;
import mindustry.graphics.Pal;
import mindustry.ui.Styles;
import mindustry.Vars;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static mindustry.Vars.ui;

/**
 * 自动检查 GitHub 更新并支持游戏内下载安装。
 * <p>
 * 启动后异步请求 GitHub releases 列表（直连优先、CDN 加速源兜底，兼顾来源可信与国内网络连通性），
 * 逐条解析 release 对象（兼容 {@code fork-latest} 滚动发布的标题/正文版本号，并忽略非版本独立分支预发布），
 * 对比当前模组版本（mod.hjson version），有更新时主界面显示更新弹窗。
 * 下载后写入游戏 mods 目录（替换旧 Silicon jar），提示玩家重启游戏。
 */
public class UpdateChecker {
    /**
     * 检查的 GitHub 仓库。
     * <p>
     * <b>必须是本 fork</b>（rt334/Silicon）：早先沿用上游 Xiaobei08/Silicon，导致 fork 用户
     * 根本收不到 fork 的构建（fork 的 release 全在 rt334 下），反而在上游发新版时被提示更新，
     * 一更新就把本地 jar 覆盖成上游版——第二阶段功能（LOIC/反卫星/效率塔等）全部丢失。
     */
    public static final String REPO = "rt334/Silicon";
    // 用 /releases 列表而非 /releases/latest：latest 端点不返回 prerelease（本仓库 release 均为 prerelease 时返回 404）
    public static final String API_URL = "https://api.github.com/repos/" + REPO + "/releases";
    public static final String DOWNLOAD_PREFIX = "https://github.com/" + REPO + "/releases/download/";

    /** 滚动发布 tag 名：tag 本身不含版本号，需从该 release 的标题/正文中提取 mod 版本号 */
    private static final String ROLLING_TAG = "fork-latest";
    private static final Pattern VERSION_IN_TEXT = Pattern.compile(
            "(?<![A-Za-z0-9_.])(v?[a-zA-Z]?\\d+(?:\\.\\d+)+[A-Za-z]?)(?![A-Za-z0-9_.])");
    private static final Pattern MOD_VERSION_IN_TEXT = Pattern.compile(
            "(?i)mod\\s*(?:版本[：:]\\s*`?)?(v?[a-zA-Z]?\\d+(?:\\.\\d+)+[A-Za-z]?)");
    private static final Pattern HAS_VERSION_NUMBER = Pattern.compile(".*\\d+\\.\\d+.*");

    /** 是否已检查（启动后只检查一次）。HTTP 线程写/UI 线程读，需 volatile 保证可见性 */
    public static volatile boolean checked = false;
    /** 是否有检查请求正在进行中，防止重复并发检查 */
    private static volatile boolean checking = false;
    /** 是否存在更新 */
    public static volatile boolean hasUpdate = false;
    /** 最新版本号（如 a0.14.1.9p 或 va0.13.0.1，用于展示与版本自校验） */
    public static volatile String latestVersion = "";
    /** 最新 jar 下载地址 */
    public static volatile String downloadUrl = "";
    /** 下载状态（均在 HTTP 线程写、UI 线程读） */
    public static volatile boolean downloading = false;
    public static volatile boolean downloadDone = false;
    public static volatile boolean downloadFailed = false;
    /** Windows 上若旧 jar 被运行中的 JVM 锁住无法即时删除/替换，暂存为 Silicon.jar.new 并由重启辅助脚本退出后完成替换 */
    private static volatile boolean pendingWindowsSwap = false;
    /** 上次检查时间（毫秒）：限制手动检查频率，避免触发 GitHub API 限流 */
    private static volatile long lastCheckTime = 0;

    /** 单条有效 release 候选（已绑定对应 release 内的 .jar 下载地址，不会跨 release 串包） */
    static final class ReleaseCandidate {
        final String tag;
        final String version;
        final String downloadUrl;

        ReleaseCandidate(String tag, String version, String downloadUrl) {
            this.tag = tag;
            this.version = version;
            this.downloadUrl = downloadUrl;
        }
    }

    /** 启动后检查一次（异步；失败静默，保持隐藏） */
    public static void check() {
        check(false);
    }

    /** 检查更新；force=true 时强制重新检查（用于设置页手动检查按钮） */
    public static void check(boolean force) {
        if (checking || downloading) return;
        if (checked && !force) return;
        if (force && System.currentTimeMillis() - lastCheckTime < 30_000) {
            // 节流：30 秒内不重复手动检查（启动自动检查不占用手动额度）
            showInfoPopup(Core.bundle.get("updatecheck.tooFrequent"));
            return;
        }
        if (force) lastCheckTime = System.currentTimeMillis();
        checked = true;
        checking = true;
        hasUpdate = false;
        latestVersion = "";
        downloadUrl = "";
        if (force) {
            // 手动检查：重置弹窗状态，允许再次弹出提示。
            // ⚠ 绝不在这里重置 downloading：在途下载线程仍会写同一个 Silicon.jar.part 与 mods 目录，
            // 把标志清零会让「下载中」的按钮回到初始态，用户再点一次就起了第二个并发下载
            //（同一 .part/moveTo/delete 竞争，可能留下截断的 jar 且两边都报成功）。
            // 下载结束的各条路径（成功/失败/全部源失败）都会自己把 downloading 复位，无需外部代劳。
            downloadDone = false;
            downloadFailed = false;
            dialogShown = false;
            dialogDismissed = false;
        }
        SiliconLog.info("Checking for updates...");
        checkFrom(0, force, false);
    }

    /** 依次尝试更新检查源：0 为 GitHub API 直连（首选，避免第三方反代篡改），1..CDN_PREFIXES.length 为 CDN 加速兜底 */
    static void checkFrom(int index, boolean force, boolean sawRateLimit) {
        if (index > CDN_PREFIXES.length) {
            checking = false;
            // 全部源均失败：清零手动节流，方便用户开代理/切网后立即重试
            if (force) {
                lastCheckTime = 0;
                showInfoPopup(Core.bundle.get(sawRateLimit ? "updatecheck.rateLimited" : "updatecheck.failed"));
            }
            return;
        }
        String url = index == 0 ? API_URL : CDN_PREFIXES[index - 1] + API_URL;
        Http.get(url).timeout(15000).error(err -> {
            SiliconLog.info("Update check failed, trying next source: " + url + " (" + err + ")");
            boolean rateLimited = sawRateLimit || (err instanceof Http.HttpStatusException
                    && ((Http.HttpStatusException) err).status != null
                    && ((Http.HttpStatusException) err).status.code == 403);
            checkFrom(index + 1, force, rateLimited);
        }).submit(res -> {
            String body = res.getResultAsString();
            ReleaseCandidate best = findLatestRelease(body);
            if (best == null) {
                // 反代抽风返回 HTML 错误页/空响应或截断 JSON 时继续回退下一个源，不误报「已是最新」
                SiliconLog.info("Update check invalid response, trying next source: " + url);
                checkFrom(index + 1, force, sawRateLimit);
                return;
            }
            String current = currentVersion();
            if (isNewer(best.version, current)) {
                latestVersion = best.version;
                downloadUrl = best.downloadUrl;
                hasUpdate = true;
                checking = false;
                if (force) {
                    // 手动检查：立即显示弹窗（不限于主界面）
                    Core.app.post(UpdateChecker::showUpdateDialog);
                } else {
                    // 启动检查：若当前已在主界面，显示弹窗
                    Core.app.post(UpdateChecker::refreshBanner);
                }
            } else {
                checking = false;
                if (force) {
                    // 手动检查且已是最新：居中弹窗提示
                    showInfoPopup(Core.bundle.get("updatecheck.none"));
                }
            }
        });
    }

    /** 当前模组版本（mod.hjson） */
    public static String currentVersion() {
        if (Vars.mods == null) return "";
        var mod = Vars.mods.locateMod("silicon");
        return mod != null && mod.meta != null && mod.meta.version != null ? mod.meta.version : "";
    }

    /** 显示用最新版本号：去掉 tag 的 v 前缀（如 va0.10.0.0 → a0.10.0.0） */
    public static String latestDisplayVersion() {
        return latestVersion != null && latestVersion.startsWith("v") ? latestVersion.substring(1) : latestVersion;
    }

    /** 从 GitHub /releases JSON 数组中选出版本号最高的有效主线/滚动 release */
    static ReleaseCandidate findLatestRelease(String body) {
        if (body == null) return null;
        List<String> objs = splitTopLevelObjects(body);
        if (objs.isEmpty()) return null;

        ReleaseCandidate best = null;
        for (int i = 0; i < objs.size(); i++) {
            String obj = objs.get(i);
            if (readTopLevelJsonBoolean(obj, "draft")) continue;
            String tag = readTopLevelJsonString(obj, "tag_name");
            if (tag == null || tag.isEmpty()) continue;

            String version = resolveReleaseVersion(tag, obj);
            if (version == null || version.isEmpty()) continue;

            String asset = findJarUrlInObject(obj);
            if (asset == null) asset = DOWNLOAD_PREFIX + tag + "/Silicon.jar";

            if (best == null || isNewer(version, best.version)) {
                best = new ReleaseCandidate(tag, version, asset);
            }
        }
        return best;
    }

    /** 解析单条 release 对应的版本号：版本 tag 直接采用；fork-latest 从标题/正文提取 mod 版本；其余非版本独立分支预发布忽略 */
    static String resolveReleaseVersion(String tag, String releaseObj) {
        if (hasVersionNumber(tag)) return tag;
        if (ROLLING_TAG.equals(tag)) {
            String title = readTopLevelJsonString(releaseObj, "name");
            String fromTitle = extractVersionFromText(title);
            if (fromTitle != null) return fromTitle;
            String releaseBody = readTopLevelJsonString(releaseObj, "body");
            return extractVersionFromText(releaseBody);
        }
        return null;
    }

    static boolean hasVersionNumber(String s) {
        return s != null && HAS_VERSION_NUMBER.matcher(s).matches();
    }

    static String extractVersionFromText(String text) {
        if (text == null || text.isEmpty()) return null;
        Matcher m = MOD_VERSION_IN_TEXT.matcher(text);
        if (m.find()) return m.group(1);
        Matcher g = VERSION_IN_TEXT.matcher(text);
        return g.find() ? g.group(1) : null;
    }

    /** 拆分 JSON 顶层数组中的各个 release 对象（正确跳过字符串与转义字符） */
    static List<String> splitTopLevelObjects(String json) {
        List<String> out = new ArrayList<>();
        int start = 0;
        int len = json.length();
        while (start < len && Character.isWhitespace(json.charAt(start))) start++;
        if (start >= len || json.charAt(start) != '[') return out;

        boolean inStr = false;
        boolean esc = false;
        int braceDepth = 0;
        int objStart = -1;
        for (int i = start + 1; i < len; i++) {
            char c = json.charAt(i);
            if (inStr) {
                if (esc) {
                    esc = false;
                } else if (c == '\\') {
                    esc = true;
                } else if (c == '"') {
                    inStr = false;
                }
                continue;
            }
            if (c == '"') {
                inStr = true;
            } else if (c == '{') {
                if (braceDepth == 0) objStart = i;
                braceDepth++;
            } else if (c == '}') {
                braceDepth--;
                if (braceDepth == 0 && objStart >= 0) {
                    out.add(json.substring(objStart, i + 1));
                    objStart = -1;
                }
            }
        }
        return out;
    }

    /** 读取单个 JSON 对象顶层（braceDepth==1, bracketDepth==0）的字符串字段并反转义 */
    static String readTopLevelJsonString(String obj, String targetKey) {
        int valStart = findTopLevelValueStart(obj, targetKey);
        if (valStart < 0 || valStart >= obj.length() || obj.charAt(valStart) != '"') return null;
        return parseJsonString(obj, valStart);
    }

    /** 读取单个 JSON 对象顶层的布尔字段 */
    static boolean readTopLevelJsonBoolean(String obj, String targetKey) {
        int valStart = findTopLevelValueStart(obj, targetKey);
        return valStart >= 0 && obj.startsWith("true", valStart);
    }

    /** 在单个 JSON 对象内定位顶层键 targetKey 对应的冒号后首个非空白字符下标 */
    private static int findTopLevelValueStart(String obj, String targetKey) {
        int len = obj.length();
        int braceDepth = 0;
        int bracketDepth = 0;
        for (int i = 0; i < len; i++) {
            char c = obj.charAt(i);
            if (c == '"') {
                int endQuote = findStringEnd(obj, i);
                if (endQuote < 0) return -1;
                if (braceDepth == 1 && bracketDepth == 0) {
                    int k = endQuote + 1;
                    while (k < len && Character.isWhitespace(obj.charAt(k))) k++;
                    if (k < len && obj.charAt(k) == ':') {
                        String key = parseJsonString(obj, i);
                        if (targetKey.equals(key)) {
                            int v = k + 1;
                            while (v < len && Character.isWhitespace(obj.charAt(v))) v++;
                            return v;
                        }
                    }
                }
                i = endQuote;
            } else if (c == '{') {
                braceDepth++;
            } else if (c == '}') {
                braceDepth--;
            } else if (c == '[') {
                bracketDepth++;
            } else if (c == ']') {
                bracketDepth--;
            }
        }
        return -1;
    }

    private static int findStringEnd(String s, int openQuote) {
        boolean esc = false;
        for (int i = openQuote + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) {
                esc = false;
            } else if (c == '\\') {
                esc = true;
            } else if (c == '"') {
                return i;
            }
        }
        return -1;
    }

    private static String parseJsonString(String s, int openQuote) {
        StringBuilder sb = new StringBuilder();
        int len = s.length();
        for (int i = openQuote + 1; i < len; i++) {
            char c = s.charAt(i);
            if (c == '"') return sb.toString();
            if (c == '\\' && i + 1 < len) {
                char n = s.charAt(++i);
                switch (n) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 < len) {
                            try {
                                sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                                i += 4;
                            } catch (NumberFormatException ignored) {
                                sb.append('u');
                            }
                        }
                        break;
                    default: sb.append(n); break;
                }
            } else {
                sb.append(c);
            }
        }
        return null;
    }

    /** 在单条 release 对象的顶层 assets 数组内查找首个来自本仓库 download 前缀的 .jar 资产下载链接 */
    static String findJarUrlInObject(String releaseObj) {
        if (releaseObj == null) return null;
        int valStart = findTopLevelValueStart(releaseObj, "assets");
        if (valStart < 0 || valStart >= releaseObj.length() || releaseObj.charAt(valStart) != '[') return null;
        // 提取顶层 assets 数组范围，防止扫描到 release body 中伪造的 browser_download_url
        int bracketDepth = 0;
        int arrEnd = -1;
        for (int i = valStart; i < releaseObj.length(); i++) {
            char c = releaseObj.charAt(i);
            if (c == '"') {
                int end = findStringEnd(releaseObj, i);
                if (end < 0) return null;
                i = end;
            } else if (c == '[') {
                bracketDepth++;
            } else if (c == ']') {
                bracketDepth--;
                if (bracketDepth == 0) {
                    arrEnd = i;
                    break;
                }
            }
        }
        if (arrEnd <= valStart) return null;
        List<String> assets = splitTopLevelObjects(releaseObj.substring(valStart, arrEnd + 1));
        for (String asset : assets) {
            String url = readTopLevelJsonString(asset, "browser_download_url");
            if (url != null && url.endsWith(".jar") && url.startsWith(DOWNLOAD_PREFIX)) {
                return url;
            }
        }
        return null;
    }

    /** 简易解析 JSON 中的 tag_name（保留兼容旧调用/测试） */
    static String extractTag(String body) {
        if (body == null) return null;
        ReleaseCandidate best = findLatestRelease(body);
        if (best != null) return best.version;
        int i = body.indexOf("\"tag_name\"");
        if (i < 0) return null;
        int s = body.indexOf('"', i + 10);
        int e = body.indexOf('"', s + 1);
        return s >= 0 && e > s ? body.substring(s + 1, e) : null;
    }

    /** 在 release JSON 中找第一个 .jar 资产地址（保留兼容旧调用/测试） */
    static String findAssetUrl(String body, String tag) {
        String url = findJarUrlInObject(body);
        return url != null ? url : DOWNLOAD_PREFIX + tag + "/Silicon.jar";
    }

    /** 版本比较（数字段逐段比）：latest 是否比 current 新 */
    public static boolean isNewer(String latest, String current) {
        if (latest == null || latest.isEmpty()) return false;
        if (current == null || current.isEmpty()) return true;
        int[] a = parse(latest), b = parse(current);
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int av = i < a.length ? a[i] : 0;
            int bv = i < b.length ? b[i] : 0;
            if (av > bv) return true;
            if (av < bv) return false;
        }
        return false;
    }

    /** 提取数字段（"va0.10.0.0" → [0,10,0,0]）；带字母后缀的预览/占位版（"a0.14.0.0p"）额外追加 -1 段 */
    static int[] parse(String v) {
        String digits = v.replaceAll("[^0-9.]", "");
        String[] parts = digits.split("\\.");
        // 尾部字母后缀（数字后紧跟字母，如 a0.14.0.0p）：按 Mindustry 的约定，预览/占位版
        // 低于同号正式版。用追加一个 -1 段表达——
        // 不处理的话 a0.14.0.0p 与 a0.14.0.0 会被判为相同版本，正式版发布时 p 版用户
        // 永远收不到更新提示（这正是 fork 占位版长期收不到上游更新的原因之一）。
        // 注意只认「数字后跟字母」：前缀里的 v/a（va0.13.0.1）不算后缀。
        boolean hasSuffix = v != null && v.matches(".*\\d[A-Za-z].*");
        int[] out = new int[parts.length + (hasSuffix ? 1 : 0)];
        for (int i = 0; i < parts.length; i++) {
            try {
                out[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException ignored) {
                out[i] = 0;
            }
        }
        if (hasSuffix) out[out.length - 1] = -1;
        return out;
    }

    /** CDN 加速前缀（检查更新与下载共用，CDN 优先、直连兜底：gh-proxy.com → gh-proxy.org → hk.gh-proxy.com → 直连） */
    public static final String[] CDN_PREFIXES = {
        "https://gh-proxy.com/",
        "https://gh-proxy.org/",
        "https://hk.gh-proxy.com/",
    };

    /** 下载新 jar 并安装到 mods 目录（替换旧 Silicon jar）；CDN 优先，直连兜底 */
    public static void downloadAndInstall(Runnable onDone, Runnable onError) {
        String targetUrl = downloadUrl;
        String expectedVersion = latestDisplayVersion();
        if (downloading || targetUrl == null || targetUrl.isEmpty()) return;
        downloading = true;
        downloadFrom(0, targetUrl, expectedVersion, onDone, onError);
    }

    /** 依次尝试下载源：0 为直连 GitHub（首选），1..CDN_PREFIXES.length 为 CDN 兜底 */
    static void downloadFrom(int index, String targetUrl, String expectedVersion, Runnable onDone, Runnable onError) {
        if (index > CDN_PREFIXES.length) {
            // 全部直连 + CDN 均失败
            downloading = false;
            downloadFailed = true;
            Core.app.post(onError);
            return;
        }
        String url = index == 0 ? targetUrl : CDN_PREFIXES[index - 1] + targetUrl;
        // 下载大 jar 需要长超时(默认仅 8 秒);失败回调挂 .error,成功回调走 .submit
        Http.get(url).timeout(60000).error(err -> {
            // 网络失败：继续尝试下一个源（CDN 加速）
            SiliconLog.info("Download failed, trying next source: " + url + " (" + err + ")");
            downloadFrom(index + 1, targetUrl, expectedVersion, onDone, onError);
        }).submit(res -> {
            byte[] data = res.getResult();
            // Arc Http.getResult() 在下载体中途 IOException(超时/断连)时会吞异常并返回空数组:
            // HTTP 状态错误走 error 回调,但"截断的 200 响应"会以成功身份进来。
            // 必须先完整校验内容,再动 mods 目录——旧实现先删旧 jar、0 字节也判"成功",
            // 结果是留下一个 0 字节 Silicon.jar 还提示"更新已安装"。
            boolean valid = data != null && data.length > 4
                    // jar 即 zip:魔数 "PK"
                    && data[0] == 'P' && data[1] == 'K'
                    // 与 Content-Length 比对(未知时为负数,跳过该项)
                    && (res.getContentLength() <= 0 || res.getContentLength() == data.length)
                    // 版本自校验:挡住第三方代理的旧缓存、以及上游仓库的同名 jar(见方法注释)
                    && jarMatchesTarget(data, expectedVersion);
            if (!valid) {
                // 内容不可信（截断/空响应）。第三方反代的典型故障正是「200 + HTML 错误页」，
                // 若在这里直接判失败，CDN 抽风期间连直连兜底都不会试——与网络错误一样继续下一个源；
                // 最后一个源也失败时由 index > CDN_PREFIXES.length 那条兜底统一收尾。
                SiliconLog.info("Update download invalid (truncated/empty response), trying next source: " + url);
                downloadFrom(index + 1, targetUrl, expectedVersion, onDone, onError);
                return;
            }
            boolean ok = false;
            arc.files.Fi tmp = null;
            try {
                var dir = Vars.modDirectory;
                // ① 先落临时文件并校验字节数—— mods 目录此刻仍未被破坏
                tmp = dir.child("Silicon.jar.part");
                tmp.writeBytes(data, false);
                if (tmp.length() != data.length) throw new Exception("temp size mismatch");
                // ② 只删除本模组的 jar：精确名 Silicon.jar，或 release 资产命名（Silicon-<版本>.jar），
                // 避免误删其他文件名含 silicon 的模组；同时记录是否有文件被 JVM 占用未能删除
                boolean anyDeleteFailed = false;
                for (var f : dir.list()) {
                    String n = f.name().toLowerCase();
                    if (f.extEquals("jar") && (n.equals("silicon.jar") || n.startsWith("silicon-"))) {
                        if (!f.delete() && f.exists()) {
                            anyDeleteFailed = true;
                        }
                    }
                }
                // ③ 同目录 rename 落位（近乎原子）。若旧包仍被占用（Windows 常见文件锁）或移动失败，
                // 绝不原地覆盖运行中的 ZIP，也不留下新旧双份 jar：改暂存为 Silicon.jar.new，交由重启脚本退出后替换。
                var target = dir.child("Silicon.jar");
                var staged = dir.child("Silicon.jar.new");
                if (anyDeleteFailed && OS.isWindows) {
                    if (staged.exists()) staged.delete();
                    tmp.moveTo(staged);
                    pendingWindowsSwap = staged.exists() && staged.length() == data.length;
                    ok = pendingWindowsSwap;
                } else {
                    try {
                        tmp.moveTo(target);
                        if (staged.exists()) staged.delete();
                        pendingWindowsSwap = false;
                        ok = target.length() == data.length;
                    } catch (Exception moveErr) {
                        if (OS.isWindows) {
                            SiliconLog.info("Update rename locked on Windows, staging Silicon.jar.new for restart swap: " + moveErr);
                            if (staged.exists()) staged.delete();
                            tmp.moveTo(staged);
                            pendingWindowsSwap = staged.exists() && staged.length() == data.length;
                            ok = pendingWindowsSwap;
                        } else {
                            SiliconLog.info("Update rename failed, fallback to direct write: " + moveErr);
                            target.writeBytes(data, false);
                            ok = target.length() == data.length;
                        }
                    }
                }
            } catch (Exception e) {
                SiliconLog.info("Update install failed: " + e);
            } finally {
                // 无论成功或失败（如 Windows 文件锁导致 moveTo 失败），清理残留 .part 临时文件
                try {
                    if (tmp != null && tmp.exists()) tmp.delete();
                } catch (Exception ignored) {
                }
            }
            if (ok) {
                downloading = false;
                downloadDone = true;
                // 回调最终会碰 scene2d(ui.showInfoToast),必须在渲染线程执行
                Core.app.post(onDone);
            } else {
                // 落盘失败（磁盘问题）：重试其他源无意义，直接失败
                downloading = false;
                downloadFailed = true;
                Core.app.post(onError);
            }
        });
    }

    /**
     * 下载内容是否属于本模组且版本匹配（Fail-Closed）：
     * 完整遍历整个 ZIP 到 EOF（挡住分块传输截断导致的半残包），
     * 确认存在 {@code mod.hjson} 且 {@code name} 为 {@code silicon}；
     * 目标版本含数字段时，要求 {@code version} 非空且严格等于去 v 前缀后的目标版本。
     */
    static boolean jarMatchesTarget(byte[] data) {
        return jarMatchesTarget(data, latestDisplayVersion());
    }

    static boolean jarMatchesTarget(byte[] data, String expectedVersion) {
        String modName = null;
        String gotVer = null;
        byte[] chunk = new byte[4096];
        try (java.util.zip.ZipInputStream zin =
                     new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(data))) {
            java.util.zip.ZipEntry e;
            int entries = 0;
            while ((e = zin.getNextEntry()) != null) {
                entries++;
                if ("mod.hjson".equals(e.getName())) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream(1024);
                    int r;
                    int total = 0;
                    while ((r = zin.read(chunk)) != -1) {
                        baos.write(chunk, 0, r);
                        total += r;
                        if (total >= 65536) return false;
                    }
                    if (total <= 0) return false;
                    String text = new String(baos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                    for (String line : text.split("\n")) {
                        String s = line.trim();
                        if (s.startsWith("name:")) {
                            modName = stripQuotes(s.substring("name:".length()).trim());
                        } else if (s.startsWith("version:")) {
                            gotVer = stripQuotes(s.substring("version:".length()).trim());
                        }
                    }
                } else {
                    // 完整读空条目以触发潜在 CRC / EOF 截断异常
                    while (zin.read(chunk) != -1) {
                        // consume
                    }
                }
                zin.closeEntry();
            }
            if (entries == 0) return false;
        } catch (Exception ignored) {
            return false;
        }
        if (!"silicon".equals(modName)) return false;
        String want = expectedVersion;
        if (want == null || want.isEmpty() || !hasVersionNumber(want)) return true;
        return gotVer != null && gotVer.equals(want);
    }

    private static String stripQuotes(String s) {
        if (s != null && s.length() >= 2
                && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))) {
            return s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    /** 从 jar 字节里读出 mod.hjson 的 version 行；读不到返回 null。 */
    static String versionInJar(byte[] data) {
        try (java.util.zip.ZipInputStream zin =
                     new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(data))) {
            java.util.zip.ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if ("mod.hjson".equals(e.getName())) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream(1024);
                    byte[] chunk = new byte[2048];
                    int r;
                    int total = 0;
                    while ((r = zin.read(chunk)) != -1) {
                        baos.write(chunk, 0, r);
                        total += r;
                        if (total >= 65536) break;
                    }
                    if (total <= 0) return null;
                    String text = new String(baos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                    for (String line : text.split("\n")) {
                        String s = line.trim();
                        if (s.startsWith("version:")) return stripQuotes(s.substring("version:".length()).trim());
                    }
                    return null;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 更新弹窗是否已显示（本次会话只弹一次） */
    public static boolean dialogShown = false;
    /** 弹窗是否被玩家手动关闭（手动关闭后不再自动重挂） */
    public static boolean dialogDismissed = false;
    /** 自定义浮动窗口（更新弹窗，只维持一个） */
    public static Table popupTable;
    /** 信息弹窗（如"已是最新版本"，只维持一个，保持在最上层） */
    public static Table infoPopup;

    public static void setupBanner() {
        // 状态变化（含进入主界面/进入游戏）时检查弹窗
        Events.on(EventType.StateChangeEvent.class, e -> refreshBanner());
    }

    /** 有更新且在主界面时弹出更新提示（自定义浮动窗口，只弹一次）；进入游戏场景切换清除弹窗时自动重新挂载（未手动关闭） */
    public static void refreshBanner() {
        // 弹窗被场景切换清除（parent 为空）但玩家未手动关闭 → 重新挂载到当前场景
        if (hasUpdate && popupTable != null && popupTable.parent == null && !dialogDismissed) {
            Core.scene.root.addChild(popupTable);
            return;
        }
        if (hasUpdate && Vars.state.isMenu() && !dialogShown) {
            showUpdateDialog();
        }
    }

    public static void showUpdateDialog() {
        if (dialogShown) return;
        dialogShown = true;
        dialogDismissed = false;

        // 只维持一个：先关闭旧弹窗（force 重复检查时避免堆叠）
        if (popupTable != null) {
            popupTable.remove();
            popupTable = null;
        }

        Table popup = new Table();
        // 用 pane 而非 pane2：pane2 九宫格贴图的上边框为近黑色，在深色背景上不可见
        popup.setBackground(Tex.pane);
        popup.margin(12f);

        // 标题行（可拖动区域）
        popup.table(tt -> {
            tt.add(Core.bundle.get("updatecheck.title")).color(Pal.accent).padRight(24f);
            addDrag(tt, popup);
        }).padBottom(8f).row();

        // 内容（版本号去掉 v 前缀显示）
        popup.add(Core.bundle.format("updatecheck.found", latestDisplayVersion(), currentVersion())).padBottom(12f).row();

        // 按钮行：[下载并安装] [关闭]
        TextButton dl = new TextButton(Core.bundle.get("updatecheck.download"), Styles.defaultt);
        dl.update(() -> {
            if (downloading) dl.setText(Core.bundle.get("updatecheck.downloading"));
            else if (downloadDone) dl.setText(Core.bundle.get("updatecheck.done"));
            else if (downloadFailed) dl.setText(Core.bundle.get("updatecheck.failed"));
            else dl.setText(Core.bundle.get("updatecheck.download"));
        });
        dl.clicked(() -> {
            if (downloading) return;
            if (downloadDone) {
                // 下载完成：点击自动重启游戏
                restartGame();
            } else {
                downloadAndInstall(
                    () -> ui.showInfoToast(Core.bundle.get("updatecheck.doneToast"), 5f),
                    () -> ui.showInfoToast(Core.bundle.get("updatecheck.failed"), 5f));
            }
        });
        popup.table(bt -> {
            bt.add(dl).size(170f, 44f).pad(5f);
            bt.button(Core.bundle.get("updatecheck.close"), UpdateChecker::hidePopup).size(170f, 44f).pad(5f);
        });

        // 保持在普通界面之上；若信息弹窗正在显示则让位给信息弹窗，避免双弹窗每帧争夺 Z-Order
        popup.update(() -> {
            if ((infoPopup == null || infoPopup.parent == null)
                    && Core.scene.root.getChildren().peek() != popup) {
                popup.toFront();
            }
        });
        popup.pack();
        // 底部中央定位
        popup.setPosition((Core.graphics.getWidth() - popup.getWidth()) / 2f, 80f);
        popupTable = popup;
        Core.scene.root.addChild(popup);
    }

    /** 给元素挂拖动监听（拖动时移动窗口） */
    static void addDrag(Element target, Table popup) {
        target.addListener(new InputListener() {
            float lastX, lastY;

            @Override
            public boolean touchDown(InputEvent e, float x, float y, int pointer, arc.input.KeyCode button) {
                lastX = e.stageX;
                lastY = e.stageY;
                return true;
            }

            @Override
            public void touchDragged(InputEvent e, float x, float y, int pointer) {
                popup.moveBy(e.stageX - lastX, e.stageY - lastY);
                lastX = e.stageX;
                lastY = e.stageY;
            }
        });
    }

    /** 关闭弹窗（手动关闭标记：不再自动重挂） */
    public static void hidePopup() {
        dialogDismissed = true;
        if (popupTable != null) {
            popupTable.remove();
            popupTable = null;
        }
    }

    /** 居中显示一个信息弹窗（如"已是最新版本"/"检查失败"），带关闭按钮；只维持一个并保持在最上层 */
    public static void showInfoPopup(String text) {
        Core.app.post(() -> {
            // 只维持一个：先关闭旧弹窗
            if (infoPopup != null) {
                infoPopup.remove();
                infoPopup = null;
            }

            Table popup = new Table();
            popup.setBackground(Tex.pane);
            popup.margin(14f);
            popup.add(text).pad(12f).row();
            popup.table(bt -> bt.button(Core.bundle.get("updatecheck.close"), () -> {
                popup.remove();
                if (infoPopup == popup) infoPopup = null;
            }).size(120f, 40f));
            // 保持在最上层（含更新弹窗之上），使用 toFront 避免反复 remove/addChild 抖动
            popup.update(() -> {
                if (Core.scene.root.getChildren().peek() != popup) {
                    popup.toFront();
                }
            });
            popup.pack();
            popup.setPosition((Core.graphics.getWidth() - popup.getWidth()) / 2f, (Core.graphics.getHeight() - popup.getHeight()) / 2f);
            infoPopup = popup;
            Core.scene.root.addChild(popup);
        });
    }

    static void restartGame() {
        if (OS.isAndroid || OS.isIos) {
            if (ui != null) ui.showInfoToast(Core.bundle.get("updatecheck.doneToast"), 5f);
            return;
        }
        try {
            File jar = new File(mindustry.Vars.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (!jar.isFile() || !jar.getName().toLowerCase().endsWith(".jar")) {
                if (ui != null) ui.showInfoToast(Core.bundle.get("updatecheck.doneToast"), 5f);
                return;
            }
            String javaBin = System.getProperty("java.home") + File.separator + "bin" + File.separator
                    + (OS.isWindows ? "javaw.exe" : "java");
            if (!new File(javaBin).exists()) {
                javaBin = System.getProperty("java.home") + File.separator + "bin" + File.separator
                        + (OS.isWindows ? "java.exe" : "java");
            }
            // 在 Core.app.exit() 之前拉起独立于当前 JVM 的外部延迟重启进程，
            // 避免原先在 JVM 内 sleep 2s 的线程随 exit() 被直接杀掉而无法重启。
            ProcessBuilder pb;
            if (OS.isWindows) {
                arc.files.Fi modDir = Vars.modDirectory;
                boolean needSwap = pendingWindowsSwap || (modDir != null && modDir.child("Silicon.jar.new").exists());
                if (needSwap && modDir != null) {
                    // 等主 JVM 退出释放文件锁后（最多重试 10 秒），仅清理 Silicon.jar / Silicon-*.jar（不误删 SiliconAddon 等其他模组，
                    // 也不动 .bak 备份），把 Silicon.jar.new 落位为 Silicon.jar，再拉起游戏。
                    // 注意：
                    // 1) cmd /c 命令行模式下的 for 变量必须是单 %（双 %% 仅适用于 .bat 文件）；
                    // 2) 外层 for /L 必须用括号包住，否则末尾 "& start ..." 会被吞进循环体连拉 10 个游戏进程；
                    // 3) 不能用内层 "for %F ... do del ... & move ..."，否则无 Silicon-*.jar 时 move 永不执行、直接删掉模组。
                    String cmd = "(for /L %I in (1,1,10) do if exist \"%SILICON_MOD_DIR%\\Silicon.jar.new\" ("
                            + "ping -n 2 127.0.0.1 >nul"
                            + " & del /F /Q \"%SILICON_MOD_DIR%\\Silicon.jar\" >nul 2>&1"
                            + " & del /F /Q \"%SILICON_MOD_DIR%\\Silicon-*.jar\" >nul 2>&1"
                            + " & move /Y \"%SILICON_MOD_DIR%\\Silicon.jar.new\" \"%SILICON_MOD_DIR%\\Silicon.jar\" >nul 2>&1"
                            + ")) & start \"\" \"%SILICON_JAVA%\" -jar \"%SILICON_JAR%\"";
                    pb = new ProcessBuilder("cmd", "/c", cmd);
                    pb.environment().put("SILICON_MOD_DIR", modDir.file().getAbsolutePath());
                } else {
                    pb = new ProcessBuilder("cmd", "/c",
                            "ping -n 3 127.0.0.1 >nul & start \"\" \"%SILICON_JAVA%\" -jar \"%SILICON_JAR%\"");
                }
                pb.environment().put("SILICON_JAVA", javaBin);
                pb.environment().put("SILICON_JAR", jar.getAbsolutePath());
            } else {
                pb = new ProcessBuilder("sh", "-c", "sleep 2 && exec \"$1\" -jar \"$2\"",
                        "_", javaBin, jar.getAbsolutePath());
            }
            pb.start();
            Core.app.exit();
        } catch (Exception e) {
            SiliconLog.info("Auto-restart unavailable, prompting manual restart: " + e);
            if (ui != null) ui.showInfoToast(Core.bundle.get("updatecheck.doneToast"), 5f);
        }
    }
}