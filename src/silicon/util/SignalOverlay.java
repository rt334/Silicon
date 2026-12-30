package silicon.util;

import arc.Core;
import arc.Events;
import arc.graphics.Color;
import arc.graphics.Pixmap;
import arc.graphics.Texture;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.GlyphLayout;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.math.geom.Rect;
import arc.math.geom.Vec2;
import arc.struct.ObjectIntMap;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Align;
import arc.util.Time;
import arc.util.Tmp;
import mindustry.Vars;
import mindustry.game.EventType;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Groups;
import mindustry.gen.Player;
import mindustry.gen.Unit;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.ui.Fonts;
import silicon.ui.SignalOverlayHud;
import silicon.world.blocks.signal.SignalChannel;
import silicon.world.blocks.signal.SignalJammer;
import silicon.world.blocks.signal.SignalJammer.SignalJammerBuild;
import silicon.world.blocks.signal.SignalRelay;
import silicon.world.blocks.signal.SignalRelay.SignalRelayBuild;
import silicon.world.blocks.signal.SignalSource;
import silicon.world.blocks.signal.SignalSource.SignalSourceBuild;

/**
 * 信号覆盖显示：H 键查看信号源覆盖、网络拓扑、光标实时探针与交互筛选。
 * <ul>
 *   <li>无论设置开关如何，按住 H 键始终显示信号强度；设置开启「切换」时按一下 H 键切换显示/隐藏；</li>
 *   <li>缩放滞回（560px ↔ 640px）平滑切换数字模式与范围热力图模式，消除阈值附近闪屏；</li>
 *   <li>范围模式使用视口预裁剪 + 节流 {@link Pixmap}/{@link Texture} 缓存，整层 1 次绘制调用；</li>
 *   <li>中继转发阈值（3.3）在数字与范围模式中均做视觉区分，并叠加本队信号拓扑与己方干扰半径；</li>
 *   <li>底部交互栏支持光标格探针读数、按信道（#1~#5）筛选与点击图例锁定单码。</li>
 * </ul>
 */
public class SignalOverlay {
    /** 信号显示颜色渐变：高强度=深蓝，低强度=浅蓝（不同强度颜色差异明显） */
    public static final Color DEEP_BLUE = Color.valueOf("1e4fb0");
    public static final Color LIGHT_BLUE = Color.valueOf("9dc3ff");
    /** 信号源选中/放置预览的范围圆颜色（深蓝） */
    public static final Color SIGNAL_COLOR = Color.valueOf("3a6fe0");
    /** 无信号颜色（灰色） */
    public static final Color NO_SIGNAL_COLOR = Color.valueOf("9a9a9a");
    /** 卫星直连中继标识色（星轨青） */
    private static final Color SAT_RELAY_COLOR = Color.valueOf("4de0ff");
    /** 信号源区分色板（备用：无编码时兜底；有编码时按 HSV 色相生成，颜色数量不限） */
    public static final Color[] SOURCE_COLORS = {
            Color.valueOf("e05555"), // 红
            Color.valueOf("e08a3a"), // 橙
            Color.valueOf("e0c43a"), // 黄
            Color.valueOf("9ec42a"), // 黄绿
            Color.valueOf("5fb04c"), // 绿
            Color.valueOf("2fbf8f"), // 青绿
            Color.valueOf("3ac0c0"), // 青
            Color.valueOf("3aa8e0"), // 天蓝
            Color.valueOf("4a6fe0"), // 蓝
            Color.valueOf("6a4ae0"), // 紫蓝
            Color.valueOf("8a4ae0"), // 紫
            Color.valueOf("bf4ae0"), // 品红
            Color.valueOf("e04a9a"), // 粉
            Color.valueOf("d07a4a"), // 棕
            Color.valueOf("9a9a9a"), // 灰
            Color.valueOf("c0c0c0"), // 银
    };
    /** 信号专属颜色缓存（编码 → Color），避免每帧分配 */
    private static final ObjectMap<String, Color> colorCache = new ObjectMap<>();
    /** 已分配的色相（度），用于为新信号选择与已有颜色差异最大的色相（保证颜色明显不同） */
    private static final Seq<Float> usedHues = new Seq<>();
    /** 色相使用次数：同色系（色相接近）时按次数交替亮度，进一步拉开区分 */
    private static final ObjectIntMap<Float> hueCount = new ObjectIntMap<>();

    /** 缩放基准阈值（兼容常量）及滞回上下界：进入范围模式 ≥ 640px，退回数字模式 ≤ 560px，避免边界闪屏 */
    public static final float ZOOM_THRESHOLD_WIDTH = 600f;
    public static final float ZOOM_RANGE_ENTER = 640f;
    public static final float ZOOM_DIGIT_ENTER = 560f;

    /** 范围热力图节流刷新周期（tick，约 12 Hz；拓扑/视角/筛选变化时立即刷新） */
    private static final float RANGE_REFRESH_TICKS = 5f;
    /** 范围热力图单边最大像素尺寸（超大图极远缩放时自动降采样步长 step≥2） */
    private static final int MAX_HEATMAP_DIM = 512;

    /** 预计算的强度数字字符串（0~MAX_STRENGTH），避免每帧分配 */
    private static final String[] NUMBER_STRINGS = new String[SignalSource.MAX_STRENGTH + 1];
    /** 逐格量字用的 GlyphLayout（静态复用，避免每格分配） */
    private static final GlyphLayout measure = new GlyphLayout();

    static {
        for (int i = 0; i < NUMBER_STRINGS.length; i++) {
            NUMBER_STRINGS[i] = String.valueOf(i);
        }
    }

    /** 光标格实时探针读数（纯数据结构，支持无头单元测试） */
    public static final class ProbeResult {
        public int gx, gy;
        public float totalEff;
        public float groundEff;
        public float satEff;
        public float interference;
        public int channel;
        public String code;
        public boolean jammed;
        public boolean relayCapable;
    }

