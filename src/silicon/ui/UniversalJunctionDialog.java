package silicon.ui;

import arc.Core;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.GlyphLayout;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.TextureRegion;
import arc.input.KeyCode;
import arc.math.Mathf;
import arc.scene.Element;
import arc.scene.event.InputEvent;
import arc.scene.event.InputListener;
import arc.scene.event.Touchable;
import arc.scene.style.Drawable;
import arc.scene.style.TextureRegionDrawable;
import arc.scene.ui.Label;
import arc.scene.ui.layout.Scl;
import arc.scene.ui.layout.Table;
import arc.util.Align;
import arc.util.Time;
import arc.util.Tmp;
import mindustry.Vars;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Icon;
import mindustry.gen.Tex;
import mindustry.type.Item;
import mindustry.ui.Fonts;
import mindustry.ui.dialogs.BaseDialog;
import silicon.world.blocks.distribution.UniversalJunction;
import silicon.world.blocks.distribution.UniversalJunctionLogic;

/**
 * 万向交叉器 V5「微距透视工作台 · 内部传送带视角」。
 * <p>
 * 交互与视觉核心：
 * <ol>
 *   <li><b>3×3 微距实景舞台</b>：中央为经过暗化降噪处理的放大万向交叉器，四周直接渲染上下左右 4 个真实接触方块
 *       （完整保留地图上的真实旋转朝向）；无方块的空位呈现为微凹暗青虚线工程蓝图槽，同样支持点选与预配置；</li>
 *   <li><b>选中亮起并立体浮起</b>：点击四周任意方向卡片（含空位），该卡片平滑放大 1.075× 向上浮起、投射多层立体阴影、
 *       点亮青色高光边框与 {@code 来料 IN} 标牌；</li>
 *   <li><b>内部真实传送带 + 实时物资滚动</b>：在暗化交叉器腔室内渲染带滚动人字纹履带的弯曲传送带，把实际经手的真实物品贴图
 *       （硅/铜/钛/任意模组物品）逐颗运送到对应出口，多条主送自动在分叉口亮起翠绿 {@code ⚖ 均分} 徽章，主送堵塞时高亮提示并导流溢流带；</li>
 *   <li><b>精准零失误直连控制</b>：非选中出口卡片底部集成 {@code [ 主 | 溢 | 关 ]} 三态切换条，一键直达；
 *       点击中央交叉器可一键切换「单路编辑 / 全景透视全部内部传送带」；底栏仅留 4 个高频工具键（直穿 / 均分 / ↻90° / 清空）。</li>
 * </ol>
 */
public class UniversalJunctionDialog extends BaseDialog {
    /** V5 工业深灰与高对比信号色系 */
    public static final Color BG_PANEL = Color.valueOf("141921");
    public static final Color BG_CHAMBER = Color.valueOf("0b1017");
    public static final Color BG_CARD_FLAT = Color.valueOf("161f2b");
    public static final Color BG_CARD_LIFT = Color.valueOf("142838");
    public static final Color BG_SOCKET = Color.valueOf("0e1822");
    public static final Color BG_SOCKET_SELECTED = Color.valueOf("102433");
    public static final Color COL_BORDER = Color.valueOf("2b3646");
    public static final Color COL_SOCKET_BORDER = Color.valueOf("366882");

    public static final Color COL_MAIN = Color.valueOf("47e6ff");
    public static final Color COL_SPLIT = Color.valueOf("4ce69a");
    public static final Color COL_OVERFLOW = Color.valueOf("ffb443");
    public static final Color COL_WARN = Color.valueOf("ff5b5b");
    public static final Color COL_DIM = Color.valueOf("7c8ea3");

    private static final int[] LANE_SEG_IDS = {
            UniversalJunctionLogic.LANE_MAIN,
            UniversalJunctionLogic.LANE_OVERFLOW,
            UniversalJunctionLogic.LANE_OFF
    };
    private static final Color[] LANE_SEG_COLS = {COL_MAIN, COL_OVERFLOW, COL_DIM};
    private static final String[] LANE_SEG_LABELS = new String[3];

    private static Drawable bgPanelDrawable;
    private static Drawable bgHeaderDrawable;
    private static Drawable bgBtnIdle;
    private static Drawable bgBtnCyan;
    private static Drawable bgBtnCrimson;

    private static void ensureSkins() {
        if (bgPanelDrawable != null) return;
        TextureRegionDrawable white = (TextureRegionDrawable) Tex.whiteui;
        bgPanelDrawable = white.tint(BG_PANEL);
        bgHeaderDrawable = white.tint(Color.valueOf("0f151d"));
        bgBtnIdle = white.tint(BG_CARD_FLAT);
        bgBtnCyan = white.tint(COL_MAIN.cpy().a(0.18f));
        bgBtnCrimson = white.tint(COL_WARN.cpy().a(0.18f));
    }

    // ============================================================
    // Level 1: 方块旁极简预览入口卡（点击方块即出，一键进微距工作台）
    // ============================================================

    public static void buildMiniCard(UniversalJunction.UniversalJunctionBuild build, Table host) {
        ensureSkins();
        host.clearChildren();

        Table card = new Table(bgPanelDrawable);
        card.margin(8f);
        host.add(card);

        // 顶部精简标题栏 + 90° 快转
        Table header = new Table(bgHeaderDrawable);
        header.margin(5f, 8f, 5f, 6f);
        if (build.blockIcon() != null) {
            header.image(build.blockIcon()).size(20f).padRight(6f);
        }
        header.add(Core.bundle.get("universal-junction.v5.miniTitle"))
                .color(Color.white).fontScale(0.90f).left().growX();

        Table rotBtn = new Table(bgBtnIdle);
        rotBtn.touchable = Touchable.enabled;
        rotBtn.margin(3f, 7f, 3f, 7f);
        rotBtn.image(Icon.rotateSmall).color(COL_MAIN).size(13f).padRight(3f);
        rotBtn.add("90°").color(COL_MAIN).fontScale(0.80f);
        rotBtn.clicked(() -> {
            if (build == null || build.dead() || !build.isAdded()) return;
            build.configureRotateClockwise();
        });
        header.add(rotBtn).height(28f);
        card.add(header).width(220f).padBottom(6f).row();

        // 实时 3×3 微缩透视图（点它也能直接打开工作台）
        MiniMacroPreview preview = new MiniMacroPreview(build, () -> openWorkbench(build));
        card.add(preview).size(140f, 140f).padBottom(6f).row();

        // 底部唯一主按钮：打开微距透视工作台
        Table openBtn = new Table(bgBtnCyan);
        openBtn.touchable = Touchable.enabled;
        openBtn.margin(7f, 10f, 7f, 10f);
        openBtn.image(Icon.resize).color(COL_MAIN).size(16f).padRight(6f);
        openBtn.add(Core.bundle.get("universal-junction.v5.openWorkbench"))
                .color(COL_MAIN).fontScale(0.92f);
        openBtn.clicked(() -> openWorkbench(build));
        card.add(openBtn).width(220f).height(44f);
    }

    public static void openWorkbench(UniversalJunction.UniversalJunctionBuild build) {
        if (build == null || build.dead() || !build.isAdded()) return;
        if (Vars.player != null && build.team != Vars.player.team()) return;
        if (Vars.control != null && Vars.control.input != null && Vars.control.input.config != null) {
            Vars.control.input.config.hideConfig();
        }
        UniversalJunctionDialog dialog = new UniversalJunctionDialog();
        dialog.show(build);
    }

    // ============================================================
    // Level 2: V5 微距透视工作台对话框
    // ============================================================

    private UniversalJunction.UniversalJunctionBuild build;
    private Team ownerTeam;
    /** 当前选中并浮起的来料方向 (0=上, 1=右, 2=下, 3=左) */
    private int selectedIn = UniversalJunctionLogic.DIR_UP;
    /** 是否处于全景透视模式（同屏展示四向全部内部传送带） */
    private boolean panoramaMode = false;
    /** 四向平滑浮起插值进度 (0=平贴, 1=完全浮起) */
    private final float[] liftProgress = new float[4];
    /** 单条方向点击闪光反馈 */
    private final float[] flashPulse = new float[4];

