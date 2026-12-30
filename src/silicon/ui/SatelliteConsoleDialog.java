package silicon.ui;

import arc.Core;
import arc.graphics.Color;
import arc.graphics.Texture;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.GlyphLayout;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.TextureRegion;
import arc.input.KeyCode;
import arc.math.Angles;
import arc.math.Mathf;
import arc.math.geom.Rect;
import arc.math.geom.Vec2;
import arc.scene.Element;
import arc.scene.event.InputEvent;
import arc.scene.event.InputListener;
import arc.scene.event.Touchable;
import arc.scene.style.Drawable;
import arc.scene.ui.ButtonGroup;
import arc.scene.ui.Image;
import arc.scene.ui.Label;
import arc.scene.ui.ScrollPane;
import arc.scene.ui.TextButton;
import arc.scene.ui.TextField;
import arc.scene.ui.layout.Scl;
import arc.scene.ui.layout.Table;
import arc.struct.IntSeq;
import arc.struct.Seq;
import arc.util.Align;
import arc.util.Time;
import arc.util.Tmp;
import mindustry.Vars;
import mindustry.content.Liquids;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Icon;
import mindustry.gen.Tex;
import mindustry.gen.Unit;
import mindustry.graphics.Pal;
import mindustry.graphics.Shaders;
import mindustry.input.DesktopInput;
import mindustry.type.ItemStack;
import mindustry.ui.Bar;
import mindustry.ui.Fonts;
import mindustry.ui.Styles;
import mindustry.ui.dialogs.BaseDialog;
import silicon.content.SatelliteUnits;
import silicon.util.LoicWeapon;
import silicon.util.OrbitSatelliteController;
import silicon.util.SatelliteIntel;
import silicon.util.SatelliteManager;
import silicon.util.SatelliteTrajectory;
import silicon.util.SignalOverlay;
import silicon.util.WorldLaunchPicker;
import silicon.world.blocks.defense.AsatInterceptor;
import silicon.world.blocks.satellite.SatelliteConsole;
import silicon.world.blocks.satellite.SatelliteLauncher;
import silicon.world.blocks.signal.SatelliteLocator;
import silicon.world.blocks.signal.SignalChannel;
import silicon.world.blocks.signal.SignalSource;

import java.util.Locale;

/**
 * 卫星任务控制终端界面（{@link SatelliteConsole} 专用）。
 * <p>
 * 视觉与信息架构参考轨道任务控制中心（Mission Control）：
 * <ul>
 *   <li>顶部遥测状态栏：终端在线状态、坐标、信号链路、1:1 中枢绑定、在轨/待发射/敌情/钉选实时计数；</li>
 *   <li>左侧实时轨道战术雷达：以当前地图缩略图为暗色战术底图，叠加本队在轨卫星、±50s 预测星下点轨迹、
 *       信号覆盖圆 / LOIC 打击圈、地面发射/探测/拦截设施与定位器上报的敌方卫星；支持点击选中目标或点击空地跳转视角；</li>
 *   <li>右侧三页签控制区：
 *     <ol>
 *       <li><b>发射控制</b>：信号编码检索（含信道标识）、绑定中枢实时遥测条（制造进度/缺料诊断/石油/发射缓冲电）、
 *           载荷与轨道规格选择器、6 项发射前自检清单与发射按钮；</li>
 *       <li><b>在轨编队</b>：类型/失联筛选、全域 LOIC 一键火控（停火/开火/对星）、逐星遥测卡片
 *           （定位 / 追踪相机 / 一键接管 / 钉选世界轨迹 / 在轨重绑信号 / 退役）；</li>
 *       <li><b>敌情防空</b>：定位器汇总的敌方天基威胁列表（严格遵守定位器情报边界，不透视迷雾）
 *           与本队定位器 / 反卫星拦截塔阵地状态总览。</li>
 *     </ol>
 *   </li>
 * </ul>
 */
public class SatelliteConsoleDialog extends BaseDialog {
    public static final int TAB_LAUNCH = 0;
    public static final int TAB_FLEET = 1;
    public static final int TAB_THREAT = 2;

    private static final int FILTER_ALL = 0;
    private static final int FILTER_SIGNAL = 1;
    private static final int FILTER_ION = 2;
    private static final int FILTER_MUTED = 3;

    // —— 轨道任务控制终端配色（与 SatelliteLauncherDialog 共享 SatelliteUiTheme）——
    private static final Color BG_DECK = SatelliteUiTheme.BG_DECK;
    private static final Color BG_CARD = SatelliteUiTheme.BG_CARD;
    private static final Color BG_CARD_ALT = SatelliteUiTheme.BG_CARD_ALT;
    private static final Color BG_HEADER = SatelliteUiTheme.BG_HEADER;
    private static final Color BG_RADAR = SatelliteUiTheme.BG_RADAR;
    private static final Color COL_CYAN = SatelliteUiTheme.COL_CYAN;
    private static final Color COL_AMBER = SatelliteUiTheme.COL_AMBER;
    private static final Color COL_CRIMSON = SatelliteUiTheme.COL_CRIMSON;
    private static final Color COL_OK = SatelliteUiTheme.COL_OK;
    private static final Color COL_DIM = SatelliteUiTheme.COL_DIM;
    private static final Color COL_GRID = SatelliteUiTheme.COL_GRID;
    private static final Color COL_MAP_TINT = SatelliteUiTheme.COL_MAP_TINT;

    private static Drawable bgDeck, bgCard, bgCardAlt, bgHeader, bgRadar, bgAccentCyan, bgAccentCrimson;

    private static void ensureSkins() {
        if (bgDeck != null) return;
        SatelliteUiTheme.ensureSkins();
        bgDeck = SatelliteUiTheme.bgDeck();
        bgCard = SatelliteUiTheme.bgCard();
        bgCardAlt = SatelliteUiTheme.bgCardAlt();
        bgHeader = SatelliteUiTheme.bgHeader();
        bgRadar = SatelliteUiTheme.bgRadar();
        bgAccentCyan = SatelliteUiTheme.bgAccentCyan();
        bgAccentCrimson = SatelliteUiTheme.bgAccentCrimson();
    }

    private final SatelliteConsole.SatelliteConsoleBuild console;
    private final Team team;

    /** 右侧工作区容器与底部页签状态 */
    private Table rightContent;
    private int activeTab;
    private int fleetFilter = FILTER_ALL;
    /** 三个页签按钮（供外部脚本切页时同步选中态；面板未建时为 null） */
    private TextButton[] tabButtons;

    /** 雷达/编队当前选中的卫星实体 id（可为己方或敌方，-1 = 未选） */
    private int selectedUnitId = -1;
    /** 正在雷达上标定手动优先打击目标的己方 LOIC unitId（-1 = 未处于标定模式） */
    private int designatingLoicId = -1;
    /** 正在雷达上为当前发射计划点选自定义目标落点/悬停点 */
    private boolean pickingLaunchTarget = false;
    private final Vec2 tmpEnemyVel = new Vec2();
    private final SatelliteManager.OrbitSolution tmpLaunchSol = new SatelliteManager.OrbitSolution();
    private final SatelliteManager.OrbitSolution tmpOtherSol = new SatelliteManager.OrbitSolution();
    private final SatelliteManager.OrbitSolution tmpPickSol = new SatelliteManager.OrbitSolution();

    /** 雷达图层开关 */
    private boolean showCoverage = true;
    private boolean showTracks = true;
    private boolean showGround = true;
    private boolean showHostiles = true;
    private OrbitalRadarView radarView;

    /** 发射页控件引用（供绑定状态刷新时更新灰化） */
    private final TextButton[] orbitBtns = new TextButton[SatelliteConsole.ORBIT_COUNT];
    private Table srcGridTable;
    private TextField srcSearchField;
    private TextField targetXField, targetYField;
    private String lastSrcSignature = "";
    private String lastTargetCoordSig = "";

    /** 节流计数与复用缓存，避免每帧全表扫描或频繁分配 */
    private int refreshTick = 0;
    private int fleetCheckTick = 0;
    private String lastFleetSignature = "";
    private int threatCheckTick = 0;
    private String lastThreatSignature = "";

    private final Seq<Unit> hostileBuf = new Seq<>();
    private final Seq<String> codeBuf = new Seq<>();
    private final Seq<SatelliteLocator.SatelliteLocatorBuild> locatorBuf = new Seq<>();
    private final Seq<AsatInterceptor.AsatInterceptorBuild> asatBuf = new Seq<>();
    /** 敌情防空页「一键同步」选中的目标信号编码（默认取控制台/防空网推荐编码，点击可切换） */
    private String aaSyncCode = null;

    public SatelliteConsoleDialog(SatelliteConsole.SatelliteConsoleBuild console) {
        super("");
        ensureSkins();
        this.console = console;
        this.team = console.team;
        this.activeTab = console.activeTab;

        setFillParent(false);
        setMovable(true);
        closeOnBack();

        // 隐藏 BaseDialog 默认粗标题栏，换用紧凑的任务控制终端顶栏
        titleTable.clear();
        titleTable.setBackground(bgHeader);
        buildTopTelemetryBar(titleTable);

        buildBody();

        buttons.clear();
        buttons.setBackground(bgHeader);
        buildFooterBar(buttons);

        // 周期刷新绑定状态与防空快照；若控制台被摧毁、换队或玩家切队，自动关闭窗口
        update(() -> {
            if (console.dead() || !console.isValid() || console.team != team
                    || (Vars.player != null && Vars.player.team() != team)
                    || Vars.state == null || Vars.state.isMenu()) {
                hide();
                return;
            }
            if (++refreshTick >= 15) {
                refreshTick = 0;
                console.refreshBinding();
                updateOrbitButtons();
                refreshDefenseCache();
                if (designatingLoicId >= 0) {
                    SatelliteManager.SatelliteRecord dr = SatelliteManager.recordOf(designatingLoicId);
                    Unit du = Groups.unit.getByID(designatingLoicId);
                    if (dr == null || dr.type != SatelliteLauncher.TYPE_ION || du == null || !du.isValid() || du.team != team) {
                        designatingLoicId = -1;
                    }
                }
            }
            if (activeTab == TAB_LAUNCH && srcGridTable != null && srcSearchField != null) {
                String sig = console.sourceSignature();
                if (!sig.equals(lastSrcSignature)) {
                    lastSrcSignature = sig;
                    rebuildSourceButtons(srcGridTable, srcSearchField.getText().trim());
                }
            }
        });

        console.refreshBinding();
        refreshDefenseCache();
        autoSelectInitialSatellite();
    }

    /** 实景地图选点确认或取消后由 WorldLaunchPicker 回调，同步刷新坐标框 */
    public void onWorldTargetPicked() {
        pickingLaunchTarget = false;
        syncTargetCoordFields(true);
    }

    /** 将控制台当前目标坐标同步到 X/Y 输入框（force=false 时不打断玩家正在输入的文本框） */
    private void syncTargetCoordFields(boolean force) {
        if (targetXField == null || targetYField == null) return;
        boolean editing = Core.scene != null
                && (Core.scene.getKeyboardFocus() == targetXField || Core.scene.getKeyboardFocus() == targetYField);
        if (!force && editing) return;
        String sig = console.planHasTarget
                ? ((int) (console.planTargetX / 8f)) + "," + ((int) (console.planTargetY / 8f))
                : "none";
        if (!force && sig.equals(lastTargetCoordSig)) return;
        lastTargetCoordSig = sig;
        if (console.planHasTarget) {
            targetXField.setText(String.valueOf((int) (console.planTargetX / 8f)));
            targetYField.setText(String.valueOf((int) (console.planTargetY / 8f)));
        } else {
            targetXField.setText("");
            targetYField.setText("");
        }
    }

    /** 解析并应用 X/Y 精确坐标输入 */
    private void applyTargetCoordFields() {
        if (targetXField == null || targetYField == null || Vars.world == null) return;
        String rawX = targetXField.getText().trim();
        String rawY = targetYField.getText().trim();
        if (rawX.isEmpty() || rawY.isEmpty()) return;
        try {
            int maxX = Math.max(0, Vars.world.width() - 1);
            int maxY = Math.max(0, Vars.world.height() - 1);
            int tx = Mathf.clamp(Integer.parseInt(rawX), 0, maxX);
            int ty = Mathf.clamp(Integer.parseInt(rawY), 0, maxY);
            pickingLaunchTarget = false;
            console.setTargetPoint(tx * 8f, ty * 8f);
            syncTargetCoordFields(true);
            if (Core.scene != null
                    && (Core.scene.getKeyboardFocus() == targetXField || Core.scene.getKeyboardFocus() == targetYField)) {
                Core.scene.setKeyboardFocus(null);
            }
            if (Vars.ui != null) {
                Vars.ui.showInfoToast(Core.bundle.format(
                        "block.silicon-satellite-console.ui.plan.targetSet", tx, ty), 2f);
            }
        } catch (NumberFormatException ignored) {
        }
    }

    /** 打开时若本队已有在轨卫星，默认高亮第一颗方便雷达立即展示轨迹 */
    private void autoSelectInitialSatellite() {
        Seq<SatelliteManager.SatelliteRecord> list = SatelliteManager.satellites(team);
        if (!list.isEmpty()) {
            selectedUnitId = list.first().unitId;
        } else if (!hostileBuf.isEmpty()) {
            selectedUnitId = hostileBuf.first().id;
        }
    }

    /** 刷新敌方卫星情报与本队定位器/拦截塔快照（每 15 tick ≈ 0.25s） */
    private void refreshDefenseCache() {
        SatelliteIntel.getAllForTeam(team, Time.time, hostileBuf);
        // 高危敌方 LOIC 置顶，其余按 unitId 稳定排序
        hostileBuf.sort((a, b) -> {
            boolean al = a.type == SatelliteUnits.ionLeo;
            boolean bl = b.type == SatelliteUnits.ionLeo;
            if (al != bl) return al ? -1 : 1;
            return Integer.compare(a.id, b.id);
        });
        locatorBuf.clear();
        locatorBuf.addAll(SatelliteLocator.allLocators(team));
        asatBuf.clear();
        asatBuf.addAll(AsatInterceptor.allInterceptors(team));
        if (aaSyncCode == null || aaSyncCode.isEmpty() || !SignalChannel.hasLiveSource(team, aaSyncCode)) {
            aaSyncCode = silicon.util.SignalAutoBind.preferredAirDefenseCode(team, console);
        }
    }

    // =========================================================================
    // 顶栏与底栏
    // =========================================================================

    private void buildTopTelemetryBar(Table bar) {
        bar.margin(8f, 12f, 8f, 12f);
        bar.table(left -> {
            left.left();
            // 在线指示灯
            left.label(() -> console.isOperational() ? "[#66e38f]●[]" : "[#ff5a4a]●[]").padRight(6f);
            left.add(Core.bundle.get("block.silicon-satellite-console.ui.header"))
                    .color(COL_CYAN).padRight(10f);
            left.label(() -> String.format(Locale.ROOT, "[#7c8ea3](%d, %d)[]",
                    console.tileX(), console.tileY())).padRight(10f);
            // 链路与绑定状态胶囊
            left.label(() -> {
                String sig = (console.selectedSignal == null || console.selectedSignal.isEmpty())
                        ? Core.bundle.get("block.silicon-satellite-console.nobind")
                        : console.selectedSignal;
                String err = console.bindingKey();
                String linkBadge = err == null
                        ? "[#66e38f]" + Core.bundle.get("block.silicon-satellite-console.ui.link.ok") + "[]"
                        : "[#ff5a4a]" + Core.bundle.get("block.silicon-satellite-console.ui.link.err") + "[]";
                return Core.bundle.format("block.silicon-satellite-console.ui.top.link", sig, linkBadge);
            });
        }).left().growX();

        bar.table(right -> {
            right.right();
            right.label(() -> {
                int total = SatelliteManager.launchedCount(team);
                int loic = SatelliteManager.launchedCount(team, SatelliteLauncher.TYPE_ION);
                int sigs = Math.max(0, total - loic);
                int ready = SatelliteManager.readyCount(team);
                int enemy = hostileBuf.size;
                String enemyTag = enemy > 0
                        ? "[#ff5a4a]" + Core.bundle.format("block.silicon-satellite-console.ui.top.threat", enemy) + "[]"
                        : "[#7c8ea3]" + Core.bundle.format("block.silicon-satellite-console.ui.top.threat", 0) + "[]";
                return Core.bundle.format("block.silicon-satellite-console.ui.top.metrics",
                        total, sigs, loic, ready, enemyTag);
            }).padRight(6f);
        }).right();

        bar.row();
        bar.image(Tex.whiteui, COL_CYAN.cpy().a(0.45f)).colspan(2).growX().height(2f).padTop(6f);
    }

    private void buildFooterBar(Table bar) {
        bar.margin(6f, 12f, 8f, 12f);
        bar.table(left -> {
            left.left();
            left.label(() -> {
                int pins = SatelliteTrajectory.pinnedCount();
                if (pins > 0) {
                    return Core.bundle.format("block.silicon-satellite-console.ui.footer.pins", pins);
                }
                return Core.bundle.get("block.silicon-satellite-console.ui.footer.hint");
            }).color(COL_DIM);
        }).left().growX();

        // 简明信号与卫星链路指南（新手速查）
        bar.button(Core.bundle.get("block.silicon-satellite-console.ui.guide"), Icon.info,
                Styles.cleart, this::showGuideDialog).size(116f, 36f).padRight(6f);

        // 若有钉选轨迹，提供一键清空按钮
        TextButton clearPinsBtn = bar.button(
                Core.bundle.get("block.silicon-satellite-console.ui.clearPins"),
                Styles.cleart, SatelliteTrajectory::clearPins).size(120f, 36f).padRight(6f).get();
        clearPinsBtn.update(() -> clearPinsBtn.setDisabled(SatelliteTrajectory.pinnedCount() == 0));

        bar.button(Core.bundle.get("block.silicon-satellite-console.close"), Icon.cancel, Styles.defaultt, this::hide)
                .size(120f, 38f);
    }

    /** 打开信号与卫星系统速查指南（四张任务卡片覆盖信号网、发射配对、LOIC 火控与防空链路） */
    private void showGuideDialog() {
        BaseDialog d = new BaseDialog(Core.bundle.get("block.silicon-satellite-console.guide.title"));
        d.addCloseButton();
        float scl = Math.max(0.5f, Scl.scl(1f));
        float w = Mathf.clamp(Core.graphics.getWidth() / scl * 0.72f, 440f, 760f);
        float h = Mathf.clamp(Core.graphics.getHeight() / scl * 0.68f, 320f, 600f);

        Table body = new Table();
        body.top().left().margin(8f);
        addGuideCard(body,
                Core.bundle.get("block.silicon-satellite-console.guide.sec1.title"),
                Core.bundle.get("block.silicon-satellite-console.guide.sec1.body"),
                COL_CYAN);
        addGuideCard(body,
                Core.bundle.get("block.silicon-satellite-console.guide.sec2.title"),
                Core.bundle.get("block.silicon-satellite-console.guide.sec2.body"),
                COL_OK);
        addGuideCard(body,
                Core.bundle.get("block.silicon-satellite-console.guide.sec3.title"),
                Core.bundle.get("block.silicon-satellite-console.guide.sec3.body"),
                COL_AMBER);
        addGuideCard(body,
                Core.bundle.get("block.silicon-satellite-console.guide.sec4.title"),
                Core.bundle.get("block.silicon-satellite-console.guide.sec4.body"),
                COL_CRIMSON);

        ScrollPane sp = new ScrollPane(body, Styles.noBarPane);
        sp.setScrollingDisabled(true, false);
        d.cont.setBackground(bgDeck);
        d.cont.add(sp).width(w).height(h).pad(6f);
        d.show();
    }

    private void addGuideCard(Table parent, String title, String text, Color accent) {
        parent.table(bgCard, card -> {
            card.top().left().margin(10f);
            card.add(title).color(accent).left().growX().padBottom(4f).row();
            card.image(Tex.whiteui, accent.cpy().a(0.35f)).growX().height(1.5f).padBottom(6f).row();
            Label lbl = card.add(text).color(Color.lightGray).left().growX().wrap().get();
            lbl.setFontScale(0.92f);
        }).growX().padBottom(8f).row();
    }

    // =========================================================================
    // 主体双栏布局
    // =========================================================================

    private void buildBody() {
        float scl = Math.max(0.5f, Scl.scl(1f));
        float availW = Core.graphics.getWidth() / scl;
        float availH = Core.graphics.getHeight() / scl;

        // 终端是"作战室大屏"型界面：按屏幕比例给足面积（4K 上可到 1400×860），
        // 窄屏则回退到纵向滚动堆叠
        float totalW = Mathf.clamp(availW * 0.92f, 560f, 1400f);
        float bodyH = Mathf.clamp(availH * 0.84f, 440f, 860f);
        boolean wide = totalW >= 720f;

        cont.clear();
        cont.setBackground(bgDeck);
        cont.margin(8f);

        if (wide) {
            float leftW = Mathf.clamp(totalW * 0.36f, 320f, 470f);
            float rightW = totalW - leftW - 10f;

            // 外层 cell 必须给死尺寸，否则 Table 会按内容 shrink，整个终端缩成一小块
            cont.table(body -> {
                body.table(left -> buildRadarColumn(left, leftW, bodyH))
                        .width(leftW).height(bodyH).top().padRight(8f);
                body.table(right -> buildControlColumn(right, rightW, bodyH))
                        .width(rightW).height(bodyH).top();
            }).width(totalW).height(bodyH);
        } else {
            // 窄屏/移动设备回退：纵向可滚动堆叠，不裁切任何按钮
            float colW = totalW - 16f;
            cont.pane(Styles.noBarPane, stack -> {
                stack.top();
                stack.table(left -> buildRadarColumn(left, colW, 360f))
                        .width(colW).top().padBottom(8f).row();
                stack.table(right -> buildControlColumn(right, colW, Math.max(360f, bodyH * 0.6f)))
                        .width(colW).top();
            }).width(totalW).height(bodyH);
        }
    }

