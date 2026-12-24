package silicon.util;

import arc.Core;
import arc.Events;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.GlyphLayout;
import arc.graphics.g2d.Lines;
import arc.input.KeyCode;
import arc.math.Angles;
import arc.math.Mathf;
import arc.math.geom.Vec2;
import arc.scene.ui.layout.Scl;
import arc.struct.IntSeq;
import arc.struct.IntSet;
import arc.util.Align;
import arc.util.Time;
import arc.util.Tmp;
import mindustry.Vars;
import mindustry.game.EventType;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.graphics.Layer;
import mindustry.ui.Fonts;
import silicon.content.SatelliteUnits;
import silicon.world.blocks.satellite.SatelliteConsole;
import silicon.world.blocks.satellite.SatelliteLauncher;

/**
 * 卫星轨迹预览与共享星下点采样引擎：
 * <ul>
 *   <li>鼠标悬停或控制台钉选本队在轨卫星时，在世界画面绘制 ±50 秒高精度星下点轨迹；</li>
 *   <li>采用子秒步长采样 + 精确回绕边裁剪（消除地图边缘断口）+ 时间衰减渐变 + 暗底描边 + 缩放自适应线宽；</li>
 *   <li>过去段虚线冷色、未来段实线暖色并配流动方向脉冲、10 秒刻度箭头与时间标牌、边缘进出传送标记；</li>
 *   <li>同时提供零分配纯数学采样与最近点投影工具，供控制台「轨道战术雷达」共用（实飞轨 + 发射预览轨 + 悬停时间轴测距）。</li>
 * </ul>
 */
public class SatelliteTrajectory {
    /** 预览的时间半窗（秒）：向前向后各这么多 */
    public static final float PREVIEW_SECONDS = 50f;
    /** 世界视图采样步长（秒）：子秒采样，正弦波峰/波谷圆滑无折角 */
    public static final float SAMPLE_STEP = 0.4f;
    /** 战术雷达采样步长（秒）：兼顾平滑与性能 */
    public static final float RADAR_SAMPLE_STEP = 0.5f;
    /** 悬停判定基础容差（世界像素，叠加在卫星视觉尺寸之上，并随镜头缩放自适应放宽） */
    public static final float HOVER_PAD = 6f;
    /** 未来时间节点刻度步长（秒） */
    public static final float TIME_TICK_INTERVAL = 10f;
    /** 悬停卫星前瞻足迹虚线环的时间偏移（秒） */
    public static final float FUTURE_FOOTPRINT_SEC = 25f;

    /** 过去段（冷色，与定位器的青蓝同族） */
    public static final Color PAST_COLOR = Color.valueOf("6fd8ff");
    /** 未来段（暖色，与拦截塔的锁定色同族） */
    public static final Color FUTURE_COLOR = Color.valueOf("ffb35c");
    /** 覆盖圆（与信号覆盖同一色系：表示"这颗卫星此刻能罩到哪"） */
    public static final Color RANGE_COLOR = Color.valueOf("9dc3ff");
    /** 攻击范围色（LOIC 的武器射程；与信号覆盖的冷色区分开） */
    public static final Color ATTACK_COLOR = Color.valueOf("ff5a4a");
    /** 发射轨道预览色（翠绿，与在轨黄/蓝区分） */
    public static final Color LAUNCH_PREVIEW_COLOR = Color.valueOf("66e38f");

    /** 复用的文字度量对象（避免每帧分配） */
    private static final GlyphLayout labelLayout = new GlyphLayout();
    /** 复用回调的脉冲位置缓冲 */
    private static final WrapPortal[] portalBuf = new WrapPortal[6];
    private static int portalCount = 0;

    static {
        for (int i = 0; i < portalBuf.length; i++) {
            portalBuf[i] = new WrapPortal();
        }
    }

    /** 单次跨越地图回绕边界的事件（供世界视图与战术雷达绘制边缘进出标） */
    public static final class WrapPortal {
        public float exitX, exitY;
        public float entryX, entryY;
        public float tCross;
        public boolean future;
        public boolean wrapX;
        public int dir = 1;
    }

    /** 雷达悬停轨迹测距的命中结果（零分配复用对象） */
    public static final class TrackHit {
        public boolean hit;
        public float tSec;
        public float x, y;
        public float u;
        public float presence;
        public float angle;
        public float dist;

        public void clear() {
            hit = false;
            tSec = 0f;
            x = y = u = presence = angle = 0f;
            dist = Float.MAX_VALUE;
        }
    }

    /** 轨迹折线段消费回调（供世界绘制与雷达绘制共用同一套精确回绕裁剪逻辑） */
    public interface SegmentConsumer {
        void accept(float x1, float y1, float x2, float y2,
                    float tMid, float uMid, float presenceMid, int stepIndex);
    }

    /** 跨越回绕边界时的回调（可选，可为 null） */
    public interface WrapConsumer {
        void accept(float exitX, float exitY, float entryX, float entryY, float tCross, boolean wrapX);
    }

    /** 当前悬停的卫星（每帧刷新；null = 鼠标没指向卫星） */
    private static Unit hoveredUnit = null;
    /** 玩家在控制台里「钉选」的卫星 unitId 集合：无需悬停，持续在世界画面绘制 ±50s 轨迹与覆盖/射程 */
    private static final IntSet pinnedUnits = new IntSet();
    /** 清理失效钉选用的临时缓冲（避免每帧分配） */
    private static final IntSeq pruneBuf = new IntSeq();

    /** 当前悬停的卫星，供其他系统查询 */
    public static Unit hovered() {
        return hoveredUnit;
    }

    /** 某颗卫星是否已被钉选持续显示轨迹 */
    public static boolean isPinned(int unitId) {
        return pinnedUnits.contains(unitId);
    }

    /** 切换某颗卫星的轨迹钉选状态，返回切换后的状态（true = 已钉选） */
    public static boolean togglePin(int unitId) {
        if (pinnedUnits.contains(unitId)) {
            pinnedUnits.remove(unitId);
            return false;
        }
        pinnedUnits.add(unitId);
        return true;
    }

    /** 取消全部轨迹钉选（换图/读档或一键清空时调用） */
    public static void clearPins() {
        pinnedUnits.clear();
        WorldLaunchPicker.reset();
    }

    /** 当前已钉选的卫星数 */
    public static int pinnedCount() {
        return pinnedUnits.size;
    }

    public static void init() {
        Events.on(EventType.ClientLoadEvent.class, e -> WorldLaunchPicker.initHud());
        Events.run(EventType.Trigger.drawOver, SatelliteTrajectory::update);
    }

