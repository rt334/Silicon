package silicon.util;

import arc.Core;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.input.KeyCode;
import arc.math.Mathf;
import arc.math.geom.Vec2;
import arc.scene.event.Touchable;
import arc.scene.ui.Label;
import arc.scene.ui.TextButton;
import arc.scene.ui.layout.Table;
import arc.util.Time;
import arc.util.Tmp;
import mindustry.Vars;
import mindustry.gen.Building;
import mindustry.gen.Sounds;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.ui.Styles;
import silicon.content.SatelliteUnits;
import silicon.ui.SatelliteConsoleDialog;
import silicon.ui.SatelliteUiTheme;
import silicon.world.blocks.satellite.SatelliteConsole;
import silicon.world.blocks.satellite.SatelliteLauncher;

/**
 * 实景地图精准发射选点控制器：
 * <ul>
 *   <li>玩家在卫星控制台发射页点击「地图选点」后暂时收起控制台，允许在真实世界画面中自由平移与缩放镜头；</li>
 *   <li>默认自动吸附可见建筑中心（严格遵守战争迷雾，开启迷雾时不透视敌方建筑），按住 Shift 强制按 1 格中心逐格精准选点；</li>
 *   <li>在世界空间实时绘制目标十字准星、所选轨道的解析过顶走廊曲线、方向箭头、实际过顶偏移线与覆盖/打击范围预览圈；</li>
 *   <li>左键确认落点并自动重新打开控制台（同步刷新坐标输入框），右键 / Esc / 顶栏「取消」放弃本次选点并返回控制台，R 键快捷切换过顶走廊。</li>
 * </ul>
 */
public final class WorldLaunchPicker {
    private static final String[] CORRIDOR_LABELS = {"↗ NE", "↘ SE", "↖ NW", "↙ SW"};

    private static SatelliteConsole.SatelliteConsoleBuild activeConsole = null;
    private static SatelliteConsoleDialog returnDialog = null;
    private static boolean active = false;
    /** 松开打开按钮时的左键后才进入可点击确认态，防止按钮点击同一帧直接误选落点 */
    private static boolean armed = false;

    /** 复用解析解缓冲，避免每帧分配 */
    private static final SatelliteManager.OrbitSolution tmpSol = new SatelliteManager.OrbitSolution();

    /** 顶部非阻塞操作提示条（固定宽度防文本变化导致抖动） */
    private static Table hudRoot;
    /** 透明全屏输入拦截层：挂载在 hudRoot 之下，拦截世界区域的左键点击防止 DesktopInput 先触发方块配置/开关 */
    private static arc.scene.Element inputShield;
    private static float lastSnapX, lastSnapY;
    private static int lastSnapTx, lastSnapTy;
    private static Building lastSnappedBuild;
    private static Label hudTitleLabel;
    private static Label hudCursorLabel;
    private static final TextButton[] hudCorridorBtns = new TextButton[SatelliteManager.CORRIDOR_COUNT];

    private WorldLaunchPicker() {
    }