    // =========================================================================
    // 左栏：实时轨道战术雷达 + 图层切换 + 选中目标遥测卡
    // =========================================================================

    private void buildRadarColumn(Table col, float width, float height) {
        col.top();
        col.setBackground(bgCard);
        col.margin(8f);

        // 雷达栏标题 + 缩放快捷按钮（滚轮缩放外兼顾触控/精准微调）
        col.table(hdr -> {
            hdr.left();
            hdr.add(Core.bundle.get("block.silicon-satellite-console.ui.radar.title"))
                    .color(COL_CYAN).left().growX();

            TextButton zOut = new TextButton("-", Styles.cleart);
            zOut.getLabel().setFontScale(0.84f);
            zOut.clicked(() -> {
                if (radarView != null) radarView.zoomByCenter(1f / 1.35f);
            });
            zOut.update(() -> zOut.setDisabled(radarView == null || radarView.radarZoom <= 1.01f));
            hdr.add(zOut).size(24f, 22f).padRight(1f);

            TextButton zReset = new TextButton("1×", Styles.cleart);
            zReset.getLabel().setFontScale(0.76f);
            zReset.clicked(() -> {
                if (radarView != null) radarView.resetZoom();
            });
            zReset.update(() -> {
                float z = radarView == null ? 1f : radarView.radarZoom;
                zReset.setText(z <= 1.01f ? "1×" : String.format(Locale.ROOT, "%.1f×", z));
                zReset.setDisabled(z <= 1.01f);
            });
            hdr.add(zReset).size(36f, 22f).padRight(1f);

            TextButton zIn = new TextButton("+", Styles.cleart);
            zIn.getLabel().setFontScale(0.84f);
            zIn.clicked(() -> {
                if (radarView != null) radarView.zoomByCenter(1.35f);
            });
            zIn.update(() -> zIn.setDisabled(radarView == null || radarView.radarZoom >= 5.99f));
            hdr.add(zIn).size(24f, 22f).padRight(6f);

            hdr.label(() -> {
                if (Vars.world == null) return "";
                return Vars.world.width() + "×" + Vars.world.height();
            }).color(COL_DIM).right();
        }).growX().padBottom(4f).row();

        // 雷达视口大小：预留下方图层条与遥测卡的高度
        float radarSize = Math.min(width - 16f, Math.max(190f, height - 282f));
        radarView = new OrbitalRadarView();
        col.table(frame -> {
            frame.setBackground(bgRadar);
            frame.add(radarView).size(radarSize, radarSize);
        }).padBottom(6f).row();

        // 图层切换条（4 个紧凑开关）
        col.table(layers -> {
            addLayerToggle(layers, "block.silicon-satellite-console.ui.layer.range",
                    () -> showCoverage, v -> showCoverage = v);
            addLayerToggle(layers, "block.silicon-satellite-console.ui.layer.track",
                    () -> showTracks, v -> showTracks = v);
            addLayerToggle(layers, "block.silicon-satellite-console.ui.layer.ground",
                    () -> showGround, v -> showGround = v);
            addLayerToggle(layers, "block.silicon-satellite-console.ui.layer.hostile",
                    () -> showHostiles, v -> showHostiles = v);
        }).growX().padBottom(6f).row();

        // 选中目标遥测卡
        col.table(card -> buildSelectedTelemetryCard(card, width - 16f))
                .growX().growY().top();
    }

    private void addLayerToggle(Table parent, String bundleKey, arc.func.Boolp getter,
                                arc.func.Boolc setter) {
        TextButton btn = new TextButton(Core.bundle.get(bundleKey), Styles.flatTogglet);
        btn.setChecked(getter.get());
        btn.clicked(() -> setter.get(btn.isChecked()));
        btn.getLabel().setFontScale(0.84f);
        parent.add(btn).height(28f).growX().uniformX().pad(1f);
    }

    private void buildSelectedTelemetryCard(Table card, float width) {
        card.setBackground(bgCardAlt);
        card.margin(6f, 8f, 6f, 8f);
        card.top().left();

        card.label(() -> Core.bundle.get("block.silicon-satellite-console.ui.telemetry.title"))
                .color(COL_AMBER).left().padBottom(3f).row();

        // 目标身份行
        Label titleLbl = card.label(() -> formatSelectedHeader()).left().growX().wrap().get();
        titleLbl.setFontScale(0.92f);
        card.row();

        // 坐标 / 存在度 / 血量 / 弹药行
        Label detailLbl = card.label(() -> formatSelectedDetails()).color(Color.lightGray).left().growX().wrap().padTop(2f).get();
        detailLbl.setFontScale(0.86f);
        card.row();

        // 快捷操作行（定位 / 追踪 / 接管 / 钉选）
        card.table(acts -> {
            acts.left();

            TextButton focusBtn = new TextButton(Core.bundle.get("block.silicon-satellite-console.roster.focus"), Styles.cleart);
            focusBtn.getLabel().setFontScale(0.84f);
            focusBtn.clicked(() -> {
                Unit u = selectedUnit();
                if (u != null) panToWorld(u.x, u.y);
            });
            focusBtn.update(() -> focusBtn.setDisabled(selectedUnit() == null));
            acts.add(focusBtn).height(30f).growX().uniformX().pad(1f);

            TextButton trackBtn = new TextButton(Core.bundle.get("block.silicon-satellite-console.roster.track"), Styles.cleart);
            trackBtn.getLabel().setFontScale(0.84f);
            trackBtn.clicked(() -> {
                Unit u = selectedUnit();
                if (u != null) spectateUnit(u);
            });
            trackBtn.update(() -> {
                Unit u = selectedUnit();
                trackBtn.setDisabled(u == null || u.team != team);
            });
            acts.add(trackBtn).height(30f).growX().uniformX().pad(1f);

            TextButton ctrlBtn = new TextButton(Core.bundle.get("block.silicon-satellite-console.roster.possess"), Styles.cleart);
            ctrlBtn.getLabel().setFontScale(0.84f);
            ctrlBtn.clicked(() -> {
                Unit u = selectedUnit();
                if (u != null) possessUnit(u);
            });
            ctrlBtn.update(() -> ctrlBtn.setDisabled(!canPossess(selectedUnit())));
            acts.add(ctrlBtn).height(30f).growX().uniformX().pad(1f);

            TextButton pinBtn = new TextButton(Core.bundle.get("block.silicon-satellite-console.roster.pin"), Styles.flatTogglet);
            pinBtn.getLabel().setFontScale(0.84f);
            pinBtn.clicked(() -> {
                SatelliteManager.SatelliteRecord r = selectedFriendlyRecord();
                if (r != null) SatelliteTrajectory.togglePin(r.unitId);
            });
            pinBtn.update(() -> {
                SatelliteManager.SatelliteRecord r = selectedFriendlyRecord();
                pinBtn.setDisabled(r == null);
                boolean pinned = r != null && SatelliteTrajectory.isPinned(r.unitId);
                if (pinBtn.isChecked() != pinned) pinBtn.setChecked(pinned);
            });
            acts.add(pinBtn).height(30f).growX().uniformX().pad(1f);
        }).growX().padTop(6f).row();

        // LOIC 专属手动优先打击操作行（标定打击 / 清除标定）
        card.table(loicActs -> {
            loicActs.left();

            TextButton strikeBtn = new TextButton(
                    Core.bundle.get("block.silicon-satellite-console.loic.strike"), Styles.flatTogglet);
            strikeBtn.getLabel().setFontScale(0.84f);
            strikeBtn.clicked(() -> {
                SatelliteManager.SatelliteRecord r = selectedFriendlyRecord();
                if (r != null && r.type == SatelliteLauncher.TYPE_ION) {
                    toggleDesignatingLoic(r.unitId);
                }
            });
            strikeBtn.update(() -> {
                SatelliteManager.SatelliteRecord r = selectedFriendlyRecord();
                boolean isLoic = r != null && r.type == SatelliteLauncher.TYPE_ION;
                strikeBtn.setDisabled(!isLoic);
                boolean active = isLoic && designatingLoicId == r.unitId;
                if (strikeBtn.isChecked() != active) strikeBtn.setChecked(active);
                strikeBtn.setText(active
                        ? "[#ff5a4a]" + Core.bundle.get("block.silicon-satellite-console.loic.striking") + "[]"
                        : Core.bundle.get("block.silicon-satellite-console.loic.strike"));
            });
            loicActs.add(strikeBtn).height(28f).growX().uniformX().pad(1f);

            TextButton clearBtn = new TextButton(
                    Core.bundle.get("block.silicon-satellite-console.loic.clearStrike"), Styles.cleart);
            clearBtn.getLabel().setFontScale(0.84f);
            clearBtn.clicked(() -> {
                SatelliteManager.SatelliteRecord r = selectedFriendlyRecord();
                if (r != null && r.type == SatelliteLauncher.TYPE_ION) {
                    if (designatingLoicId == r.unitId) designatingLoicId = -1;
                    console.clearLoicManualTarget(r.unitId);
                    Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.loic.strikeCleared"), 2f);
                }
            });
            clearBtn.update(() -> {
                SatelliteManager.SatelliteRecord r = selectedFriendlyRecord();
                LoicWeapon.State st = (r != null && r.type == SatelliteLauncher.TYPE_ION)
                        ? LoicWeapon.peekState(r.unitId) : null;
                clearBtn.setDisabled(st == null || !st.hasManualOrder());
            });
            loicActs.add(clearBtn).height(28f).growX().uniformX().pad(1f);
        }).growX().padTop(3f);
    }

    private void toggleDesignatingLoic(int unitId) {
        if (designatingLoicId == unitId) {
            designatingLoicId = -1;
        } else {
            pickingLaunchTarget = false;
            selectedUnitId = unitId;
            designatingLoicId = unitId;
        }
    }

    private Unit selectedUnit() {
        if (selectedUnitId < 0) return null;
        Unit u = Groups.unit.getByID(selectedUnitId);
        if (u == null || !u.isValid()) return null;
        if (u.team == team) return u;
        return hostileBuf.contains(u) ? u : null;
    }

    private SatelliteManager.SatelliteRecord selectedFriendlyRecord() {
        if (selectedUnitId < 0) return null;
        SatelliteManager.SatelliteRecord r = SatelliteManager.recordOf(selectedUnitId);
        if (r == null) return null;
        Unit u = Groups.unit.getByID(r.unitId);
        return (u != null && u.team == team) ? r : null;
    }

    private String formatSelectedHeader() {
        Unit u = selectedUnit();
        if (u == null) {
            return "[#7c8ea3]" + Core.bundle.get("block.silicon-satellite-console.ui.telemetry.empty") + "[]";
        }
        if (u.team == team) {
            SatelliteManager.SatelliteRecord r = SatelliteManager.recordOf(u.id);
            String typeName = r != null ? console.typeShortName(r) : u.type.localizedName;
            String orbitStr = r != null ? SatelliteConsole.orbitKeyShort(r.orbit) : "?";
            String codeStr = (r == null || r.code == null || r.code.isEmpty())
                    ? Core.bundle.get("block.silicon-satellite-console.nobind") : r.code;
            String chStr = (r != null && r.channel >= 1) ? ("CH" + r.channel) : "CH-";
            float grace = (r != null && r.code != null && !r.code.isEmpty())
                    ? SignalChannel.graceRemainingSec(team, r.code) : 0f;
            boolean muted = r != null && r.code != null && !r.code.isEmpty()
                    && !SignalChannel.hasUplink(team, r.code);
            String tag = (r != null && r.type == SatelliteLauncher.TYPE_ION) ? "[#ffb35c]" : "[#6fd8ff]";
            String stateTag = muted
                    ? " [#ff5a4a]" + Core.bundle.get("block.silicon-satellite-console.roster.state.muted") + "[]"
                    : (grace > 0f ? " [#ffb35c]" + Core.bundle.format("block.silicon-satellite-console.ui.grace",
                            (int) Math.ceil(grace)) + "[]" : "");
            return tag + typeName + " · " + orbitStr + "[]  [white]" + codeStr + "[] [#7c8ea3]" + chStr + "[]" + stateTag;
        } else {
            int orbit = SatelliteUnits.orbitOf(u);
            String orbitStr = orbit >= 0 ? SatelliteConsole.orbitKeyShort(orbit) : "?";
            String name = u.type == SatelliteUnits.ionLeo
                    ? Core.bundle.get("block.silicon-satellite-console.type.short.ion")
                    : u.type.localizedName;
            return "[#ff5a4a]" + Core.bundle.get("block.silicon-satellite-console.ui.threat.hostileTag")
                    + " " + name + " · " + orbitStr + "[]";
        }
    }

    private String formatSelectedDetails() {
        Unit u = selectedUnit();
        if (u == null) return "";
        int tx = (int) (u.x / 8f), ty = (int) (u.y / 8f);
        String hp = (int) u.health + "/" + (int) u.maxHealth;
        if (u.team == team) {
            SatelliteManager.SatelliteRecord r = SatelliteManager.recordOf(u.id);
            int pres = r == null ? 100 : (int) (SatelliteManager.presence(r.orbit, SatelliteManager.scanU(r)) * 100f);
            String base = Core.bundle.format("block.silicon-satellite-console.ui.telemetry.detail", tx, ty, hp, pres);
            if (r != null && r.type == SatelliteLauncher.TYPE_ION) {
                LoicWeapon.State st = LoicWeapon.peekState(r.unitId);
                int ammo = st == null ? 0 : (int) st.ammo;
                base += "  |  " + Core.bundle.format("block.silicon-satellite-console.loic.ammo",
                        ammo, (int) SatelliteUnits.ION_MAGAZINE);
                if (st != null && st.hasManualGround()) {
                    base += "  |  [#ff5a4a]" + Core.bundle.format(
                            "block.silicon-satellite-console.loic.orderGround",
                            (int) (st.manualTargetX / 8f), (int) (st.manualTargetY / 8f)) + "[]";
                } else if (st != null && st.hasManualUnit()) {
                    base += "  |  [#ff5a4a]" + Core.bundle.get(
                            "block.silicon-satellite-console.loic.orderUnit") + "[]";
                }
            }
            return base;
        } else {
            SatelliteIntel.collectCodesForUnit(team, u, Time.time, codeBuf);
            String codes = codeBuf.isEmpty() ? "-" : codeBuf.toString(", ");
            String detail = Core.bundle.format("block.silicon-satellite-console.ui.telemetry.hostileDetail", tx, ty, hp, codes);
            if (SatelliteIntel.getObservedVelocity(team, u, Time.time, tmpEnemyVel)) {
                float speedTiles = tmpEnemyVel.len() / 8f;
                detail += "  |  [#ffb35c]" + Core.bundle.format(
                        "block.silicon-satellite-console.ui.telemetry.hostileSpeed",
                        String.format(Locale.ROOT, "%.1f", speedTiles)) + "[]";
            }
            return detail;
        }
    }

    // =========================================================================
    // 右栏：三页签任务控制区
    // =========================================================================

    private void buildControlColumn(Table col, float width, float height) {
        col.top();
        col.setBackground(bgCard);
        col.margin(8f);

        // 页签切换条
        col.table(tabs -> {
            ButtonGroup<TextButton> group = new ButtonGroup<>();
            group.setMinCheckCount(1);

            TextButton tLaunch = new TextButton(
                    Core.bundle.get("block.silicon-satellite-console.tab.launch"), Styles.flatTogglet);
            TextButton tFleet = new TextButton(
                    Core.bundle.get("block.silicon-satellite-console.tab.roster"), Styles.flatTogglet);
            TextButton tThreat = new TextButton(
                    Core.bundle.get("block.silicon-satellite-console.tab.threat"), Styles.flatTogglet);

            tLaunch.clicked(() -> switchTab(TAB_LAUNCH));
            tFleet.clicked(() -> switchTab(TAB_FLEET));
            tThreat.clicked(() -> switchTab(TAB_THREAT));

            // 实时页签角标
            tFleet.update(() -> tFleet.setText(Core.bundle.get("block.silicon-satellite-console.tab.roster")
                    + " [" + SatelliteManager.launchedCount(team) + "]"));
            tThreat.update(() -> {
                int e = hostileBuf.size;
                String base = Core.bundle.get("block.silicon-satellite-console.tab.threat");
                tThreat.setText(e > 0 ? base + " [#ff5a4a][" + e + "][]" : base + " [0]");
            });

            group.add(tLaunch, tFleet, tThreat);
            if (activeTab == TAB_FLEET) tFleet.setChecked(true);
            else if (activeTab == TAB_THREAT) tThreat.setChecked(true);
            else tLaunch.setChecked(true);
            tabButtons = new TextButton[]{tLaunch, tFleet, tThreat};

            tabs.add(tLaunch).height(38f).growX().uniformX().pad(2f);
            tabs.add(tFleet).height(38f).growX().uniformX().pad(2f);
            tabs.add(tThreat).height(38f).growX().uniformX().pad(2f);
        }).growX().padBottom(6f).row();

        col.image(Tex.whiteui, COL_GRID).growX().height(1f).padBottom(6f).row();

        // 内容滚动区
        float paneH = Math.max(240f, height - 66f);
        col.pane(Styles.noBarPane, content -> {
            rightContent = content;
            rightContent.top().left();
            rebuildRightTab();
        }).width(width - 16f).height(paneH).top();
    }

    private void switchTab(int tab) {
        if (activeTab == tab) return;
        activeTab = tab;
        console.activeTab = tab;
        if (tab != TAB_LAUNCH) pickingLaunchTarget = false;
        lastFleetSignature = "";
        lastThreatSignature = "";
        rebuildRightTab();
    }

    /** 外部直接切到指定页签（自检/脚本用；与点击页签按钮等价） */
    public void showTab(int tab) {
        if (tab < TAB_LAUNCH || tab > TAB_THREAT) return;
        switchTab(tab);
        if (tabButtons != null && tab < tabButtons.length) {
            TextButton b = tabButtons[tab];
            if (b != null && !b.isChecked()) b.setChecked(true);
        }
    }

    private void rebuildRightTab() {
        if (rightContent == null) return;
        rightContent.clearChildren();
        rightContent.top().left();
        srcGridTable = null;
        srcSearchField = null;
        for (int i = 0; i < orbitBtns.length; i++) orbitBtns[i] = null;

        if (activeTab == TAB_FLEET) {
            buildFleetTab(rightContent);
        } else if (activeTab == TAB_THREAT) {
            buildThreatTab(rightContent);
        } else {
            buildLaunchTab(rightContent);
        }
    }

    // =========================================================================
    // 页签 1：发射控制
    // =========================================================================

