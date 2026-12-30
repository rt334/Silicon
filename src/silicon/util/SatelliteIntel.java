package silicon.util;

import arc.math.Mathf;
import arc.math.geom.Vec2;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import mindustry.game.Team;
import mindustry.gen.Unit;

/**
 * 卫星定位情报：地面**卫星定位器**探测到的敌方卫星快照，供**反卫星拦截塔**索取目标。
 * <p>
 * 连接方式与卫星控制台 / 发射中枢一致：**通过信号编码配对**。定位器把探测结果发布到它绑定的
 * 编码，拦截塔只读取自己绑定的编码 —— 不再按队伍自动共享。
 * <p>
 * <b>配对是 N:N</b>：
 * <ul>
 *   <li>多个定位器可发布到同一编码 —— 各自的探测结果会**合并去重**（不是互相覆盖）；</li>
 *   <li>一座塔可读取任意一个编码的情报；同一编码可被多座塔读取。</li>
 * </ul>
 * 因此这里按「编码 → 发布者 → 该发布者的快照」三级存储：发布是写入**自己那一格**，
 * 读取时把所有**未过期**发布者的结果聚合起来。若做成"一个编码一份快照"，
 * 两个定位器绑同一编码时后者会静默覆盖前者，表现为"其中一座定位器白建了"。
 * <p>
 * 时效：每个发布者独立计时，超过 {@link #STALE_TICKS} 未刷新即从聚合结果中剔除，
 * 因此定位器一断电/一被拆，它贡献的那部分情报在几秒内自动消失，不影响同编码的其它定位器。
 * <p>
 * <b>观测速度外推（严格防透视）</b>：仅依据本队定位器连续两次上报的观测坐标差做平滑速度估计，
 * 绝不读取敌方 {@link SatelliteManager.SatelliteRecord} 相位或轨道周期公式；跨图回绕跳变、
 * 超时失锁或静止 GEO 目标均自动重置/抑制外推。
 */
public class SatelliteIntel {
    /** 单个发布者的情报有效期（tick）：超过这个时长没被刷新就当作过期 */
    public static final int STALE_TICKS = 180;
    /** 聚合结果的条目上限（防止极端情况下快照过大） */
    public static final int MAX_ENTRIES = 64;
    /** 连续两次观测间的最大合理位移（px）：超过视为跨图回绕跳变，重置速度轨迹 */
    public static final float MAX_JUMP_PX = 160f;
    /** 最小有效采样时间基线（tick）：避免单帧噪声放大 */
    public static final float MIN_SAMPLE_DT = 4f;
    /** 最小有效外推速率（世界像素/秒）：静止的 GEO 目标不绘制抖动航向箭 */
    public static final float MIN_SPEED_PX_SEC = 2f;
    /** 控制台战术雷达短时航向矢量外推时长（秒） */
    public static final float EXTRAPOLATE_SECONDS = 15f;

    /** team -> (编码 -> 该编码下的各发布者快照) */
    private static final ObjectMap<Team, ObjectMap<String, Group>> map = new ObjectMap<>();
    /** team -> (敌星 unitId -> 仅由定位器观测推导出的运动轨迹) */
    private static final ObjectMap<Team, ObjectMap<Integer, ObservedTrack>> tracks = new ObjectMap<>();
    private static final Seq<Unit> EMPTY = new Seq<>(0);

    /** 单颗敌方卫星的观测速度缓存（纯定位器观测推导，不接触任何敌方轨道参数） */
    private static final class ObservedTrack {
        float lastX, lastY, lastTime;
        float vx, vy; // 世界像素 / tick
        boolean hasVelocity;
    }

    /** 一个编码下所有发布者的集合，以及聚合缓存 */
    public static class Group {
        /** 发布者 id -> 它本次探测到的目标 */
        final ObjectMap<Long, Seq<Unit>> byPublisher = new ObjectMap<>();
        /** 发布者 id -> 它最近一次刷新时间（{@code Time.time}） */
        final ObjectMap<Long, Float> updatedAt = new ObjectMap<>();
        /** 聚合结果（跨发布者合并去重后的视图） */
        final Seq<Unit> merged = new Seq<>();
        /** 聚合结果对应的时间戳（同一帧内不重复聚合） */
        float mergedAt = Float.NaN;