    /**
     * 判断观察者队伍是否有权预览某颗卫星的世界轨迹/覆盖圈。
     * 仅允许预览己方在轨卫星（无玩家上下文如无头测试传 null 时放行），
     * 防止在多人对抗中通过鼠标悬停直接透视敌方卫星的 ±50s 航迹、信号覆盖或 LOIC 射程。
     */
    public static boolean canPreview(Unit u, mindustry.game.Team viewerTeam) {
        if (u == null || !u.isValid() || !SatelliteUnits.isSatellite(u)) return false;
        return viewerTeam == null || u.team == viewerTeam;
    }

    /**
     * 时间衰减透明度曲线（纯函数）：t = 0 时为 1.0，随 |t| 趋近 maxSec 平滑衰减至 0.24，
     * 避免轨迹在 ±50 秒处生硬截断。
     */
    public static float horizonAlpha(float tSec, float maxSec) {
        if (maxSec <= 0f) return 1f;
        float ratio = Mathf.clamp(Math.abs(tSec) / maxSec, 0f, 1f);
        return 1f - 0.76f * (float) Math.pow(ratio, 1.35);
    }

    /**
     * 判断相邻采样点是否在同一条连续轨迹段内（未跨越主回绕轴：LEO/MEO 查 X 轴，SSO 查 Y 轴）。
     */
    public static boolean isSegmentContiguous(int orbit, float prevX, float prevY,
                                              float x, float y, float worldW, float worldH) {
        if (Float.isNaN(prevX) || Float.isNaN(prevY)) return false;
        boolean wrapX = orbit != SatelliteConsole.ORBIT_SSO;
        float wrapLimit = (wrapX ? worldW : worldH) * 0.5f;
        return wrapX ? Math.abs(x - prevX) < wrapLimit : Math.abs(y - prevY) < wrapLimit;
    }

    /** 精确采样一段轨迹（默认波偏 0、顺行 +1，向后兼容旧签名） */
    public static void sampleTrack(int orbit, float u0, float fromSec, float toSec,
                                   float stepSec, float duPerSecond,
                                   float worldW, float worldH, float inset,
                                   SegmentConsumer segConsumer, WrapConsumer wrapConsumer) {
        sampleTrack(orbit, u0, 0f, 1, fromSec, toSec, stepSec, duPerSecond,
                worldW, worldH, inset, segConsumer, wrapConsumer);
    }

    /**
     * 精确采样一段广义轨迹（支持波偏 waveOffset 与顺/逆行方向 orbitDir）：
     * 顺行（+1）在右侧/上侧离场、左侧/下侧重入；逆行（-1）在左侧/下侧离场、右侧/上侧重入。
     */
    public static void sampleTrack(int orbit, float u0, float waveOffset, int orbitDir,
                                   float fromSec, float toSec,
                                   float stepSec, float duPerSecond,
                                   float worldW, float worldH, float inset,
                                   SegmentConsumer segConsumer, WrapConsumer wrapConsumer) {
        if (orbit == SatelliteConsole.ORBIT_GEO || stepSec <= 0f || toSec <= fromSec || duPerSecond <= 0f) return;
        if (worldW <= 0f || worldH <= 0f) return;

        int dir = orbitDir < 0 ? -1 : 1;
        float signedDu = dir * duPerSecond;
        boolean wrapX = orbit != SatelliteConsole.ORBIT_SSO;
        float prevT = fromSec;
        float prevU = u0 + prevT * signedDu;
        float prevX = SatelliteManager.scanXAt(orbit, prevU, waveOffset, worldW, inset);
        float prevY = SatelliteManager.scanYAt(orbit, prevU, waveOffset, worldH, inset);
        float prevFloor = (float) Math.floor(prevU);
        int stepIndex = 0;

        float t = fromSec;
        while (t < toSec - 1e-4f) {
            float nextT = Math.min(toSec, t + stepSec);
            float nextU = u0 + nextT * signedDu;
            float nextX = SatelliteManager.scanXAt(orbit, nextU, waveOffset, worldW, inset);
            float nextY = SatelliteManager.scanYAt(orbit, nextU, waveOffset, worldH, inset);
            float nextFloor = (float) Math.floor(nextU);

            if (nextFloor != prevFloor && nextU != prevU) {
                // 顺行跨越 k = nextFloor (prevU < k <= nextU)；逆行跨越 k = prevFloor (nextU < k <= prevU)
                float k = (dir > 0) ? nextFloor : prevFloor;
                float frac = Mathf.clamp((k - prevU) / (nextU - prevU), 0f, 1f);
                float tCross = prevT + (nextT - prevT) * frac;
                float exitX, exitY, entryX, entryY;
                if (wrapX) {
                    float crossY = Mathf.clamp(SatelliteManager.scanYAt(orbit, k, waveOffset, worldH, inset), 0f, worldH);
                    exitX = dir > 0 ? worldW : 0f;
                    exitY = crossY;
                    entryX = dir > 0 ? 0f : worldW;
                    entryY = crossY;
                } else {
                    float crossX = Mathf.clamp(SatelliteManager.scanXAt(orbit, k, waveOffset, worldW, inset), 0f, worldW);
                    exitX = crossX;
                    exitY = dir > 0 ? worldH : 0f;
                    entryX = crossX;
                    entryY = dir > 0 ? 0f : worldH;
                }

                float eps = dir > 0 ? -1e-4f : 1e-4f;
                if (segConsumer != null && Mathf.dst2(prevX, prevY, exitX, exitY) > 1e-4f) {
                    float uMid = 0.5f * (prevU + k + eps);
                    segConsumer.accept(prevX, prevY, exitX, exitY,
                            0.5f * (prevT + tCross), uMid,
                            SatelliteManager.presence(orbit, uMid), stepIndex);
                }
                if (wrapConsumer != null) {
                    wrapConsumer.accept(exitX, exitY, entryX, entryY, tCross, wrapX);
                }
                if (segConsumer != null && Mathf.dst2(entryX, entryY, nextX, nextY) > 1e-4f) {
                    float uMid = 0.5f * (k - eps + nextU);
                    segConsumer.accept(entryX, entryY, nextX, nextY,
                            0.5f * (tCross + nextT), uMid,
                            SatelliteManager.presence(orbit, uMid), stepIndex);
                }
            } else if (segConsumer != null && isSegmentContiguous(orbit, prevX, prevY, nextX, nextY, worldW, worldH)) {
                float uMid = 0.5f * (prevU + nextU);
                segConsumer.accept(prevX, prevY, nextX, nextY,
                        0.5f * (prevT + nextT), uMid,
                        SatelliteManager.presence(orbit, uMid), stepIndex);
            }

            prevT = nextT;
            prevU = nextU;
            prevX = nextX;
            prevY = nextY;
            prevFloor = nextFloor;
            t = nextT;
            stepIndex++;
        }
    }