    private void buildLaunchTab(Table root) {
        root.defaults().growX().padBottom(6f);

        // —— 区块 1：中枢实时遥测（无需跑回发射中枢就能看到进度/油量/缓冲电/缺料）——
        root.table(bgCardAlt, hubBox -> {
            hubBox.margin(8f);
            hubBox.top().left();

            hubBox.table(hdr -> {
                hdr.left();
                hdr.add(Core.bundle.get("block.silicon-satellite-console.ui.hub.title"))
                        .color(COL_CYAN).left().growX();
                TextButton focusHubBtn = new TextButton(
                        Core.bundle.get("block.silicon-satellite-console.ui.hub.focus"), Styles.cleart);
                focusHubBtn.getLabel().setFontScale(0.84f);
                focusHubBtn.clicked(() -> {
                    SatelliteLauncher.SatelliteLauncherBuild h = console.boundHub();
                    if (h != null) panToWorld(h.x, h.y);
                });
                focusHubBtn.update(() -> focusHubBtn.setDisabled(console.boundHub() == null));
                hdr.add(focusHubBtn).size(96f, 26f).right();
            }).growX().padBottom(4f).row();

            // 绑定诊断行
            hubBox.label(() -> {
                String k = console.bindingKey();
                if (k == null) {
                    SatelliteLauncher.SatelliteLauncherBuild h = console.boundHub();
                    String pos = h == null ? "" : String.format(Locale.ROOT, " (%d, %d)", h.tileX(), h.tileY());
                    return "[#66e38f]● " + Core.bundle.get("block.silicon-satellite-console.bound") + pos + "[]";
                }
                return "[#ff5a4a]● " + Core.bundle.get(k) + "[]";
            }).left().wrap().growX().padBottom(5f).row();

            // 制造进度条
            hubBox.add(new Bar(
                    () -> formatHubProductionBar(),
                    () -> {
                        SatelliteLauncher.SatelliteLauncherBuild h = console.boundHub();
                        if (h == null) return Color.darkGray;
                        if (h.produced) return COL_OK;
                        return h.progress > 0f ? COL_CYAN : COL_DIM;
                    },
                    () -> {
                        SatelliteLauncher.SatelliteLauncherBuild h = console.boundHub();
                        if (h == null) return 0f;
                        if (h.produced) return 1f;
                        float total = SatelliteLauncher.produceTime(h.progress > 0f ? h.lockedType : h.selectedType);
                        return Mathf.clamp(h.progress / Math.max(total, 1f));
                    })).height(20f).growX().padBottom(4f).row();

            // 石油储备条 + 缓冲电力条（并排）
            hubBox.table(bars -> {
                bars.add(new Bar(
                        () -> {
                            SatelliteLauncher.SatelliteLauncherBuild h = console.boundHub();
                            int need = SatelliteConsole.fuelFor(console.selectedOrbit);
                            int oil = h == null ? 0 : (int) h.liquids.get(Liquids.oil);
                            return Core.bundle.format("block.silicon-satellite-console.ui.hub.oil", oil, need);
                        },
                        () -> {
                            SatelliteLauncher.SatelliteLauncherBuild h = console.boundHub();
                            int need = SatelliteConsole.fuelFor(console.selectedOrbit);
                            return (h != null && h.liquids.get(Liquids.oil) >= need) ? COL_AMBER : COL_CRIMSON;
                        },
                        () -> {
                            SatelliteLauncher.SatelliteLauncherBuild h = console.boundHub();
                            int need = Math.max(1, SatelliteConsole.fuelFor(console.selectedOrbit));
                            return h == null ? 0f : Mathf.clamp(h.liquids.get(Liquids.oil) / need);
                        })).height(20f).growX().padRight(4f);

                bars.add(new Bar(
                        () -> {
                            SatelliteLauncher.SatelliteLauncherBuild h = console.boundHub();
                            int bat = h == null ? 0 : (int) h.battery;
                            return Core.bundle.format("block.silicon-satellite-console.ui.hub.power",
                                    bat, (int) SatelliteLauncher.LAUNCH_POWER);
                        },
                        () -> {
                            SatelliteLauncher.SatelliteLauncherBuild h = console.boundHub();
                            return (h != null && h.battery >= SatelliteLauncher.LAUNCH_POWER) ? Pal.power : COL_CRIMSON;
                        },
                        () -> {
                            SatelliteLauncher.SatelliteLauncherBuild h = console.boundHub();
                            return h == null ? 0f : Mathf.clamp(h.battery / SatelliteLauncher.LAUNCH_POWER);
                        })).height(20f).growX();
            }).growX();
        }).row();

        // —— 区块 2：信号链路选择（搜索 + 带信道标识的编码网格 + 清除）——
        root.table(bgCardAlt, sigBox -> {
            sigBox.margin(8f);
            sigBox.top().left();

            sigBox.table(top -> {
                top.left();
                top.add(Core.bundle.get("block.silicon-satellite-console.ui.signal.title"))
                        .color(COL_CYAN).left().padRight(8f);
                top.label(() -> {
                    String s = console.selectedSignal;
                    if (s == null || s.isEmpty()) {
                        return "[#7c8ea3]" + Core.bundle.get("block.silicon-satellite-console.nobind") + "[]";
                    }
                    int ch = findSourceChannel(s);
                    String chTag = ch >= 1 ? " [lightgray]CH" + ch + "[]" : "";
                    return "[white]" + s + "[]" + chTag;
                }).left().growX();

                TextField search = new TextField("");
                search.setMessageText(Core.bundle.get("block.silicon-satellite-console.signal.search"));
                search.setMaxLength(4);
                srcSearchField = search;
                top.add(search).width(140f).height(30f).padRight(4f);

                top.button(Core.bundle.get("block.silicon-satellite-console.signal.clear"), Styles.cleart, () -> {
                    console.configure("");
                    if (srcGridTable != null) rebuildSourceButtons(srcGridTable, search.getText().trim());
                }).size(58f, 30f);

                search.changed(() -> {
                    if (srcGridTable != null) rebuildSourceButtons(srcGridTable, search.getText().trim());
                });
            }).growX().padBottom(4f).row();

            Table grid = new Table();
            srcGridTable = grid;
            ScrollPane sp = new ScrollPane(grid, Styles.noBarPane);
            sp.setScrollingDisabled(true, false);
            sigBox.add(sp).height(84f).growX();

            lastSrcSignature = console.sourceSignature();
            rebuildSourceButtons(grid, "");
        }).row();

        // —— 区块 3：载荷类型 & 轨道规划 ——
        root.table(bgCardAlt, cfgBox -> {
            cfgBox.margin(8f);
            cfgBox.top().left();

            // 载荷种类
            cfgBox.table(tHdr -> {
                tHdr.left();
                tHdr.add(Core.bundle.get("block.silicon-satellite-console.type.title"))
                        .color(COL_CYAN).left().padRight(8f);
                tHdr.label(() -> {
                    SatelliteLauncher.SatelliteLauncherBuild h = console.boundHub();
                    if (h == null || !(h.produced || h.progress > 0f)) return "";
                    return "[#ffb35c]" + Core.bundle.format("block.silicon-satellite-console.type.locked",
                            console.typeShortName(h.lockedType)) + "[]";
                }).left().growX();
            }).growX().padBottom(4f).row();

            cfgBox.table(typeRow -> {
                typeRow.left();
                ButtonGroup<TextButton> group = new ButtonGroup<>();
                group.setMinCheckCount(0);
                Seq<TextButton> btns = new Seq<>();
                IntSeq types = new IntSeq();
                for (int t : SatelliteLauncher.TYPES) {
                    final int type = t;
                    String label = console.typeShortName(type) + "  [#7c8ea3]"
                            + (int) (SatelliteLauncher.produceTime(type) / 60f) + "s[]";
                    TextButton btn = new TextButton(label, Styles.flatTogglet);
                    btn.setChecked(console.currentSelectedType() == type);
                    btn.clicked(() -> {
                        SatelliteLauncher.SatelliteLauncherBuild h = console.boundHub();
                        if (h != null) h.configure(type);
                    });
                    group.add(btn);
                    btns.add(btn);
                    types.add(type);
                    typeRow.add(btn).height(34f).growX().pad(2f);
                }
                typeRow.update(() -> {
                    int cur = console.currentSelectedType();
                    for (int i = 0; i < btns.size; i++) {
                        TextButton b = btns.get(i);
                        boolean want = cur == types.get(i);
                        if (b.isChecked() != want) b.setChecked(want);
                    }
                });
            }).growX().padBottom(8f).row();

            // 发射轨道选择（带燃油需求）
            cfgBox.table(oHdr -> {
                oHdr.left();
                oHdr.add(Core.bundle.get("block.silicon-satellite-console.orbit.title"))
                        .color(COL_CYAN).left().padRight(8f);
                oHdr.label(() -> "[lightgray]" + SatelliteConsole.orbitName(console.selectedOrbit) + "[]")
                        .left().growX();
            }).growX().padBottom(4f).row();

            cfgBox.table(oRow -> {
                ButtonGroup<TextButton> group = new ButtonGroup<>();
                group.setMinCheckCount(0);
                for (int o = SatelliteConsole.ORBIT_LEO; o < SatelliteConsole.ORBIT_COUNT; o++) {
                    final int orbit = o;
                    int fuel = SatelliteConsole.fuelFor(orbit);
                    String fuelStr = (fuel >= 1000 && fuel % 1000 == 0)
                            ? (fuel / 1000) + "k"
                            : String.format(Locale.ROOT, "%.1fk", fuel / 1000f);
                    TextButton btn = new TextButton(
                            SatelliteConsole.orbitKeyShort(orbit) + "\n[#ffb35c]" + fuelStr + "[]",
                            Styles.flatTogglet);
                    btn.setChecked(console.selectedOrbit == orbit);
                    btn.clicked(() -> {
                        console.selectedOrbit = orbit;
                        console.configure(orbit);
                    });
                    group.add(btn);
                    orbitBtns[orbit] = btn;
                    oRow.add(btn).height(44f).growX().pad(2f);
                }
            }).growX().padBottom(4f).row();

            // 所选轨道详细参数一行摘要
            Label specLbl = cfgBox.label(() -> formatOrbitSpec(console.selectedOrbit))
                    .color(COL_DIM).left().wrap().growX().padBottom(6f).get();
            specLbl.setFontScale(0.84f);
            cfgBox.row();

            cfgBox.image(Tex.whiteui, COL_GRID).growX().height(1f).padBottom(6f).row();

            // —— 目标落点 / 过顶走廊（支持：实景地图精准选点 / 雷达缩放选点 / 精确坐标直输 / 当前视角中心）——
            cfgBox.table(tgtRow -> {
                tgtRow.left();
                tgtRow.add(Core.bundle.get("block.silicon-satellite-console.ui.plan.target"))
                        .color(COL_CYAN).left().padRight(6f);

                TextButton worldPickBtn = new TextButton(
                        "[#66e38f]" + Core.bundle.get("block.silicon-satellite-console.ui.plan.pickWorld") + "[]",
                        Styles.cleart);
                worldPickBtn.getLabel().setFontScale(0.84f);
                worldPickBtn.clicked(() -> {
                    designatingLoicId = -1;
                    pickingLaunchTarget = false;
                    WorldLaunchPicker.begin(console, SatelliteConsoleDialog.this);
                });
                tgtRow.add(worldPickBtn).height(28f).growX().padRight(3f);

                TextButton pickBtn = new TextButton(
                        Core.bundle.get("block.silicon-satellite-console.ui.plan.pick"), Styles.flatTogglet);
                pickBtn.getLabel().setFontScale(0.84f);
                pickBtn.clicked(() -> {
                    designatingLoicId = -1;
                    pickingLaunchTarget = !pickingLaunchTarget;
                });
                pickBtn.update(() -> {
                    if (pickBtn.isChecked() != pickingLaunchTarget) pickBtn.setChecked(pickingLaunchTarget);
                    pickBtn.setText(pickingLaunchTarget
                            ? "[#66e38f]" + Core.bundle.get("block.silicon-satellite-console.ui.plan.picking") + "[]"
                            : Core.bundle.get("block.silicon-satellite-console.ui.plan.pick"));
                });
                tgtRow.add(pickBtn).height(28f).growX().padRight(3f);

                TextButton locBtn = new TextButton(
                        Core.bundle.get("block.silicon-satellite-console.ui.plan.locate"), Styles.cleart);
                locBtn.getLabel().setFontScale(0.82f);
                locBtn.clicked(() -> {
                    if (console.planHasTarget) {
                        panToWorld(console.planTargetX, console.planTargetY);
                    }
                });
                locBtn.update(() -> locBtn.setDisabled(!console.planHasTarget));
                tgtRow.add(locBtn).size(52f, 28f).padRight(3f);

                TextButton clrTgtBtn = new TextButton(
                        Core.bundle.get("block.silicon-satellite-console.signal.clear"), Styles.cleart);
                clrTgtBtn.getLabel().setFontScale(0.82f);
                clrTgtBtn.clicked(() -> {
                    pickingLaunchTarget = false;
                    console.clearTargetPoint();
                    syncTargetCoordFields(true);
                });
                clrTgtBtn.update(() -> clrTgtBtn.setDisabled(!console.planHasTarget));
                tgtRow.add(clrTgtBtn).size(50f, 28f);
            }).growX().padBottom(4f).row();

            // 精确坐标直输（X / Y 格坐标 + 回车/设定应用 + 视角中心一键取点）
            cfgBox.table(coordRow -> {
                coordRow.left();
                coordRow.add("X").color(COL_DIM).padRight(3f);
                targetXField = new TextField("");
                targetXField.setMaxLength(4);
                targetXField.setFilter(TextField.TextFieldFilter.digitsOnly);
                targetXField.addListener(new InputListener() {
                    @Override
                    public boolean keyDown(InputEvent event, KeyCode keycode) {
                        if (keycode == KeyCode.enter) {
                            applyTargetCoordFields();
                            return true;
                        }
                        return false;
                    }
                });
                coordRow.add(targetXField).width(52f).height(26f).padRight(6f);

                coordRow.add("Y").color(COL_DIM).padRight(3f);
                targetYField = new TextField("");
                targetYField.setMaxLength(4);
                targetYField.setFilter(TextField.TextFieldFilter.digitsOnly);
                targetYField.addListener(new InputListener() {
                    @Override
                    public boolean keyDown(InputEvent event, KeyCode keycode) {
                        if (keycode == KeyCode.enter) {
                            applyTargetCoordFields();
                            return true;
                        }
                        return false;
                    }
                });
                coordRow.add(targetYField).width(52f).height(26f).padRight(4f);

                TextButton applyCoordBtn = new TextButton(
                        Core.bundle.get("block.silicon-satellite-console.ui.plan.applyCoord"), Styles.cleart);
                applyCoordBtn.getLabel().setFontScale(0.80f);
                applyCoordBtn.clicked(this::applyTargetCoordFields);
                coordRow.add(applyCoordBtn).size(48f, 26f).padRight(4f);

                TextButton camBtn = new TextButton(
                        Core.bundle.get("block.silicon-satellite-console.ui.plan.useCamera"), Styles.cleart);
                camBtn.getLabel().setFontScale(0.80f);
                camBtn.clicked(() -> {
                    if (Core.camera == null || Vars.world == null) return;
                    int tx = Mathf.clamp(Math.round(Core.camera.position.x / 8f), 0, Math.max(0, Vars.world.width() - 1));
                    int ty = Mathf.clamp(Math.round(Core.camera.position.y / 8f), 0, Math.max(0, Vars.world.height() - 1));
                    pickingLaunchTarget = false;
                    console.setTargetPoint(tx * 8f, ty * 8f);
                    syncTargetCoordFields(true);
                    if (Vars.ui != null) {
                        Vars.ui.showInfoToast(Core.bundle.format(
                                "block.silicon-satellite-console.ui.plan.targetSet", tx, ty), 2f);
                    }
                });
                coordRow.add(camBtn).size(66f, 26f).padRight(6f);

                coordRow.label(() -> {
                    if (!console.planHasTarget) {
                        return "[#7c8ea3]" + Core.bundle.get("block.silicon-satellite-console.ui.plan.defaultTrack") + "[]";
                    }
                    return "[#66e38f](" + (int) (console.planTargetX / 8f) + ", "
                            + (int) (console.planTargetY / 8f) + ")[]";
                }).right().growX();

                coordRow.update(() -> syncTargetCoordFields(false));
                lastTargetCoordSig = "";
                syncTargetCoordFields(true);
            }).growX().padBottom(4f).row();

            // 4 条解析走廊（NE / SE / NW / SW；GEO 时自动灰显并提示任意悬停）
            cfgBox.table(corRow -> {
                corRow.left();
                corRow.add(Core.bundle.get("block.silicon-satellite-console.ui.plan.corridor"))
                        .color(COL_DIM).left().padRight(6f);
                String[] cLabels = {"↗ NE", "↘ SE", "↖ NW", "↙ SW"};
                TextButton[] cBtns = new TextButton[SatelliteManager.CORRIDOR_COUNT];
                for (int c = 0; c < SatelliteManager.CORRIDOR_COUNT; c++) {
                    final int corr = c;
                    TextButton cb = new TextButton(cLabels[c], Styles.flatTogglet);
                    cb.getLabel().setFontScale(0.82f);
                    cb.setChecked(console.planCorridor == corr);
                    cb.clicked(() -> console.planCorridor = corr);
                    cBtns[c] = cb;
                    corRow.add(cb).height(26f).growX().pad(1f);
                }
                corRow.update(() -> {
                    boolean isGeo = console.selectedOrbit == SatelliteConsole.ORBIT_GEO;
                    for (int c = 0; c < cBtns.length; c++) {
                        cBtns[c].setDisabled(isGeo || !console.planHasTarget);
                        boolean want = console.planCorridor == c;
                        if (cBtns[c].isChecked() != want) cBtns[c].setChecked(want);
                    }
                });
            }).growX().padBottom(6f).row();

            // —— 发射时机：立即 / 延时倒计时 / 准点抵顶 TOT + 对齐齐射 ——
            cfgBox.table(tModeRow -> {
                tModeRow.left();
                tModeRow.add(Core.bundle.get("block.silicon-satellite-console.ui.plan.timing"))
                        .color(COL_CYAN).left().padRight(6f);
                int[] modes = {SatelliteConsole.TIMING_IMMEDIATE, SatelliteConsole.TIMING_DELAY, SatelliteConsole.TIMING_TOT};
                String[] mKeys = {
                        "block.silicon-satellite-console.ui.timing.immediate",
                        "block.silicon-satellite-console.ui.timing.delay",
                        "block.silicon-satellite-console.ui.timing.tot"
                };
                TextButton[] mBtns = new TextButton[modes.length];
                for (int i = 0; i < modes.length; i++) {
                    final int mode = modes[i];
                    TextButton mb = new TextButton(Core.bundle.get(mKeys[i]), Styles.flatTogglet);
                    mb.getLabel().setFontScale(0.82f);
                    mb.setChecked(console.planTimingMode == mode);
                    mb.clicked(() -> console.planTimingMode = mode);
                    mBtns[i] = mb;
                    tModeRow.add(mb).height(28f).growX().pad(1f);
                }
                tModeRow.update(() -> {
                    for (int i = 0; i < modes.length; i++) {
                        boolean want = console.planTimingMode == modes[i];
                        if (mBtns[i].isChecked() != want) mBtns[i].setChecked(want);
                    }
                });
            }).growX().padBottom(4f).row();

            // 倒计时 / TOT 秒数快捷预设 + 手动输入 + 一键「对齐齐射」
            cfgBox.table(secRow -> {
                secRow.left();
                int[] presets = {15, 30, 60, 120};
                TextField delayField = new TextField(String.valueOf(Math.round(console.planDelaySec)));
                delayField.setMaxLength(3);
                delayField.setFilter(TextField.TextFieldFilter.digitsOnly);
                delayField.changed(() -> {
                    try {
                        String raw = delayField.getText().trim();
                        if (!raw.isEmpty()) {
                            console.planDelaySec = Mathf.clamp(Float.parseFloat(raw),
                                    SatelliteConsole.MIN_DELAY_SEC, SatelliteConsole.MAX_DELAY_SEC);
                        }
                    } catch (NumberFormatException ignored) {
                    }
                });

                TextButton[] pBtns = new TextButton[presets.length];
                for (int i = 0; i < presets.length; i++) {
                    final int sec = presets[i];
                    TextButton pb = new TextButton(sec + "s", Styles.cleart);
                    pb.getLabel().setFontScale(0.80f);
                    pb.clicked(() -> {
                        console.planDelaySec = sec;
                        delayField.setText(String.valueOf(sec));
                        if (console.planTimingMode == SatelliteConsole.TIMING_IMMEDIATE) {
                            console.planTimingMode = console.planHasTarget
                                    ? SatelliteConsole.TIMING_TOT : SatelliteConsole.TIMING_DELAY;
                        }
                    });
                    pBtns[i] = pb;
                    secRow.add(pb).size(40f, 26f).pad(1f);
                }
                secRow.add(delayField).width(52f).height(26f).padLeft(3f).padRight(2f);
                secRow.add("s").color(COL_DIM).padRight(6f);

                TextButton salvoBtn = new TextButton(
                        Core.bundle.get("block.silicon-satellite-console.ui.plan.syncSalvo"), Styles.cleart);
                salvoBtn.getLabel().setFontScale(0.82f);
                salvoBtn.clicked(() -> {
                    SatelliteConsole.SatelliteConsoleBuild partner = console.findActiveSalvoPartner();
                    if (partner != null && console.syncToSalvo(partner)) {
                        delayField.setText(String.valueOf(Math.round(console.planDelaySec)));
                        Vars.ui.showInfoToast(Core.bundle.format(
                                "block.silicon-satellite-console.ui.plan.syncSalvoOk",
                                Math.round(console.planDelaySec)), 2.5f);
                    }
                });
                salvoBtn.update(() -> salvoBtn.setDisabled(console.findActiveSalvoPartner() == null));
                secRow.add(salvoBtn).height(26f).growX();

                secRow.update(() -> {
                    boolean timed = console.planTimingMode != SatelliteConsole.TIMING_IMMEDIATE;
                    delayField.setDisabled(!timed);
                    for (TextButton pb : pBtns) pb.setDisabled(false);
                });
            }).growX().padBottom(3f).row();

            // TOT / 过顶预测摘要行
            Label planHintLbl = cfgBox.label(() -> formatPlanSummary())
                    .color(COL_DIM).left().wrap().growX().get();
            planHintLbl.setFontScale(0.82f);

            updateOrbitButtons();
        }).row();

        // —— 区块 4：发射前自检清单 + 发射 / 排程 / 取消按钮 ——
        root.table(bgCardAlt, goBox -> {
            goBox.margin(8f);
            goBox.top().left();

            goBox.label(() -> Core.bundle.get("block.silicon-satellite-console.ui.checklist.title"))
                    .color(COL_CYAN).left().padBottom(4f).row();

            goBox.label(() -> formatChecklistLine()).left().wrap().growX().padBottom(6f).row();

            // 排程倒计时实时状态条（仅武装排程时有文本）
            Label schedLbl = goBox.label(() -> {
                if (!console.scheduleActive) return "";
                int rem = Math.max(0, Mathf.ceil(console.scheduleRemainingSec()));
                int eta = Math.max(rem, Mathf.ceil(console.scheduleArrivalRemainingSec()));
                if (console.isPreheating()) {
                    return "[#ff5a4a]" + Core.bundle.format("block.silicon-satellite-console.ui.schedule.preheat",
                            rem, eta) + "[]";
                }
                return "[#ffb35c]" + Core.bundle.format("block.silicon-satellite-console.ui.schedule.armedBar",
                        rem, eta) + "[]";
            }).left().wrap().growX().padBottom(4f).get();
            schedLbl.setFontScale(0.88f);
            goBox.row();

            TextButton launchBtn = new TextButton(
                    Core.bundle.get("block.silicon-satellite-console.launch"), Styles.defaultt);
            launchBtn.clicked(() -> {
                if (console.scheduleActive) {
                    console.cancelSchedule();
                } else {
                    console.armOrLaunch();
                }
            });
            launchBtn.update(() -> {
                if (console.scheduleActive) {
                    int rem = Math.max(0, Mathf.ceil(console.scheduleRemainingSec()));
                    launchBtn.setText("[#ff5a4a]" + Core.bundle.format(
                            "block.silicon-satellite-console.ui.schedule.cancelBtn", rem) + "[]");
                } else if (console.planTimingMode == SatelliteConsole.TIMING_DELAY) {
                    launchBtn.setText("[#ffb35c]" + Core.bundle.format(
                            "block.silicon-satellite-console.ui.schedule.armDelay",
                            Math.round(console.planDelaySec)) + "[]");
                } else if (console.planTimingMode == SatelliteConsole.TIMING_TOT) {
                    launchBtn.setText("[#66e38f]" + Core.bundle.format(
                            "block.silicon-satellite-console.ui.schedule.armTot",
                            Math.round(console.planDelaySec)) + "[]");
                } else {
                    boolean ready = isAllSystemsGo();
                    launchBtn.setText(ready
                            ? "[#66e38f]▶ " + Core.bundle.get("block.silicon-satellite-console.ui.launch.go") + "[]"
                            : Core.bundle.get("block.silicon-satellite-console.launch"));
                }
            });
            goBox.add(launchBtn).height(48f).growX();
        }).row();
    }