    /** 滞回判定当前应处于范围模式还是数字模式（消除在 600px 附近来回缩放时的闪烁） */
    public static boolean nextRangeMode(boolean currentRangeMode, float cameraWidth) {
        return currentRangeMode ? cameraWidth > ZOOM_DIGIT_ENTER : cameraWidth >= ZOOM_RANGE_ENTER;
    }

    /** 按优先级解析当前查看的编码：显式锁定 > 配置面板打开 > 鼠标悬停 > null(自动) */
    public static String resolveViewCode(String locked, String config, String hover) {
        if (locked != null && !locked.isEmpty()) return locked;
        if (config != null && !config.isEmpty()) return config;
        if (hover != null && !hover.isEmpty()) return hover;
        return null;
    }

    /** 信号专属颜色：色相动态分配——新编码选择与所有已用颜色色相距离最大、且与所在区块背景色相差异大的色相
     *  （避开背景相近色，优先补色方向；bgHue=-1 表示背景无彩/未知，不限制）。
     *  信号间区分：色相最远点（主）；信号极多导致色相被迫接近（同色系）时，按色相使用次数交替亮度（75/40/100）
     *  与地图区分：有彩背景按色相避开 ±45°，无彩背景靠固定亮度（75）天然对比。结果缓存复用 */
    public static Color signalColor(String code, float bgHue) {
        Color cached = colorCache.get(code);
        if (cached != null) return cached;
        float hue;
        float minDist;
        if (usedHues.isEmpty()) {
            int h0 = code.hashCode() & 0x7fffffff;
            hue = h0 % 360f;
            if (bgHue >= 0f && hueDist(hue, bgHue) < 45f) {
                hue = (bgHue + 180f) % 360f;
            }
            minDist = 360f;
        } else {
            float bestHue = 0f, bestMin = -1f;
            for (float cand = 0f; cand < 360f; cand += 5f) {
                if (bgHue >= 0f && hueDist(cand, bgHue) < 45f) continue;
                float curMin = 360f;
                for (int i = 0; i < usedHues.size; i++) {
                    float d = hueDist(cand, usedHues.get(i));
                    if (d < curMin) curMin = d;
                }
                if (curMin > bestMin) {
                    bestMin = curMin;
                    bestHue = cand;
                }
            }
            hue = bestHue;
            minDist = bestMin;
        }
        usedHues.add(hue);
        int count = hueCount.get(hue, 0);
        float value = 75f;
        if (minDist < 30f) {
            int m = count % 3;
            value = m == 1 ? 40f : (m == 2 ? 100f : 75f);
        }
        hueCount.put(hue, count + 1);
        Color c = Color.HSVtoRGB(hue, 85f, value);
        colorCache.put(code, c);
        return c;
    }

    static float hueDist(float a, float b) {
        float d = Math.abs(a - b);
        return d > 180f ? 360f - d : d;
    }

    static float hueOf(Color c) {
        float r = c.r, g = c.g, b = c.b;
        float max = Math.max(r, Math.max(g, b)), min = Math.min(r, Math.min(g, b));
        if (max - min < 0.01f) return -1f;
        float h;
        if (max == r) h = 60f * ((g - b) / (max - min));
        else if (max == g) h = 60f * (2f + (b - r) / (max - min));
        else h = 60f * (4f + (r - g) / (max - min));
        if (h < 0f) h += 360f;
        return h;
    }

    static float groundHue(float wx, float wy) {
        if (Vars.world == null) return -1f;
        mindustry.world.Tile t = Vars.world.tileWorld(wx, wy);
        if (t == null || t.floor() == null) return -1f;
        return hueOf(t.floor().mapColor);
    }

    public static Color sourceColor(SignalSourceBuild sb) {
        if (sb.signal == null) return SOURCE_COLORS[0];
        return signalColor(sb.signal.name, groundHue(sb.x, sb.y));
    }

    public static Color relayColor(SignalRelayBuild rb) {
        String key = (rb.selectedSource != null && !rb.selectedSource.isEmpty())
                ? rb.selectedSource
                : rb.cacheId();
        return signalColor(key, groundHue(rb.x, rb.y));
    }

    static Color satelliteColor(String code, float t, Color out) {
        if (code != null) {
            out.set(signalColor(code, -1f));
        } else {
            out.set(LIGHT_BLUE).lerp(DEEP_BLUE, t);
        }
        return out;
    }

    static Color buildingColor(Building b) {
        if (b instanceof SignalSourceBuild sb) return sourceColor(sb);
        if (b instanceof SignalRelayBuild rb) {
            SignalSourceBuild src = rb.findSource();
            return src != null ? sourceColor(src) : relayColor(rb);
        }
        return LIGHT_BLUE;
    }

    private static boolean visible = false;
    private static boolean toggleVisible = false;
    private static boolean prevDown = false;
    /** 淡入淡出透明度（0~1，每帧向目标过渡；模式切换时不再归零） */
    private static float displayAlpha = 0f;
    /** 当前显示模式（true=范围，false=数字），使用滞回边界平滑切换 */
    private static boolean rangeMode = false;

    /** 用户在底部图例显式锁定的信号编码（null = 不锁定，跟随悬停/配置/自动） */
    private static String lockedCode = null;
    /** 信道筛选：0 = 全部信道，1~5 = 仅显示指定信道 */
    private static int filterChannel = 0;

    public static String lockedCode() {
        return lockedCode;
    }

    public static void setLockedCode(String code) {
        lockedCode = (code == null || code.isEmpty()) ? null : code;
        invalidateHeatmap();
    }

    public static void toggleLockedCode(String code) {
        if (code == null || code.isEmpty()) {
            lockedCode = null;
        } else {
            lockedCode = code.equals(lockedCode) ? null : code;
        }
        invalidateHeatmap();
    }

    public static int filterChannel() {
        return filterChannel;
    }

    public static void setFilterChannel(int ch) {
        filterChannel = (ch >= 1 && ch <= SignalJammer.CHANNEL_MAX) ? ch : 0;
        invalidateHeatmap();
    }

