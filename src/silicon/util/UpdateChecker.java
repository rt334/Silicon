package silicon.util;

import arc.Core;
import arc.Events;
import arc.input.KeyCode;
import arc.math.Mathf;
import arc.scene.Element;
import arc.scene.event.InputEvent;
import arc.scene.event.InputListener;
import arc.scene.event.Touchable;
import arc.scene.ui.Button;
import arc.scene.ui.TextButton;
import arc.scene.ui.layout.Scl;
import arc.scene.ui.layout.Table;
import arc.util.Http;
import mindustry.game.EventType;
import mindustry.gen.Icon;
import mindustry.gen.Tex;
import mindustry.graphics.Pal;
import mindustry.ui.Styles;
import mindustry.Vars;

import java.io.File;

import static mindustry.Vars.ui;

/**
 * 自动检查 GitHub 更新并支持游戏内下载安装。
 * <p>
 * 启动后异步请求 GitHub releases 列表，解析最新 tag 与 jar 资产下载地址；
 * 对比当前模组版本（mod.hjson version），有更新时主界面显示更新弹窗。
 * 下载后写入游戏 mods 目录（替换旧 Silicon jar），提示玩家重启游戏。
 */
public class UpdateChecker {
    /** 检查的 GitHub 仓库 */
    public static final String REPO = "Xiaobei08/Silicon";
    // 用 /releases 列表而非 /releases/latest：latest 端点不返回 prerelease（本仓库 release 均为 prerelease 时返回 404）
    public static final String API_URL = "https://api.github.com/repos/" + REPO + "/releases";
    public static final String DOWNLOAD_PREFIX = "https://github.com/" + REPO + "/releases/download/";

    /** 是否已检查（启动后只检查一次） */
    public static boolean checked = false;
    /** 是否存在更新 */
    public static boolean hasUpdate = false;
    /** 最新版本号 tag（如 va0.10.0.0，下载 URL 用） */
    public static String latestVersion = "";
    /** 最新 jar 下载地址 */
    public static String downloadUrl = "";
    /** 下载状态 */
    public static boolean downloading = false;
    public static boolean downloadDone = false;
    public static boolean downloadFailed = false;
    /** 上次检查时间（毫秒）：限制手动检查频率，避免触发 GitHub API 限流 */
    private static long lastCheckTime = 0;

    /** 启动后检查一次（异步；失败静默，保持隐藏） */
    public static void check() {
        check(false);
    }