    private Label modeBadgeLabel;
    private Label statusTipLabel;
    private String lastModeText;
    private Color lastModeColor;
    private String lastTipText;
    private Color lastTipColor;

    public UniversalJunctionDialog() {
        super("");
        titleTable.clear();
        margin(0f);
        setFillParent(true);
        shown(this::rebuildDialog);
        closeOnBack();
    }

    public void show(UniversalJunction.UniversalJunctionBuild build) {
        this.build = build;
        this.ownerTeam = build != null ? build.team : null;
        this.panoramaMode = false;
        this.selectedIn = chooseInitialInput(build);
        this.lastModeText = null;
        this.lastModeColor = null;
        this.lastTipText = null;
        this.lastTipColor = null;
        for (int i = 0; i < 4; i++) {
            liftProgress[i] = (i == selectedIn) ? 1f : 0f;
            flashPulse[i] = 0f;
        }
        show();
    }

    /** 智能自动预选来料方向：优先最近刚有货流过的方向 → 其次朝向本交叉器输入的己方方块（含多格建筑） → 其次任意己方方块 → 默认上方 */
    private static int chooseInitialInput(UniversalJunction.UniversalJunctionBuild b) {
        if (b == null) return UniversalJunctionLogic.DIR_UP;
        int live = b.mostRecentActiveInput();
        if (live >= 0 && live < 4) return live;

        // 检查是否有朝向本交叉器输入的己方旋转建筑（方位 d 上的建筑朝向本交叉器的角度恒为 3 - d）
        for (int d = 0; d < 4; d++) {
            Building near = b.neighborAt(d);
            if (near != null && near.team == b.team && near.block.rotate && near.rotation == (3 - d)) {
                return d;
            }
        }
        // 退而选第一个己方相邻方块
        for (int d = 0; d < 4; d++) {
            Building near = b.neighborAt(d);
            if (near != null && near.team == b.team) return d;
        }
        return UniversalJunctionLogic.DIR_UP;
    }

    @Override
    public void act(float delta) {
        super.act(delta);
        float step = Math.min(1f, delta * 12f);
        for (int d = 0; d < 4; d++) {
            float target = (!panoramaMode && selectedIn == d) ? 1f : 0f;
            liftProgress[d] = Mathf.lerp(liftProgress[d], target, step);
            if (flashPulse[d] > 0f) {
                flashPulse[d] = Math.max(0f, flashPulse[d] - delta * 3.2f);
            }
        }
        refreshDynamicText();

        // 多队伍与生命周期安全守卫：方块摧毁、移除或切队时立即安全关闭
        if (isShown() && build != null) {
            boolean invalid = build.dead() || !build.isAdded()
                    || (ownerTeam != null && build.team != ownerTeam)
                    || (Vars.player != null && ownerTeam != null && Vars.player.team() != ownerTeam);
            if (invalid) {
                hide();
            }
        }
    }

    private void rebuildDialog() {
        ensureSkins();
        cont.clearChildren();
        buttons.clearChildren();
        if (build == null || build.dead()) {
            hide();
            return;
        }

        float availW = Core.graphics.getWidth() / Scl.scl(1f);
        float availH = Core.graphics.getHeight() / Scl.scl(1f);
        float stageSize = Mathf.clamp(Math.min(availW * 0.92f - 28f, availH * 0.92f - 148f), 180f, 540f);
        float shellW = Math.min(availW * 0.94f, Math.max(stageSize + 24f, 340f));

        lastModeText = null;
        lastModeColor = null;
        lastTipText = null;
        lastTipColor = null;

        Table shell = new Table(bgPanelDrawable);
        shell.margin(10f);
        cont.add(shell).width(shellW);

        // 1. 顶部精简标题与图例条
        shell.add(buildTopHeader(shellW < 420f)).growX().padBottom(6f).row();

        // 2. 3×3 微距透视交互舞台（居中主角）
        MacroWorkbenchCanvas stage = new MacroWorkbenchCanvas();
        shell.add(stage).size(stageSize, stageSize).center().padBottom(6f).row();

        // 3. 一行极简实时提示条
        statusTipLabel = new Label("");
        statusTipLabel.setFontScale(0.78f);
        statusTipLabel.setAlignment(Align.center);
        statusTipLabel.setWrap(true);
        shell.add(statusTipLabel).growX().padBottom(6f).row();

        // 4. 底栏仅留 4 个高频一键工具键
        shell.add(buildBottomBar()).growX();

        refreshDynamicText();
    }

    private Table buildTopHeader(boolean compact) {
        Table bar = new Table(bgHeaderDrawable);
        bar.margin(7f, 10f, 7f, 8f);

        if (build.blockIcon() != null) {
            bar.image(build.blockIcon()).size(24f).padRight(8f);
        }

        Table titleCol = new Table();
        titleCol.left();

        Table row1 = new Table();
        row1.left();
        row1.add(Core.bundle.get("universal-junction.v5.title"))
                .color(Color.white).fontScale(compact ? 0.92f : 1.02f).left();
        row1.add(" (" + build.tileX() + "," + build.tileY() + ")")
                .color(COL_DIM).fontScale(0.78f).left().padRight(8f);
        modeBadgeLabel = new Label("");
        modeBadgeLabel.setFontScale(0.78f);
        row1.add(modeBadgeLabel).left();
        titleCol.add(row1).left().row();

        // 简洁双色图例行
        Table legend = new Table();
        legend.left();
        legend.image(Tex.whiteui).color(COL_MAIN).size(12f, 3f).padRight(4f);
        legend.add(Core.bundle.get("universal-junction.v5.legendMain"))
                .color(COL_MAIN).fontScale(0.74f).padRight(10f);
        legend.image(Tex.whiteui).color(COL_OVERFLOW).size(12f, 3f).padRight(4f);
        legend.add(Core.bundle.get("universal-junction.v5.legendOverflow"))
                .color(COL_OVERFLOW).fontScale(0.74f);
        titleCol.add(legend).left().padTop(3f);

        bar.add(titleCol).growX().left();

        Table closeBtn = new Table(bgBtnCrimson);
        closeBtn.touchable = Touchable.enabled;
        closeBtn.margin(6f, 10f, 6f, 10f);
        closeBtn.image(Icon.cancel).color(COL_WARN).size(16f);
        closeBtn.clicked(this::hide);
        bar.add(closeBtn).size(40f, 36f).right();

        return bar;
    }

    private Table buildBottomBar() {
        Table bar = new Table();
        bar.defaults().growX().height(42f).pad(2f);

        bar.add(makeQuickButton(Icon.addSmall, Core.bundle.get("universal-junction.v5.presetStraight"), Color.white, () -> {
            if (build == null || build.dead()) return;
            build.configurePreset(UniversalJunctionLogic.PRESET_STRAIGHT);
            triggerAllFlash();
            refreshDynamicText();
        }));

        bar.add(makeQuickButton(Icon.distributionSmall, Core.bundle.get("universal-junction.v5.presetEven"), COL_SPLIT, () -> {
            if (build == null || build.dead()) return;
            build.configurePreset(UniversalJunctionLogic.PRESET_EVEN);
            triggerAllFlash();
            refreshDynamicText();
        }));

        bar.add(makeQuickButton(Icon.rotateSmall, "90°", COL_MAIN, () -> {
            if (build == null || build.dead()) return;
            build.configureRotateClockwise();
            selectedIn = UniversalJunctionLogic.rotateDirClockwise(selectedIn);
            triggerAllFlash();
            refreshDynamicText();
        }));

        bar.add(makeQuickButton(Icon.trashSmall, Core.bundle.get("universal-junction.v5.presetClear"), COL_WARN, () -> {
            if (build == null || build.dead()) return;
            build.configurePreset(UniversalJunctionLogic.PRESET_CLEAR);
            triggerAllFlash();
            refreshDynamicText();
        }));

        return bar;
    }