    public static void toggleFilterChannel(int ch) {
        if (ch < 1 || ch > SignalJammer.CHANNEL_MAX) {
            filterChannel = 0;
        } else {
            filterChannel = (filterChannel == ch) ? 0 : ch;
        }
        invalidateHeatmap();
    }

    // —— 范围热力图缓存（Pixmap + Texture，整层 1 次绘制调用） ——
    private static Pixmap rangePixmap;
    private static Texture rangeTexture;
    private static TextureRegion rangeRegion;
    private static int cacheCapW = 0, cacheCapH = 0;
    private static int cacheGx0 = Integer.MIN_VALUE, cacheGy0 = Integer.MIN_VALUE;
    private static int cachePw = 0, cachePh = 0, cacheStep = 1;
    private static Team cacheTeam = null;
    private static String cacheViewCode = null;
    private static int cacheFilterCh = -1;
    private static int cacheTopoRev = -1;
    private static float cacheBuiltTime = -999f;
    private static boolean heatmapValid = false;

    private static void invalidateHeatmap() {
        heatmapValid = false;
    }

    private static void disposeHeatmap() {
        if (rangeTexture != null) {
            rangeTexture.dispose();
            rangeTexture = null;
        }
        if (rangePixmap != null) {
            rangePixmap.dispose();
            rangePixmap = null;
        }
        rangeRegion = null;
        cacheCapW = 0;
        cacheCapH = 0;
        heatmapValid = false;
    }

    public static void init() {
        if (Vars.headless) return;
        Events.run(EventType.Trigger.drawOver, SignalOverlay::update);
        Events.on(EventType.ClientLoadEvent.class, e -> SignalOverlayHud.init());
    }

    /** 世界加载时重置：清空颜色缓存/色相分配/锁定筛选/热力图纹理 */
    public static void reset() {
        colorCache.clear();
        usedHues.clear();
        hueCount.clear();
        visible = false;
        toggleVisible = false;
        prevDown = false;
        displayAlpha = 0f;
        rangeMode = false;
        lockedCode = null;
        filterChannel = 0;
        disposeHeatmap();
        SignalOverlayHud.reset();
    }

    static void update() {
        Player player = Vars.player;
        if (player == null) return;
        Team team = player.team();
        // 锁定的编码若已无可用上行（含 18s 应急维持窗口），自动释放回自动模式
        if (lockedCode != null && !SignalChannel.hasUplink(team, lockedCode)) {
            lockedCode = null;
            invalidateHeatmap();
        }
        boolean blockKey = Vars.state.isMenu()
                || (Core.scene != null && Core.scene.hasKeyboard())
                || (Vars.ui != null && Vars.ui.chatfrag != null && Vars.ui.chatfrag.shown());
        boolean toggleMode = Core.settings.getBool("signal.hkey.toggle", true);
        boolean hold = !blockKey && silicon.Silicon.keySignalView != null && Core.input.keyDown(silicon.Silicon.keySignalView);
        if (toggleMode) {
            if (hold && !prevDown) toggleVisible = !toggleVisible;
            prevDown = hold;
            visible = hold || toggleVisible;
        } else {
            visible = hold;
        }
        displayAlpha = Mathf.lerp(displayAlpha, visible ? 1f : 0f, 0.18f);
        String view = viewCode(team);
        if (displayAlpha > 0.01f) {
            drawOverlay(team, displayAlpha, view);
        }
        if (visible) {
            Vec2 m = Core.input.mouseWorld();
            ProbeResult probe = probeTile(team, m.x, m.y, view, filterChannel);
            SignalOverlayHud.update(team, view, lockedCode, filterChannel, probe);
        } else if (displayAlpha < 0.01f) {
            SignalOverlayHud.hide();
        }
    }

    static void drawOverlay(Team team, float alpha, String viewCode) {
        Draw.z(Layer.overlayUI + 1f);
        // 滞回判定：不归零 displayAlpha，彻底消除 600px 附近来回缩放的闪屏
        rangeMode = nextRangeMode(rangeMode, Core.camera.width);
        if (rangeMode) {
            drawRangeComposite(team, alpha, viewCode);
        } else {
            drawNumbersOverlay(team, alpha, viewCode);
        }
        // 叠加本队信号网络拓扑（信号源浮标、级联虚线、断链/卫星中继提示、己方干扰范围圈）
        drawTopology(team, alpha, viewCode);
        Draw.reset();
    }

    /** 每信道有效强度/最强源/干扰/编码缓冲（静态复用） */
    private static final float[] effBuf = new float[SignalJammer.CHANNEL_MAX + 1];
    private static final Building[] srcBuf = new Building[SignalJammer.CHANNEL_MAX + 1];
    private static final float[] intBuf = new float[SignalJammer.CHANNEL_MAX + 1];
    private static final String[] codeBuf = new String[SignalJammer.CHANNEL_MAX + 1];
    private static final Building[] bestSrcTmp = new Building[1];
    private static final String[] bestCodeTmp = new String[1];
    private static final ProbeResult probeTmp = new ProbeResult();

    /** 当前查看的编码：锁定编码 > 打开的配置面板 > 鼠标悬停本队建筑 > null（自动） */
    static String viewCode(Team team) {
        String cfgCode = null;
        if (Vars.control != null && Vars.control.input != null && Vars.control.input.config != null
                && Vars.control.input.config.isShown()) {
            Building b = Vars.control.input.config.getSelected();
            if (b != null && b.team == team) cfgCode = codeOf(b);
        }
        String hoverCode = null;
        if (Vars.world != null) {
            Vec2 m = Core.input.mouseWorld();
            Building b = Vars.world.buildWorld(m.x, m.y);
            if (b != null && b.team == team) hoverCode = codeOf(b);
        }
        return resolveViewCode(lockedCode, cfgCode, hoverCode);
    }