    private String formatPlanSummary() {
        int orbit = console.selectedOrbit;
        if (!console.planHasTarget) {
            if (console.planTimingMode == SatelliteConsole.TIMING_TOT) {
                return "[#ffb35c]" + Core.bundle.get("block.silicon-satellite-console.ui.plan.totNeedTarget") + "[]";
            }
            return Core.bundle.get("block.silicon-satellite-console.ui.plan.hintDefault");
        }
        if (orbit == SatelliteConsole.ORBIT_GEO) {
            return "[#66e38f]" + Core.bundle.format("block.silicon-satellite-console.ui.plan.geoHover",
                    (int) (console.planTargetX / 8f), (int) (console.planTargetY / 8f)) + "[]";
        }
        float w = Vars.world == null ? 2400f : Vars.world.unitWidth();
        float h = Vars.world == null ? 2400f : Vars.world.unitHeight();
        if (console.planTimingMode == SatelliteConsole.TIMING_TOT) {
            SatelliteManager.TotSchedule tot = SatelliteManager.solveTotSchedule(orbit, console.planDelaySec, w, h);
            if (!tot.feasible) {
                return "[#ff5a4a]" + Core.bundle.format("block.silicon-satellite-console.schedule.tooShort",
                        (int) Math.ceil(tot.minFeasibleTotSec)) + "[]";
            }
            return "[#66e38f]" + Core.bundle.format("block.silicon-satellite-console.ui.plan.totReady",
                    Math.round(tot.launchWaitSec), Math.round(tot.leadSec), Math.round(tot.launchWaitSec + tot.leadSec)) + "[]";
        }
        float lead = SatelliteManager.plannedLeadSec(orbit, console.planTimingMode, console.planDelaySec, w, h);
        return "[#6fd8ff]" + Core.bundle.format("block.silicon-satellite-console.ui.plan.corridorLead",
                Math.round(lead)) + "[]";
    }

    private String formatHubProductionBar() {
        SatelliteLauncher.SatelliteLauncherBuild h = console.boundHub();
        if (h == null) {
            return Core.bundle.get("block.silicon-satellite-console.ui.hub.unlinked");
        }
        if (h.produced) {
            return Core.bundle.format("block.silicon-satellite-console.ui.hub.ready",
                    console.typeShortName(h.lockedType));
        }
        if (h.progress > 0f) {
            float total = SatelliteLauncher.produceTime(h.lockedType);
            int pct = (int) Mathf.clamp(h.progress / Math.max(total, 1f) * 100f, 0f, 100f);
            int remSec = Math.max(0, (int) Math.ceil((total - h.progress) / 60f));
            return Core.bundle.format("block.silicon-satellite-console.ui.hub.producing",
                    console.typeShortName(h.lockedType), pct, remSec);
        }
        if (!h.hasProductionMaterials()) {
            String missing = missingMaterialSummary(h);
            return Core.bundle.format("block.silicon-satellite-console.ui.hub.waiting", missing);
        }
        return Core.bundle.format("block.silicon-satellite-console.ui.hub.standby",
                console.typeShortName(h.selectedType));
    }

    private String missingMaterialSummary(SatelliteLauncher.SatelliteLauncherBuild h) {
        StringBuilder sb = new StringBuilder();
        for (ItemStack st : SatelliteLauncher.productionItems(h.selectedType)) {
            if (h.items.get(st.item) < st.amount) {
                if (sb.length() > 0) sb.append('/');
                sb.append(st.item.localizedName);
            }
        }
        if (h.liquids.get(Liquids.cryofluid) < SatelliteLauncher.productionCryofluid(h.selectedType)) {
            if (sb.length() > 0) sb.append('/');
            sb.append(Liquids.cryofluid.localizedName);
        }
        return sb.length() == 0 ? "-" : sb.toString();
    }

    private String formatOrbitSpec(int orbit) {
        int fuel = SatelliteConsole.fuelFor(orbit);
        float periodSec = SatelliteManager.orbitPeriod(orbit) / 60f;
        String periodText = orbit == SatelliteConsole.ORBIT_GEO
                ? Core.bundle.get("block.silicon-satellite-console.ui.orbit.stationary")
                : ((int) periodSec + "s");
        String covText = orbit == SatelliteConsole.ORBIT_GEO
                ? Core.bundle.get("block.silicon-satellite-console.ui.orbit.fullmap")
                : ((int) (SatelliteManager.coverageRadius(orbit) / 8f) + " " + Core.bundle.get("unit.blocks"));
        float raw = SatelliteManager.satelliteStrength(orbit);
        float lockMul = AsatInterceptor.ORBIT_LOCK_FACTOR[Mathf.clamp(orbit, 0, AsatInterceptor.ORBIT_LOCK_FACTOR.length - 1)];
        return Core.bundle.format("block.silicon-satellite-console.ui.orbit.spec",
                fuel, periodText, covText, String.format(Locale.ROOT, "%.1f", raw),
                String.format(Locale.ROOT, "%.1f", lockMul));
    }

    private boolean isAllSystemsGo() {
        if (!console.isOperational()) return false;
        if (console.bindingKey() != null) return false;
        SatelliteLauncher.SatelliteLauncherBuild h = console.boundHub();
        if (h == null || !h.produced) return false;
        if (!SatelliteConsole.orbitAllowed(h.lockedType, console.selectedOrbit)) return false;
        int need = SatelliteConsole.fuelFor(console.selectedOrbit);
        return h.liquids.get(Liquids.oil) >= need && h.battery >= SatelliteLauncher.LAUNCH_POWER;
    }

    private String formatChecklistLine() {
        SatelliteLauncher.SatelliteLauncherBuild h = console.boundHub();
        boolean cEnabled = console.isOperational();
        boolean cBind = console.bindingKey() == null && h != null;
        boolean cReady = h != null && h.produced;
        boolean cOrbit = SatelliteConsole.orbitAllowed(console.boundType(), console.selectedOrbit);
        int need = SatelliteConsole.fuelFor(console.selectedOrbit);
        boolean cFuel = h != null && h.liquids.get(Liquids.oil) >= need;
        boolean cPower = h != null && h.battery >= SatelliteLauncher.LAUNCH_POWER;

        return checkPill(cEnabled, "block.silicon-satellite-console.ui.check.power") + "   "
                + checkPill(cBind, "block.silicon-satellite-console.ui.check.bind") + "   "
                + checkPill(cReady, "block.silicon-satellite-console.ui.check.ready") + "\n"
                + checkPill(cOrbit, "block.silicon-satellite-console.ui.check.orbit") + "   "
                + checkPill(cFuel, "block.silicon-satellite-console.ui.check.fuel") + "   "
                + checkPill(cPower, "block.silicon-satellite-console.ui.check.buffer");
    }

    private static String checkPill(boolean ok, String key) {
        return SatelliteUiTheme.checkPill(ok, key);
    }

    private void rebuildSourceButtons(Table grid, String filter) {
        grid.clearChildren();
        grid.top().left();
        Seq<SignalSource.SignalSourceBuild> srcs = SignalSource.allSources(team);
        ButtonGroup<TextButton> group = new ButtonGroup<>();
        group.setMinCheckCount(0);
        boolean any = false;
        int count = 0;
        int perRow = 4;
        arc.struct.ObjectSet<String> seen = new arc.struct.ObjectSet<>();
        for (SignalSource.SignalSourceBuild sb : srcs) {
            if (sb.signal == null) continue;
            String code = sb.signal.name;
            if (!seen.add(code)) continue;
            if (!filter.isEmpty() && !SatelliteConsole.fuzzyMatch(code, filter)) continue;
            any = true;
            String label = code + " [#7c8ea3]C" + sb.channel + "[]";
            TextButton btn = new TextButton(label, Styles.flatTogglet);
            btn.getLabel().setFontScale(0.88f);
            btn.setChecked(code.equals(console.selectedSignal));
            btn.clicked(() -> {
                console.configure(code);
                console.refreshBinding();
                updateOrbitButtons();
                rebuildSourceButtons(grid, filter);
            });
            group.add(btn);
            grid.add(btn).height(34f).growX().pad(1.5f);
            if (++count % perRow == 0) grid.row();
        }
        if (!any) {
            grid.add(Core.bundle.get("block.silicon-satellite-console.signal.none"))
                    .color(COL_DIM).pad(6f);
        }
    }

    private void updateOrbitButtons() {
        int type = console.boundType();
        boolean changed = false;
        for (int o = SatelliteConsole.ORBIT_LEO; o < SatelliteConsole.ORBIT_COUNT; o++) {
            TextButton btn = orbitBtns[o];
            boolean blocked = !SatelliteConsole.orbitAllowed(type, o);
            if (btn != null) btn.setDisabled(blocked);
            if (blocked && console.selectedOrbit == o) {
                for (int k = SatelliteConsole.ORBIT_LEO; k < SatelliteConsole.ORBIT_COUNT; k++) {
                    if (SatelliteConsole.orbitAllowed(type, k)) {
                        console.selectedOrbit = k;
                        changed = true;
                        break;
                    }
                }
            }
        }
        if (changed) {
            TextButton sel = orbitBtns[console.selectedOrbit];
            if (sel != null) sel.setChecked(true);
            console.configure(console.selectedOrbit);
        }
    }

    private int findSourceChannel(String code) {
        for (SignalSource.SignalSourceBuild sb : SignalSource.allSources(team)) {
            if (sb.signal != null && code.equals(sb.signal.name)) return sb.channel;
        }
        return -1;
    }

    // =========================================================================
    // 页签 2：在轨编队（筛选 + 全域 LOIC 火控 + 逐星操作卡片）
    // =========================================================================

    private void buildFleetTab(Table root) {
        root.defaults().growX();

        // 顶部筛选栏
        root.table(bgCardAlt, bar -> {
            bar.margin(6f);
            bar.left();
            ButtonGroup<TextButton> fg = new ButtonGroup<>();
            fg.setMinCheckCount(1);
            addFilterBtn(bar, fg, FILTER_ALL, "block.silicon-satellite-console.ui.filter.all");
            addFilterBtn(bar, fg, FILTER_SIGNAL, "block.silicon-satellite-console.ui.filter.signal");
            addFilterBtn(bar, fg, FILTER_ION, "block.silicon-satellite-console.ui.filter.ion");
            addFilterBtn(bar, fg, FILTER_MUTED, "block.silicon-satellite-console.ui.filter.muted");
        }).padBottom(6f).row();

        // 若本队存在 LOIC，提供全域一键火控栏
        int ionCount = SatelliteManager.launchedCount(team, SatelliteLauncher.TYPE_ION);
        if (ionCount > 0) {
            root.table(bgCardAlt, fcs -> {
                fcs.margin(6f, 8f, 6f, 8f);
                fcs.top().left();
                fcs.table(r1 -> {
                    r1.left();
                    r1.add(Core.bundle.format("block.silicon-satellite-console.ui.fcs.title", ionCount))
                            .color(COL_AMBER).left().padRight(8f);
                    addFcsBtn(r1, "block.silicon-satellite-console.ui.fcs.holdAll", () -> console.setAllLoic(Boolean.FALSE, null));
                    addFcsBtn(r1, "block.silicon-satellite-console.ui.fcs.fireAll", () -> console.setAllLoic(Boolean.TRUE, null));
                }).growX().padBottom(3f).row();
                fcs.table(r2 -> {
                    r2.left();
                    addFcsBtn(r2, "block.silicon-satellite-console.ui.fcs.asatOn", () -> console.setAllLoic(null, Boolean.TRUE));
                    addFcsBtn(r2, "block.silicon-satellite-console.ui.fcs.asatOff", () -> console.setAllLoic(null, Boolean.FALSE));
                    addFcsBtn(r2, "block.silicon-satellite-console.ui.fcs.clearAllTargets", console::clearAllLoicTargets);
                }).growX().padBottom(3f).row();
                fcs.table(r3 -> {
                    r3.left();
                    r3.add(Core.bundle.get("block.silicon-satellite-console.ui.fcs.prioTitle"))
                            .color(COL_DIM).left().padRight(6f);
                    for (int p = 0; p <= LoicWeapon.PRIO_ANTI_SAT; p++) {
                        final int mode = p;
                        addFcsBtn(r3, LoicWeapon.priorityShortKey(mode), () -> {
                            console.setAllLoicPriority(mode);
                            if (Vars.ui != null) {
                                Vars.ui.showInfoToast(Core.bundle.format(
                                        "block.silicon-satellite-console.ui.loic.prio.appliedAll",
                                        Core.bundle.get(LoicWeapon.priorityShortKey(mode))), 2f);
                            }
                        });
                    }
                }).growX().padBottom(3f).row();
                fcs.table(r4 -> {
                    r4.left();
                    r4.add(Core.bundle.get("block.silicon-satellite-console.ui.fcs.targetTypeTitle"))
                            .color(COL_DIM).left().padRight(6f);
                    for (int p = LoicWeapon.PRIO_TURRET; p < LoicWeapon.PRIO_COUNT; p++) {
                        final int mode = p;
                        addFcsBtn(r4, LoicWeapon.priorityShortKey(mode), () -> {
                            console.setAllLoicPriority(mode);
                            if (Vars.ui != null) {
                                Vars.ui.showInfoToast(Core.bundle.format(
                                        "block.silicon-satellite-console.ui.loic.prio.appliedAll",
                                        Core.bundle.get(LoicWeapon.priorityShortKey(mode))), 2f);
                            }
                        });
                    }
                }).growX();
            }).padBottom(6f).row();
        }

        // 卫星卡片列表容器
        Table listTable = new Table();
        listTable.top().left();
        populateFleetCards(listTable);
        root.add(listTable).growX().top().row();

        // 节流检测名册签名变化（新发射/击落/换绑/类型变动时重建卡片，常规数值由 Prov/Bar 每帧刷新）
        lastFleetSignature = fleetSignature();
        fleetCheckTick = 0;
        root.update(() -> {
            if (activeTab != TAB_FLEET) return;
            if (++fleetCheckTick < 15) return;
            fleetCheckTick = 0;
            String sig = fleetSignature();
            if (!sig.equals(lastFleetSignature)) {
                lastFleetSignature = sig;
                rebuildRightTab();
            }
        });
    }

    private void addFilterBtn(Table bar, ButtonGroup<TextButton> group, int filter, String key) {
        TextButton btn = new TextButton(Core.bundle.get(key), Styles.flatTogglet);
        btn.getLabel().setFontScale(0.86f);
        btn.setChecked(fleetFilter == filter);
        btn.clicked(() -> {
            if (fleetFilter != filter) {
                fleetFilter = filter;
                rebuildRightTab();
            }
        });
        group.add(btn);
        bar.add(btn).height(30f).growX().pad(1.5f);
    }

    private void addFcsBtn(Table bar, String key, Runnable action) {
        TextButton btn = new TextButton(Core.bundle.get(key), Styles.cleart);
        btn.getLabel().setFontScale(0.82f);
        btn.clicked(action);
        bar.add(btn).height(28f).growX().pad(1.5f);
    }

    private void populateFleetCards(Table listTable) {
        listTable.clearChildren();
        Seq<SatelliteManager.SatelliteRecord> all = SatelliteManager.satellites(team);
        int shown = 0;
        for (SatelliteManager.SatelliteRecord r : all) {
            if (!matchesFleetFilter(r)) continue;
            shown++;
            addSatelliteCard(listTable, r);
        }
        if (shown == 0) {
            String key = all.isEmpty()
                    ? "block.silicon-satellite-console.roster.empty"
                    : "block.silicon-satellite-console.ui.filter.empty";
            listTable.add(Core.bundle.get(key)).color(COL_DIM).pad(16f).center().growX();
        }
    }

    private boolean matchesFleetFilter(SatelliteManager.SatelliteRecord r) {
        if (fleetFilter == FILTER_SIGNAL) return r.type != SatelliteLauncher.TYPE_ION;
        if (fleetFilter == FILTER_ION) return r.type == SatelliteLauncher.TYPE_ION;
        if (fleetFilter == FILTER_MUTED) {
            return r.code != null && !r.code.isEmpty() && !SignalChannel.hasUplink(team, r.code);
        }
        return true;
    }

    private void addSatelliteCard(Table listTable, SatelliteManager.SatelliteRecord r) {
        Table card = new Table();
        card.margin(7f, 8f, 7f, 8f);
        card.top().left();
        card.update(() -> card.setBackground(selectedUnitId == r.unitId ? bgAccentCyan : bgCardAlt));

        // 顶部色条（区分 LOIC / 信号星）
        Color accent = r.type == SatelliteLauncher.TYPE_ION ? COL_AMBER : COL_CYAN;
        card.image(Tex.whiteui, accent).width(3f).growY().padRight(8f);

        card.table(body -> {
            body.top().left();

            // 第 1 行：身份 + 编码/信道/应急维持/ECM + 存在度/坐标 + 选中雷达按钮
            body.table(row1 -> {
                row1.left();
                // 点击标题区域选中到左侧雷达
                TextButton selectBtn = new TextButton(
                        "[" + SatelliteConsole.orbitKeyShort(r.orbit) + "] " + console.typeShortName(r),
                        Styles.nonet);
                selectBtn.getLabel().setColor(accent);
                selectBtn.getLabel().setFontScale(0.95f);
                selectBtn.clicked(() -> selectedUnitId = r.unitId);
                row1.add(selectBtn).left().padRight(8f);

                row1.label(() -> {
                    String code = (r.code == null || r.code.isEmpty())
                            ? Core.bundle.get("block.silicon-satellite-console.nobind") : r.code;
                    String ch = r.channel >= 1 ? " CH" + r.channel : "";
                    float grace = (r.code != null && !r.code.isEmpty())
                            ? SignalChannel.graceRemainingSec(team, r.code) : 0f;
                    boolean muted = r.code != null && !r.code.isEmpty()
                            && !SignalChannel.hasUplink(team, r.code);
                    String ecmTag = "";
                    if (SatelliteManager.hasPassiveEcm(r)) {
                        ecmTag = r.ecmCooldown <= 0.5f
                                ? " [#6fd8ff]" + Core.bundle.get("block.silicon-satellite-console.ui.ecm.ready") + "[]"
                                : " [#7c8ea3]" + Core.bundle.format("block.silicon-satellite-console.ui.ecm.cd",
                                        Mathf.ceil(r.ecmCooldown / 60f)) + "[]";
                    }
                    if (muted) {
                        return "[#ff5a4a]" + code + ch + " "
                                + Core.bundle.get("block.silicon-satellite-console.roster.state.muted") + "[]" + ecmTag;
                    }
                    if (grace > 0f) {
                        return "[white]" + code + "[][#7c8ea3]" + ch + "[] [#ffb35c]"
                                + Core.bundle.format("block.silicon-satellite-console.ui.grace",
                                        (int) Math.ceil(grace)) + "[]" + ecmTag;
                    }
                    return "[white]" + code + "[][#7c8ea3]" + ch + "[]" + ecmTag;
                }).left().growX();

                row1.label(() -> {
                    Unit u = Groups.unit.getByID(r.unitId);
                    if (u == null) return "[#ff5a4a]" + Core.bundle.get("block.silicon-satellite-console.roster.state.missing") + "[]";
                    int pres = (int) (SatelliteManager.presence(r.orbit, SatelliteManager.scanU(r)) * 100f);
                    return String.format(Locale.ROOT, "[#7c8ea3](%d,%d) %d%%[]",
                            (int) (u.x / 8f), (int) (u.y / 8f), pres);
                }).right();
            }).growX().padBottom(4f).row();

            // 第 2 行：血量条（LOIC 并排弹夹条）
            body.table(bars -> {
                bars.add(new Bar(
                        () -> {
                            Unit u = Groups.unit.getByID(r.unitId);
                            if (u == null) return "0/0";
                            return "HP " + (int) u.health + "/" + (int) u.maxHealth;
                        },
                        () -> {
                            Unit u = Groups.unit.getByID(r.unitId);
                            if (u == null) return Color.darkGray;
                            float f = u.healthf();
                            return f > 0.5f ? COL_OK : (f > 0.25f ? COL_AMBER : COL_CRIMSON);
                        },
                        () -> {
                            Unit u = Groups.unit.getByID(r.unitId);
                            return u == null ? 0f : Mathf.clamp(u.healthf());
                        })).height(16f).growX();

                if (r.type == SatelliteLauncher.TYPE_ION) {
                    bars.add(new Bar(
                            () -> {
                                LoicWeapon.State s = LoicWeapon.peekState(r.unitId);
                                float a = s == null ? 0f : s.ammo;
                                int full = (int) a;
                                int max = (int) SatelliteUnits.ION_MAGAZINE;
                                if (full >= max) {
                                    return Core.bundle.format("block.silicon-satellite-console.loic.ammo", full, max);
                                }
                                int pct = (int) ((a - full) * 100f);
                                return Core.bundle.format("block.silicon-satellite-console.ui.loic.ammoCharge",
                                        full, max, pct);
                            },
                            () -> COL_AMBER,
                            () -> {
                                LoicWeapon.State s = LoicWeapon.peekState(r.unitId);
                                return s == null ? 0f : Mathf.clamp(s.ammo / SatelliteUnits.ION_MAGAZINE);
                            })).height(16f).growX().padLeft(4f);
                }
            }).growX().padBottom(5f).row();

            // 第 3 行：操作按钮（定位 / 追踪 / 接管 / 钉选 / 换绑 / 退役）
            body.table(acts -> {
                acts.left();
                addSmallAction(acts, "block.silicon-satellite-console.roster.focus", () -> {
                    selectedUnitId = r.unitId;
                    console.focusOn(r);
                });
                addSmallAction(acts, "block.silicon-satellite-console.roster.track", () -> {
                    Unit u = Groups.unit.getByID(r.unitId);
                    if (u != null) spectateUnit(u);
                });
                TextButton posBtn = new TextButton(
                        Core.bundle.get("block.silicon-satellite-console.roster.possess"), Styles.cleart);
                posBtn.getLabel().setFontScale(0.82f);
                posBtn.clicked(() -> {
                    Unit u = Groups.unit.getByID(r.unitId);
                    if (u != null) possessUnit(u);
                });
                posBtn.update(() -> posBtn.setDisabled(!canPossess(Groups.unit.getByID(r.unitId))));
                acts.add(posBtn).height(28f).growX().pad(1f);

                TextButton pinBtn = new TextButton(
                        Core.bundle.get("block.silicon-satellite-console.roster.pin"), Styles.flatTogglet);
                pinBtn.getLabel().setFontScale(0.82f);
                pinBtn.clicked(() -> SatelliteTrajectory.togglePin(r.unitId));
                pinBtn.update(() -> {
                    boolean p = SatelliteTrajectory.isPinned(r.unitId);
                    if (pinBtn.isChecked() != p) pinBtn.setChecked(p);
                });
                acts.add(pinBtn).height(28f).growX().pad(1f);

                addSmallAction(acts, "block.silicon-satellite-console.roster.rebind", () -> openRebindDialog(r));

                TextButton retireBtn = new TextButton(
                        "[#ff5a4a]" + Core.bundle.get("block.silicon-satellite-console.roster.retire") + "[]",
                        Styles.cleart);
                retireBtn.getLabel().setFontScale(0.82f);
                retireBtn.clicked(() -> console.confirmRetire(r));
                acts.add(retireBtn).height(28f).growX().pad(1f);
            }).growX().row();

            // 第 4 行（仅 LOIC）：独立武器开关 + 目标教范 + 手动优先打击标定 + 屏蔽警告
            if (r.type == SatelliteLauncher.TYPE_ION) {
                body.table(loicRow -> {
                    loicRow.left();
                    TextButton autoBtn = new TextButton(
                            Core.bundle.get("block.silicon-satellite-console.loic.auto"), Styles.flatTogglet);
                    autoBtn.getLabel().setFontScale(0.80f);
                    autoBtn.clicked(() -> console.toggleLoic(r.unitId, true));
                    loicRow.add(autoBtn).height(28f).growX().pad(1f);

                    TextButton satsBtn = new TextButton(
                            Core.bundle.get("block.silicon-satellite-console.loic.sats"), Styles.flatTogglet);
                    satsBtn.getLabel().setFontScale(0.80f);
                    satsBtn.clicked(() -> console.toggleLoic(r.unitId, false));
                    loicRow.add(satsBtn).height(28f).growX().pad(1f);

                    TextButton prioBtn = new TextButton(
                            Core.bundle.get(LoicWeapon.priorityShortKey(r.loicPriority)), Styles.cleart);
                    prioBtn.getLabel().setFontScale(0.80f);
                    prioBtn.clicked(() -> openLoicPriorityDialog(r));
                    loicRow.add(prioBtn).height(28f).growX().pad(1f);

                    TextButton strikeBtn = new TextButton(
                            Core.bundle.get("block.silicon-satellite-console.loic.strike"), Styles.flatTogglet);
                    strikeBtn.getLabel().setFontScale(0.80f);
                    strikeBtn.clicked(() -> toggleDesignatingLoic(r.unitId));
                    loicRow.add(strikeBtn).height(28f).growX().pad(1f);

                    TextButton clearBtn = new TextButton(
                            Core.bundle.get("block.silicon-satellite-console.loic.clearStrike"), Styles.cleart);
                    clearBtn.getLabel().setFontScale(0.80f);
                    clearBtn.clicked(() -> {
                        if (designatingLoicId == r.unitId) designatingLoicId = -1;
                        console.clearLoicManualTarget(r.unitId);
                        Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.loic.strikeCleared"), 2f);
                    });
                    loicRow.add(clearBtn).height(28f).growX().pad(1f);

                    loicRow.update(() -> {
                        LoicWeapon.State st = LoicWeapon.peekState(r.unitId);
                        boolean autoFire = st != null && st.autoFire;
                        boolean attackSats = st != null && st.attackSats;
                        int priority = st != null ? st.priority : LoicWeapon.PRIO_NORMAL;
                        boolean uplinkLost = st != null && st.uplinkLost;
                        boolean jammedBlocked = st != null && st.jammedBlocked;
                        boolean hasManualGround = st != null && st.hasManualGround();
                        boolean hasManualUnit = st != null && st.hasManualUnit();
                        boolean hasManualOrder = st != null && st.hasManualOrder();
                        if (autoBtn.isChecked() != autoFire) autoBtn.setChecked(autoFire);
                        if (satsBtn.isChecked() != attackSats) satsBtn.setChecked(attackSats);
                        String pText = Core.bundle.get(LoicWeapon.priorityShortKey(priority));
                        if (uplinkLost) {
                            prioBtn.setText("[#ff5a4a]" + Core.bundle.get("block.silicon-satellite-console.ui.loic.uplinkLost") + "[]");
                        } else if (jammedBlocked) {
                            prioBtn.setText("[#ff5a4a]" + Core.bundle.get("block.silicon-satellite-console.ui.loic.jamBlocked") + "[]");
                        } else {
                            prioBtn.setText("[#ffb35c]" + pText + "[]");
                        }
                        boolean active = designatingLoicId == r.unitId;
                        if (strikeBtn.isChecked() != active) strikeBtn.setChecked(active);
                        if (active) {
                            strikeBtn.setText("[#ff5a4a]" + Core.bundle.get("block.silicon-satellite-console.loic.striking") + "[]");
                        } else if (hasManualGround) {
                            strikeBtn.setText("[#ffb35c]" + Core.bundle.format(
                                    "block.silicon-satellite-console.loic.orderGroundShort",
                                    (int) (st.manualTargetX / 8f), (int) (st.manualTargetY / 8f)) + "[]");
                        } else if (hasManualUnit) {
                            strikeBtn.setText("[#ff5a4a]" + Core.bundle.get("block.silicon-satellite-console.loic.orderUnit") + "[]");
                        } else {
                            strikeBtn.setText(Core.bundle.get("block.silicon-satellite-console.loic.strike"));
                        }
                        clearBtn.setDisabled(!hasManualOrder);
                    });
                }).growX().padTop(3f);
            }
        }).growX();

        listTable.add(card).growX().padBottom(5f).row();
    }