    private Table makeQuickButton(Drawable icon, String label, Color textColor, Runnable action) {
        Table btn = new Table(bgBtnIdle);
        btn.touchable = Touchable.enabled;
        btn.margin(4f, 6f, 4f, 6f);
        if (icon != null) {
            btn.image(icon).color(textColor).size(15f).padRight(5f);
        }
        btn.add(label).color(textColor).fontScale(0.86f);
        btn.clicked(action);
        return btn;
    }

    private void triggerAllFlash() {
        for (int i = 0; i < 4; i++) flashPulse[i] = 1f;
    }

    private void refreshDynamicText() {
        if (build == null) return;
        if (modeBadgeLabel != null) {
            String nextMode;
            Color nextCol;
            if (panoramaMode) {
                nextMode = "[" + Core.bundle.get("universal-junction.v5.modePanorama") + "]";
                nextCol = COL_SPLIT;
            } else {
                nextMode = "[" + Core.bundle.format("universal-junction.v5.modeSingle", UniversalJunction.dirName(selectedIn)) + "]";
                nextCol = COL_MAIN;
            }
            if (!nextMode.equals(lastModeText)) {
                lastModeText = nextMode;
                modeBadgeLabel.setText(nextMode);
            }
            if (nextCol != lastModeColor) {
                lastModeColor = nextCol;
                modeBadgeLabel.setColor(nextCol);
            }
        }
        if (statusTipLabel != null) {
            String nextTip;
            Color nextCol;
            if (panoramaMode) {
                int total = UniversalJunctionLogic.countAllActiveLanes(build.lanes);
                nextTip = Core.bundle.format("universal-junction.v5.tipPanorama", total);
                nextCol = COL_DIM;
            } else {
                int mainCnt = UniversalJunctionLogic.countLanes(build.lanes, selectedIn, UniversalJunctionLogic.LANE_MAIN);
                int overCnt = UniversalJunctionLogic.countLanes(build.lanes, selectedIn, UniversalJunctionLogic.LANE_OVERFLOW);
                boolean blocked = build.isMainBlocked(selectedIn);
                if (blocked && overCnt > 0) {
                    nextTip = Core.bundle.format("universal-junction.v5.tipOverflowing", UniversalJunction.dirName(selectedIn));
                    nextCol = COL_OVERFLOW;
                } else if (mainCnt == 0 && overCnt == 0) {
                    nextTip = Core.bundle.format("universal-junction.v5.tipAllOff", UniversalJunction.dirName(selectedIn));
                    nextCol = COL_WARN;
                } else {
                    nextTip = Core.bundle.get("universal-junction.v5.tipSingle");
                    nextCol = COL_DIM;
                }
            }
            if (!nextTip.equals(lastTipText)) {
                lastTipText = nextTip;
                statusTipLabel.setText(nextTip);
            }
            if (nextCol != lastTipColor) {
                lastTipColor = nextCol;
                statusTipLabel.setColor(nextCol);
            }
        }
    }

    // ============================================================
    // 公共绘图工具（居中文字、虚线框、弯曲履带传送带与实时物品渲染）
    // ============================================================

    private static void drawCenteredText(String text, float cx, float cy, Color col, float scale, float alpha) {
        if (text == null || text.isEmpty() || Fonts.outline == null) return;
        Color prevColor = Tmp.c2.set(Fonts.outline.getColor());
        float prevScaleX = Fonts.outline.getData().scaleX;
        float prevScaleY = Fonts.outline.getData().scaleY;
        GlyphLayout layout = GlyphLayout.obtain();
        try {
            Fonts.outline.getData().setScale(prevScaleX * scale, prevScaleY * scale);
            layout.setText(Fonts.outline, text);
            Fonts.outline.setColor(col.r, col.g, col.b, col.a * alpha);
            Fonts.outline.draw(text, cx - layout.width * 0.5f, cy + layout.height * 0.5f, Align.left);
        } finally {
            layout.free();
            Fonts.outline.setColor(prevColor);
            Fonts.outline.getData().setScale(prevScaleX, prevScaleY);
        }
    }

    /** 绘制带虚线效果的矩形边框（用于空位蓝图槽与全景提示框） */
    private static void drawDashedRect(float rx, float ry, float rw, float rh, float dash, float gap) {
        drawDashedLine(rx, ry, rx + rw, ry, dash, gap);
        drawDashedLine(rx + rw, ry, rx + rw, ry + rh, dash, gap);
        drawDashedLine(rx + rw, ry + rh, rx, ry + rh, dash, gap);
        drawDashedLine(rx, ry + rh, rx, ry, dash, gap);
    }

    private static void drawDashedLine(float x0, float y0, float x1, float y1, float dash, float gap) {
        float dist = Mathf.dst(x0, y0, x1, y1);
        if (dist <= 0.01f) return;
        float ux = (x1 - x0) / dist;
        float uy = (y1 - y0) / dist;
        float step = dash + gap;
        for (float d = 0f; d < dist; d += step) {
            float end = Math.min(dist, d + dash);
            Lines.line(x0 + ux * d, y0 + uy * d, x0 + ux * end, y0 + uy * end);
        }
    }

