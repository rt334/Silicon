package silicon.util;

import arc.Core;
import arc.Events;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Lines;
import arc.math.Mathf;
import arc.math.geom.Vec2;
import arc.struct.IntSeq;
import arc.struct.IntSet;
import mindustry.Vars;
import mindustry.game.EventType;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.graphics.Layer;
import silicon.content.SatelliteUnits;
import silicon.world.blocks.satellite.SatelliteConsole;

/**
 * 卫星轨迹预览：鼠标指向某颗在轨卫星时，画出它 **±50 秒**的星下点轨迹。
 * <p>
 * 为什么是精确的：位置是**相位的纯函数**——`scanU(r)` 直接返回存档字段 `phase`，
 * 而 {@link OrbitSatelliteController} 每帧按 `phase += delta / 周期` 自累加。
 * 所以"t 秒后的位置"就是推进同一个相位再取 `scanXAt/scanYAt`，不需要模拟推演、也不依赖全局时钟。
 * <p>
 * 两段用不同颜色区分：**过去**（冷色、半透明）与**未来**（暖色、高亮）。轨迹的透明度还会乘上该处的
 * `presence`（存在度），于是回绕边界附近自然淡出——这也解释了"卫星为什么会在那里消失/出现"。
 * <p>
 * <b>边界处理</b>：采样点一律裁剪到地图矩形内，跨越回绕轴的相邻点直接断开（否则会连出一条横穿全图的
 * 长直线）；同时按轴分别判断回绕，避免正弦轴被误当成回绕轴而画出斜线。
 * <p>
 * 定点轨道（GEO）没有轨迹可画，只在悬停时标记当前位置。
 */
public class SatelliteTrajectory {
    /** 预览的时间半窗（秒）：向前向后各这么多 */
    public static final float PREVIEW_SECONDS = 50f;
    /** 采样步长（秒）：越小越平滑，代价是每段更多次位置计算 */
    public static final float SAMPLE_STEP = 1f;
    /** 悬停判定容差（世界像素，叠加在卫星视觉尺寸之上） */
    public static final float HOVER_PAD = 6f;

    /** 过去段（冷色，与定位器的青蓝同族） */
    public static final Color PAST_COLOR = Color.valueOf("6fd8ff");
    /** 未来段（暖色，与拦截塔的锁定色同族） */
    public static final Color FUTURE_COLOR = Color.valueOf("ffb35c");
    /** 覆盖圆（与信号覆盖同一色系：它表示"这颗卫星此刻能罩到哪"） */
    public static final Color RANGE_COLOR = Color.valueOf("9dc3ff");

    /** 当前悬停的卫星（每帧刷新；null = 鼠标没指向卫星） */
    private static Unit hoveredUnit = null;
    /** 玩家在控制台里「钉选」的卫星 unitId 集合：无需悬停，持续在世界画面绘制 ±50s 轨迹与覆盖/射程 */
    private static final IntSet pinnedUnits = new IntSet();
    /** 清理失效钉选用的临时缓冲（避免每帧分配） */
    private static final IntSeq pruneBuf = new IntSeq();