    /** 客户端加载完成后挂载顶部非阻塞选点 HUD 条 */
    public static void initHud() {
        if (Vars.headless || Vars.ui == null || Vars.ui.hudGroup == null) return;
        if (hudRoot != null) hudRoot.remove();
        if (inputShield != null) inputShield.remove();

        inputShield = new arc.scene.Element();
        inputShield.setFillParent(true);
        inputShield.visible = false;
        inputShield.touchable = Touchable.enabled;
        inputShield.addListener(new arc.scene.event.InputListener() {
            float downX, downY;
            boolean draggingPan;
            boolean panButtonDown;

            @Override
            public boolean touchDown(arc.scene.event.InputEvent event, float x, float y, int pointer, KeyCode button) {
                if (!active) return false;
                if (button == KeyCode.mouseLeft) {
                    panButtonDown = false;
                    draggingPan = false;
                    if (armed) {
                        refreshSnapAtCursor();
                        confirmTarget(lastSnapX, lastSnapY, lastSnapTx, lastSnapTy, lastSnappedBuild);
                    }
                    return true;
                }
                if (button == KeyCode.mouseRight || button == KeyCode.mouseMiddle) {
                    downX = event.stageX;
                    downY = event.stageY;
                    panButtonDown = true;
                    draggingPan = button == KeyCode.mouseMiddle;
                    return true;
                }
                return false;
            }

            @Override
            public void touchDragged(arc.scene.event.InputEvent event, float x, float y, int pointer) {
                if (!active || !panButtonDown) return;
                float dx = event.stageX - downX;
                float dy = event.stageY - downY;
                if (!draggingPan && (dx * dx + dy * dy) > 36f) draggingPan = true;
                if (draggingPan && Core.camera != null && Vars.renderer != null) {
                    float scale = Vars.renderer.getScale();
                    if (scale > 0.001f) {
                        Core.camera.position.add(-dx / scale, -dy / scale);
                    }
                }
                downX = event.stageX;
                downY = event.stageY;
            }

            @Override
            public void touchUp(arc.scene.event.InputEvent event, float x, float y, int pointer, KeyCode button) {
                if (!active) return;
                if (button == KeyCode.mouseRight && panButtonDown && !draggingPan && armed) {
                    cancel(true);
                }
                panButtonDown = false;
                draggingPan = false;
            }
        });
        Vars.ui.hudGroup.addChildAt(0, inputShield);

        hudRoot = new Table(Styles.black6);
        hudRoot.margin(5f, 10f, 5f, 10f);
        hudRoot.touchable = Touchable.childrenOnly;
        hudRoot.visible = false;

        // 第 1 行：模式标题 + 实时光标坐标/吸附目标读数
        hudRoot.table(row1 -> {
            row1.left();
            hudTitleLabel = new Label("", Styles.outlineLabel);
            hudTitleLabel.setFontScale(0.82f);
            hudCursorLabel = new Label("", Styles.outlineLabel);
            hudCursorLabel.setFontScale(0.80f);
            row1.add(hudTitleLabel).width(240f).left().padRight(10f);
            row1.add(hudCursorLabel).width(310f).left();
        }).row();

        // 第 2 行：过顶走廊快捷切换 + 操作快捷键提示 + 取消按钮
        hudRoot.table(row2 -> {
            row2.left();
            for (int c = 0; c < SatelliteManager.CORRIDOR_COUNT; c++) {
                final int corr = c;
                TextButton cb = new TextButton(CORRIDOR_LABELS[c], Styles.flatTogglet);
                cb.getLabel().setFontScale(0.76f);
                cb.clicked(() -> {
                    if (activeConsole != null && activeConsole.selectedOrbit != SatelliteConsole.ORBIT_GEO) {
                        activeConsole.planCorridor = corr;
                    }
                });
                hudCorridorBtns[c] = cb;
                row2.add(cb).size(54f, 24f).padRight(2f);
            }

            Label hint = new Label(Core.bundle.get("block.silicon-satellite-console.ui.worldPick.hint"), Styles.outlineLabel);
            hint.setFontScale(0.74f);
            hint.setColor(SatelliteUiTheme.COL_DIM);
            row2.add(hint).width(268f).left().padLeft(8f).padRight(8f);

            TextButton cancelBtn = new TextButton(
                    Core.bundle.get("block.silicon-satellite-console.ui.worldPick.cancel"), Styles.cleart);
            cancelBtn.getLabel().setFontScale(0.78f);
            cancelBtn.clicked(() -> cancel(true));
            row2.add(cancelBtn).size(56f, 24f);
        }).padTop(3f).row();

        Vars.ui.hudGroup.addChild(hudRoot);
        hudRoot.pack();
    }

    /** 是否处于实景地图选点模式 */
    public static boolean isActive() {
        return active;
    }

    /** 启动实景地图选点模式并暂时隐藏控制台窗口 */
    public static void begin(SatelliteConsole.SatelliteConsoleBuild console, SatelliteConsoleDialog dialog) {
        if (Vars.headless || console == null || console.dead() || !console.isValid()) return;
        if (hudRoot == null) initHud();
        activeConsole = console;
        returnDialog = dialog;
        active = true;
        armed = false;

        if (dialog != null) {
            dialog.hide();
        }
        if (inputShield != null) inputShield.visible = true;
        clearHeldBlockAndConfig();
    }