    /** 悬停轨迹测距（默认波偏 0、顺行 +1，向后兼容旧签名） */
    public static boolean nearestPointOnTrack(int orbit, float u0, float fromSec, float toSec,
                                              float duPerSecond, float worldW, float worldH, float inset,
                                              float qx, float qy, float maxWorldDst, TrackHit out) {
        return nearestPointOnTrack(orbit, u0, 0f, 1, fromSec, toSec, duPerSecond,
                worldW, worldH, inset, qx, qy, maxWorldDst, out);
    }

    /** 广义轨迹最近点投影（支持波偏 waveOffset 与顺/逆行方向 orbitDir） */
    public static boolean nearestPointOnTrack(int orbit, float u0, float waveOffset, int orbitDir,
                                              float fromSec, float toSec,
                                              float duPerSecond, float worldW, float worldH, float inset,
                                              float qx, float qy, float maxWorldDst, TrackHit out) {
        out.clear();
        if (orbit == SatelliteConsole.ORBIT_GEO || duPerSecond <= 0f || maxWorldDst <= 0f) return false;
        if (worldW <= 0f || worldH <= 0f) return false;

        int dir = orbitDir < 0 ? -1 : 1;
        float signedDu = dir * duPerSecond;
        float bestDst2 = maxWorldDst * maxWorldDst;
        float bestT = Float.NaN;
        float step = 0.5f;
        for (float t = fromSec; t <= toSec + 1e-4f; t += step) {
            float tc = Math.min(t, toSec);
            float u = u0 + tc * signedDu;
            float sx = SatelliteManager.scanXAt(orbit, u, waveOffset, worldW, inset);
            float sy = SatelliteManager.scanYAt(orbit, u, waveOffset, worldH, inset);
            float d2 = Mathf.dst2(sx, sy, qx, qy);
            if (d2 < bestDst2) {
                bestDst2 = d2;
                bestT = tc;
            }
        }
        if (Float.isNaN(bestT)) return false;

        float lo = Math.max(fromSec, bestT - step);
        float hi = Math.min(toSec, bestT + step);
        float fineStep = 0.08f;
        for (float t = lo; t <= hi + 1e-4f; t += fineStep) {
            float tc = Math.min(t, hi);
            float u = u0 + tc * signedDu;
            float sx = SatelliteManager.scanXAt(orbit, u, waveOffset, worldW, inset);
            float sy = SatelliteManager.scanYAt(orbit, u, waveOffset, worldH, inset);
            float d2 = Mathf.dst2(sx, sy, qx, qy);
            if (d2 < bestDst2) {
                bestDst2 = d2;
                bestT = tc;
            }
        }

        float bestU = u0 + bestT * signedDu;
        out.hit = true;
        out.tSec = bestT;
        out.u = bestU;
        out.x = SatelliteManager.scanXAt(orbit, bestU, waveOffset, worldW, inset);
        out.y = SatelliteManager.scanYAt(orbit, bestU, waveOffset, worldH, inset);
        out.presence = SatelliteManager.presence(orbit, bestU);
        out.angle = OrbitSatelliteController.tangentAngle(orbit, bestU, waveOffset, dir, worldW, worldH, inset);
        out.dist = (float) Math.sqrt(bestDst2);
        return true;
    }

    /** 相机缩放自适应系数：拉远看全图时适当加粗线宽与标注，贴近看时保持精致不臃肿 */
    static float cameraWorldScale() {
        if (Core.camera == null || Core.graphics == null) return 1f;
        int gw = Math.max(1, Core.graphics.getWidth());
        float worldPerPx = Core.camera.width / gw;
        return Mathf.clamp(worldPerPx * Scl.scl(1f), 0.72f, 3.2f);
    }

    static void update() {
        mindustry.game.Team viewerTeam = Vars.player == null ? null : Vars.player.team();
        hoveredUnit = pick();
        int hoveredId = hoveredUnit == null ? -1 : hoveredUnit.id;
        boolean hoveredDrawn = false;

        // 世界画面快捷钉选：鼠标悬停在己方卫星上时，中键或 Shift+左键直接切换轨迹钉选（实景选点模式下让位）
        if (!WorldLaunchPicker.isActive() && hoveredUnit != null && Vars.state != null && !Vars.state.isMenu()
                && Core.scene != null && !Core.scene.hasMouse()
                && !Core.scene.hasKeyboard() && !Core.scene.hasDialog()
                && Core.input != null) {
            boolean quickPin = Core.input.keyTap(KeyCode.mouseMiddle)
                    || (Core.input.shift() && Core.input.keyTap(KeyCode.mouseLeft));
            if (quickPin) {
                boolean pinned = togglePin(hoveredUnit.id);
                if (!Vars.headless && mindustry.gen.Sounds.click != null) {
                    mindustry.gen.Sounds.click.play(0.55f);
                }
                if (Vars.ui != null) {
                    SatelliteManager.SatelliteRecord hr = SatelliteManager.recordOf(hoveredUnit.id);
                    String orbitShort = hr != null ? SatelliteConsole.orbitKeyShort(hr.orbit) : "";
                    String label = (hoveredUnit.type != null ? hoveredUnit.type.localizedName : "SAT")
                            + (orbitShort.isEmpty() ? "" : " · " + orbitShort);
                    Vars.ui.showInfoToast(Core.bundle.format(
                            pinned ? "satellite.trajectory.pinned" : "satellite.trajectory.unpinned", label), 2f);
                }
            }
        }

        if (pinnedUnits.size > 0 && Vars.state != null && !Vars.state.isMenu() && Vars.world != null) {
            pruneBuf.clear();
            IntSet.IntSetIterator it = pinnedUnits.iterator();
            while (it.hasNext) {
                int id = it.next();
                Unit u = Groups.unit.getByID(id);
                SatelliteManager.SatelliteRecord r = SatelliteManager.recordOf(id);
                if (u == null || !u.isValid() || r == null || !canPreview(u, viewerTeam)) {
                    pruneBuf.add(id);
                    continue;
                }
                boolean alsoHovered = (id == hoveredId);
                drawTrajectory(r, u, true, alsoHovered);
                if (alsoHovered) hoveredDrawn = true;
            }
            for (int i = 0; i < pruneBuf.size; i++) {
                pinnedUnits.remove(pruneBuf.get(i));
            }
        }

        if (hoveredUnit != null && !hoveredDrawn
                && (Core.settings == null || Core.settings.getBool("satellite.hoverTrajectory", true))) {
            SatelliteManager.SatelliteRecord r = SatelliteManager.recordOf(hoveredUnit.id);
            if (r != null) drawTrajectory(r, hoveredUnit, false, true);
        }

        if (viewerTeam != null && Vars.state != null && !Vars.state.isMenu() && Vars.world != null) {
            drawLoicManualOrders(viewerTeam, hoveredId);
            Unit playerUnit = Vars.player == null ? null : Vars.player.unit();
            if (playerUnit != null && playerUnit.isValid() && playerUnit.type == SatelliteUnits.ionLeo) {
                boolean rangeDrawn = pinnedUnits.contains(playerUnit.id) || hoveredId == playerUnit.id;
                drawLoicManualControlOverlay(playerUnit, rangeDrawn);
            }
        }

        // 实景地图精准发射选点覆层与交互
        WorldLaunchPicker.update();
    }

