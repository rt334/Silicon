package silicon.ui;

import arc.Core;
import arc.graphics.Color;
import arc.graphics.Texture;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.TextureRegion;
import arc.input.KeyCode;
import arc.math.Mathf;
import arc.math.geom.Rect;
import arc.math.geom.Vec2;
import arc.scene.Element;
import arc.scene.event.InputEvent;
import arc.scene.event.InputListener;
import arc.scene.event.Touchable;
import arc.scene.style.Drawable;
import arc.scene.style.TextureRegionDrawable;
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
import mindustry.input.DesktopInput;
import mindustry.type.ItemStack;
import mindustry.ui.Bar;
import mindustry.ui.Styles;
import mindustry.ui.dialogs.BaseDialog;
import silicon.content.SatelliteUnits;
import silicon.util.LoicWeapon;
import silicon.util.SatelliteIntel;
import silicon.util.SatelliteManager;
import silicon.util.SatelliteTrajectory;
import silicon.util.SignalOverlay;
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

    // —— 轨道任务控制终端配色 ——
    private static final Color BG_DECK = Color.valueOf("0c131c");
    private static final Color BG_CARD = Color.valueOf("131d29");
    private static final Color BG_CARD_ALT = Color.valueOf("182536");
    private static final Color BG_HEADER = Color.valueOf("101a26");
    private static final Color BG_RADAR = Color.valueOf("070d14");
    private static final Color COL_CYAN = Color.valueOf("6fd8ff");
    private static final Color COL_AMBER = Color.valueOf("ffb35c");
    private static final Color COL_CRIMSON = Color.valueOf("ff5a4a");
    private static final Color COL_OK = Color.valueOf("66e38f");
    private static final Color COL_DIM = Color.valueOf("7c8ea3");
    private static final Color COL_GRID = Color.valueOf("21384f");
    private static final Color COL_MAP_TINT = Color.valueOf("3f617c");

    // 懒加载 Drawable：不得在静态初始化期访问 Tex.whiteui（无头探针/服务端环境 Tex 未加载）
    private static Drawable bgDeck, bgCard, bgCardAlt, bgHeader, bgRadar, bgAccentCyan, bgAccentCrimson;

    private static void ensureSkins() {
        if (bgDeck != null) return;
        TextureRegionDrawable white = (TextureRegionDrawable) Tex.whiteui;
        bgDeck = white.tint(BG_DECK);
        bgCard = white.tint(BG_CARD);
        bgCardAlt = white.tint(BG_CARD_ALT);
        bgHeader = white.tint(BG_HEADER);
        bgRadar = white.tint(BG_RADAR);
        bgAccentCyan = white.tint(COL_CYAN.cpy().a(0.18f));
        bgAccentCrimson = white.tint(COL_CRIMSON.cpy().a(0.18f));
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

    /** 雷达图层开关 */
    private boolean showCoverage = true;
    private boolean showTracks = true;
    private boolean showGround = true;
    private boolean showHostiles = true;

    /** 发射页控件引用（供绑定状态刷新时更新灰化） */
    private final TextButton[] orbitBtns = new TextButton[SatelliteConsole.ORBIT_COUNT];
    private Table srcGridTable;
    private TextField srcSearchField;
    private String lastSrcSignature = "";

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

        // 周期刷新绑定状态与防空快照；若控制台在打开期间被摧毁，自动关闭窗口
        update(() -> {
            if (console.dead() || !console.isValid() || Vars.state == null || Vars.state.isMenu()) {
                hide();
                return;
            }
            if (++refreshTick >= 15) {
                refreshTick = 0;
                console.refreshBinding();
                updateOrbitButtons();
                refreshDefenseCache();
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
        locatorBuf.clear();
        asatBuf.clear();
        for (Building b : Groups.build) {
            if (b.team != team) continue;
            if (b instanceof SatelliteLocator.SatelliteLocatorBuild lb) {
                locatorBuf.add(lb);
            } else if (b instanceof AsatInterceptor.AsatInterceptorBuild ab) {
                asatBuf.add(ab);
            }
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
            left.label(() -> console.enabled ? "[#66e38f]●[]" : "[#ff5a4a]●[]").padRight(6f);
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

        // 若有钉选轨迹，提供一键清空按钮
        TextButton clearPinsBtn = bar.button(
                Core.bundle.get("block.silicon-satellite-console.ui.clearPins"),
                Styles.cleart, SatelliteTrajectory::clearPins).size(120f, 36f).padRight(6f).get();
        clearPinsBtn.update(() -> clearPinsBtn.setDisabled(SatelliteTrajectory.pinnedCount() == 0));

        bar.button(Core.bundle.get("block.silicon-satellite-console.close"), Icon.cancel, Styles.defaultt, this::hide)
                .size(120f, 38f);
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

        // 雷达栏标题
        col.table(hdr -> {
            hdr.left();
            hdr.add(Core.bundle.get("block.silicon-satellite-console.ui.radar.title"))
                    .color(COL_CYAN).left().growX();
            hdr.label(() -> {
                if (Vars.world == null) return "";
                return Vars.world.width() + "×" + Vars.world.height();
            }).color(COL_DIM).right();
        }).growX().padBottom(4f).row();

        // 雷达视口大小：预留下方图层条与遥测卡的高度
        float radarSize = Math.min(width - 16f, Math.max(200f, height - 250f));
        col.table(frame -> {
            frame.setBackground(bgRadar);
            frame.add(new OrbitalRadarView()).size(radarSize, radarSize);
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
            trackBtn.update(() -> trackBtn.setDisabled(selectedUnit() == null));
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
        }).growX().padTop(6f);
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
            boolean muted = r != null && r.code != null && !r.code.isEmpty()
                    && !SignalChannel.hasLiveSource(team, r.code);
            String tag = (r != null && r.type == SatelliteLauncher.TYPE_ION) ? "[#ffb35c]" : "[#6fd8ff]";
            return tag + typeName + " · " + orbitStr + "[]  [white]" + codeStr + "[] [#7c8ea3]" + chStr + "[]"
                    + (muted ? " [#ff5a4a]" + Core.bundle.get("block.silicon-satellite-console.roster.state.muted") + "[]" : "");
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
            }
            return base;
        } else {
            SatelliteIntel.collectCodesForUnit(team, u, Time.time, codeBuf);
            String codes = codeBuf.isEmpty() ? "-" : codeBuf.toString(", ");
            return Core.bundle.format("block.silicon-satellite-console.ui.telemetry.hostileDetail", tx, ty, hp, codes);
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
                    console.selectedSignal = null;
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
                    .color(COL_DIM).left().wrap().growX().get();
            specLbl.setFontScale(0.84f);

            updateOrbitButtons();
        }).row();

        // —— 区块 4：发射前自检清单 + 发射按钮 ——
        root.table(bgCardAlt, goBox -> {
            goBox.margin(8f);
            goBox.top().left();

            goBox.label(() -> Core.bundle.get("block.silicon-satellite-console.ui.checklist.title"))
                    .color(COL_CYAN).left().padBottom(4f).row();

            goBox.label(() -> formatChecklistLine()).left().wrap().growX().padBottom(8f).row();

            TextButton launchBtn = new TextButton(
                    Core.bundle.get("block.silicon-satellite-console.launch"), Styles.defaultt);
            launchBtn.clicked(console::launch);
            launchBtn.update(() -> {
                boolean ready = isAllSystemsGo();
                launchBtn.setText(ready
                        ? "[#66e38f]▶ " + Core.bundle.get("block.silicon-satellite-console.ui.launch.go") + "[]"
                        : Core.bundle.get("block.silicon-satellite-console.launch"));
            });
            goBox.add(launchBtn).height(48f).growX();
        }).row();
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
        if (!console.enabled) return false;
        if (console.bindingKey() != null) return false;
        SatelliteLauncher.SatelliteLauncherBuild h = console.boundHub();
        if (h == null || !h.produced) return false;
        if (!SatelliteConsole.orbitAllowed(h.lockedType, console.selectedOrbit)) return false;
        int need = SatelliteConsole.fuelFor(console.selectedOrbit);
        return h.liquids.get(Liquids.oil) >= need && h.battery >= SatelliteLauncher.LAUNCH_POWER;
    }

    private String formatChecklistLine() {
        SatelliteLauncher.SatelliteLauncherBuild h = console.boundHub();
        boolean cEnabled = console.enabled;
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
        return (ok ? "[#66e38f]✓ " : "[#ff5a4a]✗ ") + Core.bundle.get(key) + "[]";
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
        for (SignalSource.SignalSourceBuild sb : srcs) {
            String code = sb.signal == null ? "----" : sb.signal.name;
            if (!filter.isEmpty() && !SatelliteConsole.fuzzyMatch(code, filter)) continue;
            any = true;
            String label = code + " [#7c8ea3]C" + sb.channel + "[]";
            TextButton btn = new TextButton(label, Styles.flatTogglet);
            btn.getLabel().setFontScale(0.88f);
            btn.setChecked(code.equals(console.selectedSignal));
            btn.clicked(() -> {
                console.selectedSignal = code;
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
                fcs.left();
                fcs.add(Core.bundle.format("block.silicon-satellite-console.ui.fcs.title", ionCount))
                        .color(COL_AMBER).left().padRight(8f);
                addFcsBtn(fcs, "block.silicon-satellite-console.ui.fcs.holdAll", () -> console.setAllLoic(Boolean.FALSE, null));
                addFcsBtn(fcs, "block.silicon-satellite-console.ui.fcs.fireAll", () -> console.setAllLoic(Boolean.TRUE, null));
                addFcsBtn(fcs, "block.silicon-satellite-console.ui.fcs.asatOn", () -> console.setAllLoic(null, Boolean.TRUE));
                addFcsBtn(fcs, "block.silicon-satellite-console.ui.fcs.asatOff", () -> console.setAllLoic(null, Boolean.FALSE));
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
            return r.code != null && !r.code.isEmpty() && !SignalChannel.hasLiveSource(team, r.code);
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

            // 第 1 行：身份 + 编码/信道 + 存在度/坐标 + 选中雷达按钮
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
                    boolean muted = r.code != null && !r.code.isEmpty()
                            && !SignalChannel.hasLiveSource(team, r.code);
                    if (muted) {
                        return "[#ff5a4a]" + code + ch + " "
                                + Core.bundle.get("block.silicon-satellite-console.roster.state.muted") + "[]";
                    }
                    return "[white]" + code + "[][#7c8ea3]" + ch + "[]";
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

            // 第 4 行（仅 LOIC）：独立武器开关
            if (r.type == SatelliteLauncher.TYPE_ION) {
                body.table(loicRow -> {
                    loicRow.left();
                    TextButton autoBtn = new TextButton(
                            Core.bundle.get("block.silicon-satellite-console.loic.auto"), Styles.flatTogglet);
                    autoBtn.getLabel().setFontScale(0.84f);
                    autoBtn.clicked(() -> console.toggleLoic(r.unitId, true));
                    loicRow.add(autoBtn).height(28f).growX().pad(1f);

                    TextButton satsBtn = new TextButton(
                            Core.bundle.get("block.silicon-satellite-console.loic.sats"), Styles.flatTogglet);
                    satsBtn.getLabel().setFontScale(0.84f);
                    satsBtn.clicked(() -> console.toggleLoic(r.unitId, false));
                    loicRow.add(satsBtn).height(28f).growX().pad(1f);

                    loicRow.update(() -> {
                        LoicWeapon.State st = LoicWeapon.state(r.unitId);
                        if (autoBtn.isChecked() != st.autoFire) autoBtn.setChecked(st.autoFire);
                        if (satsBtn.isChecked() != st.attackSats) satsBtn.setChecked(st.attackSats);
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

        picker.buttons.button(Core.bundle.get("block.silicon-satellite-console.ui.rebind.unbind"), Styles.defaultt, () -> {
            console.rebindSatellite(r.unitId, "");
            picker.hide();
        }).size(130f, 40f).pad(4f);
        picker.buttons.button(Core.bundle.get("block.silicon-satellite-console.close"), Styles.defaultt, picker::hide)
                .size(110f, 40f).pad(4f);
        picker.show();
    }

    private String fleetSignature() {
        StringBuilder sb = new StringBuilder();
        Seq<SatelliteManager.SatelliteRecord> list = SatelliteManager.satellites(team);
        sb.append(fleetFilter).append('|').append(list.size).append('|');
        for (SatelliteManager.SatelliteRecord r : list) {
            boolean muted = r.code != null && !r.code.isEmpty() && !SignalChannel.hasLiveSource(team, r.code);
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

        // 3) 本队防空设施（定位器 + 反卫星拦截塔）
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
                top.add(sel).left().padRight(6f);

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
                bot.add(focus).size(56f, 24f).padRight(2f);

                TextButton track = new TextButton(Core.bundle.get("block.silicon-satellite-console.roster.track"), Styles.cleart);
                track.getLabel().setFontScale(0.82f);
                track.clicked(() -> spectateUnit(u));
                bot.add(track).size(56f, 24f);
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
                String dot = on ? "[#6fd8ff]●[]" : "[#7c8ea3]●[]";
                String sig = lb.selectedSignal == null || lb.selectedSignal.isEmpty()
                        ? Core.bundle.get("block.silicon-satellite-console.nobind") : lb.selectedSignal;
                return dot + " " + Core.bundle.format("block.silicon-satellite-console.ui.threat.locatorRow",
                        lb.tileX(), lb.tileY(), sig, lb.detected.size);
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
                String dot = ab.target != null ? "[#ffb35c]●[]" : (ab.canAffordShot() ? "[#66e38f]●[]" : "[#7c8ea3]●[]");
                int chargePct = (int) Mathf.clamp(ab.storedPower()
                        / Math.max(((AsatInterceptor) ab.block).powerPerShot, 1f) * 100f, 0f, 100f);
                String stateText = ab.target != null
                        ? Core.bundle.format("block.silicon-satellite-console.ui.threat.asatLock",
                                (int) (ab.lockProgress() * 100f))
                        : Core.bundle.format("block.silicon-satellite-console.ui.threat.asatCharge", chargePct);
                return dot + " " + Core.bundle.format("block.silicon-satellite-console.ui.threat.asatRow",
                        ab.tileX(), ab.tileY(), sig, stateText);
            }).left().growX();
            TextButton btn = new TextButton(Core.bundle.get("block.silicon-satellite-console.roster.focus"), Styles.cleart);
            btn.getLabel().setFontScale(0.82f);
            btn.clicked(() -> panToWorld(ab.x, ab.y));
            row.add(btn).size(56f, 24f).right();
        }).growX().padBottom(3f).row();
    }

    private String threatSignature() {
        StringBuilder sb = new StringBuilder();
        sb.append(hostileBuf.size).append(':');
        for (Unit u : hostileBuf) sb.append(u.id).append(',');
        sb.append('|').append(locatorBuf.size).append('|').append(asatBuf.size);
        return sb.toString();
    }

    // =========================================================================
    // 相机定位 / 追踪 / 一键接管工具方法
    // =========================================================================

    private void panToWorld(float wx, float wy) {
        if (Vars.control == null || Vars.control.input == null) return;
        Vars.control.input.panCamera(new Vec2(wx, wy));
    }

    private void spectateUnit(Unit u) {
        if (u == null || !u.isValid() || Vars.control == null || Vars.control.input == null) return;
        if (Vars.control.input instanceof DesktopInput di) {
            di.panning = false;
        }
        Vars.control.input.spectate(u);
        hide();
    }

    private boolean canPossess(Unit u) {
        if (u == null || !u.isValid() || u.dead) return false;
        if (u.team != team) return false;
        if (Vars.player == null || Vars.state == null || Vars.state.rules == null) return false;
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
        private float mapX, mapY, mapW, mapH;

        OrbitalRadarView() {
            touchable = Touchable.enabled;
            addListener(new InputListener() {
                @Override
                public boolean touchDown(InputEvent event, float lx, float ly, int pointer, KeyCode button) {
                    handleRadarClick(lx, ly, button == KeyCode.mouseRight);
                    return true;
                }
            });
        }

        private void computeMapRect() {
            float worldW = (Vars.world == null || Vars.world.unitWidth() <= 0) ? 1f : Vars.world.unitWidth();
            float worldH = (Vars.world == null || Vars.world.unitHeight() <= 0) ? 1f : Vars.world.unitHeight();
            float pad = 6f;
            float aw = Math.max(1f, width - pad * 2f);
            float ah = Math.max(1f, height - pad * 2f);
            float scale = Math.min(aw / worldW, ah / worldH);
            mapW = worldW * scale;
            mapH = worldH * scale;
            mapX = x + (width - mapW) * 0.5f;
            mapY = y + (height - mapH) * 0.5f;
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

            // 2) 点在地图区域空白处（或右键）：直接跳转世界相机到该点
            if (clickX >= mapX && clickX <= mapX + mapW && clickY >= mapY && clickY <= mapY + mapH) {
                float wx = ((clickX - mapX) / mapW) * worldW;
                float wy = ((clickY - mapY) / mapH) * worldH;
                panToWorld(wx, wy);
            }
        }

        @Override
        public void draw() {
            if (Vars.world == null || Vars.world.unitWidth() <= 0 || Vars.world.unitHeight() <= 0) return;
            computeMapRect();
            float worldW = Vars.world.unitWidth();
            float worldH = Vars.world.unitHeight();
            float scale = mapW / worldW;

            if (!clipBegin(x, y, width, height)) return;

            // 1) 暗色底框 + 地图缩略图（冷蓝战术滤镜）
            Draw.color(BG_RADAR, parentAlpha);
            Fill.crect(x, y, width, height);

            Texture tex = (Vars.renderer != null && Vars.renderer.minimap != null)
                    ? Vars.renderer.minimap.getTexture() : null;
            if (tex != null) {
                TextureRegion reg = Draw.wrap(tex);
                Draw.color(COL_MAP_TINT, 0.58f * parentAlpha);
                Draw.rect(reg, mapX + mapW * 0.5f, mapY + mapH * 0.5f, mapW, mapH);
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
            // 缓慢自转的雷达扫描线（纯氛围反馈，证明终端实时运行）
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

            // 4) 己方在轨卫星 + 覆盖/射程 + 轨道轨迹
            for (SatelliteManager.SatelliteRecord r : SatelliteManager.satellites(team)) {
                Unit u = Groups.unit.getByID(r.unitId);
                if (u == null || !u.isValid()) continue;
                boolean isSel = r.unitId == selectedUnitId;
                boolean isPinned = SatelliteTrajectory.isPinned(r.unitId);
                boolean isLoic = r.type == SatelliteLauncher.TYPE_ION;
                float sx = toRadarX(u.x, worldW), sy = toRadarY(u.y, worldH);
                float pres = SatelliteManager.presence(r.orbit, SatelliteManager.scanU(r));

                if (showTracks) {
                    if (isSel || isPinned) {
                        drawRadarTrack(r, worldW, worldH, isSel ? 0.9f : 0.58f, true);
                    } else {
                        // 未选中的非静止卫星也画一条简短的前向 20s 航迹矢量，增强全网态势感
                        drawRadarTrack(r, worldW, worldH, 0.28f, false);
                    }
                }
                if (showCoverage) {
                    if (isLoic) {
                        float rr = SatelliteUnits.ION_RANGE_TILES * 8f * scale;
                        Lines.stroke(isSel ? 1.5f : 1f);
                        Draw.color(COL_CRIMSON, (isSel ? 0.55f : 0.24f) * parentAlpha);
                        Lines.circle(sx, sy, rr);
                    } else if (r.orbit != SatelliteConsole.ORBIT_GEO) {
                        float rr = SatelliteManager.coverageRadius(r.orbit) * scale;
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

            // 5) 敌方卫星层（仅定位器情报上报的目标）
            if (showHostiles) {
                for (Unit u : hostileBuf) {
                    if (u == null || !u.isValid()) continue;
                    boolean isSel = u.id == selectedUnitId;
                    float sx = toRadarX(u.x, worldW), sy = toRadarY(u.y, worldH);
                    float pulse = 1f + 0.18f * Mathf.sin(Time.time * 0.16f);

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

            // 6) 当前相机视野框 + 视口内框与四角战术标尺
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
            Lines.stroke(1.2f);
            Draw.color(COL_CYAN, 0.55f * parentAlpha);
            Lines.rect(mapX, mapY, mapW, mapH);
            drawCornerTicks(mapX, mapY, mapW, mapH, Scl.scl(9f));

            Draw.reset();
            clipEnd();
        }

        private void drawGroundLayer(float worldW, float worldH, float scale) {
            // 信号源小点
            for (SignalSource.SignalSourceBuild sb : SignalSource.allSources(team)) {
                float rx = toRadarX(sb.x, worldW), ry = toRadarY(sb.y, worldH);
                Color c = sb.signal == null ? COL_DIM : SignalOverlay.signalColor(sb.signal.name, -1f);
                Draw.color(c, 0.7f * parentAlpha);
                Fill.circle(rx, ry, Scl.scl(2.2f));
            }
            // 定位器及其 80 格探测圈
            float locR = SatelliteLocator.DETECT_RANGE_TILES * 8f * scale;
            for (SatelliteLocator.SatelliteLocatorBuild lb : locatorBuf) {
                float rx = toRadarX(lb.x, worldW), ry = toRadarY(lb.y, worldH);
                boolean on = lb.enabled && lb.reporting && lb.selectedSignal != null && !lb.selectedSignal.isEmpty();
                Lines.stroke(1f);
                Draw.color(COL_CYAN, (on ? 0.20f : 0.07f) * parentAlpha);
                Lines.circle(rx, ry, locR);
                Draw.color(COL_CYAN, (on ? 0.85f : 0.35f) * parentAlpha);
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
                                    float alphaMul, boolean full) {
            if (r.orbit == SatelliteConsole.ORBIT_GEO) return;
            float duPerSec = 60f / SatelliteManager.orbitPeriod(r.orbit);
            if (full) {
                drawRadarSegment(r, -SatelliteTrajectory.PREVIEW_SECONDS, 0f, duPerSec,
                        worldW, worldH, SatelliteTrajectory.PAST_COLOR, 0.45f * alphaMul);
                drawRadarSegment(r, 0f, SatelliteTrajectory.PREVIEW_SECONDS, duPerSec,
                        worldW, worldH, SatelliteTrajectory.FUTURE_COLOR, 0.90f * alphaMul);
            } else {
                drawRadarSegment(r, 0f, 20f, duPerSec,
                        worldW, worldH, SatelliteTrajectory.FUTURE_COLOR, 0.85f * alphaMul);
            }
        }

        private void drawRadarSegment(SatelliteManager.SatelliteRecord r, float fromSec, float toSec,
                                      float duPerSec, float worldW, float worldH, Color col, float alpha) {
            int orbit = r.orbit;
            float u0 = SatelliteManager.scanU(r);
            boolean wrapX = orbit != SatelliteConsole.ORBIT_SSO;
            float wrapLimit = (wrapX ? worldW : worldH) * 0.5f;
            float prevWX = Float.NaN, prevWY = Float.NaN;

            Lines.stroke(1.4f);
            for (float t = fromSec; t <= toSec + 0.001f; t += 2f) {
                float u = u0 + t * duPerSec;
                float wx = SatelliteManager.scanXAt(orbit, u);
                float wy = SatelliteManager.scanYAt(orbit, u);
                float fade = SatelliteManager.presence(orbit, u);
                boolean inside = wx >= 0f && wx <= worldW && wy >= 0f && wy <= worldH;
                boolean contiguous = !Float.isNaN(prevWX)
                        && (wrapX ? Math.abs(wx - prevWX) < wrapLimit : Math.abs(wy - prevWY) < wrapLimit);
                if (inside && contiguous && fade > 0.03f) {
                    Draw.color(col, alpha * fade * parentAlpha);
                    Lines.line(toRadarX(prevWX, worldW), toRadarY(prevWY, worldH),
                            toRadarX(wx, worldW), toRadarY(wy, worldH));
                }
                if (inside) {
                    prevWX = wx;
                    prevWY = wy;
                } else {
                    prevWX = Float.NaN;
                    prevWY = Float.NaN;
                }
            }
        }

        private void drawCornerTicks(float rx, float ry, float rw, float rh, float len) {
            Lines.stroke(2f);
            Draw.color(COL_CYAN, 0.9f * parentAlpha);
            // 左下
            Lines.line(rx, ry, rx + len, ry);
            Lines.line(rx, ry, rx, ry + len);
            // 右下
            Lines.line(rx + rw, ry, rx + rw - len, ry);
            Lines.line(rx + rw, ry, rx + rw, ry + len);
            // 左上
            Lines.line(rx, ry + rh, rx + len, ry + rh);
            Lines.line(rx, ry + rh, rx, ry + rh - len);
            // 右上
            Lines.line(rx + rw, ry + rh, rx + rw - len, ry + rh);
            Lines.line(rx + rw, ry + rh, rx + rw, ry + rh - len);
        }
    }
}