    /** 建筑携带的编码：信号源=自身编码；中继=绑定编码；卫星控制台/定位器/反卫星拦截塔=所选编码；其余（含检测器）→ null */
    public static String codeOf(Building b) {
        if (b instanceof SignalSourceBuild sb) {
            return sb.signal == null ? null : sb.signal.name;
        }
        if (b instanceof SignalRelayBuild rb) {
            return (rb.selectedSource == null || rb.selectedSource.isEmpty()) ? null : rb.selectedSource;
        }
        if (b instanceof silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild cb) {
            return (cb.selectedSignal == null || cb.selectedSignal.isEmpty()) ? null : cb.selectedSignal;
        }
        if (b instanceof silicon.world.blocks.signal.SatelliteLocator.SatelliteLocatorBuild lb) {
            return (lb.selectedSignal == null || lb.selectedSignal.isEmpty()) ? null : lb.selectedSignal;
        }
        if (b instanceof silicon.world.blocks.defense.AsatInterceptor.AsatInterceptorBuild ab) {
            return (ab.selectedSignal == null || ab.selectedSignal.isEmpty()) ? null : ab.selectedSignal;
        }
        return null;
    }

    /**
     * 探测指定世界坐标所在格的实时信号状态（光标探针用，纯计算无渲染依赖）。
     * 严格遵循当前 {@code viewCode} 与 {@code filterCh}（0=全信道，1~5=单信道）。
     */
    /** 战争迷雾可见性判断：迷雾未启用时全图可见；启用时严格尊重队伍视野，防止信号覆盖/探针透视敌方干扰器 */
    static boolean isFogVisible(Team team, int gx, int gy) {
        if (Vars.state == null || !Vars.state.rules.fog || Vars.fogControl == null || team == null) return true;
        return Vars.fogControl.isVisibleTile(team, gx, gy);
    }

    public static ProbeResult probeTile(Team team, float worldX, float worldY, String viewCode, int filterCh) {
        int gx = Mathf.round(worldX / 8f);
        int gy = Mathf.round(worldY / 8f);
        ProbeResult r = probeTmp;
        r.gx = gx;
        r.gy = gy;
        r.totalEff = 0f;
        r.groundEff = 0f;
        r.satEff = 0f;
        r.interference = 0f;
        r.channel = 0;
        r.code = null;
        r.jammed = false;
        r.relayCapable = false;
        if (!isFogVisible(team, gx, gy)) {
            return r;
        }
        float wx = gx * 8f, wy = gy * 8f;
        SignalChannel.usableAll(team, wx, wy, effBuf, srcBuf, intBuf, codeBuf, viewCode);

        int chStart = (filterCh >= 1 && filterCh <= SignalJammer.CHANNEL_MAX) ? filterCh : 1;
        int chEnd = (filterCh >= 1 && filterCh <= SignalJammer.CHANNEL_MAX) ? filterCh : SignalJammer.CHANNEL_MAX;
        float maxJamInt = 0f;
        for (int ch = chStart; ch <= chEnd; ch++) {
            float e = effBuf[ch];
            if (e > r.totalEff) {
                r.totalEff = e;
                r.channel = ch;
                r.code = codeBuf[ch];
                r.groundEff = SignalChannel.lastGroundEff(ch);
                r.satEff = SignalChannel.lastSatEff(ch);
                r.interference = Math.max(0f, intBuf[ch] - SignalChannel.NOISE_FLOOR);
            }
            if (SignalChannel.lastUsableJammed(ch)) {
                float extra = Math.max(0f, intBuf[ch] - SignalChannel.NOISE_FLOOR);
                if (extra > maxJamInt) maxJamInt = extra;
            }
        }
        if (r.totalEff > 0f) {
            r.relayCapable = r.totalEff > SignalRelay.FORWARD_THRESHOLD;
        } else if (SignalChannel.lastUsableJammed(filterCh)) {
            r.jammed = true;
            r.interference = maxJamInt;
        }
        return r;
    }

    /** 每格最大有效信号（支持按 filterCh 过滤单信道；与频谱面板共用 SignalChannel.usableAll） */
    static float bestSignal(Team team, float wx, float wy, Building[] bestSrcOut, String[] bestCodeOut,
                            String viewCode, int filterCh) {
        SignalChannel.usableAll(team, wx, wy, effBuf, srcBuf, null, codeBuf, viewCode);
        float best = 0f;
        Building bestSrc = null;
        String bestCode = null;
        int chStart = (filterCh >= 1 && filterCh <= SignalJammer.CHANNEL_MAX) ? filterCh : 1;
        int chEnd = (filterCh >= 1 && filterCh <= SignalJammer.CHANNEL_MAX) ? filterCh : SignalJammer.CHANNEL_MAX;
        for (int ch = chStart; ch <= chEnd; ch++) {
            if (effBuf[ch] > best) {
                best = effBuf[ch];
                bestSrc = srcBuf[ch];
                bestCode = codeBuf[ch];
            }
        }
        bestSrcOut[0] = bestSrc;
        bestCodeOut[0] = bestSrc == null ? bestCode : null;
        return best;
    }

    /** 本帧"可能有信号"的包围盒（按当前 viewCode 与 filterCh 精确裁剪，显著减少无用遍历） */
    private static final Rect coverBounds = new Rect();