    /** 确认选点并回到控制台 */
    private static void confirmTarget(float snapX, float snapY, int tx, int ty, Building snappedBuild) {
        if (activeConsole == null || !activeConsole.isValid() || activeConsole.dead()) {
            cancel(true);
            return;
        }
        activeConsole.setTargetPoint(snapX, snapY);
        if (Sounds.click != null) Sounds.click.play(0.65f);
        if (Vars.ui != null) {
            if (snappedBuild != null && snappedBuild.block != null) {
                Vars.ui.showInfoToast(Core.bundle.format(
                        "block.silicon-satellite-console.ui.plan.targetSetBuild",
                        snappedBuild.block.localizedName, tx, ty), 2.5f);
            } else {
                Vars.ui.showInfoToast(Core.bundle.format(
                        "block.silicon-satellite-console.ui.plan.targetSet", tx, ty), 2f);
            }
        }
        cancel(true);
    }

    /** 退出实景选点；reopenDialog=true 时自动重新打开原控制台窗口 */
    public static void cancel(boolean reopenDialog) {
        SatelliteConsoleDialog dlg = returnDialog;
        SatelliteConsole.SatelliteConsoleBuild cons = activeConsole;
        active = false;
        armed = false;
        activeConsole = null;
        returnDialog = null;
        if (hudRoot != null) hudRoot.visible = false;
        if (inputShield != null) inputShield.visible = false;
        lastSnappedBuild = null;

        if (reopenDialog && cons != null && !cons.dead() && cons.isValid()
                && Vars.state != null && !Vars.state.isMenu()) {
            Core.app.post(() -> {
                if (Vars.ui != null && Vars.ui.paused != null && Vars.ui.paused.isShown()) {
                    Vars.ui.paused.hide();
                }
                clearHeldBlockAndConfig();
                if (dlg != null) {
                    dlg.onWorldTargetPicked();
                    dlg.show();
                } else {
                    new SatelliteConsoleDialog(cons).show();
                }
            });
        }
    }

    /** 换图/重置世界时立即清理状态 */
    public static void reset() {
        active = false;
        armed = false;
        activeConsole = null;
        returnDialog = null;
        if (hudRoot != null) hudRoot.visible = false;
        if (inputShield != null) inputShield.visible = false;
        lastSnappedBuild = null;
    }