        /** 重新聚合：跳过过期发布者、过滤已转友方/废弃实体、按实体去重、截断到上限 */
        void rebuild(Team ownerTeam, float now) {
            if (mergedAt == now) return;
            mergedAt = now;
            merged.clear();
            // 快照键再改表（ObjectMap 迭代中 remove 不安全）
            Seq<Long> dead = null;
            for (ObjectMap.Entry<Long, Seq<Unit>> e : byPublisher) {
                Float t = updatedAt.get(e.key);
                if (t == null || now < t || now - t > STALE_TICKS) {
                    if (dead == null) dead = new Seq<>();
                    dead.add(e.key);
                    continue;
                }
                for (Unit u : e.value) {
                    if (u == null || !u.isValid() || u.team == Team.derelict) continue;
                    if (ownerTeam != null && u.team == ownerTeam && !SatelliteManager.isSandboxTarget(u)) continue;
                    if (merged.contains(u)) continue;
                    merged.add(u);
                    if (merged.size >= MAX_ENTRIES) break;
                }
                if (merged.size >= MAX_ENTRIES) break;
            }
            if (dead != null) {
                for (Long id : dead) {
                    byPublisher.remove(id);
                    updatedAt.remove(id);
                }
            }
        }
    }

    /**
     * 发布/覆盖**某个发布者**在某编码下的探测快照（由定位器每 tick 调用）。
     * <p>
     * 只写自己那一格：同编码的其它定位器不受影响，读取端会合并所有人的结果。
     *
     * @param code        定位器绑定的信号编码（空值直接忽略：未绑定信号的定位器不发布任何情报）
     * @param publisherId 发布者标识（方块 id）——同一编码下用来区分是谁的贡献
     * @param units       本次探测到的敌方卫星
     * @param now         当前时间（{@code Time.time}），用于过期判定
     */
    public static void publish(Team team, String code, long publisherId, Seq<Unit> units, float now) {
        if (team == null || code == null || code.isEmpty()) return;
        ObjectMap<String, Group> byCode = map.get(team);
        if (byCode == null) {
            byCode = new ObjectMap<>();
            map.put(team, byCode);
        }
        Group g = byCode.get(code);
        if (g == null) {
            g = new Group();
            byCode.put(code, g);
        }
        Seq<Unit> own = g.byPublisher.get(publisherId);
        if (own == null) {
            own = new Seq<>();
            g.byPublisher.put(publisherId, own);
        }
        own.clear();
        int n = Math.min(units.size, MAX_ENTRIES);
        for (int i = 0; i < n; i++) {
            Unit u = units.get(i);
            own.add(u);
            if (u != null && u.isValid() && u.team != Team.derelict
                    && (u.team != team || SatelliteManager.isSandboxTarget(u))) {
                recordObservation(team, u.id, u.x, u.y, now);
            }
        }
        g.updatedAt.put(publisherId, now);
        g.mergedAt = Float.NaN; // 失效缓存：下一次 get 重新聚合
    }

    /**
     * 记录定位器对某颗敌星的一次位置观测（严格只用定位器上报的坐标，绝不接触敌方轨道参数）。
     * <ul>
     *   <li>同 tick 多定位器重复上报自动忽略；</li>
     *   <li>断档超过 {@link #STALE_TICKS} 或发生超过 {@link #MAX_JUMP_PX} 的回绕跳变时重置轨迹；</li>
     *   <li>间隔达到 {@link #MIN_SAMPLE_DT} 后计算差分速度并做指数平滑。</li>
     * </ul>
     */
    /** 敌方卫星坠毁时清除所有队伍对该单位的速度轨迹记录，防止长局 tracks 表持续累积 */
    public static void forgetUnit(int unitId) {
        if (unitId < 0) return;
        for (ObjectMap<Integer, ObservedTrack> teamTracks : tracks.values()) {
            teamTracks.remove(unitId);
        }
    }