    private void addSmallAction(Table parent, String key, Runnable onClick) {
        TextButton btn = new TextButton(Core.bundle.get(key), Styles.cleart);
        btn.getLabel().setFontScale(0.82f);
        btn.clicked(onClick);
        parent.add(btn).height(28f).growX().pad(1f);
    }

    /** 弹出紧凑的「在轨重绑信号」子窗口，把失联或需改频的卫星切到另一条存活信号编码 */
    private void openRebindDialog(SatelliteManager.SatelliteRecord r) {
        BaseDialog picker = new BaseDialog(Core.bundle.get("block.silicon-satellite-console.ui.rebind.title"));
        picker.setFillParent(false);
        picker.closeOnBack();
        picker.cont.margin(10f);
        picker.cont.add(Core.bundle.format("block.silicon-satellite-console.ui.rebind.desc",
                console.typeShortName(r),
                r.code == null ? Core.bundle.get("block.silicon-satellite-console.nobind") : r.code))
                .color(Color.lightGray).padBottom(8f).row();

        Seq<SignalSource.SignalSourceBuild> srcs = SignalSource.allSources(team);
        picker.cont.pane(Styles.noBarPane, grid -> {
            grid.top().left();
            if (srcs.isEmpty()) {
                grid.add(Core.bundle.get("block.silicon-satellite-console.nosignal")).color(COL_DIM).pad(8f);
                return;
            }
            int col = 0;
            for (SignalSource.SignalSourceBuild sb : srcs) {
                if (sb.signal == null) continue;
                final String code = sb.signal.name;
                TextButton btn = new TextButton(code + " [#7c8ea3]CH" + sb.channel + "[]", Styles.flatTogglet);
                btn.setChecked(code.equals(r.code));
                btn.clicked(() -> {
                    console.rebindSatellite(r.unitId, code);
                    picker.hide();
                });
                grid.add(btn).size(110f, 38f).pad(2f);
                if (++col % 3 == 0) grid.row();
            }
        }).width(360f).height(160f).row();

        if (r.type != SatelliteLauncher.TYPE_ION) {
            picker.buttons.button(Core.bundle.get("block.silicon-satellite-console.ui.rebind.unbind"), Styles.defaultt, () -> {
                console.rebindSatellite(r.unitId, "");
                picker.hide();
            }).size(130f, 40f).pad(4f);
        }
        picker.update(() -> {
            if (console.dead() || !console.isValid() || console.team != team
                    || (Vars.player != null && Vars.player.team() != team)
                    || Vars.state == null || Vars.state.isMenu()
                    || SatelliteManager.recordOf(r.unitId) == null) {
                picker.hide();
            }
        });
        picker.buttons.button(Core.bundle.get("block.silicon-satellite-console.close"), Styles.defaultt, picker::hide)
                .size(110f, 40f).pad(4f);
        picker.show();
    }

    /** 弹出紧凑的「指定 LOIC 优先目标种类」子窗口，一键直选目标教范与优先建筑种类 */
    private void openLoicPriorityDialog(SatelliteManager.SatelliteRecord r) {
        BaseDialog picker = new BaseDialog(Core.bundle.get("block.silicon-satellite-console.ui.loic.prio.pickerTitle"));
        picker.setFillParent(false);
        picker.closeOnBack();
        picker.cont.margin(10f);
        LoicWeapon.State peek = LoicWeapon.peekState(r.unitId);
        int curPrio = LoicWeapon.clampPriority(peek != null ? peek.priority : LoicWeapon.PRIO_NORMAL);
        picker.cont.add(Core.bundle.format("block.silicon-satellite-console.ui.loic.prio.pickerDesc",
                console.typeShortName(r),
                Core.bundle.get(LoicWeapon.priorityShortKey(curPrio))))
                .color(Color.lightGray).padBottom(8f).left().row();

        picker.cont.table(list -> {
            list.top().left();
            for (int p = 0; p < LoicWeapon.PRIO_COUNT; p++) {
                final int mode = p;
                boolean selected = (curPrio == mode);
                String title = Core.bundle.get(LoicWeapon.priorityShortKey(mode));
                String desc = Core.bundle.get(LoicWeapon.priorityDescKey(mode));
                TextButton btn = new TextButton(
                        (selected ? "[#ffb35c]● " : "[#d9e4f2]") + title + "[]  [#9aa8b8]" + desc + "[]",
                        Styles.flatTogglet);
                btn.setChecked(selected);
                btn.getLabel().setFontScale(0.86f);
                btn.getLabel().setAlignment(Align.left);
                btn.getLabel().setWrap(true);
                btn.getLabelCell().growX().left();
                btn.left();
                btn.clicked(() -> {
                    console.setLoicPriority(r.unitId, mode);
                    picker.hide();
                });
                list.add(btn).width(440f).minHeight(38f).pad(2f).left().row();
            }
        }).row();

        picker.update(() -> {
            if (console.dead() || !console.isValid() || console.team != team
                    || (Vars.player != null && Vars.player.team() != team)
                    || Vars.state == null || Vars.state.isMenu()
                    || SatelliteManager.recordOf(r.unitId) == null) {
                picker.hide();
            }
        });
        picker.buttons.button(Core.bundle.get("block.silicon-satellite-console.close"), Styles.defaultt, picker::hide)
                .size(110f, 40f).pad(4f);
        picker.show();
    }

    private String fleetSignature() {
        StringBuilder sb = new StringBuilder();
        Seq<SatelliteManager.SatelliteRecord> list = SatelliteManager.satellites(team);
        sb.append(fleetFilter).append('|').append(list.size).append('|');
        for (SatelliteManager.SatelliteRecord r : list) {
            boolean muted = r.code != null && !r.code.isEmpty() && !SignalChannel.hasUplink(team, r.code);
            sb.append(r.unitId).append(':')
                    .append(r.code == null ? "" : r.code).append(':')
                    .append(r.channel).append(':')
                    .append(r.type).append(':')
                    .append(muted ? 1 : 0).append(';');
        }
        return sb.toString();
    }

    // =========================================================================
    // 页签 3：敌情防空（定位器情报汇总 + 拦截塔阵地总览）
    // =========================================================================

    private void buildThreatTab(Table root) {
        root.defaults().growX().padBottom(6f);

        // 1) 防空网络概览卡
        root.table(bgCardAlt, sum -> {
            sum.margin(8f);
            sum.left();
            sum.label(() -> {
                int locOnline = 0;
                for (SatelliteLocator.SatelliteLocatorBuild lb : locatorBuf) {
                    if (lb.enabled && lb.reporting && lb.selectedSignal != null && !lb.selectedSignal.isEmpty()
                            && lb.power != null && lb.power.status > 0.001f) {
                        locOnline++;
                    }
                }
                int asatEngaged = 0, asatReady = 0;
                for (AsatInterceptor.AsatInterceptorBuild ab : asatBuf) {
                    if (ab.target != null) asatEngaged++;
                    if (ab.canAffordShot()) asatReady++;
                }
                return Core.bundle.format("block.silicon-satellite-console.ui.threat.summary",
                        hostileBuf.size, locOnline, locatorBuf.size, asatEngaged, asatReady, asatBuf.size);
            }).left().wrap().growX();
        }).row();

        // 2) 探测到的敌方在轨目标
        root.table(bgCardAlt, hostBox -> {
            hostBox.margin(8f);
            hostBox.top().left();
            hostBox.add(Core.bundle.get("block.silicon-satellite-console.ui.threat.hostiles"))
                    .color(COL_CRIMSON).left().padBottom(5f).row();

            if (hostileBuf.isEmpty()) {
                hostBox.add(Core.bundle.get("block.silicon-satellite-console.ui.threat.none"))
                        .color(COL_DIM).left().pad(4f);
            } else {
                for (Unit u : hostileBuf) {
                    addHostileRow(hostBox, u);
                }
            }
        }).row();

        // 3) 防空一键同步（批量绑定空闲/全队防空信号 + 全队拦截塔优先策略）
        if (!locatorBuf.isEmpty() || !asatBuf.isEmpty()) {
            root.table(bgCardAlt, syncBox -> {
                syncBox.margin(7f, 8f, 7f, 8f);
                syncBox.top().left();

                // 行 1：目标编码切换 + 绑定空闲 / 全队统一
                syncBox.table(r1 -> {
                    r1.left();
                    r1.add(Core.bundle.get("block.silicon-satellite-console.ui.threat.syncTitle"))
                            .color(COL_CYAN).left().padRight(6f);

                    TextButton codeBtn = new TextButton("", Styles.flatBordert);
                    codeBtn.getLabel().setFontScale(0.84f);
                    codeBtn.update(() -> {
                        String label = (aaSyncCode == null || aaSyncCode.isEmpty())
                                ? Core.bundle.get("block.silicon-satellite-console.nobind")
                                : aaSyncCode;
                        codeBtn.setText(label);
                    });
                    codeBtn.clicked(this::cycleAaSyncCode);
                    r1.add(codeBtn).size(72f, 28f).padRight(4f);

                    addFcsBtn(r1, "block.silicon-satellite-console.ui.threat.syncIdle",
                            () -> console.syncAirDefenseSignal(aaSyncCode, true));
                    addFcsBtn(r1, "block.silicon-satellite-console.ui.threat.syncAll",
                            () -> console.syncAirDefenseSignal(aaSyncCode, false));
                }).growX().padBottom(4f).row();

                // 行 2：全队拦截塔目标优先策略（仅当本队存在拦截塔时显示）
                if (!asatBuf.isEmpty()) {
                    syncBox.table(r2 -> {
                        r2.left();
                        r2.add(Core.bundle.get("block.silicon-satellite-console.ui.threat.syncPrio"))
                                .color(COL_AMBER).left().padRight(6f);
                        for (int p = 0; p < AsatInterceptor.PRIORITY_COUNT; p++) {
                            final int mode = p;
                            addFcsBtn(r2, AsatInterceptor.priorityShortKey(mode),
                                    () -> console.setAllAsatPriority(mode));
                        }
                    }).growX();
                }
            }).row();
        }

        // 4) 本队防空设施（定位器 + 反卫星拦截塔）
        root.table(bgCardAlt, defBox -> {
            defBox.margin(8f);
            defBox.top().left();
            defBox.add(Core.bundle.get("block.silicon-satellite-console.ui.threat.assets"))
                    .color(COL_CYAN).left().padBottom(5f).row();

            if (locatorBuf.isEmpty() && asatBuf.isEmpty()) {
                defBox.add(Core.bundle.get("block.silicon-satellite-console.ui.threat.noAssets"))
                        .color(COL_DIM).left().pad(4f);
            } else {
                for (SatelliteLocator.SatelliteLocatorBuild lb : locatorBuf) {
                    addLocatorRow(defBox, lb);
                }
                for (AsatInterceptor.AsatInterceptorBuild ab : asatBuf) {
                    addAsatRow(defBox, ab);
                }
            }
        }).row();

        lastThreatSignature = threatSignature();
        threatCheckTick = 0;
        root.update(() -> {
            if (activeTab != TAB_THREAT) return;
            if (++threatCheckTick < 20) return;
            threatCheckTick = 0;
            String sig = threatSignature();
            if (!sig.equals(lastThreatSignature)) {
                lastThreatSignature = sig;
                rebuildRightTab();
            }
        });
    }

    private void addHostileRow(Table parent, Unit u) {
        Table row = new Table();
        row.margin(5f, 6f, 5f, 6f);
        row.update(() -> row.setBackground(selectedUnitId == u.id ? bgAccentCrimson : bgCard));

        row.image(Tex.whiteui, COL_CRIMSON).width(3f).growY().padRight(6f);
        row.table(info -> {
            info.top().left();
            int orbit = SatelliteUnits.orbitOf(u);
            String orbitTag = orbit >= 0 ? SatelliteConsole.orbitKeyShort(orbit) : "?";
            boolean isLoic = u.type == SatelliteUnits.ionLeo;
            String name = isLoic
                    ? Core.bundle.get("block.silicon-satellite-console.type.short.ion")
                    : u.type.localizedName;

            info.table(top -> {
                top.left();
                TextButton sel = new TextButton("[" + orbitTag + "] " + name, Styles.nonet);
                sel.getLabel().setColor(isLoic ? COL_CRIMSON : COL_AMBER);
                sel.clicked(() -> selectedUnitId = u.id);
                top.add(sel).left().padRight(4f);

                if (isLoic) {
                    top.add(Core.bundle.get("block.silicon-satellite-console.ui.threat.loicDanger"))
                            .color(COL_CRIMSON).fontScale(0.82f).left().padRight(6f);
                }

                top.label(() -> {
                    SatelliteIntel.collectCodesForUnit(team, u, Time.time, codeBuf);
                    int locking = 0;
                    for (AsatInterceptor.AsatInterceptorBuild ab : asatBuf) {
                        if (ab.target == u) locking++;
                    }
                    String codes = codeBuf.isEmpty() ? "-" : codeBuf.toString(",");
                    return "[#7c8ea3]" + codes + "[]"
                            + (locking > 0 ? "  [#ffb35c]⊕×" + locking + "[]" : "");
                }).left().growX();

                top.label(() -> String.format(Locale.ROOT, "[#7c8ea3](%d,%d)[]",
                        (int) (u.x / 8f), (int) (u.y / 8f))).right();
            }).growX().padBottom(3f).row();

            info.table(bot -> {
                bot.add(new Bar(
                        () -> "HP " + (int) u.health + "/" + (int) u.maxHealth,
                        () -> COL_CRIMSON,
                        () -> Mathf.clamp(u.healthf()))).height(15f).growX().padRight(6f);
                TextButton focus = new TextButton(Core.bundle.get("block.silicon-satellite-console.roster.focus"), Styles.cleart);
                focus.getLabel().setFontScale(0.82f);
                focus.clicked(() -> {
                    selectedUnitId = u.id;
                    panToWorld(u.x, u.y);
                });
                bot.add(focus).size(56f, 24f);
            }).growX();
        }).growX();

        parent.add(row).growX().padBottom(4f).row();
    }

    private void addLocatorRow(Table parent, SatelliteLocator.SatelliteLocatorBuild lb) {
        parent.table(bgCard, row -> {
            row.margin(4f, 6f, 4f, 6f);
            row.left();
            row.label(() -> {
                boolean on = lb.enabled && lb.reporting && lb.selectedSignal != null
                        && !lb.selectedSignal.isEmpty() && lb.power != null && lb.power.status > 0.001f;
                String dot = lb.jammedBlind ? "[#ff5a4a]●[]" : (on ? "[#6fd8ff]●[]" : "[#7c8ea3]●[]");
                String sig = lb.selectedSignal == null || lb.selectedSignal.isEmpty()
                        ? Core.bundle.get("block.silicon-satellite-console.nobind") : lb.selectedSignal;
                String base = dot + " " + Core.bundle.format("block.silicon-satellite-console.ui.threat.locatorRow",
                        lb.tileX(), lb.tileY(), sig, lb.detected.size);
                if (lb.jammedBlind) {
                    return base + " [#ff5a4a][" + Core.bundle.get("block.silicon-satellite-locator.jammed") + "][]";
                }
                if (lb.effectiveRangeTiles < SatelliteLocator.DETECT_RANGE_TILES - 0.5f) {
                    return base + " [#ffb35c][" + Core.bundle.format("block.silicon-satellite-locator.degraded",
                            (int) lb.effectiveRangeTiles) + "][]";
                }
                return base;
            }).left().growX();
            TextButton btn = new TextButton(Core.bundle.get("block.silicon-satellite-console.roster.focus"), Styles.cleart);
            btn.getLabel().setFontScale(0.82f);
            btn.clicked(() -> panToWorld(lb.x, lb.y));
            row.add(btn).size(56f, 24f).right();
        }).growX().padBottom(3f).row();
    }