    /** 绘制单条内部弯曲传送带（护槽暗影 + 履带床 + 双侧导轨 + 人字纹 + 真实运输物品；出口堵塞时停运并隐藏物品流动） */
    private static void drawConveyorBelt(float x0, float y0, float cx, float cy, float x2, float y2,
                                         int laneType, float beltWidth, float alpha,
                                         boolean exitBlocked, boolean overflowActive,
                                         Item liveItem, boolean showItems) {
        boolean isOverflow = laneType == UniversalJunctionLogic.LANE_OVERFLOW;
        Color railCol = isOverflow ? COL_OVERFLOW : COL_MAIN;
        float effectiveAlpha = exitBlocked
                ? 0.72f * alpha
                : (isOverflow ? (overflowActive ? 0.98f * alpha : 0.62f * alpha) : 0.96f * alpha);

        int segs = 22;

        // 1. 底部深色护槽阴影（确保履带在放大交叉器底景上极度锐利）
        Lines.stroke(beltWidth * 1.48f);
        Draw.color(0.03f, 0.05f, 0.08f, 0.84f * effectiveAlpha);
        drawQuadPath(x0, y0, cx, cy, x2, y2, segs, false);

        // 2. 履带暗色底床
        Lines.stroke(beltWidth * 0.92f);
        if (isOverflow) {
            Draw.color(0.16f, 0.12f, 0.06f, 0.92f * effectiveAlpha);
        } else {
            Draw.color(0.06f, 0.14f, 0.20f, 0.92f * effectiveAlpha);
        }
        drawQuadPath(x0, y0, cx, cy, x2, y2, segs, false);

        // 3. 两侧发光导轨（主送实线青光 / 溢流虚线琥珀）
        float railHalf = beltWidth * 0.46f;
        Lines.stroke(Math.max(1.5f, beltWidth * 0.13f));
        Draw.color(railCol, (exitBlocked ? 0.58f : 0.88f) * effectiveAlpha);
        drawOffsetQuadRails(x0, y0, cx, cy, x2, y2, segs, railHalf, isOverflow);

        // 4. 人字纹履带花纹（畅通时沿切线滚动，出口堵塞时静止停运）
        float beltSpeed = isOverflow ? (overflowActive ? 0.0098f : 0.0040f) : 0.0085f;
        int chevrons = 7;
        float chevSize = beltWidth * 0.34f;
        Lines.stroke(Math.max(1.4f, beltWidth * 0.12f));
        float chevAlpha = exitBlocked ? 0.30f : (isOverflow && !overflowActive ? 0.55f : 0.82f);
        Draw.color(railCol, chevAlpha * effectiveAlpha);
        for (int k = 0; k < chevrons; k++) {
            float t = exitBlocked
                    ? (k + 0.5f) / chevrons
                    : (Time.time * beltSpeed + k / (float) chevrons) % 1f;
            if (t < 0.06f || t > 0.94f) continue;
            float px = UniversalJunctionLogic.quadBezier(x0, cx, x2, t);
            float py = UniversalJunctionLogic.quadBezier(y0, cy, y2, t);
            float dx = UniversalJunctionLogic.quadBezierDeriv(x0, cx, x2, t);
            float dy = UniversalJunctionLogic.quadBezierDeriv(y0, cy, y2, t);
            float len = Mathf.len(dx, dy);
            if (len < 0.001f) continue;
            float ux = dx / len;
            float uy = dy / len;
            float nx = -uy;
            float ny = ux;
            // 人字纹尖端朝前进方向
            float tipX = px + ux * chevSize * 0.65f;
            float tipY = py + uy * chevSize * 0.65f;
            float tailX = px - ux * chevSize * 0.55f;
            float tailY = py - uy * chevSize * 0.55f;
            Lines.line(tailX + nx * chevSize, tailY + ny * chevSize, tipX, tipY);
            Lines.line(tailX - nx * chevSize, tailY - ny * chevSize, tipX, tipY);
        }

        // 5. 出口末端方向箭头
        float ax = UniversalJunctionLogic.quadBezier(x0, cx, x2, 0.92f);
        float ay = UniversalJunctionLogic.quadBezier(y0, cy, y2, 0.92f);
        float adx = UniversalJunctionLogic.quadBezierDeriv(x0, cx, x2, 0.92f);
        float ady = UniversalJunctionLogic.quadBezierDeriv(y0, cy, y2, 0.92f);
        float ang = Mathf.atan2(adx, ady) * Mathf.radDeg;
        Draw.color(exitBlocked ? COL_WARN : railCol, 0.96f * effectiveAlpha);
        Fill.poly(ax, ay, 3, Math.max(Scl.scl(3.2f), beltWidth * 0.52f), ang);

        // 6. 堵塞脉动警示（任意出口堵塞时在末端亮起红琥珀脉动警示）
        if (exitBlocked) {
            float bx = UniversalJunctionLogic.quadBezier(x0, cx, x2, 0.82f);
            float by = UniversalJunctionLogic.quadBezier(y0, cy, y2, 0.82f);
            float pulse = 0.55f + 0.45f * Mathf.absin(Time.time, 5f, 1f);
            Draw.color(COL_WARN, 0.88f * pulse * alpha);
            Fill.circle(bx, by, beltWidth * 0.46f);
            Lines.stroke(Scl.scl(2f));
            Draw.color(COL_OVERFLOW, 0.9f * pulse * alpha);
            Lines.circle(bx, by, beltWidth * (0.55f + 0.2f * pulse));
        }

        // 7. 实时运输物资图标（出口堵塞时彻底停止流动与渲染，避免误导）
        if (showItems && !exitBlocked) {
            boolean hasSprite = liveItem != null && liveItem.uiIcon != null && liveItem.uiIcon.found();
            int itemSlots = 3;
            float itemSpeed = isOverflow ? (overflowActive ? 0.0092f : 0.0036f) : 0.0078f;
            float iconSize = beltWidth * 1.06f;

            for (int m = 0; m < itemSlots; m++) {
                float t = (Time.time * itemSpeed + m / (float) itemSlots) % 1f;
                if (t < 0.08f || t > 0.92f) continue;
                float ix = UniversalJunctionLogic.quadBezier(x0, cx, x2, t);
                float iy = UniversalJunctionLogic.quadBezier(y0, cy, y2, t);
                if (hasSprite) {
                    // 物品微投影增强立体感
                    Draw.color(0f, 0f, 0f, 0.52f * effectiveAlpha);
                    Fill.circle(ix + 1f, iy - 1.5f, iconSize * 0.44f);
                    Draw.color(Color.white, effectiveAlpha);
                    Draw.rect(liveItem.uiIcon, ix, iy, iconSize, iconSize);
                } else {
                    // 空载态：柔和几何光点，绝不伪造虚假物资
                    Draw.color(railCol, 0.40f * effectiveAlpha);
                    Fill.circle(ix, iy, beltWidth * 0.24f);
                    Draw.color(Color.white, 0.55f * effectiveAlpha);
                    Fill.circle(ix, iy, beltWidth * 0.12f);
                }
            }
        }
    }

    private static void drawQuadPath(float x0, float y0, float cx, float cy, float x2, float y2, int segs, boolean dashed) {
        float px = x0;
        float py = y0;
        for (int i = 1; i <= segs; i++) {
            float t = i / (float) segs;
            float nx = UniversalJunctionLogic.quadBezier(x0, cx, x2, t);
            float ny = UniversalJunctionLogic.quadBezier(y0, cy, y2, t);
            if (!dashed || (i & 1) == 1) {
                Lines.line(px, py, nx, ny);
            }
            px = nx;
            py = ny;
        }
    }

    private static void drawOffsetQuadRails(float x0, float y0, float cx, float cy, float x2, float y2,
                                            int segs, float halfWidth, boolean dashed) {
        float plx = 0f, ply = 0f, prx = 0f, pry = 0f;
        for (int i = 0; i <= segs; i++) {
            float t = i / (float) segs;
            float px = UniversalJunctionLogic.quadBezier(x0, cx, x2, t);
            float py = UniversalJunctionLogic.quadBezier(y0, cy, y2, t);
            float dx = UniversalJunctionLogic.quadBezierDeriv(x0, cx, x2, t);
            float dy = UniversalJunctionLogic.quadBezierDeriv(y0, cy, y2, t);
            float len = Mathf.len(dx, dy);
            float nx = len > 0.001f ? (-dy / len) * halfWidth : 0f;
            float ny = len > 0.001f ? (dx / len) * halfWidth : 0f;
            float lx = px + nx, ly = py + ny;
            float rx = px - nx, ry = py - ny;
            if (i > 0 && (!dashed || (i % 3 != 0))) {
                Lines.line(plx, ply, lx, ly);
                Lines.line(prx, pry, rx, ry);
            }
            plx = lx;
            ply = ly;
            prx = rx;
            pry = ry;
        }
    }

    /** 绘制原路回流 U 形内部传送带 */
    private static void drawUturnConveyor(float cx, float cy, float centerHalf, int dir,
                                          int laneType, float beltWidth, float alpha,
                                          boolean exitBlocked, boolean overflowActive,
                                          Item liveItem, boolean showItems) {
        float dx = UniversalJunctionLogic.DIR_DX[dir];
        float dy = UniversalJunctionLogic.DIR_DY[dir];
        float px = -dy;
        float py = dx;
        float edgeX = cx + dx * (centerHalf - beltWidth * 0.25f);
        float edgeY = cy + dy * (centerHalf - beltWidth * 0.25f);
        float spread = centerHalf * 0.34f;
        float x0 = edgeX + px * spread;
        float y0 = edgeY + py * spread;
        float x2 = edgeX - px * spread;
        float y2 = edgeY - py * spread;
        float ctrlX = cx + dx * (centerHalf * 0.12f);
        float ctrlY = cy + dy * (centerHalf * 0.12f);
        drawConveyorBelt(x0, y0, ctrlX, ctrlY, x2, y2, laneType, beltWidth * 0.86f, alpha, exitBlocked, overflowActive, liveItem, showItems);
    }

    // ============================================================
    // 核心 3×3 微距透视交互舞台
    // ============================================================

    private final class MacroWorkbenchCanvas extends Element {
        MacroWorkbenchCanvas() {
            touchable = Touchable.enabled;
            addListener(new InputListener() {
                @Override
                public boolean touchDown(InputEvent event, float lx, float ly, int pointer, KeyCode button) {
                    if (button == KeyCode.mouseMiddle || build == null) return false;
                    handleStageClick(lx, ly);
                    return true;
                }
            });
        }

        private static final float STRIP_RATIO = 0.33f;

        private float centerHalf() {
            return Math.min(width, height) * 0.205f;
        }

        private float cardHalf() {
            return Math.min(width, height) * 0.118f;
        }

        private float cardOffset() {
            return Math.min(width, height) * 0.352f;
        }