    public static void recordObservation(Team team, int unitId, float ux, float uy, float now) {
        if (team == null || unitId < 0 || !Float.isFinite(ux) || !Float.isFinite(uy) || !Float.isFinite(now)) return;
        ObjectMap<Integer, ObservedTrack> teamTracks = tracks.get(team);
        if (teamTracks == null) {
            teamTracks = new ObjectMap<>();
            tracks.put(team, teamTracks);
        }
        ObservedTrack tr = teamTracks.get(unitId);
        if (tr == null) {
            tr = new ObservedTrack();
            tr.lastX = ux;
            tr.lastY = uy;
            tr.lastTime = now;
            tr.hasVelocity = false;
            teamTracks.put(unitId, tr);
            return;
        }
        float dt = now - tr.lastTime;
        if (dt <= 0f) return; // 同帧重复上报
        if (dt > STALE_TICKS) {
            tr.lastX = ux;
            tr.lastY = uy;
            tr.lastTime = now;
            tr.vx = 0f;
            tr.vy = 0f;
            tr.hasVelocity = false;
            return;
        }
        float dx = ux - tr.lastX;
        float dy = uy - tr.lastY;
        if (dx * dx + dy * dy > MAX_JUMP_PX * MAX_JUMP_PX) {
            // 跨图回绕跳变：重置基线，防止算出跨越整张地图的虚假高速箭头
            tr.lastX = ux;
            tr.lastY = uy;
            tr.lastTime = now;
            tr.vx = 0f;
            tr.vy = 0f;
            tr.hasVelocity = false;
            return;
        }
        if (dt < MIN_SAMPLE_DT) return; // 保持基线不动，待累计足 4 tick 再做差分

        float ivx = dx / dt;
        float ivy = dy / dt;
        if (!tr.hasVelocity) {
            tr.vx = ivx;
            tr.vy = ivy;
            tr.hasVelocity = true;
        } else {
            tr.vx = tr.vx * 0.65f + ivx * 0.35f;
            tr.vy = tr.vy * 0.65f + ivy * 0.35f;
        }
        tr.lastX = ux;
        tr.lastY = uy;
        tr.lastTime = now;
    }

    /**
     * 查询某颗敌方卫星由本队定位器持续观测推导出的速度矢量（世界像素/秒）。
     * 若尚未形成稳定观测、情报已超时过期或目标近似静止（GEO），返回 {@code false}。
     */
    public static boolean getObservedVelocity(Team team, int unitId, float now, Vec2 outPxPerSec) {
        if (team == null || unitId < 0 || outPxPerSec == null) return false;
        ObjectMap<Integer, ObservedTrack> teamTracks = tracks.get(team);
        if (teamTracks == null) return false;
        ObservedTrack tr = teamTracks.get(unitId);
        if (tr == null) return false;
        if (now - tr.lastTime > STALE_TICKS) {
            teamTracks.remove(unitId);
            return false;
        }
        if (!tr.hasVelocity) return false;
        float vxSec = tr.vx * 60f;
        float vySec = tr.vy * 60f;
        if (vxSec * vxSec + vySec * vySec < MIN_SPEED_PX_SEC * MIN_SPEED_PX_SEC) return false;
        outPxPerSec.set(vxSec, vySec);
        return true;
    }

    /**
     * 带迷雾校验的观测速度查询：仅当该敌星当前仍由本队至少一台未过期定位器上报时才返回观测速度。
     */
    public static boolean getObservedVelocity(Team team, Unit unit, float now, Vec2 outPxPerSec) {
        if (team == null || unit == null || !unit.isValid() || outPxPerSec == null) return false;
        if (!isReported(team, unit, now)) return false;
        return getObservedVelocity(team, unit.id, now, outPxPerSec);
    }

    /** 判断某敌星当前是否仍在某队至少一个未过期编码的定位快照中（严格迷雾边界校验） */
    public static boolean isReported(Team team, Unit unit, float now) {
        if (team == null || unit == null || !unit.isValid()) return false;
        ObjectMap<String, Group> byCode = map.get(team);
        if (byCode == null) return false;
        for (ObjectMap.Entry<String, Group> e : byCode) {
            e.value.rebuild(team, now);
            if (e.value.merged.contains(unit)) return true;
        }
        return false;
    }

    /**
     * 纯数学射线-矩形裁剪（Liang-Barsky）：求线段 {@code (x0, y0) + t * (dx, dy)}（{@code t ∈ [0, 1]}）
     * 在 {@code [0, width] × [0, height]} 内的最大有效参数 {@code tMax}，用于将雷达外推航向矢量优雅截断在地图边界。
     */
    public static float clipRayToRect(float x0, float y0, float dx, float dy, float width, float height) {
        if (width <= 0f || height <= 0f) return 0f;
        float t0 = 0f, t1 = 1f;
        // 展开四条边界半空间检查（无数组堆分配，供渲染热路径每帧安全调用）
        if (Math.abs(dx) < 1e-6f) {
            if (x0 < 0f || x0 > width) return 0f;
        } else {
            float invDx = 1f / dx;
            float rMin = -x0 * invDx;
            float rMax = (width - x0) * invDx;
            if (dx > 0f) {
                if (rMin > t1 || rMax < t0) return 0f;
                if (rMin > t0) t0 = rMin;
                if (rMax < t1) t1 = rMax;
            } else {
                if (rMax > t1 || rMin < t0) return 0f;
                if (rMax > t0) t0 = rMax;
                if (rMin < t1) t1 = rMin;
            }
        }
        if (Math.abs(dy) < 1e-6f) {
            if (y0 < 0f || y0 > height) return 0f;
        } else {
            float invDy = 1f / dy;
            float rMin = -y0 * invDy;
            float rMax = (height - y0) * invDy;
            if (dy > 0f) {
                if (rMin > t1 || rMax < t0) return 0f;
                if (rMin > t0) t0 = rMin;
                if (rMax < t1) t1 = rMax;
            } else {
                if (rMax > t1 || rMin < t0) return 0f;
                if (rMax > t0) t0 = rMax;
                if (rMin < t1) t1 = rMin;
            }
        }
        return Mathf.clamp(t1, 0f, 1f);
    }