    private void addAsatRow(Table parent, AsatInterceptor.AsatInterceptorBuild ab) {
        parent.table(bgCard, row -> {
            row.margin(4f, 6f, 4f, 6f);
            row.left();
            row.label(() -> {
                String sig = ab.selectedSignal == null || ab.selectedSignal.isEmpty()
                        ? Core.bundle.get("block.silicon-satellite-console.nobind") : ab.selectedSignal;
                String dot = (ab.ecmBlindTimer > 0f || ab.jammed) ? "[#ff5a4a]●[]"
                        : (ab.target != null ? "[#ffb35c]●[]" : (ab.canAffordShot() ? "[#66e38f]●[]" : "[#7c8ea3]●[]"));
                int chargePct = (int) Mathf.clamp(ab.storedPower()
                        / Math.max(((AsatInterceptor) ab.block).powerPerShot, 1f) * 100f, 0f, 100f);
                String stateText;
                if (ab.ecmBlindTimer > 0f) {
                    stateText = "[#6fd8ff]" + Core.bundle.format("block.silicon-asat-interceptor.ui.ecmBlind",
                            arc.util.Strings.fixed(ab.ecmBlindTimer / 60f, 1)) + "[]";
                } else if (ab.jammed) {
                    stateText = "[#ff5a4a]" + Core.bundle.get("block.silicon-asat-interceptor.ui.jammed") + "[]";
                } else if (ab.target != null) {
                    stateText = Core.bundle.format("block.silicon-satellite-console.ui.threat.asatLock",
                            (int) (ab.lockProgress() * 100f));
                } else {
                    stateText = Core.bundle.format("block.silicon-satellite-console.ui.threat.asatCharge", chargePct);
                }
                String prioTag = Core.bundle.get(AsatInterceptor.priorityShortKey(ab.targetPriority));
                return dot + " " + Core.bundle.format("block.silicon-satellite-console.ui.threat.asatRow",
                        ab.tileX(), ab.tileY(), sig, stateText)
                        + " [#ffb35c][" + prioTag + "][]";
            }).left().growX();
            TextButton btn = new TextButton(Core.bundle.get("block.silicon-satellite-console.roster.focus"), Styles.cleart);
            btn.getLabel().setFontScale(0.82f);
            btn.clicked(() -> panToWorld(ab.x, ab.y));
            row.add(btn).size(56f, 24f).right();
        }).growX().padBottom(3f).row();
    }

    /** 在本队全部存活信号源编码间循环切换防空同步目标编码 */
    private void cycleAaSyncCode() {
        Seq<SignalSource.SignalSourceBuild> srcs = SignalSource.allSources(team);
        Seq<String> codes = new Seq<>();
        for (SignalSource.SignalSourceBuild sb : srcs) {
            if (sb.signal != null && sb.signal.name != null && !sb.signal.name.isEmpty()
                    && !codes.contains(sb.signal.name)) {
                codes.add(sb.signal.name);
            }
        }
        if (codes.isEmpty()) {
            aaSyncCode = null;
            return;
        }
        int idx = aaSyncCode == null ? -1 : codes.indexOf(aaSyncCode);
        aaSyncCode = codes.get((idx + 1) % codes.size);
    }

    private String threatSignature() {
        StringBuilder sb = new StringBuilder();
        sb.append(hostileBuf.size).append(':');
        for (Unit u : hostileBuf) sb.append(u.id).append(',');
        sb.append('|').append(locatorBuf.size).append(':');
        for (SatelliteLocator.SatelliteLocatorBuild lb : locatorBuf) sb.append(lb.id).append(',');
        sb.append('|').append(asatBuf.size).append(':');
        for (AsatInterceptor.AsatInterceptorBuild ab : asatBuf) sb.append(ab.id).append(',');
        return sb.toString();
    }

    // =========================================================================
    // 相机定位 / 追踪 / 一键接管工具方法
    // =========================================================================

    private void panToWorld(float wx, float wy) {
        SatelliteUiTheme.panToWorld(wx, wy);
    }

    private void spectateUnit(Unit u) {
        if (u == null || !u.isValid() || u.team != team || Vars.control == null || Vars.control.input == null) return;
        if (Vars.control.input instanceof DesktopInput di) {
            di.panning = false;
        }
        Vars.control.input.spectate(u);
        hide();
    }

    private boolean canPossess(Unit u) {
        if (u == null || !u.isValid() || u.dead) return false;
        if (u.team != team) return false;
        if (Vars.player == null || Vars.player.team() != team || Vars.state == null || Vars.state.rules == null) return false;
        if (!Vars.state.rules.possessionAllowed) return false;
        return u.playerControllable() && u.isAI();
    }

    private void possessUnit(Unit u) {
        if (!canPossess(u)) {
            Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.ui.possess.denied"), 3f);
            return;
        }
        Call.unitControl(Vars.player, u);
        hide();
    }

    // =========================================================================
    // 实时轨道战术雷达（Canvas Element）
    // =========================================================================

    private class OrbitalRadarView extends Element {
        private static final float MAX_ZOOM = 6f;
        private float viewX, viewY, viewW, viewH;
        private float mapX, mapY, mapW, mapH;
        private float radarZoom = 1f;
        private float viewCenterX = -1f, viewCenterY = -1f;
        private boolean hoverInside = false;
        private float hoverLocalX = -1f, hoverLocalY = -1f;
        private float downLocalX = 0f, downLocalY = 0f;
        private float dragStartCX = 0f, dragStartCY = 0f;
        private boolean draggingPan = false;
        private KeyCode downButton = null;
        private boolean pickPreviewValid = false;
        private int pickPreviewTx = 0, pickPreviewTy = 0;
        private final SatelliteTrajectory.TrackHit scrubHit = new SatelliteTrajectory.TrackHit();
        private final GlyphLayout hudLayout = new GlyphLayout();

        OrbitalRadarView() {
            touchable = Touchable.enabled;
            addListener(new InputListener() {
                @Override
                public boolean touchDown(InputEvent event, float lx, float ly, int pointer, KeyCode button) {
                    computeMapRect();
                    downLocalX = lx;
                    downLocalY = ly;
                    dragStartCX = viewCenterX;
                    dragStartCY = viewCenterY;
                    draggingPan = false;
                    downButton = button;
                    hoverInside = true;
                    hoverLocalX = lx;
                    hoverLocalY = ly;
                    return true;
                }

                @Override
                public void touchDragged(InputEvent event, float lx, float ly, int pointer) {
                    hoverInside = true;
                    hoverLocalX = lx;
                    hoverLocalY = ly;
                    if (radarZoom <= 1.01f) return;
                    if (downButton != KeyCode.mouseLeft && downButton != KeyCode.mouseMiddle) return;
                    float dx = lx - downLocalX;
                    float dy = ly - downLocalY;
                    float thresh = Scl.scl(6f);
                    if (!draggingPan && (dx * dx + dy * dy) >= thresh * thresh) {
                        draggingPan = true;
                    }
                    if (draggingPan && Vars.world != null && Vars.world.unitWidth() > 0f && Vars.world.unitHeight() > 0f) {
                        computeMapRect();
                        float scale = mapW / Vars.world.unitWidth();
                        if (scale > 0f) {
                            viewCenterX = dragStartCX - dx / scale;
                            viewCenterY = dragStartCY - dy / scale;
                            clampViewCenter(Vars.world.unitWidth(), Vars.world.unitHeight());
                        }
                    }
                }

                @Override
                public void touchUp(InputEvent event, float lx, float ly, int pointer, KeyCode button) {
                    boolean wasPan = draggingPan;
                    draggingPan = false;
                    if (!wasPan && button != KeyCode.mouseMiddle) {
                        handleRadarClick(lx, ly, button == KeyCode.mouseRight);
                    }
                    downButton = null;
                }

                @Override
                public boolean scrolled(InputEvent event, float lx, float ly, float amountX, float amountY) {
                    if (Math.abs(amountY) < 1e-4f) return false;
                    float factor = amountY < 0f ? 1.25f : (1f / 1.25f);
                    zoomAtScreen(factor, x + lx, y + ly);
                    return true;
                }

                @Override
                public boolean mouseMoved(InputEvent event, float lx, float ly) {
                    hoverInside = true;
                    hoverLocalX = lx;
                    hoverLocalY = ly;
                    return false;
                }

                @Override
                public void enter(InputEvent event, float lx, float ly, int pointer, Element fromActor) {
                    if (pointer == -1 && Core.scene != null) {
                        Core.scene.setScrollFocus(OrbitalRadarView.this);
                    }
                }

                @Override
                public void exit(InputEvent event, float lx, float ly, int pointer, Element toActor) {
                    if (pointer == -1) {
                        hoverInside = false;
                        scrubHit.clear();
                        if (Core.scene != null && Core.scene.getScrollFocus() == OrbitalRadarView.this) {
                            Core.scene.setScrollFocus(null);
                        }
                    }
                }
            });
        }

        private void clampViewCenter(float worldW, float worldH) {
            float halfW = worldW * 0.5f / Math.max(1f, radarZoom);
            float halfH = worldH * 0.5f / Math.max(1f, radarZoom);
            viewCenterX = Mathf.clamp(viewCenterX, halfW, Math.max(halfW, worldW - halfW));
            viewCenterY = Mathf.clamp(viewCenterY, halfH, Math.max(halfH, worldH - halfH));
        }

        private void zoomAtScreen(float factor, float screenX, float screenY) {
            if (Vars.world == null || Vars.world.unitWidth() <= 0f || Vars.world.unitHeight() <= 0f) return;
            computeMapRect();
            float worldW = Vars.world.unitWidth();
            float worldH = Vars.world.unitHeight();
            float oldZoom = radarZoom;
            float newZoom = Mathf.clamp(oldZoom * factor, 1f, MAX_ZOOM);
            if (Math.abs(newZoom - oldZoom) < 1e-4f) return;

            float sx = Mathf.clamp(screenX, viewX, viewX + viewW);
            float sy = Mathf.clamp(screenY, viewY, viewY + viewH);
            float wx = ((sx - mapX) / mapW) * worldW;
            float wy = ((sy - mapY) / mapH) * worldH;

            radarZoom = newZoom;
            float baseScale = viewW / worldW;
            float newScale = baseScale * radarZoom;
            viewCenterX = wx - (sx - (viewX + viewW * 0.5f)) / newScale;
            viewCenterY = wy - (sy - (viewY + viewH * 0.5f)) / newScale;
            clampViewCenter(worldW, worldH);
        }

        void zoomByCenter(float factor) {
            computeMapRect();
            zoomAtScreen(factor, viewX + viewW * 0.5f, viewY + viewH * 0.5f);
        }

        void resetZoom() {
            radarZoom = 1f;
            if (Vars.world != null) {
                viewCenterX = Vars.world.unitWidth() * 0.5f;
                viewCenterY = Vars.world.unitHeight() * 0.5f;
            }
        }

        private boolean isInsideView(float sx, float sy) {
            return sx >= viewX && sx <= viewX + viewW && sy >= viewY && sy <= viewY + viewH;
        }

        private void computeMapRect() {
            float worldW = (Vars.world == null || Vars.world.unitWidth() <= 0) ? 1f : Vars.world.unitWidth();
            float worldH = (Vars.world == null || Vars.world.unitHeight() <= 0) ? 1f : Vars.world.unitHeight();
            float pad = 6f;
            float aw = Math.max(1f, width - pad * 2f);
            float ah = Math.max(1f, height - pad * 2f);
            float baseScale = Math.min(aw / worldW, ah / worldH);
            viewW = worldW * baseScale;
            viewH = worldH * baseScale;
            viewX = x + (width - viewW) * 0.5f;
            viewY = y + (height - viewH) * 0.5f;

            if (viewCenterX < 0f || viewCenterY < 0f) {
                viewCenterX = worldW * 0.5f;
                viewCenterY = worldH * 0.5f;
            }
            clampViewCenter(worldW, worldH);

            float scale = baseScale * radarZoom;
            mapW = worldW * scale;
            mapH = worldH * scale;
            mapX = (viewX + viewW * 0.5f) - viewCenterX * scale;
            mapY = (viewY + viewH * 0.5f) - viewCenterY * scale;
        }

        private float toRadarX(float wx, float worldW) {
            return mapX + (wx / worldW) * mapW;
        }

        private float toRadarY(float wy, float worldH) {
            return mapY + (wy / worldH) * mapH;
        }

        private void handleRadarClick(float lx, float ly, boolean forcePan) {
            if (Vars.world == null || Vars.world.unitWidth() <= 0 || Vars.world.unitHeight() <= 0) return;
            computeMapRect();
            float clickX = x + lx;
            float clickY = y + ly;
            float worldW = Vars.world.unitWidth();
            float worldH = Vars.world.unitHeight();

            // -1) 发射选点模式：右键取消；左键吸附到精确格中心并设定过顶目标点 / GEO 悬停点
            if (pickingLaunchTarget) {
                if (forcePan) {
                    pickingLaunchTarget = false;
                    return;
                }
                if (isInsideView(clickX, clickY)) {
                    float rawWX = Mathf.clamp(((clickX - mapX) / mapW) * worldW, 0f, worldW);
                    float rawWY = Mathf.clamp(((clickY - mapY) / mapH) * worldH, 0f, worldH);
                    int tx = Mathf.clamp(Math.round(rawWX / 8f), 0, Math.max(0, Vars.world.width() - 1));
                    int ty = Mathf.clamp(Math.round(rawWY / 8f), 0, Math.max(0, Vars.world.height() - 1));
                    console.setTargetPoint(tx * 8f, ty * 8f);
                    syncTargetCoordFields(true);
                    pickingLaunchTarget = false;
                    Vars.ui.showInfoToast(Core.bundle.format(
                            "block.silicon-satellite-console.ui.plan.targetSet", tx, ty), 2f);
                }
                return;
            }

            // 0) LOIC 手动点名标定模式：右键取消；左键优先锁定低轨敌星（或沙盒靶标），否则标定地面打击坐标
            if (designatingLoicId >= 0) {
                if (forcePan) {
                    designatingLoicId = -1;
                    return;
                }
                Unit hitSat = pickDesignatableSatellite(clickX, clickY, worldW, worldH);
                if (hitSat != null) {
                    if (!LoicWeapon.isLowOrbitSatellite(hitSat)) {
                        Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.loic.strikeLowOrbitOnly"), 2.5f);
                        return;
                    }
                    if (console.setLoicManualUnit(designatingLoicId, hitSat.id)) {
                        Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.loic.strikeSetUnit"), 2.5f);
                        designatingLoicId = -1;
                    }
                    return;
                }
                if (isInsideView(clickX, clickY)) {
                    float wx = Mathf.clamp(((clickX - mapX) / mapW) * worldW, 0f, worldW);
                    float wy = Mathf.clamp(((clickY - mapY) / mapH) * worldH, 0f, worldH);
                    if (console.setLoicManualGround(designatingLoicId, wx, wy)) {
                        Vars.ui.showInfoToast(Core.bundle.format(
                                "block.silicon-satellite-console.loic.strikeSetGround",
                                (int) (wx / 8f), (int) (wy / 8f)), 2.5f);
                        designatingLoicId = -1;
                    }
                }
                return;
            }

            // 1) 左键优先拾取卫星（己方 + 敌方，点击半径 14dp）；右键直接跳转相机
            if (!forcePan) {
                float bestDst = Scl.scl(14f);
                int pickedId = -1;

                for (SatelliteManager.SatelliteRecord r : SatelliteManager.satellites(team)) {
                    Unit u = Groups.unit.getByID(r.unitId);
                    if (u == null) continue;
                    float rx = toRadarX(u.x, worldW), ry = toRadarY(u.y, worldH);
                    float d = Mathf.dst(clickX, clickY, rx, ry);
                    if (d < bestDst) {
                        bestDst = d;
                        pickedId = r.unitId;
                    }
                }
                if (showHostiles) {
                    for (Unit u : hostileBuf) {
                        if (u == null || !u.isValid()) continue;
                        float rx = toRadarX(u.x, worldW), ry = toRadarY(u.y, worldH);
                        float d = Mathf.dst(clickX, clickY, rx, ry);
                        if (d < bestDst) {
                            bestDst = d;
                            pickedId = u.id;
                        }
                    }
                }
                if (pickedId >= 0) {
                    selectedUnitId = pickedId;
                    return;
                }
            }

            // 2) 若当前正悬停在选中卫星的预测轨迹点上，点击直接跳转至该预测坐标；否则跳转到地图点击处
            if (!forcePan && scrubHit.hit) {
                panToWorld(scrubHit.x, scrubHit.y);
                return;
            }
            if (isInsideView(clickX, clickY)) {
                float wx = Mathf.clamp(((clickX - mapX) / mapW) * worldW, 0f, worldW);
                float wy = Mathf.clamp(((clickY - mapY) / mapH) * worldH, 0f, worldH);
                panToWorld(wx, wy);
            }
        }

        /** 标定模式下拾取点击半径内的敌方卫星（或沙盒靶标卫星） */
        private Unit pickDesignatableSatellite(float clickX, float clickY, float worldW, float worldH) {
            float bestDst = Scl.scl(15f);
            Unit best = null;
            if (showHostiles) {
                for (Unit u : hostileBuf) {
                    if (u == null || !u.isValid()) continue;
                    float d = Mathf.dst(clickX, clickY, toRadarX(u.x, worldW), toRadarY(u.y, worldH));
                    if (d < bestDst) {
                        bestDst = d;
                        best = u;
                    }
                }
            }
            for (SatelliteManager.SatelliteRecord r : SatelliteManager.satellites(team)) {
                Unit u = Groups.unit.getByID(r.unitId);
                if (u == null || !u.isValid() || !SatelliteManager.isSandboxTarget(u)) continue;
                float d = Mathf.dst(clickX, clickY, toRadarX(u.x, worldW), toRadarY(u.y, worldH));
                if (d < bestDst) {
                    bestDst = d;
                    best = u;
                }
            }
            return best;
        }