        private float liftDeltaY(float lift) {
            return Math.min(Scl.scl(6f), Math.min(width, height) * 0.014f) * lift;
        }

        private float liftScale(float lift) {
            return 1f + 0.065f * lift;
        }

        private void handleStageClick(float lx, float ly) {
            float cx = width * 0.5f;
            float cy = height * 0.5f;
            float cHalf = centerHalf();
            float kHalf = cardHalf();
            float kOff = cardOffset();

            // 1. 先检查当前浮起来料卡的精确命中（包含右上角原路回流小开关）
            if (!panoramaMode) {
                float lift = liftProgress[selectedIn];
                float scale = liftScale(lift);
                float liftY = liftDeltaY(lift);
                float sx = cx + UniversalJunctionLogic.DIR_DX[selectedIn] * kOff;
                float sy = cy + UniversalJunctionLogic.DIR_DY[selectedIn] * kOff + liftY;
                float hw = kHalf * scale;
                float hh = kHalf * scale;
                if (Math.abs(lx - sx) <= hw && Math.abs(ly - sy) <= hh) {
                    Building selNear = build.neighborAt(selectedIn);
                    boolean selEnemy = selNear != null && selNear.team != build.team;
                    if (!selEnemy) {
                        // 右上角小区域：切换原路回流（关 → 主送 → 溢流 → 关）
                        float uSize = Math.min(Scl.scl(18f), hw * 0.44f);
                        float hitBox = Math.max(Scl.scl(26f), uSize * 1.35f);
                        if (lx >= sx + hw - hitBox && ly >= sy + hh - hitBox) {
                            int cur = build.getLane(selectedIn, selectedIn);
                            build.setLaneAndSync(selectedIn, selectedIn, UniversalJunctionLogic.nextLaneCycle(cur));
                            flashPulse[selectedIn] = 1f;
                            refreshDynamicText();
                        }
                    }
                    return;
                }
            }

            // 2. 命中检测：四周卡片或中央交叉器
            int hit = UniversalJunctionLogic.hitTestMacroStage(lx, ly, cx, cy, cHalf, kOff, kHalf, kHalf);
            if (hit == UniversalJunctionLogic.HIT_CENTER) {
                panoramaMode = !panoramaMode;
                refreshDynamicText();
                return;
            }
            if (hit < 0 || hit >= 4) return;

            // 全景模式下点击任意外围方向：立即切回单路编辑并浮起该方向
            if (panoramaMode) {
                panoramaMode = false;
                selectedIn = hit;
                flashPulse[hit] = 0.8f;
                refreshDynamicText();
                return;
            }

            // 单路编辑模式下点击非选中方向卡片：
            // 底部 33% 为精准 [主 | 溢 | 关] 按钮条；上部 67% 为切换来料方向（点哪边哪边亮起浮起）
            float kx = cx + UniversalJunctionLogic.DIR_DX[hit] * kOff;
            float ky = cy + UniversalJunctionLogic.DIR_DY[hit] * kOff;
            float stripH = kHalf * 2f * STRIP_RATIO;
            int lanePick = UniversalJunctionLogic.hitTestLaneStrip(lx, ly, kx, ky, kHalf, kHalf, stripH);
            if (lanePick != -1) {
                build.setLaneAndSync(selectedIn, hit, lanePick);
                flashPulse[hit] = 1f;
                refreshDynamicText();
            } else {
                selectedIn = hit;
                flashPulse[hit] = 0.8f;
                refreshDynamicText();
            }
        }

        @Override
        public void draw() {
            if (build == null || build.dead()) return;

            float cx = x + width * 0.5f;
            float cy = y + height * 0.5f;
            float cHalf = centerHalf();
            float cSize = cHalf * 2f;
            float kHalf = cardHalf();
            float kOff = cardOffset();
            float beltW = Math.max(Scl.scl(11f), cSize * 0.082f);

            // 1. 整体 3×3 微距暗蓝工程底板与淡网格
            Draw.color(0.05f, 0.08f, 0.12f, 0.96f * parentAlpha);
            Fill.rect(cx, cy, width, height);
            Lines.stroke(Scl.scl(1f));
            Draw.color(COL_BORDER, 0.35f * parentAlpha);
            Lines.rect(x, y, width, height);
            // 柔和 3×3 参考格线
            Draw.color(COL_BORDER, 0.22f * parentAlpha);
            Lines.line(cx - cHalf, y + 6f, cx - cHalf, y + height - 6f);
            Lines.line(cx + cHalf, y + 6f, cx + cHalf, y + height - 6f);
            Lines.line(x + 6f, cy - cHalf, x + width - 6f, cy - cHalf);
            Lines.line(x + 6f, cy + cHalf, x + width - 6f, cy + cHalf);

            // 2. 中央放大的万向交叉器底景（暗化降噪 + 内部腔室透视感）
            Draw.color(BG_CHAMBER, 0.98f * parentAlpha);
            Fill.rect(cx, cy, cSize, cSize);

            TextureRegion jIcon = build.blockIcon();
            if (jIcon != null && jIcon.found()) {
                // 压低亮度与饱和度至深冷蓝灰，保留标志性结构轮廓而不干扰前景传送带
                Draw.color(0.26f, 0.34f, 0.44f, 0.68f * parentAlpha);
                Draw.rect(jIcon, cx, cy, cSize * 0.94f, cSize * 0.94f);
            }
            // 叠加轻微腔室暗化滤层进一步确保前景对比度
            Draw.color(BG_CHAMBER, 0.42f * parentAlpha);
            Fill.rect(cx, cy, cSize * 0.88f, cSize * 0.88f);

            // 中央交叉器边框（全景模式高亮青色虚线框）
            if (panoramaMode) {
                Lines.stroke(Scl.scl(2f));
                Draw.color(COL_SPLIT, 0.85f * parentAlpha);
                drawDashedRect(cx - cHalf, cy - cHalf, cSize, cSize, Scl.scl(8f), Scl.scl(5f));
            } else {
                Lines.stroke(Scl.scl(1.8f));
                Draw.color(COL_BORDER, 0.92f * parentAlpha);
                Lines.rect(cx - cHalf, cy - cHalf, cSize, cSize);
                SatelliteUiTheme.drawCornerTicks(cx - cHalf, cy - cHalf, cSize, cSize, Scl.scl(10f), parentAlpha * 0.65f);
            }

            // 3. 中央内部传送带层（先画溢流，再画主送，让主送清晰压在上方）
            if (panoramaMode) {
                drawAllBeltsPanorama(cx, cy, cHalf, beltW * 0.82f);
            } else {
                drawSingleInputBelts(cx, cy, cHalf, beltW, selectedIn);
            }

            // 中心小提示：点击中央切换全景 / 返回单路
            String centerHint = Core.bundle.get(panoramaMode
                    ? "universal-junction.v5.centerHintExit"
                    : "universal-junction.v5.centerHintPanorama");
            drawCenteredText(centerHint, cx, cy - cHalf + Scl.scl(11f),
                    panoramaMode ? COL_SPLIT : COL_DIM, 0.66f, 0.78f * parentAlpha);

            // 4. 四周真实接触方块卡片（先画平贴的，最后画浮起选中的以保证投影和层级在最顶）
            for (int d = 0; d < 4; d++) {
                if (!panoramaMode && d == selectedIn) continue;
                drawNeighborCard(d, cx, cy, kOff, kHalf, false);
            }
            if (!panoramaMode) {
                drawNeighborCard(selectedIn, cx, cy, kOff, kHalf, true);
            }

            Draw.color();
            Lines.stroke(1f);
        }