    /**
     * 取某队某编码当前**仍有效**的定位快照（已合并该编码下所有未过期发布者的结果）。
     * 过期、未发布或未绑定编码则返回空。返回的是内部对象，调用方只读遍历，不要修改。
     */
    public static Seq<Unit> get(Team team, String code, float now) {
        if (team == null || code == null || code.isEmpty()) return EMPTY;
        ObjectMap<String, Group> byCode = map.get(team);
        if (byCode == null) return EMPTY;
        Group g = byCode.get(code);
        if (g == null) return EMPTY;
        g.rebuild(team, now);
        return g.merged;
    }

    /** 某个定位器断电/被拆：只撤掉它自己的贡献，同编码的其它定位器不受影响 */
    public static void clearPublisher(Team team, String code, long publisherId) {
        if (team == null || code == null || code.isEmpty()) return;
        ObjectMap<String, Group> byCode = map.get(team);
        if (byCode == null) return;
        Group g = byCode.get(code);
        if (g == null) return;
        g.byPublisher.remove(publisherId);
        g.updatedAt.remove(publisherId);
        g.mergedAt = Float.NaN;
        if (g.byPublisher.isEmpty()) byCode.remove(code);
        if (byCode.isEmpty()) map.remove(team);
    }

    /** 清理某队某编码的全部发布者 */
    public static void clearFrom(Team team, String code) {
        if (team == null) return;
        ObjectMap<String, Group> byCode = map.get(team);
        if (byCode == null) return;
        if (code == null || code.isEmpty()) {
            map.remove(team);
            tracks.remove(team);
            return;
        }
        byCode.remove(code);
        if (byCode.isEmpty()) map.remove(team);
    }

    /** 清理某队全部编码（换队/整体重置用） */
    public static void clearFrom(Team team) {
        if (team != null) {
            map.remove(team);
            tracks.remove(team);
        }
    }

    /**
     * 聚合某队**全部信号编码**下当前仍有效的敌方卫星（去重写入 {@code out}）。
     * <p>
     * 供卫星控制台的「轨道战术雷达」与「敌情监视」页使用：拦截塔只消费自己绑定的单条编码，
     * 而控制台是全队轨道指挥终端，需要把本队全部定位器汇集来的天基威胁汇总到一张态势图上。
     */
    public static Seq<Unit> getAllForTeam(Team team, float now, Seq<Unit> out) {
        out.clear();
        if (team == null) return out;
        ObjectMap<String, Group> byCode = map.get(team);
        if (byCode == null) return out;
        for (ObjectMap.Entry<String, Group> e : byCode) {
            e.value.rebuild(team, now);
            for (Unit u : e.value.merged) {
                if (!out.contains(u)) {
                    out.add(u);
                    if (out.size >= MAX_ENTRIES) return out;
                }
            }
        }
        return out;
    }

    /** 查询本队哪些信号编码当前正在上报该敌方卫星（写入 {@code out}，供敌情列表显示情报来源编码） */
    public static void collectCodesForUnit(Team team, Unit unit, float now, Seq<String> out) {
        out.clear();
        if (team == null || unit == null) return;
        ObjectMap<String, Group> byCode = map.get(team);
        if (byCode == null) return;
        for (ObjectMap.Entry<String, Group> e : byCode) {
            e.value.rebuild(team, now);
            if (e.value.merged.contains(unit)) {
                out.add(e.key);
            }
        }
    }

    /** 本队当前仍有活跃（未过期）情报贡献的定位器总数（跨全部编码） */
    public static int activePublisherCount(Team team, float now) {
        if (team == null) return 0;
        ObjectMap<String, Group> byCode = map.get(team);
        if (byCode == null) return 0;
        int count = 0;
        for (ObjectMap.Entry<String, Group> e : byCode) {
            e.value.rebuild(team, now);
            count += e.value.byPublisher.size;
        }
        return count;
    }

    /** 换图/读档时整体清空（由 SatelliteManager 的重置路径调用） */
    public static void clear() {
        map.clear();
        tracks.clear();
    }
}