    /**
     * 玩家亲自接管 LOIC 卫星时的世界空间手操火控覆层：
     * <ul>
     *   <li>若未悬停/钉选，自动绘制 80 格射程边界圈；</li>
     *   <li>在实时截断落点绘制 10 格离子炮溅射半径预览圈与十字准星（无弹时切为灰色充能提示）；</li>
     *   <li>若鼠标正指向射程内敌方低轨卫星，切换为菱形对星锁定框，所见即所打。</li>
     * </ul>
     */
    private static void drawLoicManualControlOverlay(Unit loic, boolean rangeAlreadyDrawn) {
        float attackRange = SatelliteUnits.ION_RANGE_TILES * 8f;
        float splashRadius = SatelliteUnits.ION_RADIUS_TILES * 8f;
        float zoomScl = cameraWorldScale();
        LoicWeapon.State st = LoicWeapon.peekState(loic.id);
        float ammo = st != null ? st.ammo : SatelliteUnits.ION_MAGAZINE;
        boolean ready = ammo >= 1f;
        Color reticleCol = ready ? SatelliteUnits.ION_COL_MID : Color.gray;
        Color ringCol = ready ? ATTACK_COLOR : Color.gray;

        float prevZ = Draw.z();
        Draw.z(Layer.overlayUI + 1.4f);

        // 1) 射程圈（若该星未钉选/未悬停，帮玩家常显 80 格最大打击边界）
        if (!rangeAlreadyDrawn) {
            drawTacticalCircle(loic.x, loic.y, attackRange, ATTACK_COLOR, 0.58f, 1.5f * zoomScl, false, zoomScl);
        }

        // 2) 判断准星是否吸附到射程内合法敌方低轨卫星（与 LoicWeapon.shoot 使用同一函数）
        float rawAimX = loic.aimX();
        float rawAimY = loic.aimY();
        Unit aimedSat = LoicWeapon.findAimedSatellite(loic, loic.x, loic.y, rawAimX, rawAimY, attackRange);

        if (aimedSat != null) {
            float sx = aimedSat.x, sy = aimedSat.y;
            float pulse = 1f + 0.14f * Mathf.sin(Time.time * 0.22f);
            drawWorldDashedLine(loic.x, loic.y, sx, sy, ringCol, ready ? 0.78f : 0.42f, 1.5f * zoomScl, 12f * zoomScl);

            Draw.color(Color.black, 0.55f);
            Lines.stroke(3.4f * zoomScl);
            Lines.poly(sx, sy, 4, 16f * zoomScl * pulse, 0f);
            Draw.color(ringCol, ready ? 0.96f : 0.6f);
            Lines.stroke(1.9f * zoomScl);
            Lines.poly(sx, sy, 4, 16f * zoomScl * pulse, 0f);
            Lines.circle(sx, sy, 10.5f * zoomScl);
            drawWorldBadge(ready ? "SAT LOCK" : "RECHARGE " + (int) (ammo * 100f) + "%",
                    sx, sy + 22f * zoomScl, ringCol, 0.95f, zoomScl * 0.88f);
        } else {
            Vec2 impact = LoicWeapon.clampAimPoint(loic.x, loic.y, rawAimX, rawAimY, attackRange, Tmp.v1);
            float ix = impact.x, iy = impact.y;
            boolean clamped = Mathf.dst2(rawAimX, rawAimY, ix, iy) > 4f;

            // 炮口到实际落点的淡色虚线；若光标超射程，再补一段极淡虚线指示截断方向
            drawWorldDashedLine(loic.x, loic.y, ix, iy, reticleCol, ready ? 0.52f : 0.30f, 1.25f * zoomScl, 14f * zoomScl);
            if (clamped) {
                drawWorldDashedLine(ix, iy, rawAimX, rawAimY, Color.gray, 0.26f, 1.0f * zoomScl, 12f * zoomScl);
            }

            // 10 格爆炸溅射范围预览圈
            drawDashedCircle(ix, iy, splashRadius, ringCol, ready ? 0.55f : 0.28f, 1.35f * zoomScl, 32);

            // 中心落点十字准星
            float cr = 8.5f * zoomScl;
            Draw.color(Color.black, 0.52f);
            Lines.stroke(3.0f * zoomScl);
            Lines.circle(ix, iy, 10f * zoomScl);
            Draw.color(reticleCol, ready ? 0.94f : 0.60f);
            Lines.stroke(1.6f * zoomScl);
            Lines.circle(ix, iy, 10f * zoomScl);
            Lines.line(ix - cr, iy, ix + cr, iy);
            Lines.line(ix, iy - cr, ix, iy + cr);
            Fill.circle(ix, iy, 2.0f * zoomScl);

            if (!ready) {
                drawWorldBadge((int) (ammo * 100f) + "%", ix, iy + 18f * zoomScl, Color.lightGray, 0.9f, zoomScl * 0.85f);
            }
        }

        Lines.stroke(1f);
        Draw.reset();
        Draw.z(prevZ);
    }