    static boolean computeCoverBounds(Team team, String viewCode, int filterCh) {
        float r = SignalSource.RADIUS * 8f;
        float minx = Float.MAX_VALUE, miny = Float.MAX_VALUE, maxx = -Float.MAX_VALUE, maxy = -Float.MAX_VALUE;
        for (SignalSourceBuild sb : SignalSource.allSources(team)) {
            if (sb.signal == null) continue;
            if (viewCode != null && !viewCode.equals(sb.signal.name)) continue;
            if (filterCh > 0 && sb.channel != filterCh) continue;
            minx = Math.min(minx, sb.x - r);
            miny = Math.min(miny, sb.y - r);
            maxx = Math.max(maxx, sb.x + r);
            maxy = Math.max(maxy, sb.y + r);
        }
        for (SignalRelayBuild rb : SignalRelay.allRelays(team)) {
            if (!rb.active) continue;
            if (viewCode != null && !viewCode.equals(rb.selectedSource)) continue;
            if (filterCh > 0 && rb.signalChannel() != filterCh) continue;
            minx = Math.min(minx, rb.x - r);
            miny = Math.min(miny, rb.y - r);
            maxx = Math.max(maxx, rb.x + r);
            maxy = Math.max(maxy, rb.y + r);
        }
        for (SatelliteManager.SatelliteRecord rec : SatelliteManager.satellites(team)) {
            if (viewCode != null && !viewCode.equals(rec.code)) continue;
            if (filterCh > 0 && rec.channel != filterCh) continue;
            if (rec.code != null && !SignalChannel.hasUplink(team, rec.code)) continue;
            Unit u = Groups.unit.getByID(rec.unitId);
            if (u == null) continue;
            float cr = SatelliteManager.coverageRadius(rec);
            minx = Math.min(minx, u.x - cr);
            miny = Math.min(miny, u.y - cr);
            maxx = Math.max(maxx, u.x + cr);
            maxy = Math.max(maxy, u.y + cr);
        }
        if (minx > maxx) {
            coverBounds.set(0f, 0f, 0f, 0f);
            return false;
        }
        coverBounds.set(minx, miny, maxx - minx, maxy - miny);
        return true;
    }

    /** 数字模式：可见区域内逐格显示可用度数字；≤ 3.3 弱信号边缘灰暗区分，被干扰盲区标绯红 × */
    static void drawNumbersOverlay(Team team, float alpha, String viewCode) {
        if (!computeCoverBounds(team, viewCode, filterChannel)) return;
        Rect view = Core.camera.bounds(Tmp.r1);
        int x0 = Math.max((int) Math.floor(view.x / 8f) - 1, (int) Math.floor(coverBounds.x / 8f));
        int x1 = Math.min((int) Math.ceil((view.x + view.width) / 8f) + 1, (int) Math.ceil((coverBounds.x + coverBounds.width) / 8f));
        int y0 = Math.max((int) Math.floor(view.y / 8f) - 1, (int) Math.floor(coverBounds.y / 8f));
        int y1 = Math.min((int) Math.ceil((view.y + view.height) / 8f) + 1, (int) Math.ceil((coverBounds.y + coverBounds.height) / 8f));
        if (Vars.world != null) {
            x0 = Math.max(0, x0);
            y0 = Math.max(0, y0);
            x1 = Math.min(Vars.world.width() - 1, x1);
            y1 = Math.min(Vars.world.height() - 1, y1);
        }
        if (x0 > x1 || y0 > y1) return;

        float digitAlpha = Core.settings.getInt("signal.digitAlpha", 80) / 100f;
        Color oldFontColor = Fonts.def.getColor();
        float oldScale = Fonts.def.getData().scaleX;
        float screenH = Core.graphics.getBackBufferHeight();
        float scale = Mathf.clamp(0.2f * Core.graphics.getHeight() / (screenH <= 0f ? 1440f : screenH), 0.1f, 0.5f);
        Fonts.def.getData().setScale(scale);
        Building[] bestSrc = bestSrcTmp;
        String[] bestCode = bestCodeTmp;

        SignalChannel.setOverlayBounds(team, x0 * 8f, y0 * 8f, x1 * 8f, y1 * 8f);
        try {
            final float cell = 8f;
            final float digitH = Fonts.def.getCapHeight();
            for (int gx = x0; gx <= x1; gx++) {
                for (int gy = y0; gy <= y1; gy++) {
                    if (!isFogVisible(team, gx, gy)) continue;
                    float wx = gx * cell, wy = gy * cell;
                    float s = bestSignal(team, wx, wy, bestSrc, bestCode, viewCode, filterChannel);
                    if (s <= 0f) {
                        if (SignalChannel.lastUsableJammed(filterChannel)) {
                            Tmp.c1.set(SignalJammer.JAM_COLOR).a(0.68f * digitAlpha * alpha);
                            Fonts.def.setColor(Tmp.c1);
                            measure.setText(Fonts.def, "×");
                            Fonts.def.draw("×", wx - measure.width * 0.5f, wy + digitH * 0.5f, Align.left);
                        }
                        continue;
                    }
                    int val = Mathf.round(s);
                    float t = s / SignalSource.MAX_STRENGTH;
                    if (bestSrc[0] != null) {
                        Tmp.c1.set(buildingColor(bestSrc[0]));
                    } else {
                        satelliteColor(bestCode[0], t, Tmp.c1);
                    }
                    // 中继转发阈值（3.3）视觉区分：不可转发的弱边缘明显降饱和与透明度
                    if (s <= SignalRelay.FORWARD_THRESHOLD) {
                        Tmp.c1.lerp(NO_SIGNAL_COLOR, 0.55f);
                        Tmp.c1.a(0.45f * digitAlpha * alpha);
                    } else {
                        Tmp.c1.a((0.68f + 0.32f * t) * digitAlpha * alpha);
                    }
                    String num = NUMBER_STRINGS[Mathf.clamp(val, 0, SignalSource.MAX_STRENGTH)];
                    Fonts.def.setColor(Tmp.c1);
                    measure.setText(Fonts.def, num);
                    Fonts.def.draw(num, wx - measure.width * 0.5f, wy + digitH * 0.5f, Align.left);
                }
            }
        } finally {
            SignalChannel.clearOverlayBounds();
            Fonts.def.setColor(oldFontColor);
            Fonts.def.getData().setScale(oldScale);
        }
    }

    private static int nextBucket(int size) {
        int b = ((size + 63) / 64) * 64;
        return Math.max(64, Math.min(MAX_HEATMAP_DIM, b));
    }