        /** 单路编辑模式：只画当前选中浮起方向的内部传送带、真实物品与多主送均分徽章 */
        private void drawSingleInputBelts(float cx, float cy, float cHalf, float beltW, int inDir) {
            int mainTotal = UniversalJunctionLogic.countLanes(build.lanes, inDir, UniversalJunctionLogic.LANE_MAIN);
            boolean overflowActive = build.isMainBlocked(inDir) || mainTotal == 0;
            float inEdgeX = cx + UniversalJunctionLogic.DIR_DX[inDir] * (cHalf - beltW * 0.15f);
            float inEdgeY = cy + UniversalJunctionLogic.DIR_DY[inDir] * (cHalf - beltW * 0.15f);

            // 第一遍：溢流带（琥珀；出口堵塞或未触发溢流时不显示物品流动）
            for (int out = 0; out < 4; out++) {
                if (build.getLane(inDir, out) != UniversalJunctionLogic.LANE_OVERFLOW) continue;
                boolean laneBlocked = build.isLaneBlocked(inDir, out);
                boolean canFlow = !laneBlocked && build.hasFriendlyNeighbor(out);
                Item item = (canFlow && overflowActive) ? build.recentActiveLaneItem(inDir, out) : null;
                if (out == inDir) {
                    drawUturnConveyor(cx, cy, cHalf, inDir, UniversalJunctionLogic.LANE_OVERFLOW, beltW, parentAlpha, laneBlocked, overflowActive, item, canFlow);
                } else {
                    float outEdgeX = cx + UniversalJunctionLogic.DIR_DX[out] * (cHalf - beltW * 0.15f);
                    float outEdgeY = cy + UniversalJunctionLogic.DIR_DY[out] * (cHalf - beltW * 0.15f);
                    drawConveyorBelt(inEdgeX, inEdgeY, cx, cy, outEdgeX, outEdgeY,
                            UniversalJunctionLogic.LANE_OVERFLOW, beltW, parentAlpha, laneBlocked, overflowActive, item, canFlow);
                }
            }

            // 第二遍：主送带（青色；单个出口堵塞时立即停运且不显示物品流动）
            int mainCount = 0;
            for (int out = 0; out < 4; out++) {
                if (build.getLane(inDir, out) != UniversalJunctionLogic.LANE_MAIN) continue;
                mainCount++;
                boolean laneBlocked = build.isLaneBlocked(inDir, out);
                boolean canFlow = !laneBlocked && build.hasFriendlyNeighbor(out);
                Item item = canFlow ? build.recentActiveLaneItem(inDir, out) : null;
                if (out == inDir) {
                    drawUturnConveyor(cx, cy, cHalf, inDir, UniversalJunctionLogic.LANE_MAIN, beltW, parentAlpha, laneBlocked, false, item, canFlow);
                } else {
                    float outEdgeX = cx + UniversalJunctionLogic.DIR_DX[out] * (cHalf - beltW * 0.15f);
                    float outEdgeY = cy + UniversalJunctionLogic.DIR_DY[out] * (cHalf - beltW * 0.15f);
                    drawConveyorBelt(inEdgeX, inEdgeY, cx, cy, outEdgeX, outEdgeY,
                            UniversalJunctionLogic.LANE_MAIN, beltW, parentAlpha, laneBlocked, false, item, canFlow);
                }
            }

            // 入口接口发光节点（连接浮起来料卡与内部履带）
            Draw.color(COL_MAIN, 0.92f * parentAlpha);
            Fill.circle(inEdgeX, inEdgeY, beltW * 0.34f);

            // 多条主送自动亮起翠绿「均分」分叉徽章（配 Mindustry 原生分流图标，无缺字风险）
            if (mainCount >= 2) {
                float pillW = Scl.scl(56f);
                float pillH = Scl.scl(20f);
                Draw.color(0.05f, 0.12f, 0.10f, 0.94f * parentAlpha);
                Fill.rect(cx, cy, pillW, pillH);
                Lines.stroke(Scl.scl(1.5f));
                Draw.color(COL_SPLIT, 0.96f * parentAlpha);
                Lines.rect(cx - pillW * 0.5f, cy - pillH * 0.5f, pillW, pillH);
                float iconSz = Scl.scl(11f);
                Draw.color(COL_SPLIT, parentAlpha);
                Draw.rect(Icon.distributionSmall.getRegion(), cx - pillW * 0.27f, cy, iconSz, iconSz);
                drawCenteredText(Core.bundle.get("universal-junction.v5.splitBadge"),
                        cx + iconSz * 0.45f, cy, COL_SPLIT, 0.72f, parentAlpha);
            }
        }

        /** 全景透视模式：同屏绘制四向全部内部传送带（带对向双轨错位与真实物资；堵塞出口停运） */
        private void drawAllBeltsPanorama(float cx, float cy, float cHalf, float beltW) {
            float halfTrack = beltW * 0.72f;
            for (int pass = 0; pass < 2; pass++) {
                int targetLane = pass == 0 ? UniversalJunctionLogic.LANE_OVERFLOW : UniversalJunctionLogic.LANE_MAIN;
                for (int in = 0; in < 4; in++) {
                    boolean overflowActive = build.isMainBlocked(in)
                            || UniversalJunctionLogic.countLanes(build.lanes, in, UniversalJunctionLogic.LANE_MAIN) == 0;
                    for (int out = 0; out < 4; out++) {
                        if (build.getLane(in, out) != targetLane) continue;
                        boolean laneBlocked = build.isLaneBlocked(in, out);
                        boolean canFlow = !laneBlocked && build.hasFriendlyNeighbor(out);
                        boolean allowItem = canFlow && (targetLane == UniversalJunctionLogic.LANE_MAIN || overflowActive);
                        Item item = allowItem ? build.recentActiveLaneItem(in, out) : null;
                        if (out == in) {
                            drawUturnConveyor(cx, cy, cHalf, in, targetLane, beltW, 0.88f * parentAlpha, laneBlocked, overflowActive, item, canFlow);
                        } else {
                            float lat = UniversalJunctionLogic.laneLateralOffset(in, out, true, halfTrack);
                            float px = -UniversalJunctionLogic.DIR_DY[in] * lat;
                            float py = UniversalJunctionLogic.DIR_DX[in] * lat;
                            float x0 = cx + UniversalJunctionLogic.DIR_DX[in] * (cHalf - beltW * 0.15f) + px;
                            float y0 = cy + UniversalJunctionLogic.DIR_DY[in] * (cHalf - beltW * 0.15f) + py;
                            float x2 = cx + UniversalJunctionLogic.DIR_DX[out] * (cHalf - beltW * 0.15f) + px;
                            float y2 = cy + UniversalJunctionLogic.DIR_DY[out] * (cHalf - beltW * 0.15f) + py;
                            drawConveyorBelt(x0, y0, cx + px, cy + py, x2, y2,
                                    targetLane, beltW, 0.88f * parentAlpha, laneBlocked, overflowActive, item, canFlow);
                        }
                    }
                }
            }
        }