    /** 在世界画面绘制本队 LOIC 当前生效的手动优先打击标定（地面 14 格打击区或敌方低轨卫星锁定环） */
    private static void drawLoicManualOrders(mindustry.game.Team viewerTeam, int hoveredId) {
        arc.struct.Seq<SatelliteManager.SatelliteRecord> list = SatelliteManager.satellites(viewerTeam);
        if (list == null || list.isEmpty()) return;
        float zoomScl = cameraWorldScale();
        float prevZ = Draw.z();
        boolean drewAny = false;

        for (SatelliteManager.SatelliteRecord r : list) {
            if (r.type != SatelliteLauncher.TYPE_ION) continue;
            LoicWeapon.State st = LoicWeapon.peekState(r.unitId);
            if (st == null || !st.hasManualOrder()) continue;
            Unit loic = Groups.unit.getByID(r.unitId);
            boolean emphasized = (r.unitId == hoveredId) || pinnedUnits.contains(r.unitId);

            if (!drewAny) {
                Draw.z(Layer.overlayUI + 1.2f);
                drewAny = true;
            }

            if (st.hasManualGround()) {
                float tx = st.manualTargetX, ty = st.manualTargetY;
                float pulse = 1f + 0.12f * Mathf.sin(Time.time * 0.14f);
                float rot = (Time.time * 0.9f) % 360f;
                float alpha = emphasized ? 0.90f : 0.62f;

                drawDashedCircle(tx, ty, LoicWeapon.MANUAL_ZONE_RADIUS, ATTACK_COLOR,
                        emphasized ? 0.55f : 0.30f, (emphasized ? 1.5f : 1.1f) * zoomScl, 32);

                Draw.color(Color.black, alpha * 0.5f);
                Lines.stroke(3.2f * zoomScl);
                Lines.circle(tx, ty, 11f * zoomScl * pulse);

                Draw.color(ATTACK_COLOR, alpha);
                Lines.stroke(1.8f * zoomScl);
                Lines.circle(tx, ty, 11f * zoomScl * pulse);
                Lines.arc(tx, ty, 16f * zoomScl, 0.18f, rot);
                Lines.arc(tx, ty, 16f * zoomScl, 0.18f, rot + 180f);

                float cr = 7.5f * zoomScl;
                Lines.line(tx - cr, ty, tx + cr, ty);
                Lines.line(tx, ty - cr, tx, ty + cr);
                Fill.circle(tx, ty, 2.2f * zoomScl);

                if (emphasized && loic != null && loic.isValid()) {
                    drawWorldDashedLine(loic.x, loic.y, tx, ty, ATTACK_COLOR, 0.65f, 1.4f * zoomScl, 10f * zoomScl);
                }
                drawWorldBadge("LOIC", tx, ty + 20f * zoomScl, ATTACK_COLOR, alpha, zoomScl * 0.85f);
            } else if (st.hasManualUnit()) {
                Unit tu = Groups.unit.getByID(st.manualTargetUnitId);
                if (tu == null || !tu.isValid()) continue;
                // 严格遵守定位器迷雾边界：敌星未被本队定位器上报时不绘制世界锁定标
                if (tu.team != viewerTeam && !SatelliteIntel.isReported(viewerTeam, tu, Time.time)) continue;

                float tx = tu.x, ty = tu.y;
                float pulse = 1f + 0.15f * Mathf.sin(Time.time * 0.18f);
                float alpha = emphasized ? 0.95f : 0.72f;

                Draw.color(Color.black, alpha * 0.5f);
                Lines.stroke(3.2f * zoomScl);
                Lines.poly(tx, ty, 4, 15f * zoomScl * pulse, 0f);
                Draw.color(ATTACK_COLOR, alpha);
                Lines.stroke(1.8f * zoomScl);
                Lines.poly(tx, ty, 4, 15f * zoomScl * pulse, 0f);
                Lines.circle(tx, ty, 10.5f * zoomScl);

                if (emphasized && loic != null && loic.isValid()) {
                    drawWorldDashedLine(loic.x, loic.y, tx, ty, ATTACK_COLOR, 0.72f, 1.5f * zoomScl, 10f * zoomScl);
                }
                drawWorldBadge("LOIC", tx, ty + 20f * zoomScl, ATTACK_COLOR, alpha, zoomScl * 0.85f);
            }
        }

        if (drewAny) {
            Lines.stroke(1f);
            Draw.reset();
            Draw.z(prevZ);
        }
    }