    /** 当前悬停的卫星，供其他系统查询（例如想"聚焦到这颗"的逻辑） */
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
    }

    /** 当前已钉选的卫星数 */
    public static int pinnedCount() {
        return pinnedUnits.size;
    }

    public static void init() {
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

    static void update() {
        mindustry.game.Team viewerTeam = Vars.player == null ? null : Vars.player.team();
        hoveredUnit = pick();
        int hoveredId = hoveredUnit == null ? -1 : hoveredUnit.id;
        boolean hoveredDrawn = false;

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
                drawTrajectory(r, u, true);
                if (id == hoveredId) hoveredDrawn = true;
            }
            for (int i = 0; i < pruneBuf.size; i++) {
                pinnedUnits.remove(pruneBuf.get(i));
            }
        }

        if (hoveredUnit != null && !hoveredDrawn) {
            SatelliteManager.SatelliteRecord r = SatelliteManager.recordOf(hoveredUnit.id);
            if (r != null) drawTrajectory(r, hoveredUnit, false);
        }
    }

    /** 鼠标下最近的己方卫星（判定窗：视觉尺寸的一半 + 少量容差；过滤敌方卫星防航迹泄露） */
    static Unit pick() {
        if (Vars.state == null || Vars.state.isMenu() || Vars.world == null) return null;
        mindustry.game.Team viewerTeam = Vars.player == null ? null : Vars.player.team();
        Vec2 m = Core.input.mouseWorld();
        Unit best = null;
        float bestDst = Float.MAX_VALUE;
        for (Unit u : Groups.unit) {
            if (!canPreview(u, viewerTeam)) continue;
            float pad = u.type.hitSize / 2f + HOVER_PAD;
            float dst = Mathf.dst(m.x, m.y, u.x, u.y);
            if (dst > pad || dst >= bestDst) continue;
            bestDst = dst;
            best = u;
        }
        return best;
    }

    /** 攻击范围色（LOIC 的武器射程；与信号覆盖的冷色区分开） */
    public static final Color ATTACK_COLOR = Color.valueOf("ff5a4a");

    static void drawTrajectory(SatelliteManager.SatelliteRecord r, Unit unit, boolean pinned) {
        int orbit = r.orbit;
        if (Vars.world == null || Vars.world.unitWidth() <= 0 || Vars.world.unitHeight() <= 0) return;

        float x0 = SatelliteManager.scanX(r), y0 = SatelliteManager.scanY(r);

        float prevZ = Draw.z();
        Draw.z(Layer.overlayUI + 1f);

        boolean loic = (unit != null && unit.type == SatelliteUnits.ionLeo)
                || r.type == silicon.world.blocks.satellite.SatelliteLauncher.TYPE_ION;

        if (orbit != SatelliteConsole.ORBIT_GEO) {
            // 每秒推进的相位：period 的单位是 tick，60 tick = 1 秒
            float duPerSecond = 60f / SatelliteManager.orbitPeriod(orbit);
            drawSegment(orbit, r, -PREVIEW_SECONDS, 0f, duPerSecond, PAST_COLOR, pinned ? 0.42f : 0.5f);
            drawSegment(orbit, r, 0f, PREVIEW_SECONDS, duPerSecond, FUTURE_COLOR, pinned ? 0.85f : 0.95f);

            // 覆盖圆：这颗卫星此刻能罩到哪。信号强度本身由 H 覆盖负责（按住/切换 H 键），
            // 这里只画几何范围，让"轨迹经过哪里"与"覆盖到哪里"能在同一屏上看清。
            // GEO 的覆盖是全图（对角线），画出来会糊满屏幕，因此跳过；
            // LOIC 是武器卫星、不提供信号覆盖（见 SatelliteManager.satelliteRawAt），同样跳过。
            if (!loic) {
                Draw.color(RANGE_COLOR, pinned ? 0.38f : 0.5f);
                Lines.stroke(1.4f);
                Lines.circle(x0, y0, SatelliteManager.coverageRadius(orbit));
            }
        }

        // 攻击范围：只对挂武器的机型（LOIC）画。这是**武器索敌射程**，与信号覆盖是两回事。
        if (loic) {
            float attackRange = SatelliteUnits.ION_RANGE_TILES * 8f;
            Draw.color(ATTACK_COLOR, pinned ? 0.72f : 0.85f);
            Lines.stroke(2f);
            Lines.circle(x0, y0, attackRange);
            // 内侧一圈淡描，让边界在亮色地形上也看得清
            Draw.color(ATTACK_COLOR, 0.35f);
            Lines.stroke(1f);
            Lines.circle(x0, y0, attackRange - 3f);
        }

        // 当前位置标记（定点轨道也画，它至少告诉玩家"这颗在这儿"）
        Draw.color(pinned ? FUTURE_COLOR : Color.white, 1f);
        Lines.stroke(2.2f);
        Lines.circle(x0, y0, pinned ? 9f : 7f);
        if (pinned) {
            Draw.color(Color.white, 1f);
            Lines.stroke(1.2f);
            Lines.poly(x0, y0, 4, 13f, 45f);
        }
        Lines.stroke(1f);
        Draw.reset();

        Draw.z(prevZ);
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

    /**
     * 画一段轨迹。[fromSec, toSec] 之间按 {@link #SAMPLE_STEP} 采样，
     * 相邻两点跨越**回绕轴**时断开，越出地图矩形的点直接丢弃（边界裁剪）。
     */
    static void drawSegment(int orbit, SatelliteManager.SatelliteRecord r,
                            float fromSec, float toSec, float duPerSecond, Color color, float alpha) {
        float u0 = SatelliteManager.scanU(r);
        float w = Vars.world.unitWidth(), h = Vars.world.unitHeight();

        float prevX = Float.NaN, prevY = Float.NaN;
        for (float t = fromSec; t <= toSec + 0.0001f; t += SAMPLE_STEP) {
            float u = u0 + t * duPerSecond;
            float x = SatelliteManager.scanXAt(orbit, u);
            float y = SatelliteManager.scanYAt(orbit, u);
            // 回绕附近的存在度：轨迹在那里自然淡出，与卫星本体的淡入淡出一致
            float fade = SatelliteManager.presence(orbit, u);
            // 边界裁剪：越出地图矩形的采样点不画（回绕轴允许贴边，但不出界）
            boolean inside = x >= 0f && x <= w && y >= 0f && y <= h;
            boolean contiguous = isSegmentContiguous(orbit, prevX, prevY, x, y, w, h);
            if (inside && contiguous && fade > 0.02f) {
                Draw.color(color, alpha * fade);
                Lines.stroke(2f);
                Lines.line(prevX, prevY, x, y);
            }
            // 出界后重置链头，避免用一条长线跨过缺口
            if (inside) {
                prevX = x;
                prevY = y;
            } else {
                prevX = Float.NaN;
                prevY = Float.NaN;
            }
        }
        Draw.reset();
    }
}