        @Override
        public void draw() {
            if (Vars.world == null || Vars.world.unitWidth() <= 0 || Vars.world.unitHeight() <= 0) return;
            computeMapRect();
            float worldW = Vars.world.unitWidth();
            float worldH = Vars.world.unitHeight();
            float scale = mapW / worldW;

            if (!clipBegin(x, y, width, height)) return;

            // 1) 暗色底框
            Draw.color(BG_RADAR, parentAlpha);
            Fill.crect(x, y, width, height);
            clipEnd();

            // 1.5) 视口裁剪区：仅在 (viewX, viewY, viewW, viewH) 内绘制可缩放的底图与战术层
            if (!clipBegin(viewX, viewY, viewW, viewH)) return;
            pickPreviewValid = false;

            Texture tex = (Vars.renderer != null && Vars.renderer.minimap != null)
                    ? Vars.renderer.minimap.getTexture() : null;
            if (tex != null) {
                TextureRegion reg = Draw.wrap(tex);
                Draw.color(COL_MAP_TINT, 0.58f * parentAlpha);
                Draw.rect(reg, mapX + mapW * 0.5f, mapY + mapH * 0.5f, mapW, mapH);
                // 迷雾规则开启时叠加原版动态/静态战争迷雾，禁止经由轨道雷达小地图底图透视未探索区域敌方建筑
                if (Vars.state != null && Vars.state.rules.fog
                        && Vars.renderer.fog != null && Vars.fogControl != null
                        && Vars.player != null && Vars.fogControl.getDiscovered(Vars.player.team()) != null
                        && Shaders.fog != null) {
                    Texture dynTex = Vars.renderer.fog.getDynamicTexture();
                    Texture statTex = Vars.state.rules.staticFog ? Vars.renderer.fog.getStaticTexture() : null;
                    if (dynTex != null) {
                        Texture.TextureFilter prevDynMin = dynTex.getMinFilter();
                        Texture.TextureFilter prevDynMag = dynTex.getMagFilter();
                        Texture.TextureFilter prevStatMin = statTex != null ? statTex.getMinFilter() : null;
                        Texture.TextureFilter prevStatMag = statTex != null ? statTex.getMagFilter() : null;
                        Draw.shader(Shaders.fog);
                        dynTex.setFilter(Texture.TextureFilter.nearest);
                        Tmp.tr1.set(dynTex);
                        Tmp.tr1.set(0f, 1f, 1f, 0f);
                        float dynAlpha = Float.isNaN(Vars.state.rules.dynamicColor.a)
                                ? 0.5f : Math.max(0.5f, Vars.state.rules.dynamicColor.a);
                        Draw.color(Vars.state.rules.dynamicColor, dynAlpha * parentAlpha);
                        Draw.rect(Tmp.tr1, mapX + mapW * 0.5f, mapY + mapH * 0.5f, mapW, mapH);
                        if (statTex != null) {
                            statTex.setFilter(Texture.TextureFilter.nearest);
                            Tmp.tr1.texture = statTex;
                            Draw.color(0f, 0f, 0f, parentAlpha);
                            Draw.rect(Tmp.tr1, mapX + mapW * 0.5f, mapY + mapH * 0.5f, mapW, mapH);
                        }
                        Draw.color();
                        Draw.shader();
                        dynTex.setFilter(prevDynMin, prevDynMag);
                        if (statTex != null) statTex.setFilter(prevStatMin, prevStatMag);
                    }
                }
            }

            // 2) 经纬战术网格 + 扫描线
            Lines.stroke(1f);
            Draw.color(COL_GRID, 0.55f * parentAlpha);
            for (int i = 1; i < 4; i++) {
                float gx = mapX + mapW * (i / 4f);
                float gy = mapY + mapH * (i / 4f);
                Lines.line(gx, mapY, gx, mapY + mapH);
                Lines.line(mapX, gy, mapX + mapW, gy);
            }
            float cx = mapX + mapW * 0.5f, cy = mapY + mapH * 0.5f;
            float sweepAng = (-Time.time * 0.8f) % 360f;
            float sweepR = Math.min(mapW, mapH) * 0.48f;
            Draw.color(COL_CYAN, 0.14f * parentAlpha);
            Lines.circle(cx, cy, sweepR);
            Lines.circle(cx, cy, sweepR * 0.5f);
            Draw.color(COL_CYAN, 0.28f * parentAlpha);
            Lines.lineAngle(cx, cy, sweepAng, sweepR);

            // 3) 地面设施层（信号源 / 定位器 80 格圈 / 拦截塔 80 格圈与锁定射线 / 中枢 / 控制台）
            if (showGround) {
                drawGroundLayer(worldW, worldH, scale);
            }

            // 3.5) 发射页签：所选发射轨道的实时入轨点 + 前瞻 50s 虚线预览轨 + 同队齐射排程叠加
            boolean drewLaunchPreview = false;
            if (showTracks) {
                drawOtherScheduledPreviews(worldW, worldH);
                if (activeTab == TAB_LAUNCH) {
                    drewLaunchPreview = drawPlannedLaunchPreview(worldW, worldH, scale);
                }
            }

            // 4) 己方在轨卫星 + 覆盖/射程 + 高精度轨道轨迹
            SatelliteManager.SatelliteRecord selectedRec = null;
            for (SatelliteManager.SatelliteRecord r : SatelliteManager.satellites(team)) {
                Unit u = Groups.unit.getByID(r.unitId);
                if (u == null || !u.isValid()) continue;
                boolean isSel = r.unitId == selectedUnitId;
                if (isSel) selectedRec = r;
                boolean isPinned = SatelliteTrajectory.isPinned(r.unitId);
                boolean isLoic = r.type == SatelliteLauncher.TYPE_ION;
                float sx = toRadarX(u.x, worldW), sy = toRadarY(u.y, worldH);
                float pres = SatelliteManager.presence(r.orbit, SatelliteManager.scanU(r));

                if (showTracks) {
                    if (isSel || isPinned) {
                        drawRadarTrack(r, worldW, worldH, isSel ? 0.95f : 0.62f, true, isSel);
                    } else {
                        drawRadarTrack(r, worldW, worldH, 0.30f, false, false);
                    }
                }
                if (showCoverage) {
                    if (isLoic) {
                        float rr = SatelliteUnits.ION_RANGE_TILES * 8f * scale;
                        Lines.stroke(isSel ? 1.5f : 1f);
                        Draw.color(COL_CRIMSON, (isSel ? 0.55f : 0.24f) * parentAlpha);
                        Lines.circle(sx, sy, rr);
                    } else if (r.orbit != SatelliteConsole.ORBIT_GEO) {
                        float rr = SatelliteManager.coverageRadius(r) * scale;
                        Color sigCol = (r.code == null || r.code.isEmpty())
                                ? COL_CYAN : SignalOverlay.signalColor(r.code, -1f);
                        Lines.stroke(isSel ? 1.4f : 1f);
                        Draw.color(sigCol, (isSel ? 0.50f : 0.22f) * pres * parentAlpha);
                        Lines.circle(sx, sy, rr);
                    }
                }

                // 卫星符号
                Color iconCol = isLoic ? COL_AMBER : COL_CYAN;
                float alpha = (0.35f + 0.65f * pres) * parentAlpha;
                if (isLoic) {
                    Draw.color(iconCol, alpha);
                    Fill.poly(sx, sy, 3, Scl.scl(4.5f), u.rotation - 90f);
                } else {
                    Draw.color(iconCol, alpha);
                    Fill.circle(sx, sy, Scl.scl(3.2f));
                    Lines.stroke(1.2f);
                    Lines.circle(sx, sy, Scl.scl(5.5f));
                }
                if (isPinned) {
                    Lines.stroke(1.1f);
                    Draw.color(COL_AMBER, 0.85f * parentAlpha);
                    Lines.poly(sx, sy, 4, Scl.scl(8.5f), 45f);
                }
                if (isSel) {
                    float pulse = 1f + 0.14f * Mathf.sin(Time.time * 0.12f);
                    Lines.stroke(1.6f);
                    Draw.color(Color.white, 0.95f * parentAlpha);
                    Lines.poly(sx, sy, 4, Scl.scl(10f) * pulse, 0f);
                }
            }

            // 4.2) LOIC 手动优先打击标定连线与打击区 / 锁星准星
            drawLoicManualOrdersOnRadar(worldW, worldH, scale);

            // 4.5) 悬停轨迹时间轴测距（标定/选点模式下让位给准星预览，常规模式下拖显幽灵星位与 T±Xs）
            if (designatingLoicId < 0 && !pickingLaunchTarget) {
                updateAndDrawTrackScrub(selectedRec, worldW, worldH, scale);
            } else {
                scrubHit.clear();
            }

            // 5) 敌方卫星层（仅定位器情报上报的目标 + 定位器观测速度 15s 短时航向矢量外推）
            if (showHostiles) {
                for (Unit u : hostileBuf) {
                    if (u == null || !u.isValid()) continue;
                    boolean isSel = u.id == selectedUnitId;
                    float sx = toRadarX(u.x, worldW), sy = toRadarY(u.y, worldH);
                    float pulse = 1f + 0.18f * Mathf.sin(Time.time * 0.16f);

                    if (showTracks && SatelliteIntel.getObservedVelocity(team, u, Time.time, tmpEnemyVel)) {
                        drawEnemyExtrapolation(u, tmpEnemyVel, worldW, worldH, isSel);
                    }
                    if (showCoverage && u.type == SatelliteUnits.ionLeo) {
                        Lines.stroke(1f);
                        Draw.color(COL_CRIMSON, 0.25f * parentAlpha);
                        Lines.circle(sx, sy, SatelliteUnits.ION_RANGE_TILES * 8f * scale);
                    }
                    Draw.color(COL_CRIMSON, 0.95f * parentAlpha);
                    Fill.poly(sx, sy, 4, Scl.scl(4.2f), 45f);
                    Lines.stroke(isSel ? 1.8f : 1.2f);
                    Draw.color(isSel ? Color.white : COL_CRIMSON, 0.9f * parentAlpha);
                    Lines.poly(sx, sy, 4, Scl.scl(isSel ? 10.5f : 7.5f) * pulse, 0f);
                }
            }

            // 5.5) LOIC 标定模式 / 发射落点选点模式实时准星
            if (designatingLoicId >= 0) {
                drawDesignationPreview(worldW, worldH, scale);
            } else if (pickingLaunchTarget) {
                drawLaunchPickPreview(worldW, worldH, scale);
            }

            // 6) 当前相机视野框
            if (Core.camera != null) {
                Rect cam = Core.camera.bounds(Tmp.r1);
                float bx = toRadarX(cam.x, worldW);
                float by = toRadarY(cam.y, worldH);
                float bw = cam.width * scale;
                float bh = cam.height * scale;
                Lines.stroke(1f);
                Draw.color(Color.white, 0.35f * parentAlpha);
                Lines.rect(bx, by, bw, bh);
            }
            Draw.reset();
            clipEnd();

            // 6.5) 视口外框、四角标尺与角标 HUD（贴齐固定视口，不随缩放平移跑偏）
            if (!clipBegin(x, y, width, height)) return;
            Lines.stroke(1.2f);
            Color borderCol = designatingLoicId >= 0 ? COL_CRIMSON : (pickingLaunchTarget ? COL_OK : COL_CYAN);
            Draw.color(borderCol, 0.65f * parentAlpha);
            Lines.rect(viewX, viewY, viewW, viewH);
            SatelliteUiTheme.drawCornerTicks(viewX, viewY, viewW, viewH, Scl.scl(9f), parentAlpha);

            // 7) 雷达角标 HUD（发射选点提示 / LOIC 标定提示 / 发射预览角标 / 实时落点坐标 / 悬停轨迹时间轴读数）
            if (pickingLaunchTarget) {
                drawRadarHudChip(Core.bundle.get("block.silicon-satellite-console.ui.radar.pickTarget"),
                        viewX + Scl.scl(6f), viewY + viewH - Scl.scl(6f), COL_OK, true);
            } else if (designatingLoicId >= 0) {
                drawRadarHudChip(Core.bundle.get("block.silicon-satellite-console.ui.radar.designate"),
                        viewX + Scl.scl(6f), viewY + viewH - Scl.scl(6f), COL_CRIMSON, true);
            } else if (drewLaunchPreview) {
                int planOrbit = console.selectedOrbit;
                boolean allowed = SatelliteConsole.orbitAllowed(console.boundType(), planOrbit);
                String tag = Core.bundle.format("block.silicon-satellite-console.ui.radar.launchPreview",
                        SatelliteConsole.orbitKeyShort(planOrbit));
                drawRadarHudChip(tag, viewX + Scl.scl(6f), viewY + viewH - Scl.scl(6f),
                        allowed ? COL_OK : COL_CRIMSON, true);
            }
            if (pickingLaunchTarget && pickPreviewValid) {
                String[] cLabels = {"↗ NE", "↘ SE", "↖ NW", "↙ SW"};
                String corrTag = console.selectedOrbit == SatelliteConsole.ORBIT_GEO
                        ? "GEO"
                        : cLabels[SatelliteManager.clampCorridor(console.planCorridor)];
                String zoomTag = radarZoom > 1.01f
                        ? String.format(Locale.ROOT, " · %.1f×", radarZoom) : "";
                String text = Core.bundle.format("block.silicon-satellite-console.ui.radar.pickCoord",
                        pickPreviewTx, pickPreviewTy, corrTag + zoomTag);
                drawRadarHudChip(text, viewX + Scl.scl(6f), viewY + Scl.scl(6f), COL_OK, false);
            } else if (scrubHit.hit) {
                int sec = Math.round(scrubHit.tSec);
                String sign = sec >= 0 ? "+" : "";
                int tx = (int) (scrubHit.x / 8f), ty = (int) (scrubHit.y / 8f);
                int presPct = (int) (scrubHit.presence * 100f);
                String text = Core.bundle.format("block.silicon-satellite-console.ui.radar.scrub",
                        sign + sec, tx, ty, presPct);
                Color chipCol = scrubHit.tSec >= 0f ? SatelliteTrajectory.FUTURE_COLOR : SatelliteTrajectory.PAST_COLOR;
                drawRadarHudChip(text, viewX + Scl.scl(6f), viewY + Scl.scl(6f), chipCol, false);
            } else if (radarZoom > 1.01f) {
                String zoomHint = Core.bundle.format("block.silicon-satellite-console.ui.radar.zoomChip",
                        String.format(Locale.ROOT, "%.1f", radarZoom));
                drawRadarHudChip(zoomHint, viewX + Scl.scl(6f), viewY + Scl.scl(6f), COL_CYAN, false);
            }

            Draw.reset();
            clipEnd();
        }

        /** 绘制所有已下达的 LOIC 手动优先打击标定（地面 14 格区 / 敌方低轨卫星点名） */
        private void drawLoicManualOrdersOnRadar(float worldW, float worldH, float scale) {
            for (SatelliteManager.SatelliteRecord r : SatelliteManager.satellites(team)) {
                if (r.type != SatelliteLauncher.TYPE_ION) continue;
                LoicWeapon.State st = LoicWeapon.peekState(r.unitId);
                if (st == null || !st.hasManualOrder()) continue;
                Unit loic = Groups.unit.getByID(r.unitId);
                boolean isSel = r.unitId == selectedUnitId;
                float alpha = (isSel ? 0.92f : 0.62f) * parentAlpha;

                if (st.hasManualGround()) {
                    float tx = toRadarX(st.manualTargetX, worldW);
                    float ty = toRadarY(st.manualTargetY, worldH);
                    if (loic != null && loic.isValid()) {
                        drawRadarDashedLine(toRadarX(loic.x, worldW), toRadarY(loic.y, worldH),
                                tx, ty, COL_CRIMSON, alpha * 0.72f, 1.15f, Scl.scl(5f));
                    }
                    SatelliteTrajectory.drawDashedCircle(tx, ty, LoicWeapon.MANUAL_ZONE_RADIUS * scale,
                            COL_CRIMSON, alpha * 0.75f, isSel ? 1.35f : 1.0f, 20);
                    float pulse = 1f + 0.14f * Mathf.sin(Time.time * 0.14f);
                    float cr = Scl.scl(6f) * pulse;
                    Lines.stroke(isSel ? 1.5f : 1.1f);
                    Draw.color(COL_CRIMSON, alpha);
                    Lines.circle(tx, ty, cr);
                    Lines.line(tx - cr * 1.25f, ty, tx + cr * 1.25f, ty);
                    Lines.line(tx, ty - cr * 1.25f, tx, ty + cr * 1.25f);
                    Fill.circle(tx, ty, Scl.scl(1.8f));
                } else if (st.hasManualUnit()) {
                    Unit tu = Groups.unit.getByID(st.manualTargetUnitId);
                    if (tu == null || !tu.isValid()) continue;
                    // 严格迷雾校验：敌星仅在被定位器上报时才显示锁定连线
                    if (tu.team != team && !hostileBuf.contains(tu)) continue;
                    float tx = toRadarX(tu.x, worldW);
                    float ty = toRadarY(tu.y, worldH);
                    if (loic != null && loic.isValid()) {
                        drawRadarDashedLine(toRadarX(loic.x, worldW), toRadarY(loic.y, worldH),
                                tx, ty, COL_CRIMSON, alpha * 0.85f, 1.25f, Scl.scl(5f));
                    }
                    float pulse = 1f + 0.18f * Mathf.sin(Time.time * 0.18f);
                    Lines.stroke(1.6f);
                    Draw.color(COL_CRIMSON, alpha);
                    Lines.circle(tx, ty, Scl.scl(10.5f) * pulse);
                }
            }
        }

        /** 标定模式下绘制鼠标准星、14 格打击区或敌星吸附锁定预览 */
        private void drawDesignationPreview(float worldW, float worldH, float scale) {
            if (!hoverInside) return;
            float mx = x + hoverLocalX;
            float my = y + hoverLocalY;
            if (!isInsideView(mx, my)) return;

            Unit loic = Groups.unit.getByID(designatingLoicId);
            Unit snapSat = pickDesignatableSatellite(mx, my, worldW, worldH);
            if (snapSat != null) {
                float sx = toRadarX(snapSat.x, worldW), sy = toRadarY(snapSat.y, worldH);
                boolean ok = LoicWeapon.isLowOrbitSatellite(snapSat);
                Color col = ok ? COL_CRIMSON : COL_DIM;
                if (loic != null && loic.isValid()) {
                    drawRadarDashedLine(toRadarX(loic.x, worldW), toRadarY(loic.y, worldH),
                            sx, sy, col, 0.78f * parentAlpha, 1.2f, Scl.scl(5f));
                }
                Lines.stroke(1.6f);
                Draw.color(col, 0.95f * parentAlpha);
                Lines.circle(sx, sy, Scl.scl(11.5f));
                Lines.poly(sx, sy, 4, Scl.scl(14f), 0f);
                return;
            }

            if (loic != null && loic.isValid()) {
                drawRadarDashedLine(toRadarX(loic.x, worldW), toRadarY(loic.y, worldH),
                        mx, my, COL_CRIMSON, 0.65f * parentAlpha, 1.15f, Scl.scl(5f));
            }
            SatelliteTrajectory.drawDashedCircle(mx, my, LoicWeapon.MANUAL_ZONE_RADIUS * scale,
                    COL_CRIMSON, 0.72f * parentAlpha, 1.25f, 22);
            Lines.stroke(1.3f);
            Draw.color(COL_CRIMSON, 0.92f * parentAlpha);
            float cr = Scl.scl(7.5f);
            Lines.line(mx - cr, my, mx + cr, my);
            Lines.line(mx, my - cr, mx, my + cr);
            Lines.circle(mx, my, Scl.scl(4.5f));
        }

        /** 用定位器观测速度短时外推 15 秒敌星航向矢量（不读取敌方轨道公式，严格不透视迷雾） */
        private void drawEnemyExtrapolation(Unit enemy, Vec2 velPxSec, float worldW, float worldH, boolean emphasized) {
            float dx = velPxSec.x * SatelliteIntel.EXTRAPOLATE_SECONDS;
            float dy = velPxSec.y * SatelliteIntel.EXTRAPOLATE_SECONDS;
            float tMax = SatelliteIntel.clipRayToRect(enemy.x, enemy.y, dx, dy, worldW, worldH);
            if (tMax <= 0.02f) return;

            float sx = toRadarX(enemy.x, worldW), sy = toRadarY(enemy.y, worldH);
            float ex = toRadarX(enemy.x + dx * tMax, worldW);
            float ey = toRadarY(enemy.y + dy * tMax, worldH);
            Color vecCol = Tmp.c3.set(COL_CRIMSON).lerp(COL_AMBER, 0.35f);
            float alpha = (emphasized ? 0.92f : 0.68f) * parentAlpha;

            drawRadarDashedLine(sx, sy, ex, ey, vecCol, alpha, emphasized ? 1.55f : 1.2f, Scl.scl(4.5f));

            // +5s / +10s / +15s 时间刻度小点（方便目测拦截窗口）
            for (float sec = 5f; sec <= SatelliteIntel.EXTRAPOLATE_SECONDS + 0.01f; sec += 5f) {
                float frac = sec / SatelliteIntel.EXTRAPOLATE_SECONDS;
                if (frac > tMax) break;
                float px = toRadarX(enemy.x + dx * frac, worldW);
                float py = toRadarY(enemy.y + dy * frac, worldH);
                Draw.color(vecCol, alpha * 0.9f);
                Fill.circle(px, py, Scl.scl(emphasized ? 2.0f : 1.5f));
            }

            // 矢量末端方向箭头
            float ang = Angles.angle(0f, 0f, velPxSec.x, velPxSec.y);
            Draw.color(vecCol, alpha);
            SatelliteTrajectory.drawChevron(ex, ey, ang, Scl.scl(emphasized ? 4.8f : 3.8f), emphasized ? 1.5f : 1.2f);
        }

        /** 发射选点模式下绘制吸附格中心准星、实时解析走廊曲线、过顶偏移与覆盖/射程圈预览 */
        private void drawLaunchPickPreview(float worldW, float worldH, float scale) {
            if (!hoverInside) return;
            float mx = x + hoverLocalX;
            float my = y + hoverLocalY;
            if (!isInsideView(mx, my)) return;

            float rawWX = Mathf.clamp(((mx - mapX) / mapW) * worldW, 0f, worldW);
            float rawWY = Mathf.clamp(((my - mapY) / mapH) * worldH, 0f, worldH);
            int tx = Mathf.clamp(Math.round(rawWX / 8f), 0, Math.max(0, Vars.world.width() - 1));
            int ty = Mathf.clamp(Math.round(rawWY / 8f), 0, Math.max(0, Vars.world.height() - 1));
            float snapWX = Mathf.clamp(tx * 8f, 0f, worldW);
            float snapWY = Mathf.clamp(ty * 8f, 0f, worldH);
            pickPreviewValid = true;
            pickPreviewTx = tx;
            pickPreviewTy = ty;

            float sx = toRadarX(snapWX, worldW);
            float sy = toRadarY(snapWY, worldH);
            int planOrbit = console.selectedOrbit;
            boolean isLoic = console.boundType() == SatelliteLauncher.TYPE_ION;

            if (planOrbit != SatelliteConsole.ORBIT_GEO) {
                float inset = SatelliteManager.scanInset(planOrbit);
                float reqLead = SatelliteManager.plannedLeadSec(
                        planOrbit, console.planTimingMode, console.planDelaySec, worldW, worldH);
                SatelliteManager.solveCorridor(planOrbit, snapWX, snapWY, console.planCorridor,
                        worldW, worldH, inset, reqLead, tmpPickSol);
                float duPerSec = 60f / SatelliteManager.orbitPeriod(planOrbit);
                float previewDur = Math.max(SatelliteTrajectory.PREVIEW_SECONDS, tmpPickSol.leadSec + 18f);

                // 光标实时解析走廊曲线（高亮翠绿虚线）
                drawRadarSegment(planOrbit, tmpPickSol.uLaunch, tmpPickSol.waveOffset, tmpPickSol.orbitDir,
                        0f, previewDur, duPerSec, worldW, worldH, inset, COL_OK, 0.85f, true, false);

                float uHit = tmpPickSol.uLaunch + tmpPickSol.orbitDir * tmpPickSol.leadSec * duPerSec;
                float passWX = SatelliteManager.scanXAt(planOrbit, uHit, tmpPickSol.waveOffset, worldW, inset);
                float passWY = SatelliteManager.scanYAt(planOrbit, uHit, tmpPickSol.waveOffset, worldH, inset);
                float px = toRadarX(passWX, worldW);
                float py = toRadarY(passWY, worldH);

                if (showCoverage) {
                    float radiusPx = isLoic
                            ? SatelliteUnits.ION_RANGE_TILES * 8f * scale
                            : SatelliteManager.coverageRadius(planOrbit) * scale;
                    SatelliteTrajectory.drawDashedCircle(px, py, radiusPx, isLoic ? COL_CRIMSON : COL_OK,
                            0.52f * parentAlpha, 1.2f, 28);
                }

                // 若靠近边界触发包络钳制，标出实际过顶星下点偏移
                if (Mathf.dst2(passWX, passWY, snapWX, snapWY) > 12f * 12f) {
                    drawRadarDashedLine(px, py, sx, sy, COL_AMBER, 0.78f * parentAlpha, 1.15f, Scl.scl(4f));
                    Lines.stroke(1.2f);
                    Draw.color(COL_AMBER, 0.90f * parentAlpha);
                    Lines.poly(px, py, 4, Scl.scl(4.2f), 45f);
                }
            }

            Lines.stroke(1.4f);
            Draw.color(COL_OK, 0.95f * parentAlpha);
            float cr = Scl.scl(8f);
            Lines.line(sx - cr, sy, sx + cr, sy);
            Lines.line(sx, sy - cr, sx, sy + cr);
            Lines.circle(sx, sy, Scl.scl(4.5f));
            Draw.color(Color.white, 0.92f * parentAlpha);
            Fill.circle(sx, sy, Scl.scl(1.5f));
        }