    /** 每帧在 Trigger.drawOver 驱动：处理输入、绘制世界空间精准准星/走廊预览、更新顶部 HUD */
    static void update() {
        if (!active) {
            if (hudRoot != null && hudRoot.visible) hudRoot.visible = false;
            return;
        }
        if (Vars.headless || activeConsole == null || activeConsole.dead() || !activeConsole.isValid()
                || Vars.state == null || Vars.state.isMenu() || Vars.world == null
                || Vars.world.unitWidth() <= 0f || Vars.world.unitHeight() <= 0f
                || (Vars.player != null && Vars.player.team() != activeConsole.team)) {
            reset();
            return;
        }

        // 防止选点期间误放置方块
        if (Vars.control != null && Vars.control.input != null && Vars.control.input.block != null) {
            Vars.control.input.block = null;
        }

        // 等打开按钮的左键释放后再进入可点击确认状态
        if (!armed && Core.input != null && !Core.input.keyDown(KeyCode.mouseLeft)) {
            armed = true;
        }

        // 快捷键：Esc 取消；R 切走廊；右键取消
        boolean keyboardBusy = Core.scene != null && Core.scene.hasKeyboard();
        boolean mouseOnUi = Core.scene != null && Core.scene.hasMouse()
                && Core.input != null
                && Core.scene.hit(Core.input.mouseX(), Core.input.mouseY(), true) != inputShield;
        boolean dialogOpen = Core.scene != null && Core.scene.hasDialog();

        if (!keyboardBusy && Core.input != null) {
            if (Core.input.keyTap(KeyCode.escape)) {
                cancel(true);
                return;
            }
            if (Core.input.keyTap(KeyCode.r) && activeConsole.selectedOrbit != SatelliteConsole.ORBIT_GEO) {
                activeConsole.planCorridor = (activeConsole.planCorridor + 1) % SatelliteManager.CORRIDOR_COUNT;
                if (Sounds.click != null) Sounds.click.play(0.5f);
            }
        }
        if (inputShield == null && armed && !mouseOnUi && !dialogOpen && Core.input != null && Core.input.keyTap(KeyCode.mouseRight)) {
            cancel(true);
            return;
        }

        // 计算光标世界坐标与智能吸附点
        float worldW = Vars.world.unitWidth();
        float worldH = Vars.world.unitHeight();
        boolean rawTileMode = refreshSnapAtCursor();
        float snapX = lastSnapX;
        float snapY = lastSnapY;
        int tx = lastSnapTx;
        int ty = lastSnapTy;
        Building snappedBuild = lastSnappedBuild;

        // 左键确认落点（兜底：若 inputShield 未挂载则在此处理）
        if (inputShield == null && armed && !mouseOnUi && !dialogOpen && Core.input != null && Core.input.keyTap(KeyCode.mouseLeft)) {
            confirmTarget(snapX, snapY, tx, ty, snappedBuild);
            return;
        }

        // 绘制世界空间预览（仅当无模态弹窗遮挡时）
        if (!dialogOpen) {
            drawWorldPreview(snapX, snapY, tx, ty, snappedBuild, worldW, worldH);
        }

        // 更新顶部非阻塞 HUD 条
        updateHud(tx, ty, snappedBuild, rawTileMode);
    }

    /** 实时计算当前光标对应的吸附落点并写入 lastSnap*，返回是否处于原始格点模式（未启用建筑吸附） */
    private static boolean refreshSnapAtCursor() {
        float worldW = Vars.world.unitWidth();
        float worldH = Vars.world.unitHeight();
        Vec2 m = Core.input == null ? Tmp.v1.set(worldW * 0.5f, worldH * 0.5f) : Core.input.mouseWorld();
        float clampedMX = Mathf.clamp(m.x, 0f, worldW);
        float clampedMY = Mathf.clamp(m.y, 0f, worldH);

        boolean defaultSnapBuilding = Core.settings == null || Core.settings.getBool("satellite.pickSnapBuilding", true);
        boolean shiftHeld = Core.input != null && Core.input.shift();
        boolean snapBuilding = defaultSnapBuilding != shiftHeld;
        Building snappedBuild = null;
        if (snapBuilding) {
            Building b = Vars.world.buildWorld(clampedMX, clampedMY);
            if (b != null && b.isValid() && canSnapBuilding(b)) {
                snappedBuild = b;
            }
        }

        float snapX;
        float snapY;
        int tx;
        int ty;
        if (snappedBuild != null) {
            snapX = Mathf.clamp(snappedBuild.x, 0f, worldW);
            snapY = Mathf.clamp(snappedBuild.y, 0f, worldH);
            tx = Mathf.clamp(snappedBuild.tileX(), 0, Math.max(0, Vars.world.width() - 1));
            ty = Mathf.clamp(snappedBuild.tileY(), 0, Math.max(0, Vars.world.height() - 1));
        } else {
            tx = Mathf.clamp(Math.round(clampedMX / 8f), 0, Math.max(0, Vars.world.width() - 1));
            ty = Mathf.clamp(Math.round(clampedMY / 8f), 0, Math.max(0, Vars.world.height() - 1));
            snapX = Mathf.clamp(tx * 8f, 0f, worldW);
            snapY = Mathf.clamp(ty * 8f, 0f, worldH);
        }

        lastSnapX = snapX;
        lastSnapY = snapY;
        lastSnapTx = tx;
        lastSnapTy = ty;
        lastSnappedBuild = snappedBuild;
        return !snapBuilding;
    }