    /**
     * 范围模式（节流 Pixmap/Texture 缓存）：
     * - 仅计算视口与覆盖包围盒的交集（去掉旧版 ±15 格无效外扩），并在单帧预裁剪视口内源/中继/干扰器；
     * - 正常每 5 tick 更新一次（拓扑变更/视口移动/编码或信道切换时立即更新），整层仅 1 次 Draw.rect；
     * - 超过转发阈值（3.3）的格全饱和绘制，0 < eff ≤ 3.3 的弱边缘明显变淡形成清晰可转发轮廓，受干扰盲区绘绯红块。
     */
    static void drawRangeComposite(Team team, float alpha, String viewCode) {
        if (!computeCoverBounds(team, viewCode, filterChannel)) return;
        Rect view = Core.camera.bounds(Tmp.r1);
        int covX0 = (int) Math.floor(coverBounds.x / 8f);
        int covY0 = (int) Math.floor(coverBounds.y / 8f);
        int covX1 = (int) Math.ceil((coverBounds.x + coverBounds.width) / 8f);
        int covY1 = (int) Math.ceil((coverBounds.y + coverBounds.height) / 8f);
        if (Vars.world != null) {
            covX0 = Math.max(0, covX0);
            covY0 = Math.max(0, covY0);
            covX1 = Math.min(Vars.world.width() - 1, covX1);
            covY1 = Math.min(Vars.world.height() - 1, covY1);
        }
        int x0 = Math.max((int) Math.floor(view.x / 8f) - 1, covX0);
        int x1 = Math.min((int) Math.ceil((view.x + view.width) / 8f) + 1, covX1);
        int y0 = Math.max((int) Math.floor(view.y / 8f) - 1, covY0);
        int y1 = Math.min((int) Math.ceil((view.y + view.height) / 8f) + 1, covY1);
        if (x0 > x1 || y0 > y1) return;

        // 重建时增加外边距缓冲，小幅平移视口可直接复用既有 GPU 纹理而不逐帧上传
        final int pad = 16;
        int rx0 = Math.max(x0 - pad, covX0);
        int ry0 = Math.max(y0 - pad, covY0);
        int rx1 = Math.min(x1 + pad, covX1);
        int ry1 = Math.min(y1 + pad, covY1);
        int tileW = rx1 - rx0 + 1;
        int tileH = ry1 - ry0 + 1;
        int step = Math.max(1, (Math.max(tileW, tileH) + MAX_HEATMAP_DIM - 1) / MAX_HEATMAP_DIM);
        int pw = (tileW + step - 1) / step;
        int ph = (tileH + step - 1) / step;

        int cacheGx1 = cacheGx0 + Math.max(0, cachePw - 1) * cacheStep;
        int cacheGy1 = cacheGy0 + Math.max(0, cachePh - 1) * cacheStep;
        int topoRev = SignalChannel.topologyRevision();
        boolean sameView = heatmapValid
                && x0 >= cacheGx0 && y0 >= cacheGy0 && x1 <= cacheGx1 && y1 <= cacheGy1
                && cacheStep == step
                && cacheTeam == team
                && (viewCode == null ? cacheViewCode == null : viewCode.equals(cacheViewCode))
                && cacheFilterCh == filterChannel
                && cacheTopoRev == topoRev;
        // 有在轨卫星移动时按 5 tick 节流平滑刷新；静态地面网靠 topoRev 即时刷新，并保留 30 tick 兜底（覆盖应急窗口到期等边界）
        boolean hasMovingSat = !SatelliteManager.satellites(team).isEmpty();
        float refreshTicks = hasMovingSat ? RANGE_REFRESH_TICKS : 30f;
        boolean expired = Time.time - cacheBuiltTime >= refreshTicks || Time.time < cacheBuiltTime;

        if (!sameView || expired) {
            rebuildRangeHeatmap(team, viewCode, rx0, ry0, pw, ph, step, topoRev);
        }

        if (rangeRegion != null && cachePw > 0 && cachePh > 0) {
            float rangeAlpha = Core.settings.getInt("signal.rangeAlpha", 45) / 100f;
            float worldW = cachePw * cacheStep * 8f;
            float worldH = cachePh * cacheStep * 8f;
            // 像素中心对齐格心（tile gx 占据 [gx*8 - 4, gx*8 + 4]）
            float cx = cacheGx0 * 8f - 4f + worldW * 0.5f;
            float cy = cacheGy0 * 8f - 4f + worldH * 0.5f;
            Draw.color(1f, 1f, 1f, rangeAlpha * alpha);
            Draw.rect(rangeRegion, cx, cy, worldW, worldH);
            Draw.color();
        }
    }