        /** 渲染单个四周方向卡片（真实接触方块或空位蓝图槽 + 浮起阴影 + 底部控制/状态条） */
        private void drawNeighborCard(int dir, float cx, float cy, float kOff, float kHalf, boolean isSelected) {
            float lift = liftProgress[dir];
            float scale = liftScale(lift);
            float liftY = liftDeltaY(lift);
            float kx = cx + UniversalJunctionLogic.DIR_DX[dir] * kOff;
            float ky = cy + UniversalJunctionLogic.DIR_DY[dir] * kOff + liftY;
            float hw = kHalf * scale;
            float hh = kHalf * scale;
            float w = hw * 2f;
            float h = hh * 2f;
            float stripH = h * STRIP_RATIO;
            float upperCenterY = ky + stripH * 0.5f;
            float upperH = h - stripH;

            Building near = build.neighborAt(dir);
            boolean empty = near == null;
            boolean enemy = near != null && near.team != build.team;
            int outLane = (!panoramaMode && !isSelected) ? build.getLane(selectedIn, dir) : UniversalJunctionLogic.LANE_OFF;

            // 1. 浮起多层立体投影（视觉清晰传达「亮起并浮起」）
            if (lift > 0.02f) {
                float baseDrop = Math.min(Scl.scl(2.6f), kHalf * 0.055f);
                for (int s = 3; s >= 1; s--) {
                    float spread = Scl.scl(2.0f) * s * lift;
                    float drop = baseDrop * s * lift;
                    Draw.color(0f, 0f, 0f, 0.24f * lift * parentAlpha);
                    Fill.rect(kx, ky - drop, w + spread, h + spread);
                }
                // 外围柔和青光晕
                Lines.stroke(Scl.scl(4.0f) * lift);
                Draw.color(COL_MAIN, 0.22f * lift * parentAlpha);
                Lines.rect(kx - hw - 1f, ky - hh - 1f, w + 2f, h + 2f);
            }

            // 2. 卡片底面（空位蓝图槽 vs 真实方块底座）
            if (empty) {
                Draw.color(isSelected ? BG_SOCKET_SELECTED : BG_SOCKET, 0.96f * parentAlpha);
            } else {
                Draw.color(isSelected ? BG_CARD_LIFT : BG_CARD_FLAT, 0.96f * parentAlpha);
            }
            Fill.rect(kx, ky, w, h);

            // 3. 上半区内容：真实接触方块贴图（保留真实朝向）或 空位工程蓝图槽
            if (empty) {
                // 微凹虚线蓝图准星
                float crossR = Math.min(w, upperH) * 0.22f;
                Lines.stroke(Scl.scl(1.5f));
                Draw.color(isSelected ? COL_MAIN : COL_DIM, (isSelected ? 0.85f : 0.45f) * parentAlpha);
                Lines.line(kx - crossR, upperCenterY + Scl.scl(4f), kx + crossR, upperCenterY + Scl.scl(4f));
                Lines.line(kx, upperCenterY + Scl.scl(4f) - crossR, kx, upperCenterY + Scl.scl(4f) + crossR);
                drawCenteredText(
                        Core.bundle.format("universal-junction.v5.emptySlot", UniversalJunction.dirName(dir)),
                        kx, upperCenterY - upperH * 0.28f,
                        isSelected ? COL_MAIN : COL_DIM, 0.68f, (isSelected ? 0.95f : 0.78f) * parentAlpha
                );
            } else {
                TextureRegion icon = (near.block.fullIcon != null && near.block.fullIcon.found())
                        ? near.block.fullIcon
                        : near.block.uiIcon;
                float iconDim = Math.min(w * 0.68f, upperH * 0.78f);
                float rot = (near.block.rotate && near.block.rotateDraw) ? near.rotation * 90f : 0f;
                if (icon != null && icon.found()) {
                    float bright = isSelected ? 1.0f : (outLane == UniversalJunctionLogic.LANE_OFF && !panoramaMode ? 0.66f : 0.90f);
                    Draw.color(bright, bright, bright, parentAlpha);
                    Draw.rect(icon, kx, upperCenterY, iconDim, iconDim, rot);
                }
                // 左上角极简方位字标
                drawCenteredText(UniversalJunction.dirName(dir),
                        kx - hw + Scl.scl(11f), ky + hh - Scl.scl(10f),
                        isSelected ? COL_MAIN : COL_DIM, 0.64f, 0.90f * parentAlpha);
                // 敌方建筑醒目标记（置顶居中，绝不与右上角按钮冲突）
                if (enemy) {
                    drawCenteredText(Core.bundle.get("universal-junction.v5.enemy"),
                            kx, ky + hh - Scl.scl(10f),
                            COL_WARN, 0.62f, parentAlpha);
                }
            }

            // 4. 浮起来料卡右上角：低调的原路回流小开关（原生 undo 图标，无缺字风险）
            if (isSelected && !panoramaMode && !enemy) {
                int uLane = build.getLane(dir, dir);
                float uSize = Math.min(Scl.scl(18f), hw * 0.44f);
                float ux = kx + hw - uSize * 0.62f;
                float uy = ky + hh - uSize * 0.62f;
                Color uCol = uLane == UniversalJunctionLogic.LANE_MAIN ? COL_MAIN
                        : (uLane == UniversalJunctionLogic.LANE_OVERFLOW ? COL_OVERFLOW : COL_DIM);
                Draw.color(0.06f, 0.10f, 0.14f, 0.88f * parentAlpha);
                Fill.rect(ux, uy, uSize, uSize);
                Lines.stroke(Scl.scl(1.2f));
                Draw.color(uCol, (uLane == UniversalJunctionLogic.LANE_OFF ? 0.45f : 0.95f) * parentAlpha);
                Lines.rect(ux - uSize * 0.5f, uy - uSize * 0.5f, uSize, uSize);
                Draw.color(uCol, (uLane == UniversalJunctionLogic.LANE_OFF ? 0.55f : 1f) * parentAlpha);
                Draw.rect(Icon.undoSmall.getRegion(), ux, uy, uSize * 0.68f, uSize * 0.68f);
            }

            // 5. 底部集成功能/状态条
            float stripBottom = ky - hh;
            float stripCy = stripBottom + stripH * 0.5f;
            if (!panoramaMode && isSelected) {
                // 来料 IN 高亮状态条 + 实时来料物品图标
                Draw.color(COL_MAIN, 0.24f * parentAlpha);
                Fill.rect(kx, stripCy, w, stripH);
                Lines.stroke(Scl.scl(1.2f));
                Draw.color(COL_MAIN, 0.70f * parentAlpha);
                Lines.line(kx - hw, stripBottom + stripH, kx + hw, stripBottom + stripH);

                Item inItem = build.recentInputItem(dir);
                if (inItem != null && inItem.uiIcon != null && inItem.uiIcon.found()) {
                    float iSz = stripH * 0.72f;
                    Draw.color(Color.white, parentAlpha);
                    Draw.rect(inItem.uiIcon, kx - hw + iSz * 0.85f, stripCy, iSz, iSz);
                    drawCenteredText(Core.bundle.get("universal-junction.v5.inBadge"),
                            kx + iSz * 0.42f, stripCy, COL_MAIN, 0.70f, parentAlpha);
                } else {
                    drawCenteredText(Core.bundle.get("universal-junction.v5.inBadge"),
                            kx, stripCy, COL_MAIN, 0.72f, parentAlpha);
                }
            } else if (!panoramaMode) {
                // 非选中出口：精准三段式 [ 主 | 溢 | 关 ] 按钮条
                Draw.color(0.06f, 0.09f, 0.13f, 0.95f * parentAlpha);
                Fill.rect(kx, stripCy, w, stripH);
                Lines.stroke(Scl.scl(1f));
                Draw.color(COL_BORDER, 0.80f * parentAlpha);
                Lines.line(kx - hw, stripBottom + stripH, kx + hw, stripBottom + stripH);

                float segW = w / 3f;
                LANE_SEG_LABELS[0] = Core.bundle.get("universal-junction.v5.shortMain");
                LANE_SEG_LABELS[1] = Core.bundle.get("universal-junction.v5.shortOverflow");
                LANE_SEG_LABELS[2] = Core.bundle.get("universal-junction.v5.shortOff");

                for (int s = 0; s < 3; s++) {
                    float sx = (kx - hw) + segW * (s + 0.5f);
                    boolean active = outLane == LANE_SEG_IDS[s];
                    if (active) {
                        Draw.color(LANE_SEG_COLS[s], s == 2 ? 0.20f * parentAlpha : 0.32f * parentAlpha);
                        Fill.rect(sx, stripCy, segW - 1f, stripH - 1f);
                    }
                    if (s > 0) {
                        Lines.stroke(Scl.scl(1f));
                        Draw.color(COL_BORDER, 0.7f * parentAlpha);
                        float divX = (kx - hw) + segW * s;
                        Lines.line(divX, stripBottom + 2f, divX, stripBottom + stripH - 2f);
                    }
                    drawCenteredText(LANE_SEG_LABELS[s], sx, stripCy,
                            active ? (s == 2 ? Color.white : LANE_SEG_COLS[s]) : COL_DIM,
                            0.72f, (active ? 1.0f : 0.65f) * parentAlpha);
                }
            } else {
                // 全景模式：底部显示该来料方向的精简统计与来料图标
                Draw.color(0.06f, 0.09f, 0.13f, 0.90f * parentAlpha);
                Fill.rect(kx, stripCy, w, stripH);
                int mCnt = UniversalJunctionLogic.countLanes(build.lanes, dir, UniversalJunctionLogic.LANE_MAIN);
                int oCnt = UniversalJunctionLogic.countLanes(build.lanes, dir, UniversalJunctionLogic.LANE_OVERFLOW);
                String tag = (mCnt == 0 && oCnt == 0)
                        ? Core.bundle.get("universal-junction.v5.shortOff")
                        : Core.bundle.format("universal-junction.v5.panoTag", mCnt, oCnt);
                Item inItem = build.recentInputItem(dir);
                if (inItem != null && inItem.uiIcon != null && inItem.uiIcon.found()) {
                    float iSz = stripH * 0.70f;
                    Draw.color(Color.white, parentAlpha);
                    Draw.rect(inItem.uiIcon, kx - hw + iSz * 0.82f, stripCy, iSz, iSz);
                    drawCenteredText(tag, kx + iSz * 0.42f, stripCy, mCnt > 0 ? COL_MAIN : COL_DIM, 0.66f, parentAlpha);
                } else {
                    drawCenteredText(tag, kx, stripCy, mCnt > 0 ? COL_MAIN : (oCnt > 0 ? COL_OVERFLOW : COL_DIM), 0.68f, parentAlpha);
                }
            }

            // 6. 卡片外框（空位未选中=虚线蓝图槽；选中=实线发光青框；敌方=红警示框）
            Color borderCol;
            if (enemy) {
                borderCol = COL_WARN;
            } else if (isSelected) {
                borderCol = COL_MAIN;
            } else if (!panoramaMode && outLane == UniversalJunctionLogic.LANE_MAIN) {
                borderCol = COL_MAIN;
            } else if (!panoramaMode && outLane == UniversalJunctionLogic.LANE_OVERFLOW) {
                borderCol = COL_OVERFLOW;
            } else {
                borderCol = empty ? COL_SOCKET_BORDER : COL_BORDER;
            }

            float flash = flashPulse[dir];
            Lines.stroke(Scl.scl(isSelected ? 2.4f : (outLane != UniversalJunctionLogic.LANE_OFF ? 1.8f : 1.4f)));
            Draw.color(borderCol, (isSelected || flash > 0.1f ? 0.98f : 0.78f) * parentAlpha);
            if (empty && !isSelected) {
                drawDashedRect(kx - hw, ky - hh, w, h, Scl.scl(6f), Scl.scl(4f));
            } else {
                Lines.rect(kx - hw, ky - hh, w, h);
            }
        }
    }