    /** 迷雾安全判定：己方建筑或无迷雾局的建筑允许吸附并显示名称；开启迷雾时不透视敌方建筑 */
    private static boolean canSnapBuilding(Building b) {
        if (b == null || activeConsole == null) return false;
        if (b.team == activeConsole.team) return true;
        return Vars.state == null || Vars.state.rules == null || !Vars.state.rules.fog;
    }

    private static void drawWorldPreview(float snapX, float snapY, int tx, int ty,
                                         Building snappedBuild, float worldW, float worldH) {
        int planOrbit = activeConsole.selectedOrbit;
        int planType = activeConsole.boundType();
        boolean allowed = SatelliteConsole.orbitAllowed(planType, planOrbit);
        boolean isLoic = planType == SatelliteLauncher.TYPE_ION;
        Color accent = allowed ? SatelliteTrajectory.LAUNCH_PREVIEW_COLOR : SatelliteTrajectory.ATTACK_COLOR;
        float zoomScl = SatelliteTrajectory.cameraWorldScale();
        float pulse = 1f + 0.12f * Mathf.sin(Time.time * 0.14f);

        float prevZ = Draw.z();
        Draw.z(Layer.overlayUI + 1.6f);

        // 0) 若已有旧目标点，画一枚淡灰参考十字方便对比微调
        if (activeConsole.planHasTarget) {
            float ox = activeConsole.planTargetX;
            float oy = activeConsole.planTargetY;
            float or = 7f * zoomScl;
            Draw.color(SatelliteUiTheme.COL_DIM, 0.55f);
            Lines.stroke(1.2f * zoomScl);
            Lines.circle(ox, oy, or);
            Lines.line(ox - or * 1.4f, oy, ox + or * 1.4f, oy);
            Lines.line(ox, oy - or * 1.4f, ox, oy + or * 1.4f);
        }

        // 1) 移动轨道：实时解析过顶走廊并在世界空间画出未来轨线与实际过顶位置
        float passX = snapX;
        float passY = snapY;
        if (planOrbit != SatelliteConsole.ORBIT_GEO) {
            float inset = SatelliteManager.scanInset(planOrbit);
            float reqLead = SatelliteManager.plannedLeadSec(
                    planOrbit, activeConsole.planTimingMode, activeConsole.planDelaySec, worldW, worldH);
            SatelliteManager.solveCorridor(planOrbit, snapX, snapY, activeConsole.planCorridor,
                    worldW, worldH, inset, reqLead, tmpSol);
            float duPerSec = 60f / SatelliteManager.orbitPeriod(planOrbit);
            float previewDur = Math.max(SatelliteTrajectory.PREVIEW_SECONDS, tmpSol.leadSec + 18f);

            // 轨道预览曲线（暗底描边 + 翠绿亮线）
            SatelliteTrajectory.sampleTrack(planOrbit, tmpSol.uLaunch, tmpSol.waveOffset, tmpSol.orbitDir,
                    0f, previewDur, SatelliteTrajectory.SAMPLE_STEP, duPerSec, worldW, worldH, inset,
                    (x1, y1, x2, y2, tMid, uMid, pres, idx) -> {
                        if ((idx & 2) == 2) return; // 清晰长虚线区分预览轨与实飞轨
                        float visFade = 0.24f + 0.76f * pres;
                        float taper = SatelliteTrajectory.horizonAlpha(tMid, previewDur);
                        float a = 0.86f * visFade * taper;
                        if (a < 0.04f) return;
                        Draw.color(Color.black, a * 0.45f);
                        Lines.stroke(3.0f * zoomScl);
                        Lines.line(x1, y1, x2, y2);
                        Draw.color(accent, a);
                        Lines.stroke(1.5f * zoomScl);
                        Lines.line(x1, y1, x2, y2);
                    }, null);

            // 沿预览轨每隔 15s 画方向箭头
            for (float t = 12f; t <= Math.min(50f, previewDur - 4f); t += 16f) {
                float u = tmpSol.uLaunch + tmpSol.orbitDir * t * duPerSec;
                float px = SatelliteManager.scanXAt(planOrbit, u, tmpSol.waveOffset, worldW, inset);
                float py = SatelliteManager.scanYAt(planOrbit, u, tmpSol.waveOffset, worldH, inset);
                float pres = SatelliteManager.presence(planOrbit, u);
                if (pres < 0.15f) continue;
                float ang = OrbitSatelliteController.tangentAngle(
                        planOrbit, u, tmpSol.waveOffset, tmpSol.orbitDir, worldW, worldH, inset);
                Draw.color(Color.black, 0.50f);
                SatelliteTrajectory.drawChevron(px, py, ang, 6.2f * zoomScl, 3.0f * zoomScl);
                Draw.color(accent, 0.90f);
                SatelliteTrajectory.drawChevron(px, py, ang, 6.2f * zoomScl, 1.6f * zoomScl);
            }

            // 计算实际解析过顶星下点（当地图边缘触发正弦包络钳制时，可能与鼠标点略有偏移）
            float uHit = tmpSol.uLaunch + tmpSol.orbitDir * tmpSol.leadSec * duPerSec;
            passX = SatelliteManager.scanXAt(planOrbit, uHit, tmpSol.waveOffset, worldW, inset);
            passY = SatelliteManager.scanYAt(planOrbit, uHit, tmpSol.waveOffset, worldH, inset);

            // 覆盖/打击范围虚线圆（以实际过顶星下点为圆心，直观验证是否罩住目标点）
            float radiusPx = isLoic
                    ? SatelliteUnits.ION_RANGE_TILES * 8f
                    : SatelliteManager.coverageRadius(planOrbit);
            Color ringCol = isLoic ? SatelliteTrajectory.ATTACK_COLOR : accent;
            SatelliteTrajectory.drawDashedCircle(passX, passY, radiusPx, ringCol,
                    0.56f, 1.5f * zoomScl, 44);

            // 若边缘包络钳制导致过顶星下点与目标点相距 > 1.5 格，画出偏移连线与过顶菱形标
            if (Mathf.dst2(passX, passY, snapX, snapY) > 12f * 12f) {
                SatelliteTrajectory.drawWorldDashedLine(passX, passY, snapX, snapY,
                        SatelliteUiTheme.COL_AMBER, 0.78f, 1.3f * zoomScl, 8f * zoomScl);
                Draw.color(SatelliteUiTheme.COL_AMBER, 0.92f);
                Lines.stroke(1.5f * zoomScl);
                Lines.poly(passX, passY, 4, 7.5f * zoomScl, 45f);
            }
        }

        // 2) LOIC 额外在目标落点画 10 格离子炮溅射半径虚线环，辅助精确瞄准核心/炮塔群
        if (isLoic) {
            SatelliteTrajectory.drawDashedCircle(snapX, snapY, SatelliteUnits.ION_RADIUS_TILES * 8f,
                    SatelliteTrajectory.ATTACK_COLOR, 0.72f, 1.35f * zoomScl, 24);
        }

        // 3) 吸附建筑高亮框 或 1 格精确方块框
        if (snappedBuild != null && snappedBuild.block != null) {
            Drawf.select(snappedBuild.x, snappedBuild.y, snappedBuild.block.size * 4f + 2f, accent);
        } else {
            Draw.color(Color.black, 0.55f);
            Lines.stroke(2.4f);
            Lines.rect(snapX - 4f, snapY - 4f, 8f, 8f);
            Draw.color(accent, 0.92f);
            Lines.stroke(1.2f);
            Lines.rect(snapX - 4f, snapY - 4f, 8f, 8f);
        }

        // 4) 中心精准十字准星 + 脉冲外环
        float ringR = 11f * zoomScl * pulse;
        float armIn = 4.5f * zoomScl;
        float armOut = 18f * zoomScl;
        Draw.color(Color.black, 0.58f);
        Lines.stroke(3.0f * zoomScl);
        Lines.circle(snapX, snapY, ringR);
        Lines.line(snapX - armOut, snapY, snapX - armIn, snapY);
        Lines.line(snapX + armIn, snapY, snapX + armOut, snapY);
        Lines.line(snapX, snapY - armOut, snapX, snapY - armIn);
        Lines.line(snapX, snapY + armIn, snapX, snapY + armOut);

        Draw.color(accent, 0.96f);
        Lines.stroke(1.5f * zoomScl);
        Lines.circle(snapX, snapY, ringR);
        Lines.line(snapX - armOut, snapY, snapX - armIn, snapY);
        Lines.line(snapX + armIn, snapY, snapX + armOut, snapY);
        Lines.line(snapX, snapY - armOut, snapX, snapY - armIn);
        Lines.line(snapX, snapY + armIn, snapX, snapY + armOut);
        Draw.color(Color.white, 0.95f);
        Fill.circle(snapX, snapY, 1.8f * zoomScl);

        // 5) 准星旁紧凑坐标/建筑标牌
        String corrTag = planOrbit == SatelliteConsole.ORBIT_GEO
                ? "GEO"
                : CORRIDOR_LABELS[SatelliteManager.clampCorridor(activeConsole.planCorridor)];
        String badgeText;
        if (snappedBuild != null && snappedBuild.block != null) {
            badgeText = snappedBuild.block.localizedName + " (" + tx + ", " + ty + ") · " + corrTag;
        } else {
            badgeText = "(" + tx + ", " + ty + ") · " + corrTag;
        }
        SatelliteTrajectory.drawWorldBadge(badgeText, snapX, snapY + 24f * zoomScl, accent, 0.95f, zoomScl * 0.92f);

        Lines.stroke(1f);
        Draw.reset();
        Draw.z(prevZ);
    }