    private static void rebuildRangeHeatmap(Team team, String viewCode, int x0, int y0,
                                            int pw, int ph, int step, int topoRev) {
        int needW = nextBucket(pw);
        int needH = nextBucket(ph);
        if (rangePixmap == null || needW > cacheCapW || needH > cacheCapH
                || needW * 2 < cacheCapW || needH * 2 < cacheCapH) {
            disposeHeatmap();
            cacheCapW = needW;
            cacheCapH = needH;
            rangePixmap = new Pixmap(cacheCapW, cacheCapH);
            rangeTexture = new Texture(rangePixmap);
            rangeTexture.setFilter(Texture.TextureFilter.nearest);
            rangeRegion = new TextureRegion(rangeTexture);
        }
        rangePixmap.fill(0);

        Building[] bestSrc = bestSrcTmp;
        String[] bestCode = bestCodeTmp;
        float maxWx = (x0 + (pw - 1) * step) * 8f;
        float maxWy = (y0 + (ph - 1) * step) * 8f;

        SignalChannel.setOverlayBounds(team, x0 * 8f, y0 * 8f, maxWx, maxWy);
        try {
            float halfStepOffset = (step - 1) * 4f;
            for (int ix = 0; ix < pw; ix++) {
                int gx = x0 + ix * step;
                float wx = gx * 8f + halfStepOffset;
                for (int iy = 0; iy < ph; iy++) {
                    int gy = y0 + iy * step;
                    if (!isFogVisible(team, gx, gy)) continue;
                    float wy = gy * 8f + halfStepOffset;
                    float s = bestSignal(team, wx, wy, bestSrc, bestCode, viewCode, filterChannel);
                    int py = ph - 1 - iy; // Pixmap Y 向下，世界 Y 向上
                    if (s <= 0f) {
                        if (SignalChannel.lastUsableJammed(filterChannel)) {
                            Tmp.c2.set(SignalJammer.JAM_COLOR).a(0.46f);
                            rangePixmap.setRaw(ix, py, Tmp.c2.rgba());
                        }
                        continue;
                    }
                    float t = s / SignalSource.MAX_STRENGTH;
                    if (bestSrc[0] != null) {
                        Tmp.c2.set(buildingColor(bestSrc[0]));
                    } else {
                        satelliteColor(bestCode[0], t, Tmp.c2);
                    }
                    // 中继转发阈值（3.3）分界：可转发区饱和高亮，弱边缘明显淡化灰移
                    if (s <= SignalRelay.FORWARD_THRESHOLD) {
                        Tmp.c2.lerp(NO_SIGNAL_COLOR, 0.35f).a(0.22f);
                    } else {
                        Tmp.c2.a(0.48f + 0.38f * t);
                    }
                    rangePixmap.setRaw(ix, py, Tmp.c2.rgba());
                }
            }
        } finally {
            SignalChannel.clearOverlayBounds();
        }

        rangeTexture.draw(rangePixmap);
        rangeRegion.set(0, 0, pw, ph);
        cacheGx0 = x0;
        cacheGy0 = y0;
        cachePw = pw;
        cachePh = ph;
        cacheStep = step;
        cacheTeam = team;
        cacheViewCode = viewCode;
        cacheFilterCh = filterChannel;
        cacheTopoRev = topoRev;
        cacheBuiltTime = Time.time;
        heatmapValid = true;
    }

    /**
     * H 键网络拓扑叠加层（严格只绘制本队建筑，零战争迷雾泄露）：
     * - 信号源：编码色定位圈 + 小型悬浮标签 {@code CODE #CH}（断电/停用灰显）；
     * - 信号中继器：源 → 中继 → 下一跳级联虚线、激活/断链状态环、纯卫星供电中继青色菱标；
     * - 己方运行中的干扰器：淡绯红 15 格干扰范围圈。
     */
    static void drawTopology(Team team, float alpha, String viewCode) {
        Rect view = Core.camera.bounds(Tmp.r2);
        float margin = SignalSource.RADIUS * 8f + 16f;
        float vx0 = view.x - margin, vy0 = view.y - margin;
        float vx1 = view.x + view.width + margin, vy1 = view.y + view.height + margin;

        Seq<SignalSourceBuild> sources = SignalSource.allSources(team);
        Seq<SignalRelayBuild> relays = SignalRelay.allRelays(team);

        // 1) 己方运行中的干扰器 15 格淡圈（不显示敌方干扰器）
        for (int i = 0; i < SignalJammer.allJammers().size; i++) {
            SignalJammerBuild jb = SignalJammer.allJammers().get(i);
            if (jb.team != team || !jb.jamming()) continue;
            if (jb.x < vx0 || jb.x > vx1 || jb.y < vy0 || jb.y > vy1) continue;
            if (filterChannel > 0 && jb.jamChannel != SignalJammer.ALL && jb.jamChannel != filterChannel) continue;
            Tmp.c1.set(SignalJammer.JAM_COLOR).a(0.42f * alpha);
            Drawf.dashCircle(jb.x, jb.y, SignalSource.RADIUS * 8f, Tmp.c1);
        }

        // 1.5) 本队信号检测器的被动干扰测向扇区（±18°，仅方向不泄坐标）
        Seq<silicon.world.blocks.signal.SignalDetector.SignalDetectorBuild> detectors =
                silicon.world.blocks.signal.SignalDetector.allDetectors(team);
        for (int i = 0; i < detectors.size; i++) {
            silicon.world.blocks.signal.SignalDetector.SignalDetectorBuild db = detectors.get(i);
            if (db.x < vx0 || db.x > vx1 || db.y < vy0 || db.y > vy1) continue;
            if (silicon.world.blocks.signal.SignalDetector.computeJammerBearing(team, db.x, db.y, Tmp.v1) > 0f) {
                silicon.world.blocks.signal.SignalDetector.drawDfCone(db.x, db.y, Tmp.v1, 0.75f * alpha);
            }
        }

        // 2) 中继器级联连线 + 状态环
        for (int i = 0; i < relays.size; i++) {
            SignalRelayBuild rb = relays.get(i);
            if (rb.x < vx0 || rb.x > vx1 || rb.y < vy0 || rb.y > vy1) continue;
            String code = rb.selectedSource;
            if (viewCode != null && !viewCode.equals(code)) continue;
            if (filterChannel > 0 && rb.signalChannel() != filterChannel) continue;

            if (code == null || code.isEmpty()) {
                Lines.stroke(1.1f);
                Draw.color(NO_SIGNAL_COLOR, 0.55f * alpha);
                Lines.square(rb.x, rb.y, 6f, 45f);
                continue;
            }

            Color sigCol = buildingColor(rb);
            Building upstream = findUpstream(rb, sources, relays);
            if (upstream != null) {
                float dist = Mathf.dst(upstream.x, upstream.y, rb.x, rb.y);
                int segs = Math.max(4, (int) (dist / 10f));
                Lines.stroke(rb.active ? 1.4f : 1.1f);
                if (rb.active) {
                    Draw.color(sigCol, 0.72f * alpha);
                } else {
                    Draw.color(SignalJammer.JAM_COLOR, 0.58f * alpha);
                }
                Lines.dashLine(upstream.x, upstream.y, rb.x, rb.y, segs);
            } else if (rb.active) {
                // 地面无直连上游但处于激活态 → 由在轨卫星供信，标出星轨青菱形
                Lines.stroke(1.4f);
                Draw.color(SAT_RELAY_COLOR, 0.85f * alpha);
                Lines.poly(rb.x, rb.y, 4, 8.5f, 45f);
            }

            Lines.stroke(1.4f);
            Draw.color(rb.active ? sigCol : SignalJammer.JAM_COLOR, 0.85f * alpha);
            Lines.square(rb.x, rb.y, 5.5f, 45f);
        }

        // 3) 信号源标记环 + 精简悬浮标签（CODE #CH）
        Color oldCol = Fonts.outline.getColor();
        float oldScale = Fonts.outline.getData().scaleX;
        float tagScale = Mathf.clamp(Core.camera.width / 2600f, 0.16f, 0.34f);
        Fonts.outline.getData().setScale(tagScale);
        try {
            float capH = Fonts.outline.getCapHeight();
            for (int i = 0; i < sources.size; i++) {
                SignalSourceBuild sb = sources.get(i);
                if (sb.signal == null) continue;
                if (sb.x < vx0 || sb.x > vx1 || sb.y < vy0 || sb.y > vy1) continue;
                if (viewCode != null && !viewCode.equals(sb.signal.name)) continue;
                if (filterChannel > 0 && sb.channel != filterChannel) continue;

                boolean online = sb.strengthAt(sb.x, sb.y) > 0f;
                Color col = online ? sourceColor(sb) : NO_SIGNAL_COLOR;
                Lines.stroke(1.6f);
                Draw.color(col, 0.9f * alpha);
                Lines.circle(sb.x, sb.y, 6.5f);

                String tag = sb.signal.name + " #" + sb.channel + (online ? "" : " ×");
                measure.setText(Fonts.outline, tag);
                float ty = sb.y + 9f + capH;
                Draw.color(0f, 0f, 0f, 0.52f * alpha);
                Fill.rect(sb.x, ty - capH * 0.5f, measure.width + 4f, capH + 3f);
                Tmp.c1.set(col).a(0.95f * alpha);
                Fonts.outline.setColor(Tmp.c1);
                Fonts.outline.draw(tag, sb.x - measure.width * 0.5f, ty, Align.left);
            }
        } finally {
            Fonts.outline.setColor(oldCol);
            Fonts.outline.getData().setScale(oldScale);
        }
    }