    /** 检查更新；force=true 时强制重新检查（用于设置页手动检查按钮） */
    public static void check(boolean force) {
        if (checked && !force) return;
        if (force && System.currentTimeMillis() - lastCheckTime < 30_000) {
            // 节流：30 秒内不重复手动检查（启动自动检查不占用手动额度）
            showInfoPopup(Core.bundle.get("updatecheck.tooFrequent"));
            return;
        }
        if (force) lastCheckTime = System.currentTimeMillis();
        checked = true;
        hasUpdate = false;
        latestVersion = "";
        downloadUrl = "";
        if (force) {
            // 手动检查：重置下载与弹窗状态，允许再次弹出提示
            downloading = false;
            downloadDone = false;
            downloadFailed = false;
            dialogShown = false;
        }
        SiliconLog.info("Checking for updates...");
        Http.get(API_URL, res -> {
            String body = res.getResultAsString();
            String tag = extractTag(body);
            String current = currentVersion();
            if (tag == null) {
                // 响应异常（限流/格式变化）：手动检查时提示失败
                if (force) showInfoPopup(Core.bundle.get("updatecheck.failed"));
                return;
            }
            if (isNewer(tag, current)) {
                latestVersion = tag;
                downloadUrl = findAssetUrl(body, tag);
                hasUpdate = true;
                if (force) {
                    // 手动检查：立即显示弹窗（不限于主界面）
                    Core.app.post(UpdateChecker::showUpdateDialog);
                } else {
                    // 启动检查：若当前已在主界面，显示弹窗
                    Core.app.post(UpdateChecker::refreshBanner);
                }
            } else if (force) {
                // 手动检查且已是最新：居中弹窗提示
                showInfoPopup(Core.bundle.get("updatecheck.none"));
            }
        }, err -> {
            SiliconLog.info("Update check failed: " + err);
            if (force) {
                // GitHub API 限流（403）与普通网络失败区分提示
                if (err instanceof Http.HttpStatusException
                        && ((Http.HttpStatusException)err).status != null
                        && ((Http.HttpStatusException)err).status.code == 403) {
                    showInfoPopup(Core.bundle.get("updatecheck.rateLimited"));
                } else {
                    showInfoPopup(Core.bundle.get("updatecheck.failed"));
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

    /** 简易解析 JSON 中的 tag_name */
    static String extractTag(String body) {
        int i = body.indexOf("\"tag_name\"");
        if (i < 0) return null;
        int s = body.indexOf('"', i + 10);
        int e = body.indexOf('"', s + 1);
        return s >= 0 && e > s ? body.substring(s + 1, e) : null;
    }

    /** 在 release JSON 中找第一个 .jar 资产地址 */
    static String findAssetUrl(String body, String tag) {
        int i = body.indexOf("browser_download_url");
        while (i >= 0) {
            int s = body.indexOf('"', i + 22);
            int e = body.indexOf('"', s + 1);
            if (s >= 0 && e > s) {
                String url = body.substring(s + 1, e);
                if (url.endsWith(".jar")) return url;
            }
            i = body.indexOf("browser_download_url", i + 1);
        }
        return DOWNLOAD_PREFIX + tag + "/Silicon.jar";
    }

    /** 版本比较（数字段逐段比）：latest 是否比 current 新 */
    public static boolean isNewer(String latest, String current) {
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

    /** 提取数字段（"va0.10.0.0" → [0,10,0,0]） */
    static int[] parse(String v) {
        String digits = v.replaceAll("[^0-9.]", "");
        String[] parts = digits.split("\\.");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                out[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException ignored) {
                out[i] = 0;
            }
        }
        return out;
    }

    /** CDN 加速前缀（GitHub 下载加速，直连失败时按序尝试；格式为 <前缀> + 原始 GitHub URL） */
    public static final String[] CDN_PREFIXES = {
        "https://ghproxy.net/",
        "https://gh-proxy.com/",
        "https://ghfast.top/",
        "https://github.moeyy.xyz/",
    };

    /** 下载新 jar 并安装到 mods 目录（替换旧 Silicon jar）；直连失败自动依次尝试 CDN 加速源 */
    public static void downloadAndInstall(Runnable onDone, Runnable onError) {
        if (downloading || downloadUrl.isEmpty()) return;
        downloading = true;
        downloadFrom(0, onDone, onError);
    }

    /** 依次尝试下载源：index=0 为直连，1..CDN_PREFIXES.length 依次使用 CDN 前缀 */
    static void downloadFrom(int index, Runnable onDone, Runnable onError) {
        if (index > CDN_PREFIXES.length) {
            // 所有源（直连 + 全部 CDN）均失败
            downloading = false;
            downloadFailed = true;
            if (onError != null) Core.app.post(onError);
            return;
        }
        String url = index == 0 ? downloadUrl : CDN_PREFIXES[index - 1] + downloadUrl;
        Http.get(url, res -> {
            byte[] data = res.getResult();
            // 校验是否为合法 ZIP/JAR 魔数（PK\x03\x04）：防 CDN 返回 HTML 错误页时误删现有模组
            if (data == null || data.length < 4
                    || (data[0] & 0xFF) != 0x50 || (data[1] & 0xFF) != 0x4B
                    || (data[2] & 0xFF) != 0x03 || (data[3] & 0xFF) != 0x04) {
                SiliconLog.info("Invalid jar payload from source, trying next: " + url);
                downloadFrom(index + 1, onDone, onError);
                return;
            }
            boolean ok = false;
            var part = Vars.modDirectory.child("Silicon.jar.part");
            try {
                // 先写入临时文件并核验长度，再删除旧 jar 并原子替换，防止写盘失败导致模组被清空
                part.writeBytes(data);
                if (part.length() == data.length) {
                    for (var f : Vars.modDirectory.list()) {
                        String n = f.name().toLowerCase();
                        if (f.extEquals("jar") && (n.equals("silicon.jar") || n.startsWith("silicon-"))) {
                            f.delete();
                        }
                    }
                    var target = Vars.modDirectory.child("Silicon.jar");
                    part.moveTo(target);
                    ok = target.exists() && target.length() == data.length;
                } else {
                    part.delete();
                }
            } catch (Exception ignored) {
                try { if (part.exists()) part.delete(); } catch (Exception ignored2) {}
            }
            if (ok) {
                downloading = false;
                downloadDone = true;
                if (onDone != null) Core.app.post(onDone);
            } else {
                // 写入失败（磁盘问题）：重试其他源无意义，直接失败
                downloading = false;
                downloadFailed = true;
                if (onError != null) Core.app.post(onError);
            }
        }, err -> {
            // 网络失败：继续尝试下一个源（CDN 加速）
            SiliconLog.info("Download failed, trying next source: " + url + " (" + err + ")");
            downloadFrom(index + 1, onDone, onError);
        });
    }

    /** 更新弹窗是否已显示（本次会话只弹一次） */
    public static boolean dialogShown = false;
    /** 自定义浮动窗口（更新弹窗，只维持一个） */
    public static Table popupTable;
    /** 信息弹窗（如"已是最新版本"，只维持一个，保持在最上层） */
    public static Table infoPopup;

    public static void setupBanner() {
        // 状态变化（含进入主界面）时检查是否弹窗
        Events.on(EventType.StateChangeEvent.class, e -> refreshBanner());
    }

    /** 有更新且在主界面时弹出更新提示（自定义浮动窗口，只弹一次） */
    public static void refreshBanner() {
        if (hasUpdate && Vars.state.isMenu() && !dialogShown) {
            showUpdateDialog();
        }
    }

    public static void showUpdateDialog() {
        if (dialogShown) return;
        dialogShown = true;

        // 只维持一个：先关闭旧弹窗（force 重复检查时避免堆叠）
        if (popupTable != null) {
            popupTable.remove();
            popupTable = null;
        }

        Table popup = new Table();
        // 整窗接收点击：支持在弹窗任意空白背景/文字处拖动，同时阻止点穿到下方界面
        popup.touchable = Touchable.enabled;
        // 用 pane 而非 pane2：pane2 九宫格贴图的上边框为近黑色，在深色背景上不可见
        popup.setBackground(Tex.pane);
        popup.margin(12f);

        // 标题行
        popup.add(Core.bundle.get("updatecheck.title")).color(Pal.accent).padBottom(8f).row();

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

        // 整个弹窗（标题、正文、空白背景）均可拖动，仅按钮区域保留点击交互
        addDrag(popup, popup);

        // 保持在最上层（仅让位于 infoPopup，避免两个弹窗每帧互相抢顶）
        popup.update(() -> {
            if (Core.scene == null || Core.scene.root.getChildren().isEmpty()) return;
            Element top = Core.scene.root.getChildren().peek();
            if (top != popup && top != infoPopup) {
                popup.toFront();
            }
        });
        popup.pack();
        // 底部中央定位
        popup.setPosition((Core.graphics.getWidth() - popup.getWidth()) / 2f, 80f);
        popupTable = popup;
        Core.scene.root.addChild(popup);
    }

    /** 判断事件命中的目标元素是否位于按钮内部（避免拖动监听抢占按钮点击） */
    private static boolean isInsideButton(Element actor, Element stopAt) {
        Element cur = actor;
        while (cur != null && cur != stopAt) {
            if (cur instanceof Button) return true;
            cur = cur.parent;
        }
        return false;
    }

    /** 给元素挂拖动监听（除按钮外整块区域均可左键拖动，采用抓取偏移绝对定位并夹取在屏幕内） */
    static void addDrag(Element target, Table popup) {
        target.touchable = Touchable.enabled;
        target.addListener(new InputListener() {
            float grabOffsetX, grabOffsetY;
            int activePointer = -1;

            @Override
            public boolean touchDown(InputEvent e, float x, float y, int pointer, KeyCode button) {
                if (button != KeyCode.mouseLeft) return false;
                if (isInsideButton(e.targetActor, target)) return false;
                if (activePointer != -1 && activePointer != pointer && Core.input.keyDown(KeyCode.mouseLeft)) return false;
                activePointer = pointer;
                grabOffsetX = e.stageX - popup.x;
                grabOffsetY = e.stageY - popup.y;
                popup.toFront();
                return true;
            }

            @Override
            public void touchDragged(InputEvent e, float x, float y, int pointer) {
                if (pointer != activePointer) return;
                float m = Scl.scl(4f);
                float maxX = Math.max(m, Core.graphics.getWidth() - popup.getWidth() - m);
                float maxY = Math.max(m, Core.graphics.getHeight() - popup.getHeight() - m);
                float nx = Mathf.clamp(e.stageX - grabOffsetX, m, maxX);
                float ny = Mathf.clamp(e.stageY - grabOffsetY, m, maxY);
                popup.setPosition(nx, ny);
            }

            @Override
            public void touchUp(InputEvent e, float x, float y, int pointer, KeyCode button) {
                if (pointer != activePointer) return;
                activePointer = -1;
            }
        });
    }

    /** 关闭弹窗 */
    public static void hidePopup() {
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
            popup.touchable = Touchable.enabled;
            popup.setBackground(Tex.pane);
            popup.margin(14f);
            popup.add(text).pad(12f).row();
            popup.table(bt -> bt.button(Core.bundle.get("updatecheck.close"), () -> {
                popup.remove();
                if (infoPopup == popup) infoPopup = null;
            }).size(120f, 40f));
            addDrag(popup, popup);
            // 保持在最上层（高于更新弹窗）
            popup.update(() -> {
                if (Core.scene == null || Core.scene.root.getChildren().isEmpty()) return;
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
        if (!Core.app.isMobile()) {
            try {
                boolean isWin = System.getProperty("os.name", "").toLowerCase().contains("win");
                String javaBin = System.getProperty("java.home") + File.separator + "bin" + File.separator + (isWin ? "java.exe" : "java");
                File jar = new File(mindustry.Vars.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                if (jar.isFile() && jar.getName().toLowerCase().endsWith(".jar")) {
                    new Thread(() -> {
                        try {
                            Thread.sleep(2000L); // 等当前进程退出后再启动
                            Runtime.getRuntime().exec(new String[]{javaBin, "-jar", jar.getAbsolutePath()});
                        } catch (Exception ignored) {
                        }
                    }).start();
                }
            } catch (Exception ignored) {
            }
        }
        Core.app.exit();
    }
}