    private static void updateHud(int tx, int ty, Building snappedBuild, boolean rawTileMode) {
        if (hudRoot == null) return;
        int planOrbit = activeConsole.selectedOrbit;
        boolean isGeo = planOrbit == SatelliteConsole.ORBIT_GEO;

        hudTitleLabel.setText("[#66e38f]" + Core.bundle.format(
                "block.silicon-satellite-console.ui.worldPick.title",
                SatelliteConsole.orbitKeyShort(planOrbit)) + "[]");

        String snapLabel;
        if (snappedBuild != null && snappedBuild.block != null) {
            snapLabel = "[#6fd8ff]" + snappedBuild.block.localizedName + "[]";
        } else {
            snapLabel = "[#7c8ea3]" + Core.bundle.get(rawTileMode
                    ? "block.silicon-satellite-console.ui.worldPick.tileExact"
                    : "block.silicon-satellite-console.ui.worldPick.tileCenter") + "[]";
        }
        hudCursorLabel.setText(Core.bundle.format(
                "block.silicon-satellite-console.ui.worldPick.cursor", tx, ty, snapLabel));

        int curCorr = SatelliteManager.clampCorridor(activeConsole.planCorridor);
        for (int c = 0; c < hudCorridorBtns.length; c++) {
            TextButton cb = hudCorridorBtns[c];
            if (cb == null) continue;
            cb.setDisabled(isGeo);
            boolean want = !isGeo && curCorr == c;
            if (cb.isChecked() != want) cb.setChecked(want);
        }

        hudRoot.visible = true;
        float x = Core.graphics.getWidth() * 0.5f - hudRoot.getWidth() * 0.5f;
        float y = Core.graphics.getHeight() - hudRoot.getHeight() - 54f;
        hudRoot.setPosition(
                Mathf.round(Mathf.clamp(x, 8f, Math.max(8f, Core.graphics.getWidth() - hudRoot.getWidth() - 8f))),
                Mathf.round(Mathf.clamp(y, 8f, Math.max(8f, Core.graphics.getHeight() - hudRoot.getHeight() - 8f))));
    }

    private static void clearHeldBlockAndConfig() {
        if (Vars.control == null || Vars.control.input == null) return;
        Vars.control.input.block = null;
        if (Vars.control.input.config != null) {
            Vars.control.input.config.hideConfig();
        }
    }
}