    /** 供中继器选中绘制与拓扑叠加共用：查找中继器最近的同编码上游地面发射机 */
    public static Building findRelayUpstream(Team team, SignalRelayBuild rb) {
        if (team == null || rb == null) return null;
        return findUpstream(rb, SignalSource.allSources(team), SignalRelay.allRelays(team));
    }

    /** 查找中继器最近的同编码上游地面发射机（优先 15 格内正在发射的信号源，其次更近活源的激活同码中继，最后回退离线源） */
    private static Building findUpstream(SignalRelayBuild rb, Seq<SignalSourceBuild> sources, Seq<SignalRelayBuild> relays) {
        String code = rb.selectedSource;
        if (code == null || code.isEmpty()) return null;
        float maxR2 = (SignalSource.RADIUS * 8f) * (SignalSource.RADIUS * 8f);

        SignalSourceBuild bestLiveSrc = null;
        float bestLiveSrcD2 = maxR2;
        SignalSourceBuild bestOfflineSrc = null;
        float bestOfflineSrcD2 = maxR2;
        float myMinLiveSrcD2 = Float.MAX_VALUE;
        float myMinAnySrcD2 = Float.MAX_VALUE;
        for (int i = 0; i < sources.size; i++) {
            SignalSourceBuild sb = sources.get(i);
            if (sb.signal == null || !code.equals(sb.signal.name)) continue;
            float d2 = Mathf.dst2(rb.x, rb.y, sb.x, sb.y);
            if (d2 < myMinAnySrcD2) myMinAnySrcD2 = d2;
            if (sb.emitting()) {
                if (d2 < myMinLiveSrcD2) myMinLiveSrcD2 = d2;
                if (d2 < bestLiveSrcD2) {
                    bestLiveSrcD2 = d2;
                    bestLiveSrc = sb;
                }
            } else if (d2 < bestOfflineSrcD2) {
                bestOfflineSrcD2 = d2;
                bestOfflineSrc = sb;
            }
        }
        if (bestLiveSrc != null) return bestLiveSrc;

        boolean useLiveRef = myMinLiveSrcD2 < Float.MAX_VALUE;
        float myMinSrcD2 = useLiveRef ? myMinLiveSrcD2 : myMinAnySrcD2;
        SignalRelayBuild bestRelay = null;
        float bestRelayD2 = maxR2;
        for (int i = 0; i < relays.size; i++) {
            SignalRelayBuild other = relays.get(i);
            if (other == rb || !other.active || !code.equals(other.selectedSource)) continue;
            float d2 = Mathf.dst2(rb.x, rb.y, other.x, other.y);
            if (d2 >= bestRelayD2) continue;
            float otherMinSrcD2 = minDist2ToSource(other.x, other.y, code, sources, useLiveRef);
            if (otherMinSrcD2 < myMinSrcD2 - 1f || (Math.abs(otherMinSrcD2 - myMinSrcD2) <= 1f && other.id < rb.id)) {
                bestRelayD2 = d2;
                bestRelay = other;
            }
        }
        return bestRelay != null ? bestRelay : bestOfflineSrc;
    }

    private static float minDist2ToSource(float x, float y, String code, Seq<SignalSourceBuild> sources, boolean onlyEmitting) {
        float best = Float.MAX_VALUE;
        for (int i = 0; i < sources.size; i++) {
            SignalSourceBuild sb = sources.get(i);
            if (sb.signal == null || !code.equals(sb.signal.name)) continue;
            if (onlyEmitting && !sb.emitting()) continue;
            float d2 = Mathf.dst2(x, y, sb.x, sb.y);
            if (d2 < best) best = d2;
        }
        return best;
    }
}