    // ============================================================
    // 迷你弹窗实时 3×3 微缩透视图
    // ============================================================

    private static final class MiniMacroPreview extends Element {
        private final UniversalJunction.UniversalJunctionBuild build;

        MiniMacroPreview(UniversalJunction.UniversalJunctionBuild build, Runnable onTap) {
            this.build = build;
            touchable = Touchable.enabled;
            clicked(onTap);
        }

        @Override
        public void draw() {
            if (build == null || build.dead()) return;
            float cx = x + width * 0.5f;
            float cy = y + height * 0.5f;
            float cHalf = Math.min(width, height) * 0.25f;
            float cSize = cHalf * 2f;
            float nSize = Math.min(width, height) * 0.19f;
            float nOff = cHalf + nSize * 0.62f;

            // 暗化交叉器底板
            Draw.color(BG_CHAMBER, 0.96f * parentAlpha);
            Fill.rect(cx, cy, cSize, cSize);
            TextureRegion jIcon = build.blockIcon();
            if (jIcon != null && jIcon.found()) {
                Draw.color(0.28f, 0.36f, 0.46f, 0.65f * parentAlpha);
                Draw.rect(jIcon, cx, cy, cSize * 0.92f, cSize * 0.92f);
            }
            Lines.stroke(Scl.scl(1.4f));
            Draw.color(COL_BORDER, 0.9f * parentAlpha);
            Lines.rect(cx - cHalf, cy - cHalf, cSize, cSize);

            // 微缩内部传送带（先溢流、后主送，出口堵塞时停运并隐藏物品流动）
            float beltW = Math.max(Scl.scl(4.5f), cSize * 0.11f);
            for (int pass = 0; pass < 2; pass++) {
                int targetLane = pass == 0 ? UniversalJunctionLogic.LANE_OVERFLOW : UniversalJunctionLogic.LANE_MAIN;
                for (int in = 0; in < 4; in++) {
                    boolean overflowActive = build.isMainBlocked(in)
                            || UniversalJunctionLogic.countLanes(build.lanes, in, UniversalJunctionLogic.LANE_MAIN) == 0;
                    for (int out = 0; out < 4; out++) {
                        if (build.getLane(in, out) != targetLane) continue;
                        boolean laneBlocked = build.isLaneBlocked(in, out);
                        boolean canFlow = !laneBlocked && build.hasFriendlyNeighbor(out);
                        boolean allowItem = canFlow && (targetLane == UniversalJunctionLogic.LANE_MAIN || overflowActive);
                        Item item = allowItem ? build.recentActiveLaneItem(in, out) : null;
                        if (in == out) {
                            drawUturnConveyor(cx, cy, cHalf, in, targetLane, beltW, 0.9f * parentAlpha, laneBlocked, overflowActive, item, false);
                        } else {
                            float lat = UniversalJunctionLogic.laneLateralOffset(in, out, true, beltW * 0.65f);
                            float px = -UniversalJunctionLogic.DIR_DY[in] * lat;
                            float py = UniversalJunctionLogic.DIR_DX[in] * lat;
                            float x0 = cx + UniversalJunctionLogic.DIR_DX[in] * cHalf + px;
                            float y0 = cy + UniversalJunctionLogic.DIR_DY[in] * cHalf + py;
                            float x2 = cx + UniversalJunctionLogic.DIR_DX[out] * cHalf + px;
                            float y2 = cy + UniversalJunctionLogic.DIR_DY[out] * cHalf + py;
                            drawConveyorBelt(x0, y0, cx + px, cy + py, x2, y2,
                                    targetLane, beltW, 0.88f * parentAlpha, laneBlocked, overflowActive, item, canFlow);
                        }
                    }
                }
            }

            // 四周真实相邻方块小缩略图 / 空位虚线框
            for (int d = 0; d < 4; d++) {
                float nx = cx + UniversalJunctionLogic.DIR_DX[d] * nOff;
                float ny = cy + UniversalJunctionLogic.DIR_DY[d] * nOff;
                Building near = build.neighborAt(d);
                if (near == null) {
                    Draw.color(BG_SOCKET, 0.88f * parentAlpha);
                    Fill.rect(nx, ny, nSize, nSize);
                    Lines.stroke(Scl.scl(1f));
                    Draw.color(COL_DIM, 0.55f * parentAlpha);
                    drawDashedRect(nx - nSize * 0.5f, ny - nSize * 0.5f, nSize, nSize, Scl.scl(3f), Scl.scl(3f));
                } else {
                    Draw.color(BG_CARD_FLAT, 0.92f * parentAlpha);
                    Fill.rect(nx, ny, nSize, nSize);
                    TextureRegion icon = (near.block.fullIcon != null && near.block.fullIcon.found())
                            ? near.block.fullIcon
                            : near.block.uiIcon;
                    if (icon != null && icon.found()) {
                        Draw.color(Color.white, 0.92f * parentAlpha);
                        float rot = (near.block.rotate && near.block.rotateDraw) ? near.rotation * 90f : 0f;
                        Draw.rect(icon, nx, ny, nSize * 0.82f, nSize * 0.82f, rot);
                    }
                    Lines.stroke(Scl.scl(1f));
                    Draw.color(near.team != build.team ? COL_WARN : COL_BORDER, 0.85f * parentAlpha);
                    Lines.rect(nx - nSize * 0.5f, ny - nSize * 0.5f, nSize, nSize);
                }
            }
            Draw.color();
            Lines.stroke(1f);
        }
    }
}