        /** 叠加同队其他已武装排程控制台的预告走廊与目标准星（琥珀虚线，便于多台协同 TOT 齐射） */
        private void drawOtherScheduledPreviews(float worldW, float worldH) {
            Seq<SatelliteConsole.SatelliteConsoleBuild> consoles = SatelliteConsole.allConsoles(team);
            for (int i = 0; i < consoles.size; i++) {
                SatelliteConsole.SatelliteConsoleBuild other = consoles.get(i);
                if (other == console || !other.scheduleActive || !other.planHasTarget) continue;
                int orb = other.scheduleOrbit;
                float tx = toRadarX(other.planTargetX, worldW);
                float ty = toRadarY(other.planTargetY, worldH);
                if (orb != SatelliteConsole.ORBIT_GEO) {
                    float inset = SatelliteManager.scanInset(orb);
                    float lead = other.scheduleLeadSec > 0f ? other.scheduleLeadSec : SatelliteManager.standardLeadSec(orb);
                    SatelliteManager.solveCorridor(orb, other.planTargetX, other.planTargetY, other.planCorridor,
                            worldW, worldH, inset, lead, tmpOtherSol);
                    float duPerSec = 60f / SatelliteManager.orbitPeriod(orb);
                    drawRadarSegment(orb, tmpOtherSol.uLaunch, tmpOtherSol.waveOffset, tmpOtherSol.orbitDir,
                            0f, Math.max(lead + 15f, 35f), duPerSec, worldW, worldH, inset,
                            COL_AMBER, 0.48f, true, false);
                }
                Lines.stroke(1.2f);
                Draw.color(COL_AMBER, 0.80f * parentAlpha);
                Lines.poly(tx, ty, 4, Scl.scl(5.5f), 0f);
            }
        }

        /** 发射页签下，在雷达上实时预览当前所选发射轨道（含自定义目标点/4 走廊/GEO 定点）的入轨点、前瞻轨线与足迹圈 */
        private boolean drawPlannedLaunchPreview(float worldW, float worldH, float scale) {
            int planOrbit = console.selectedOrbit;
            int planType = console.boundType();
            boolean allowed = SatelliteConsole.orbitAllowed(planType, planOrbit);
            boolean isLoic = planType == SatelliteLauncher.TYPE_ION;
            Color planCol = allowed ? SatelliteTrajectory.LAUNCH_PREVIEW_COLOR : COL_CRIMSON;

            SatelliteLauncher.SatelliteLauncherBuild hub = console.boundHub();
            float refX = hub != null ? hub.x : console.x;
            float refY = hub != null ? hub.y : console.y;
            float inset = SatelliteManager.scanInset(planOrbit);

            float u0;
            float waveOffset = 0f;
            int orbitDir = 1;
            float insWX, insWY;
            float previewDur = SatelliteTrajectory.PREVIEW_SECONDS;

            if (console.planHasTarget) {
                float reqLead = SatelliteManager.plannedLeadSec(
                        planOrbit, console.planTimingMode, console.planDelaySec, worldW, worldH);
                SatelliteManager.solveCorridor(planOrbit, console.planTargetX, console.planTargetY,
                        console.planCorridor, worldW, worldH, inset, reqLead, tmpLaunchSol);
                u0 = tmpLaunchSol.uLaunch;
                waveOffset = tmpLaunchSol.waveOffset;
                orbitDir = tmpLaunchSol.orbitDir;
                previewDur = Math.max(SatelliteTrajectory.PREVIEW_SECONDS, tmpLaunchSol.leadSec + 18f);
                if (planOrbit == SatelliteConsole.ORBIT_GEO) {
                    insWX = tmpLaunchSol.geoX;
                    insWY = tmpLaunchSol.geoY;
                } else {
                    insWX = SatelliteManager.scanXAt(planOrbit, u0, waveOffset, worldW, inset);
                    insWY = SatelliteManager.scanYAt(planOrbit, u0, waveOffset, worldH, inset);
                }
            } else {
                u0 = SatelliteManager.initialLaunchPhase(planOrbit, refX, refY, worldW, worldH, inset);
                if (planOrbit == SatelliteConsole.ORBIT_GEO) {
                    insWX = SatelliteManager.geoX(u0, worldW, worldH);
                    insWY = SatelliteManager.geoY(u0, worldW, worldH);
                } else {
                    insWX = SatelliteManager.scanXAt(planOrbit, u0, worldW, inset);
                    insWY = SatelliteManager.scanYAt(planOrbit, u0, worldH, inset);
                }
            }

            float rx0 = toRadarX(refX, worldW), ry0 = toRadarY(refY, worldH);
            float ix = toRadarX(insWX, worldW), iy = toRadarY(insWY, worldH);

            // 发射中枢/控制台 -> 入轨点的虚线上升向量
            drawRadarDashedLine(rx0, ry0, ix, iy, planCol, 0.55f * parentAlpha, Scl.scl(1.1f), Scl.scl(5f));

            if (planOrbit == SatelliteConsole.ORBIT_GEO) {
                // GEO 定点：脉冲准星 + 全图覆盖虚框
                if (showCoverage) {
                    Lines.stroke(1.2f);
                    Draw.color(planCol, 0.35f * parentAlpha);
                    Lines.rect(mapX + 2f, mapY + 2f, mapW - 4f, mapH - 4f);
                }
                float pulse = 1f + 0.16f * Mathf.sin(Time.time * 0.10f);
                Lines.stroke(1.5f);
                Draw.color(planCol, 0.88f * parentAlpha);
                Lines.circle(ix, iy, Scl.scl(7.5f) * pulse);
                Lines.poly(ix, iy, 4, Scl.scl(4.5f), 45f);
            } else {
                // 移动轨道：虚线前瞻轨线 + 方向箭头 + 目标/入轨覆盖圈
                float duPerSec = 60f / SatelliteManager.orbitPeriod(planOrbit);
                drawRadarSegment(planOrbit, u0, waveOffset, orbitDir, 0f, previewDur, duPerSec,
                        worldW, worldH, inset, planCol, 0.72f, true, true);

                // 入轨 15s / 35s 处画方向箭头
                for (float t = 15f; t <= Math.min(40f, previewDur - 5f); t += 20f) {
                    float u = u0 + orbitDir * t * duPerSec;
                    float wx = SatelliteManager.scanXAt(planOrbit, u, waveOffset, worldW, inset);
                    float wy = SatelliteManager.scanYAt(planOrbit, u, waveOffset, worldH, inset);
                    float pres = SatelliteManager.presence(planOrbit, u);
                    float ang = OrbitSatelliteController.tangentAngle(planOrbit, u, waveOffset, orbitDir, worldW, worldH, inset);
                    Draw.color(planCol, (0.30f + 0.70f * pres) * 0.85f * parentAlpha);
                    SatelliteTrajectory.drawChevron(toRadarX(wx, worldW), toRadarY(wy, worldH),
                            ang, Scl.scl(4.2f), 1.3f);
                }

                float footX = console.planHasTarget ? toRadarX(console.planTargetX, worldW) : ix;
                float footY = console.planHasTarget ? toRadarY(console.planTargetY, worldH) : iy;
                if (showCoverage) {
                    float radiusPx = isLoic
                            ? SatelliteUnits.ION_RANGE_TILES * 8f * scale
                            : SatelliteManager.coverageRadius(planOrbit) * scale;
                    Color footCol = isLoic ? COL_CRIMSON : planCol;
                    SatelliteTrajectory.drawDashedCircle(footX, footY, radiusPx, footCol,
                            0.42f * parentAlpha, 1.15f, 28);
                }

                float pulse = 1f + 0.16f * Mathf.sin(Time.time * 0.11f);
                Lines.stroke(1.5f);
                Draw.color(planCol, 0.92f * parentAlpha);
                Lines.poly(ix, iy, 4, Scl.scl(6.5f) * pulse, 45f);
                Fill.circle(ix, iy, Scl.scl(2.2f));

                // 自定义目标点十字准星
                if (console.planHasTarget) {
                    float cr = Scl.scl(6.5f) * pulse;
                    Lines.stroke(1.4f);
                    Draw.color(COL_OK, 0.95f * parentAlpha);
                    Lines.circle(footX, footY, cr);
                    Lines.line(footX - cr * 1.2f, footY, footX + cr * 1.2f, footY);
                    Lines.line(footX, footY - cr * 1.2f, footX, footY + cr * 1.2f);
                }
            }
            return true;
        }

        /** 鼠标悬停在选中卫星的轨道线上时，实时计算最近点并绘制幽灵星位与预测覆盖/打击圈 */
        private void updateAndDrawTrackScrub(SatelliteManager.SatelliteRecord selectedRec,
                                             float worldW, float worldH, float scale) {
            scrubHit.clear();
            if (!hoverInside || !showTracks || selectedRec == null
                    || selectedRec.orbit == SatelliteConsole.ORBIT_GEO || scale <= 0f) {
                return;
            }
            float mx = x + hoverLocalX;
            float my = y + hoverLocalY;
            if (!isInsideView(mx, my)) return;

            float qwx = ((mx - mapX) / mapW) * worldW;
            float qwy = ((my - mapY) / mapH) * worldH;
            float duPerSec = 60f / SatelliteManager.orbitPeriod(selectedRec.orbit);
            float inset = SatelliteManager.scanInset(selectedRec.orbit);
            float maxWorldDst = Scl.scl(15f) / scale;

            if (!SatelliteTrajectory.nearestPointOnTrack(selectedRec.orbit, SatelliteManager.scanU(selectedRec),
                    selectedRec.waveOffset, selectedRec.orbitDir,
                    -SatelliteTrajectory.PREVIEW_SECONDS, SatelliteTrajectory.PREVIEW_SECONDS,
                    duPerSec, worldW, worldH, inset, qwx, qwy, maxWorldDst, scrubHit)) {
                return;
            }

            float gx = toRadarX(scrubHit.x, worldW);
            float gy = toRadarY(scrubHit.y, worldH);
            boolean isLoic = selectedRec.type == SatelliteLauncher.TYPE_ION;
            Color col = scrubHit.tSec >= 0f ? SatelliteTrajectory.FUTURE_COLOR : SatelliteTrajectory.PAST_COLOR;

            // 预测覆盖圈 / LOIC 打击圈（虚线）
            if (showCoverage) {
                if (isLoic) {
                    float rr = SatelliteUnits.ION_RANGE_TILES * 8f * scale;
                    SatelliteTrajectory.drawDashedCircle(gx, gy, rr, COL_CRIMSON,
                            0.65f * parentAlpha, 1.3f, 30);
                } else {
                    float rr = SatelliteManager.coverageRadius(selectedRec) * scale;
                    Color sigCol = (selectedRec.code == null || selectedRec.code.isEmpty())
                            ? COL_CYAN : SignalOverlay.signalColor(selectedRec.code, -1f);
                    SatelliteTrajectory.drawDashedCircle(gx, gy, rr, sigCol,
                            (0.25f + 0.45f * scrubHit.presence) * parentAlpha, 1.25f, 30);
                }
            }

            // 幽灵星位：细十字 + 切线箭头 + 白芯
            Lines.stroke(1.1f);
            Draw.color(col, 0.72f * parentAlpha);
            float cr = Scl.scl(8f);
            Lines.line(gx - cr, gy, gx + cr, gy);
            Lines.line(gx, gy - cr, gx, gy + cr);
            Draw.color(Color.white, 0.95f * parentAlpha);
            SatelliteTrajectory.drawChevron(gx, gy, scrubHit.angle, Scl.scl(5.2f), 1.5f);
            Draw.color(col, 0.95f * parentAlpha);
            Fill.circle(gx, gy, Scl.scl(2.4f));
        }

        private void drawGroundLayer(float worldW, float worldH, float scale) {
            // 信号源小点
            for (SignalSource.SignalSourceBuild sb : SignalSource.allSources(team)) {
                float rx = toRadarX(sb.x, worldW), ry = toRadarY(sb.y, worldH);
                Color c = sb.signal == null ? COL_DIM : SignalOverlay.signalColor(sb.signal.name, -1f);
                Draw.color(c, 0.7f * parentAlpha);
                Fill.circle(rx, ry, Scl.scl(2.2f));
            }
            // 定位器及其实际有效探测圈（受干扰时缩圈并变琥珀/绯红）
            for (SatelliteLocator.SatelliteLocatorBuild lb : locatorBuf) {
                float rx = toRadarX(lb.x, worldW), ry = toRadarY(lb.y, worldH);
                boolean on = lb.enabled && lb.reporting && lb.selectedSignal != null && !lb.selectedSignal.isEmpty();
                boolean degraded = lb.jammedBlind || lb.effectiveRangeTiles < SatelliteLocator.DETECT_RANGE_TILES - 0.5f;
                Color lc = lb.jammedBlind ? COL_CRIMSON : (degraded ? COL_AMBER : COL_CYAN);
                float locR = (lb.jammedBlind ? 8f : lb.effectiveRangeTiles) * 8f * scale;
                Lines.stroke(1f);
                Draw.color(lc, (on ? 0.22f : 0.07f) * parentAlpha);
                Lines.circle(rx, ry, locR);
                Draw.color(lc, (on ? 0.85f : 0.35f) * parentAlpha);
                Fill.rect(rx, ry, Scl.scl(4f), Scl.scl(4f));
            }
            // 反卫星拦截塔 + 当前锁定连线
            for (AsatInterceptor.AsatInterceptorBuild ab : asatBuf) {
                float rx = toRadarX(ab.x, worldW), ry = toRadarY(ab.y, worldH);
                float ar = ab.range() * scale;
                Lines.stroke(1f);
                Draw.color(COL_AMBER, 0.14f * parentAlpha);
                Lines.circle(rx, ry, ar);
                Draw.color(COL_AMBER, 0.9f * parentAlpha);
                Fill.poly(rx, ry, 3, Scl.scl(3.5f), 90f);
                if (ab.target instanceof Unit tu && tu.isValid()) {
                    float tx = toRadarX(tu.x, worldW), ty = toRadarY(tu.y, worldH);
                    Lines.stroke(1.2f);
                    Draw.color(COL_CRIMSON, 0.75f * parentAlpha);
                    Lines.line(rx, ry, tx, ty);
                }
            }
            // 绑定发射中枢（琥珀方框）
            SatelliteLauncher.SatelliteLauncherBuild hub = console.boundHub();
            if (hub != null) {
                float hx = toRadarX(hub.x, worldW), hy = toRadarY(hub.y, worldH);
                Draw.color(COL_AMBER, parentAlpha);
                Lines.stroke(1.5f);
                Lines.rect(hx - Scl.scl(4.5f), hy - Scl.scl(4.5f), Scl.scl(9f), Scl.scl(9f));
            }
            // 当前控制台自身（青色菱形）
            float cx = toRadarX(console.x, worldW), cy = toRadarY(console.y, worldH);
            Draw.color(COL_OK, parentAlpha);
            Lines.stroke(1.5f);
            Lines.poly(cx, cy, 4, Scl.scl(5.5f), 0f);
        }

        private void drawRadarTrack(SatelliteManager.SatelliteRecord r, float worldW, float worldH,
                                    float alphaMul, boolean full, boolean emphasized) {
            if (r.orbit == SatelliteConsole.ORBIT_GEO) return;
            float duPerSec = 60f / SatelliteManager.orbitPeriod(r.orbit);
            float inset = SatelliteManager.scanInset(r.orbit);
            float u0 = SatelliteManager.scanU(r);
            float waveOffset = r.waveOffset;
            int orbitDir = r.orbitDir;
            Color futCol = r.type == SatelliteLauncher.TYPE_ION
                    ? Tmp.c3.set(SatelliteTrajectory.FUTURE_COLOR).lerp(COL_CRIMSON, 0.30f)
                    : SatelliteTrajectory.FUTURE_COLOR;

            if (full) {
                // 过去段：虚线冷蓝 + 时间衰减
                drawRadarSegment(r.orbit, u0, waveOffset, orbitDir, -SatelliteTrajectory.PREVIEW_SECONDS, 0f, duPerSec,
                        worldW, worldH, inset, SatelliteTrajectory.PAST_COLOR, 0.55f * alphaMul, true, false);
                // 未来段：实线暖色 + 时间衰减 + 边缘穿越点
                drawRadarSegment(r.orbit, u0, waveOffset, orbitDir, 0f, SatelliteTrajectory.PREVIEW_SECONDS, duPerSec,
                        worldW, worldH, inset, futCol, 0.94f * alphaMul, false, emphasized);

                // 方向箭头（每 15s）与流动脉冲光点（仅选中或钉选时绘制）
                if (emphasized) {
                    for (float t = 15f; t <= 45.1f; t += 15f) {
                        float u = u0 + orbitDir * t * duPerSec;
                        float wx = SatelliteManager.scanXAt(r.orbit, u, waveOffset, worldW, inset);
                        float wy = SatelliteManager.scanYAt(r.orbit, u, waveOffset, worldH, inset);
                        float pres = SatelliteManager.presence(r.orbit, u);
                        float taper = SatelliteTrajectory.horizonAlpha(t, SatelliteTrajectory.PREVIEW_SECONDS);
                        float ang = OrbitSatelliteController.tangentAngle(r.orbit, u, waveOffset, orbitDir, worldW, worldH, inset);
                        Draw.color(futCol, (0.28f + 0.72f * pres) * Math.max(0.5f, taper) * alphaMul * parentAlpha);
                        SatelliteTrajectory.drawChevron(toRadarX(wx, worldW), toRadarY(wy, worldH),
                                ang, Scl.scl(4.0f), 1.3f);
                    }
                    // 流动方向脉冲点（每 2.5 秒一轮）
                    float p = (Time.time / 150f) % 1f;
                    float tPulse = p * SatelliteTrajectory.PREVIEW_SECONDS;
                    float uPulse = u0 + orbitDir * tPulse * duPerSec;
                    float px = toRadarX(SatelliteManager.scanXAt(r.orbit, uPulse, waveOffset, worldW, inset), worldW);
                    float py = toRadarY(SatelliteManager.scanYAt(r.orbit, uPulse, waveOffset, worldH, inset), worldH);
                    float env = Mathf.sin(p * Mathf.pi) * (0.25f + 0.75f * SatelliteManager.presence(r.orbit, uPulse));
                    Draw.color(Color.white, env * 0.92f * parentAlpha);
                    Fill.circle(px, py, Scl.scl(2.1f));
                }
            } else {
                drawRadarSegment(r.orbit, u0, waveOffset, orbitDir, 0f, 22f, duPerSec,
                        worldW, worldH, inset, futCol, 0.85f * alphaMul, false, false);
            }
        }

        private void drawRadarSegment(int orbit, float u0, float waveOffset, int orbitDir,
                                      float fromSec, float toSec,
                                      float duPerSec, float worldW, float worldH, float inset,
                                      Color col, float alpha, boolean dashed, boolean drawPortals) {
            float maxWindow = Math.max(Math.abs(fromSec), Math.abs(toSec));
            SatelliteTrajectory.WrapConsumer portalCb = drawPortals ? (ex, ey, nx, ny, tCross, wrapX) -> {
                float rEx = toRadarX(ex, worldW), rEy = toRadarY(ey, worldH);
                float rNx = toRadarX(nx, worldW), rNy = toRadarY(ny, worldH);
                Draw.color(col, 0.9f * parentAlpha);
                Fill.circle(rEx, rEy, Scl.scl(2.2f));
                Draw.color(Color.white, 0.92f * parentAlpha);
                Fill.circle(rNx, rNy, Scl.scl(2.2f));
            } : null;

            Lines.stroke(dashed ? 1.15f : 1.55f);
            SatelliteTrajectory.sampleTrack(orbit, u0, waveOffset, orbitDir, fromSec, toSec,
                    SatelliteTrajectory.RADAR_SAMPLE_STEP, duPerSec, worldW, worldH, inset,
                    (x1, y1, x2, y2, tMid, uMid, pres, idx) -> {
                        if (dashed && (idx & 1) == 1) return;
                        float visFade = 0.22f + 0.78f * pres;
                        float taper = SatelliteTrajectory.horizonAlpha(tMid, maxWindow);
                        float a = alpha * visFade * taper * parentAlpha;
                        if (a < 0.03f) return;
                        Draw.color(col, a);
                        Lines.line(toRadarX(x1, worldW), toRadarY(y1, worldH),
                                toRadarX(x2, worldW), toRadarY(y2, worldH));
                    }, portalCb);
        }

        private void drawRadarDashedLine(float x1, float y1, float x2, float y2,
                                         Color col, float alpha, float stroke, float dashLen) {
            float dist = Mathf.dst(x1, y1, x2, y2);
            if (dist < 2f || dashLen <= 0f) return;
            int segs = Math.max(2, (int) (dist / dashLen));
            Lines.stroke(stroke);
            Draw.color(col, alpha);
            for (int i = 0; i < segs; i += 2) {
                float f0 = i / (float) segs;
                float f1 = Math.min(1f, (i + 1) / (float) segs);
                Lines.line(Mathf.lerp(x1, x2, f0), Mathf.lerp(y1, y2, f0),
                        Mathf.lerp(x1, x2, f1), Mathf.lerp(y1, y2, f1));
            }
        }

        /** 雷达内角紧凑信息条（topAnchor=true 贴顶，false 贴底） */
        private void drawRadarHudChip(String text, float leftX, float anchorY, Color col, boolean topAnchor) {
            if (text == null || text.isEmpty() || Fonts.outline == null) return;
            Color prevColor = Tmp.c2.set(Fonts.outline.getColor());
            float prevSX = Fonts.outline.getData().scaleX;
            float prevSY = Fonts.outline.getData().scaleY;
            try {
                float fontScale = 0.72f * prevSX;
                Fonts.outline.getData().setScale(fontScale, 0.72f * prevSY);
                hudLayout.setText(Fonts.outline, text);
                float padX = Scl.scl(5f), padY = Scl.scl(3f);
                float bw = hudLayout.width + padX * 2f;
                float bh = hudLayout.height + padY * 2f;
                float bx = leftX;
                float by = topAnchor ? (anchorY - bh) : anchorY;

                Draw.color(0.03f, 0.06f, 0.10f, 0.80f * parentAlpha);
                Fill.crect(bx, by, bw, bh);
                Draw.color(col, 0.65f * parentAlpha);
                Lines.stroke(1f);
                Lines.rect(bx, by, bw, bh);

                Fonts.outline.setColor(col.r, col.g, col.b, 0.96f * parentAlpha);
                Fonts.outline.draw(text, bx + padX, by + bh - padY, Align.left);
            } finally {
                Fonts.outline.setColor(prevColor);
                Fonts.outline.getData().setScale(prevSX, prevSY);
            }
        }
    }
}