    static void drawWorldDashedLine(float x1, float y1, float x2, float y2,
                                    Color col, float alpha, float stroke, float dashLen) {
        float dist = Mathf.dst(x1, y1, x2, y2);
        if (dist < 4f || dashLen <= 0f) return;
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

    /** 鼠标下最近的己方卫星（缩放自适应判定窗，拉远全图也能顺手悬停；过滤敌方防航迹泄露） */
    static Unit pick() {
        if (Vars.state == null || Vars.state.isMenu() || Vars.world == null) return null;
        mindustry.game.Team viewerTeam = Vars.player == null ? null : Vars.player.team();
        Vec2 m = Core.input.mouseWorld();
        float zoomPad = 14f * cameraWorldScale();
        Unit best = null;
        float bestDst = Float.MAX_VALUE;
        for (Unit u : Groups.unit) {
            if (!canPreview(u, viewerTeam)) continue;
            float pad = Math.max(u.type.hitSize / 2f + HOVER_PAD, zoomPad);
            float dst = Mathf.dst(m.x, m.y, u.x, u.y);
            if (dst > pad || dst >= bestDst) continue;
            bestDst = dst;
            best = u;
        }
        return best;
    }

    static void drawTrajectory(SatelliteManager.SatelliteRecord r, Unit unit, boolean pinned, boolean hovered) {
        int orbit = r.orbit;
        if (Vars.world == null || Vars.world.unitWidth() <= 0 || Vars.world.unitHeight() <= 0) return;

        float w = Vars.world.unitWidth(), h = Vars.world.unitHeight();
        float inset = SatelliteManager.scanInset(orbit);
        float u0 = SatelliteManager.scanU(r);
        float x0 = SatelliteManager.scanX(r), y0 = SatelliteManager.scanY(r);
        float zoomScl = cameraWorldScale();

        float prevZ = Draw.z();
        Draw.z(Layer.overlayUI + 1f);

        boolean loic = (unit != null && unit.type == SatelliteUnits.ionLeo)
                || r.type == SatelliteLauncher.TYPE_ION;
        Color futureCol = loic ? Tmp.c3.set(FUTURE_COLOR).lerp(ATTACK_COLOR, 0.35f) : FUTURE_COLOR;

        if (orbit != SatelliteConsole.ORBIT_GEO) {
            float duPerSecond = 60f / SatelliteManager.orbitPeriod(orbit);
            float waveOffset = r.waveOffset;
            int dir = r.orbitDir < 0 ? -1 : 1;
            float baseAlpha = hovered ? 1.0f : 0.86f;
            portalCount = 0;

            // 1) 过去段（-50s ~ 0s）
            drawWorldSegment(orbit, u0, waveOffset, dir, -PREVIEW_SECONDS, 0f, duPerSecond, w, h, inset,
                    PAST_COLOR, (pinned && !hovered ? 0.50f : 0.62f) * baseAlpha, true, zoomScl, false);

            // 2) 未来段（0s ~ +50s）
            drawWorldSegment(orbit, u0, waveOffset, dir, 0f, PREVIEW_SECONDS, duPerSecond, w, h, inset,
                    futureCol, (pinned && !hovered ? 0.85f : 0.96f) * baseAlpha, false, zoomScl, true);

            // 3) 未来轨迹上的流动方向脉冲
            drawFlowPulse(orbit, u0, waveOffset, dir, duPerSecond, w, h, inset, futureCol, baseAlpha, zoomScl);

            // 4) 10 秒时间刻度节点 + 切线方向箭头 + 时间标牌
            drawTimeMilestones(orbit, u0, waveOffset, dir, duPerSecond, w, h, inset, futureCol, baseAlpha, hovered, zoomScl);

            // 5) 地图边缘回绕进出传送标
            drawWrapPortals(futureCol, baseAlpha, hovered, zoomScl);

            // 6) 信号覆盖圆
            if (!loic) {
                float covR = SatelliteManager.coverageRadius(r);
                drawTacticalCircle(x0, y0, covR, RANGE_COLOR, (pinned && !hovered ? 0.44f : 0.58f),
                        1.4f * zoomScl, true, zoomScl);
                if (hovered) {
                    float uFut = u0 + dir * FUTURE_FOOTPRINT_SEC * duPerSecond;
                    float fx = SatelliteManager.scanXAt(orbit, uFut, waveOffset, w, inset);
                    float fy = SatelliteManager.scanYAt(orbit, uFut, waveOffset, h, inset);
                    float fPres = SatelliteManager.presence(orbit, uFut);
                    if (fPres > 0.15f) {
                        drawDashedCircle(fx, fy, covR, RANGE_COLOR, 0.28f * fPres, 1.1f * zoomScl, 36);
                    }
                }
            }
        } else {
            // GEO 地球静止轨道：专属定点锁相双弧准星
            drawGeoReticle(x0, y0, pinned, hovered, zoomScl);
        }

        // 7) LOIC 武器攻击范围
        if (loic) {
            float attackRange = SatelliteUnits.ION_RANGE_TILES * 8f;
            drawTacticalCircle(x0, y0, attackRange, ATTACK_COLOR, pinned && !hovered ? 0.72f : 0.88f,
                    2.0f * zoomScl, false, zoomScl);
            Draw.color(ATTACK_COLOR, 0.30f);
            Lines.stroke(1.0f * zoomScl);
            Lines.circle(x0, y0, Math.max(4f, attackRange - 3.5f * zoomScl));
            if (hovered && orbit != SatelliteConsole.ORBIT_GEO) {
                float duPerSecond = 60f / SatelliteManager.orbitPeriod(orbit);
                int dir = r.orbitDir < 0 ? -1 : 1;
                float uFut = u0 + dir * FUTURE_FOOTPRINT_SEC * duPerSecond;
                float fx = SatelliteManager.scanXAt(orbit, uFut, r.waveOffset, w, inset);
                float fy = SatelliteManager.scanYAt(orbit, uFut, r.waveOffset, h, inset);
                float fPres = SatelliteManager.presence(orbit, uFut);
                if (fPres > 0.15f) {
                    drawDashedCircle(fx, fy, attackRange, ATTACK_COLOR, 0.38f * fPres, 1.25f * zoomScl, 40);
                }
            }
        }

        // 8) 当前位置中心标环 + 卫星紧凑身份标牌
        Draw.color(Color.black, 0.55f);
        Lines.stroke(3.4f * zoomScl);
        Lines.circle(x0, y0, (pinned ? 9.5f : 7.5f) * zoomScl);
        Draw.color(pinned ? futureCol : Color.white, 1f);
        Lines.stroke(1.9f * zoomScl);
        Lines.circle(x0, y0, (pinned ? 9.5f : 7.5f) * zoomScl);
        if (pinned) {
            Draw.color(Color.white, 0.95f);
            Lines.stroke(1.1f * zoomScl);
            Lines.poly(x0, y0, 4, 13.5f * zoomScl, 45f);
        }

        if (hovered) {
            String orbitShort = SatelliteConsole.orbitKeyShort(orbit);
            String tag;
            if (loic) {
                LoicWeapon.State st = LoicWeapon.peekState(r.unitId);
                int ammo = st == null ? (int) SatelliteUnits.ION_MAGAZINE : (int) st.ammo;
                tag = "LOIC · " + ammo + "/" + (int) SatelliteUnits.ION_MAGAZINE + (pinned ? " [PIN]" : "");
            } else {
                String code = (r.code == null || r.code.isEmpty()) ? "----" : r.code;
                tag = orbitShort + " · " + code + (pinned ? " [PIN]" : "");
            }
            drawWorldBadge(tag, x0, y0 + 18f * zoomScl, loic ? ATTACK_COLOR : futureCol, 0.95f, zoomScl);
        }

        Lines.stroke(1f);
        Draw.reset();
        Draw.z(prevZ);
    }

    /** 绘制带暗底对比描边、时间衰减渐变、虚/实区分且精确贴边回绕的轨迹段 */
    private static void drawWorldSegment(int orbit, float u0, float waveOffset, int orbitDir,
                                         float fromSec, float toSec,
                                         float duPerSecond, float w, float h, float inset,
                                         Color color, float alpha, boolean dashed,
                                         float zoomScl, boolean recordPortals) {
        final float fgBase = (dashed ? 1.55f : 2.1f) * zoomScl;
        final float bgExtra = 1.9f * zoomScl;
        final int dir = orbitDir < 0 ? -1 : 1;

        WrapConsumer wrapCb = recordPortals ? (ex, ey, nx, ny, tCross, wrapX) -> {
            if (portalCount < portalBuf.length) {
                WrapPortal p = portalBuf[portalCount++];
                p.exitX = ex;
                p.exitY = ey;
                p.entryX = nx;
                p.entryY = ny;
                p.tCross = tCross;
                p.future = true;
                p.wrapX = wrapX;
                p.dir = dir;
            }
        } : null;

        sampleTrack(orbit, u0, waveOffset, dir, fromSec, toSec, SAMPLE_STEP, duPerSecond, w, h, inset,
                (x1, y1, x2, y2, tMid, uMid, pres, idx) -> {
                    if (dashed && (idx & 1) == 1) return;
                    float visFade = 0.22f + 0.78f * pres;
                    float taper = horizonAlpha(tMid, PREVIEW_SECONDS);
                    float a = alpha * visFade * taper;
                    if (a < 0.04f) return;
                    Draw.color(Color.black, a * 0.48f);
                    Lines.stroke(fgBase * (0.72f + 0.28f * taper) + bgExtra);
                    Lines.line(x1, y1, x2, y2);
                }, wrapCb);

        sampleTrack(orbit, u0, waveOffset, dir, fromSec, toSec, SAMPLE_STEP, duPerSecond, w, h, inset,
                (x1, y1, x2, y2, tMid, uMid, pres, idx) -> {
                    if (dashed && (idx & 1) == 1) return;
                    float visFade = 0.22f + 0.78f * pres;
                    float taper = horizonAlpha(tMid, PREVIEW_SECONDS);
                    float a = alpha * visFade * taper;
                    if (a < 0.04f) return;
                    Draw.color(color, a);
                    Lines.stroke(fgBase * (0.72f + 0.28f * taper));
                    Lines.line(x1, y1, x2, y2);
                }, null);
    }

    /** 沿未来轨迹匀速前行的方向脉冲光点 */
    private static void drawFlowPulse(int orbit, float u0, float waveOffset, int orbitDir, float duPerSecond,
                                      float w, float h, float inset,
                                      Color col, float alpha, float zoomScl) {
        int dir = orbitDir < 0 ? -1 : 1;
        float phase = (Time.time / 180f) % 1f;
        for (int k = 0; k < 2; k++) {
            float p = (phase + k * 0.5f) % 1f;
            float t = p * PREVIEW_SECONDS;
            float u = u0 + dir * t * duPerSecond;
            float px = SatelliteManager.scanXAt(orbit, u, waveOffset, w, inset);
            float py = SatelliteManager.scanYAt(orbit, u, waveOffset, h, inset);
            float pres = SatelliteManager.presence(orbit, u);
            float env = Mathf.sin(p * Mathf.pi);
            float a = alpha * (0.25f + 0.75f * pres) * env;
            if (a < 0.06f) continue;

            float ang = OrbitSatelliteController.tangentAngle(orbit, u, waveOffset, dir, w, h, inset);
            Draw.color(col, a * 0.42f);
            Fill.circle(px, py, 5.2f * zoomScl);
            Draw.color(Color.white, a * 0.95f);
            drawChevron(px, py, ang, 4.4f * zoomScl, 1.6f * zoomScl);
        }
    }

    /** 在 +10s / +20s / +30s / +40s / +50s 绘制切线方向箭头与时间标牌 */
    private static void drawTimeMilestones(int orbit, float u0, float waveOffset, int orbitDir, float duPerSecond,
                                           float w, float h, float inset,
                                           Color col, float alpha, boolean hovered, float zoomScl) {
        int dir = orbitDir < 0 ? -1 : 1;
        for (float t = TIME_TICK_INTERVAL; t <= PREVIEW_SECONDS + 0.01f; t += TIME_TICK_INTERVAL) {
            float u = u0 + dir * t * duPerSecond;
            float px = SatelliteManager.scanXAt(orbit, u, waveOffset, w, inset);
            float py = SatelliteManager.scanYAt(orbit, u, waveOffset, h, inset);
            float pres = SatelliteManager.presence(orbit, u);
            float taper = horizonAlpha(t, PREVIEW_SECONDS);
            float a = alpha * (0.30f + 0.70f * pres) * Math.max(0.45f, taper);
            float ang = OrbitSatelliteController.tangentAngle(orbit, u, waveOffset, dir, w, h, inset);

            Draw.color(Color.black, a * 0.6f);
            drawChevron(px, py, ang, 5.6f * zoomScl, 3.0f * zoomScl);
            Draw.color(col, a);
            drawChevron(px, py, ang, 5.6f * zoomScl, 1.7f * zoomScl);

            Draw.color(Color.white, a * 0.9f);
            Fill.circle(px, py, 1.8f * zoomScl);

            int sec = Math.round(t);
            boolean showText = hovered || (sec == 20 || sec == 40);
            if (showText && pres > 0.08f) {
                float normalAng = ang + 90f;
                float off = 11.5f * zoomScl;
                float lx = Mathf.clamp(px + Angles.trnsx(normalAng, off), 18f * zoomScl, w - 18f * zoomScl);
                float ly = Mathf.clamp(py + Angles.trnsy(normalAng, off), 12f * zoomScl, h - 12f * zoomScl);
                drawWorldBadge("+" + sec + "s", lx, ly, col, a * 0.95f, zoomScl * 0.88f);
            }
        }
    }

    /** 绘制未来轨迹跨越地图边界的离场/重入传送标（兼容顺行与逆行） */
    private static void drawWrapPortals(Color col, float alpha, boolean hovered, float zoomScl) {
        for (int i = 0; i < portalCount; i++) {
            WrapPortal p = portalBuf[i];
            int dir = p.dir < 0 ? -1 : 1;
            float exitAng = p.wrapX ? (dir > 0 ? 0f : 180f) : (dir > 0 ? 90f : 270f);
            float entryAng = exitAng;
            float insetOff = 5f * zoomScl;

            float ex = p.wrapX ? (dir > 0 ? p.exitX - insetOff : p.exitX + insetOff) : p.exitX;
            float ey = p.wrapX ? p.exitY : (dir > 0 ? p.exitY - insetOff : p.exitY + insetOff);
            Draw.color(Color.black, alpha * 0.6f);
            drawChevron(ex, ey, exitAng, 6.2f * zoomScl, 3.2f * zoomScl);
            Draw.color(col, alpha * 0.92f);
            drawChevron(ex, ey, exitAng, 6.2f * zoomScl, 1.8f * zoomScl);

            float nx = p.wrapX ? (dir > 0 ? p.entryX + insetOff : p.entryX - insetOff) : p.entryX;
            float ny = p.wrapX ? p.entryY : (dir > 0 ? p.entryY + insetOff : p.entryY - insetOff);
            Draw.color(Color.black, alpha * 0.6f);
            drawChevron(nx, ny, entryAng, 6.2f * zoomScl, 3.2f * zoomScl);
            Draw.color(Color.white, alpha * 0.95f);
            drawChevron(nx, ny, entryAng, 6.2f * zoomScl, 1.8f * zoomScl);

            if (hovered) {
                int sec = Math.max(1, Math.round(p.tCross));
                String tag = "»+" + sec + "s";
                float tx1 = p.wrapX ? ex - dir * 18f * zoomScl : ex;
                float ty1 = p.wrapX ? ey + 10f * zoomScl : ey - dir * 12f * zoomScl;
                drawWorldBadge(tag, tx1, ty1, col, alpha * 0.9f, zoomScl * 0.82f);

                float tx2 = p.wrapX ? nx + dir * 18f * zoomScl : nx;
                float ty2 = p.wrapX ? ny + 10f * zoomScl : ny + dir * 12f * zoomScl;
                drawWorldBadge("«+" + sec + "s", tx2, ty2, Color.white, alpha * 0.9f, zoomScl * 0.82f);
            }
        }
    }

    /** GEO 定点轨道悬停/钉选准星：旋转双向弧段 + 十字刻度 */
    private static void drawGeoReticle(float x0, float y0, boolean pinned, boolean hovered, float zoomScl) {
        float rot = (Time.time * 0.65f) % 360f;
        float rOuter = (pinned ? 22f : 18f) * zoomScl;
        float rInner = (pinned ? 14f : 11.5f) * zoomScl;
        Color c = pinned ? FUTURE_COLOR : RANGE_COLOR;
        float a = hovered ? 0.92f : 0.72f;

        Draw.color(Color.black, a * 0.45f);
        Lines.stroke(3.0f * zoomScl);
        Lines.arc(x0, y0, rOuter, 0.22f, rot);
        Lines.arc(x0, y0, rOuter, 0.22f, rot + 180f);

        Draw.color(c, a);
        Lines.stroke(1.6f * zoomScl);
        Lines.arc(x0, y0, rOuter, 0.22f, rot);
        Lines.arc(x0, y0, rOuter, 0.22f, rot + 180f);

        Draw.color(Color.white, a * 0.75f);
        Lines.stroke(1.1f * zoomScl);
        Lines.arc(x0, y0, rInner, 0.20f, -rot * 1.4f + 90f);
        Lines.arc(x0, y0, rInner, 0.20f, -rot * 1.4f + 270f);

        // 四向短标尺
        float tickLen = 4.5f * zoomScl;
        Draw.color(c, a * 0.85f);
        Lines.stroke(1.3f * zoomScl);
        for (int q = 0; q < 4; q++) {
            float ang = q * 90f;
            Lines.lineAngle(x0 + Angles.trnsx(ang, rOuter + 1.5f * zoomScl),
                    y0 + Angles.trnsy(ang, rOuter + 1.5f * zoomScl), ang, tickLen);
        }
    }

    /** 战术范围圈：淡底填充 + 暗衬外环 + 亮色主环 + 四向短刻度 */
    private static void drawTacticalCircle(float cx, float cy, float radius, Color col,
                                           float alpha, float stroke, boolean softFill, float zoomScl) {
        if (softFill) {
            Draw.color(col, alpha * 0.08f);
            Fill.circle(cx, cy, radius);
        }
        Draw.color(Color.black, alpha * 0.35f);
        Lines.stroke(stroke + 1.4f * zoomScl);
        Lines.circle(cx, cy, radius);

        Draw.color(col, alpha);
        Lines.stroke(stroke);
        Lines.circle(cx, cy, radius);

        // 四向内缩短刻度，强化雷达测距观感
        float tick = Math.min(10f * zoomScl, radius * 0.12f);
        Lines.stroke(stroke * 0.9f);
        for (int q = 0; q < 4; q++) {
            float ang = q * 90f;
            Lines.lineAngle(cx + Angles.trnsx(ang, radius), cy + Angles.trnsy(ang, radius), ang + 180f, tick);
        }
    }

    /** 绘制虚线圆（用于前瞻足迹 / 发射预览覆盖范围） */
    public static void drawDashedCircle(float cx, float cy, float radius, Color col,
                                        float alpha, float stroke, int dashes) {
        if (radius <= 0.5f || alpha <= 0.01f || dashes < 4) return;
        float stepDeg = 360f / dashes;
        float arcFrac = (stepDeg * 0.52f) / 360f;
        Lines.stroke(stroke);
        Draw.color(col, alpha);
        for (int i = 0; i < dashes; i++) {
            Lines.arc(cx, cy, radius, arcFrac, i * stepDeg);
        }
    }

    /** 绘制指向 angleDeg 的 V 形方向箭头 */
    public static void drawChevron(float cx, float cy, float angleDeg, float size, float stroke) {
        Lines.stroke(stroke);
        float tipX = cx + Angles.trnsx(angleDeg, size * 0.55f);
        float tipY = cy + Angles.trnsy(angleDeg, size * 0.55f);
        float lx = tipX + Angles.trnsx(angleDeg + 142f, size);
        float ly = tipY + Angles.trnsy(angleDeg + 142f, size);
        float rx = tipX + Angles.trnsx(angleDeg - 142f, size);
        float ry = tipY + Angles.trnsy(angleDeg - 142f, size);
        Lines.line(lx, ly, tipX, tipY);
        Lines.line(rx, ry, tipX, tipY);
    }

    /** 世界空间紧凑战术标牌（暗底微框 + 描边字，保证各种地形清晰不糊） */
    static void drawWorldBadge(String text, float cx, float cy, Color col, float alpha, float zoomScl) {
        if (text == null || text.isEmpty() || Fonts.outline == null) return;
        Color prevColor = Tmp.c2.set(Fonts.outline.getColor());
        float prevSX = Fonts.outline.getData().scaleX;
        float prevSY = Fonts.outline.getData().scaleY;
        boolean prevInt = Fonts.outline.usesIntegerPositions();

        float fontScale = Mathf.clamp(0.24f * zoomScl, 0.16f, 0.85f);
        try {
            Fonts.outline.setUseIntegerPositions(false);
            Fonts.outline.getData().setScale(fontScale);
            labelLayout.setText(Fonts.outline, text);
            float bw = labelLayout.width + 5f * zoomScl;
            float bh = labelLayout.height + 3.2f * zoomScl;

            Draw.color(0.04f, 0.07f, 0.11f, alpha * 0.72f);
            Fill.rect(cx, cy, bw, bh);
            Draw.color(col, alpha * 0.55f);
            Lines.stroke(0.9f * zoomScl);
            Lines.rect(cx - bw * 0.5f, cy - bh * 0.5f, bw, bh);

            Fonts.outline.setColor(col.r, col.g, col.b, alpha);
            Fonts.outline.draw(text, cx - labelLayout.width * 0.5f, cy + labelLayout.height * 0.5f, Align.left);
        } finally {
            Fonts.outline.setColor(prevColor);
            Fonts.outline.getData().setScale(prevSX, prevSY);
            Fonts.outline.setUseIntegerPositions(prevInt);
        }
    }
}
