package silicon.util;

import arc.Core;
import arc.graphics.Color;
import arc.math.Angles;
import arc.math.Mathf;
import arc.math.geom.Vec2;
import arc.struct.ObjectMap;
import arc.util.Time;
import mindustry.content.Fx;
import mindustry.entities.Predict;
import mindustry.entities.Sized;
import mindustry.entities.units.WeaponMount;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Teamc;
import mindustry.gen.Unit;
import mindustry.type.Category;
import mindustry.type.Weapon;
import mindustry.world.blocks.defense.turrets.Turret;
import mindustry.world.blocks.power.BeamNode;
import mindustry.world.blocks.power.PowerGenerator;
import mindustry.world.blocks.power.PowerNode;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.blocks.storage.CoreBlock;
import mindustry.world.blocks.storage.StorageBlock;
import mindustry.world.blocks.units.Reconstructor;
import mindustry.world.blocks.units.UnitFactory;
import mindustry.world.meta.BlockGroup;
import silicon.content.SatelliteUnits;

/**
 * 离子炮武器（LOIC 专用）：弹夹 5 发、每 30 秒回 1 发、开火间隔 1 秒；可对地（建筑）与对**低轨卫星**开火。
 * <p>
 * 为什么需要 {@link Weapon} 的子类：引擎的武器没有"弹夹"概念（`reload` 只是开火间隔）。
 * 这里用同一个 `reload` 表达 1 秒连射间隔，另外用一张按 unitId 的状态表表达弹药与两个开关。
 * <p>
 * <b>索敌是重写的</b>（而不是在 `super.findTarget` 之后过滤）：后者只会返回"最近的那一个"，
 * 若最近的恰是卫星而"攻击卫星"关着，就会整个返回 null、连更远的建筑都打不到。这里直接给
 * `Units.closestTarget` 传带条件的谓词，让引擎在候选集层面就排除掉不该打的东西。
 * <p>
 * 状态（弹药 / 两个开关）运行期按 unitId 缓存在内存里，并在存档与广播前同步回名册
 * （见 {@link SatelliteManager#syncLoicIntoRecords()}，由 {@code SatelliteConsole} v4 存档块持久化、
 * 经 {@code sat-state} 广播到客机）；开关的权威端语义由主机 {@code sat-loic} 处理器维护。
 */
public class LoicWeapon extends Weapon {
    /** 弹夹容量 */
    public float maxAmmo = 5f;
    /** 每恢复 1 发所需时间（tick）：30 秒 */
    public float rechargeTicks = 30f * 60f;
    /** 手动标定地面优先打击区域半径（14 格 = 112 世界像素） */
    public static final float MANUAL_ZONE_RADIUS = 14f * 8f;
    /** 玩家接管 LOIC 手动瞄准低轨卫星时的光标吸附半径（世界像素） */
    public static final float MANUAL_SAT_SNAP_RADIUS = 28f;
    /** 手动点名模式编码（用于多人包同步） */
    public static final int MANUAL_NONE = 0;
    public static final int MANUAL_GROUND = 1;
    public static final int MANUAL_UNIT = 2;

    // —— LOIC 目标优先教范与指定优先目标种类 ——
    /** 常规：智能索敌（功能建筑与低轨敌星按距离竞争，自动降权墙体与传送带/导管） */
    public static final int PRIO_NORMAL = 0;
    /** 反防空（SEAD）：定位器 > 干扰器 > 反卫星拦截塔 > 信号源 > 其它功能建筑 > 墙体/物流 */
    public static final int PRIO_SEAD = 1;
    /** 反星优先：优先打击低轨敌星（敌方 LOIC > 普通低轨星），无敌星再转打地面 */
    public static final int PRIO_ANTI_SAT = 2;
    /** 炮塔优先：防御炮塔 > 护盾/修复/超速投影 > 其它功能建筑 > 墙体/物流 */
    public static final int PRIO_TURRET = 3;
    /** 电力优先：发电机/反应堆 > 电力节点/电池/电力设施 > 其它功能建筑 > 墙体/物流 */
    public static final int PRIO_POWER = 4;
    /** 工业/产线：单位工厂/重构厂 > 合成工厂 > 钻头/采矿 > 其它功能建筑 > 墙体/物流 */
    public static final int PRIO_INDUSTRY = 5;
    /** 核心/仓储：敌方核心 > 卫星发射中枢/控制台 > 仓库/传输中枢 > 其它功能建筑 > 墙体/物流 */
    public static final int PRIO_CORE = 6;
    public static final int PRIO_COUNT = 7;
    /** 非优先目标的普通功能建筑等级 */
    public static final int RANK_FALLBACK = 4;
    /** 低价值被动结构（墙体/传送带/导管等）等级，作为最后兜底 */
    public static final int RANK_LOW_VALUE = 5;
    /** 地面干扰穹顶反制阈值：目标点在 LOIC 信道受干扰强度 ≥ 22 时拒绝自动与手操对地开火（不影响反星） */
    public static final float LOIC_JAM_THRESHOLD = 22f;

    public static int clampPriority(int p) {
        return Math.max(PRIO_NORMAL, Math.min(PRIO_COUNT - 1, p));
    }

    public static String priorityShortKey(int p) {
        switch (clampPriority(p)) {
            case PRIO_SEAD: return "block.silicon-satellite-console.ui.loic.prio.sead";
            case PRIO_ANTI_SAT: return "block.silicon-satellite-console.ui.loic.prio.antisat";
            case PRIO_TURRET: return "block.silicon-satellite-console.ui.loic.prio.turret";
            case PRIO_POWER: return "block.silicon-satellite-console.ui.loic.prio.power";
            case PRIO_INDUSTRY: return "block.silicon-satellite-console.ui.loic.prio.industry";
            case PRIO_CORE: return "block.silicon-satellite-console.ui.loic.prio.core";
            default: return "block.silicon-satellite-console.ui.loic.prio.normal";
        }
    }

    public static String priorityDescKey(int p) {
        switch (clampPriority(p)) {
            case PRIO_SEAD: return "block.silicon-satellite-console.ui.loic.prio.sead.desc";
            case PRIO_ANTI_SAT: return "block.silicon-satellite-console.ui.loic.prio.antisat.desc";
            case PRIO_TURRET: return "block.silicon-satellite-console.ui.loic.prio.turret.desc";
            case PRIO_POWER: return "block.silicon-satellite-console.ui.loic.prio.power.desc";
            case PRIO_INDUSTRY: return "block.silicon-satellite-console.ui.loic.prio.industry.desc";
            case PRIO_CORE: return "block.silicon-satellite-console.ui.loic.prio.core.desc";
            default: return "block.silicon-satellite-console.ui.loic.prio.normal.desc";
        }
    }

    /** 是否属于「指定优先地面目标种类」的教范（匹配优先建筑时优先于卫星与常规建筑） */
    public static boolean isPreferredGroundPriority(int p) {
        int c = clampPriority(p);
        return c == PRIO_SEAD || c == PRIO_TURRET || c == PRIO_POWER
                || c == PRIO_INDUSTRY || c == PRIO_CORE;
    }

    public LoicWeapon(String name) {
        super(name);
        // 构造期不再无条件写盘：mod 每次加载都会构造武器，无条件 diagLine 等于给每个玩家平白
        // 在 mods 目录落一个诊断日志文件（生产代码不该有这类副作用）。仅在 debug 开启时记录。
        if (debug) diagLine("[constructed] " + name + " @ " + System.currentTimeMillis());
    }

    /** 单颗卫星的武器状态 */
    public static class State {
        /** 当前弹药（浮点：恢复是连续累积的） */
        public float ammo = 5f;
        /** 是否自动发射（关掉即完全停火） */
        public boolean autoFire = true;
        /** 是否攻击低轨卫星（关掉则只打地面建筑） */
        public boolean attackSats = true;
        /** 目标优先教范/目标种类（0=常规 / 1=反防空 / 2=反星 / 3=炮塔 / 4=电力 / 5=工业 / 6=核心） */
        public int priority = PRIO_NORMAL;
        /** 运行期状态：当前锁定目标获取时所用的优先级（切换优先级后立即触发换目标，不落存档） */
        public int lockedPriority = -1;
        /** 运行期状态：是否因上行链路中断而停火（不落存档） */
        public boolean uplinkLost = false;
        /** 运行期状态：当前目标区是否受地面强干扰穹顶屏蔽（不落存档） */
        public boolean jammedBlocked = false;
        /** 手动优先打击地面坐标（世界像素；NaN 表示未标定地面目标） */
        public float manualTargetX = Float.NaN;
        public float manualTargetY = Float.NaN;
        /** 手动优先打击敌方低轨卫星 unitId（< 0 表示未点名卫星） */
        public int manualTargetUnitId = -1;

        public boolean hasManualGround() {
            return !Float.isNaN(manualTargetX) && !Float.isNaN(manualTargetY);
        }

        public boolean hasManualUnit() {
            return manualTargetUnitId >= 0;
        }

        public boolean hasManualOrder() {
            return hasManualGround() || hasManualUnit();
        }

        public int manualMode() {
            if (hasManualUnit()) return MANUAL_UNIT;
            if (hasManualGround()) return MANUAL_GROUND;
            return MANUAL_NONE;
        }

        public void setManualGround(float wx, float wy) {
            this.manualTargetX = wx;
            this.manualTargetY = wy;
            this.manualTargetUnitId = -1;
        }

        public void setManualUnit(int targetUnitId) {
            this.manualTargetUnitId = targetUnitId;
            this.manualTargetX = Float.NaN;
            this.manualTargetY = Float.NaN;
        }

        public void clearManualTarget() {
            this.manualTargetX = Float.NaN;
            this.manualTargetY = Float.NaN;
            this.manualTargetUnitId = -1;
        }
    }

    private static final ObjectMap<Integer, State> states = new ObjectMap<>();

    /** 取（必要时创建）某卫星的武器状态 */
    public static State state(int unitId) {
        State s = states.get(unitId);
        if (s == null) {
            s = new State();
            // 用名册里的持久值初始化：读档后名册由 SatelliteConsole 存档块（v4）恢复，
            // 中途加入的客机由 sat-state 广播恢复。不这样做的话弹夹会瞬间回满
            // （可反复存读档刷爆发伤害）、手动关掉的「自动/对星」开关也会静默重置回全开。
            SatelliteManager.SatelliteRecord r = SatelliteManager.recordOf(unitId);
            if (r != null) {
                s.ammo = r.loicAmmo;
                s.autoFire = r.loicAutoFire;
                s.attackSats = r.loicAttackSats;
                s.priority = clampPriority(r.loicPriority);
                if (r.loicManualMode == MANUAL_GROUND
                        && !Float.isNaN(r.loicManualX) && !Float.isNaN(r.loicManualY)) {
                    s.setManualGround(r.loicManualX, r.loicManualY);
                } else if (r.loicManualMode == MANUAL_UNIT && r.loicManualUnitId >= 0) {
                    s.setManualUnit(r.loicManualUnitId);
                }
            }
            states.put(unitId, s);
        }
        return s;
    }

    /** 标定某颗 LOIC 的手动优先打击地面坐标 */
    public static void setManualGround(int unitId, float wx, float wy) {
        state(unitId).setManualGround(wx, wy);
    }

    /** 标定某颗 LOIC 的手动优先打击低轨卫星目标 */
    public static void setManualUnit(int unitId, int targetUnitId) {
        state(unitId).setManualUnit(targetUnitId);
    }

    /** 清除某颗 LOIC 的手动优先打击标定（恢复自动索敌） */
    public static void clearManualTarget(int unitId) {
        State s = states.get(unitId);
        if (s != null) s.clearManualTarget();
    }

    /**
     * 丢弃某单位的状态。由 {@link SatelliteManager#onUnitDestroyed} 调用。
     * <p>
     * 不清理的话，长局多人对战里每被击落一颗 LOIC 就留下一条永不释放的
     * {@code ammo/autoFire/attackSats} 记录，{@code states} 只增不减。
     */
    public static void forget(int unitId) {
        states.remove(unitId);
        debugTick.remove(unitId);
        debugHadTarget.remove(unitId);
    }

    /** 已知状态（不存在返回 null；UI 只读用，不要凭空创建） */
    public static State peekState(int unitId) {
        return states.get(unitId);
    }

    /** 换图/读档时清空（与 SatelliteIntel 同步，见 SatelliteManager.reset） */
    public static void clear() {
        states.clear();
        debugTick.clear();
        debugHadTarget.clear();
    }

    /** 该单位是不是"低轨卫星"（LEO 或 SSO：SSO 与 LEO 同属低轨，只是倾角不同） */
    public static boolean isLowOrbitSatellite(Unit u) {
        // 判据必须走机型（SatelliteUnits.orbitOf）：玩家 Ctrl 接管后 controller 被换成 Player，
        // 按 controller 类型判断会把接管中的低轨卫星漏掉，LOIC 就能对它开火以外的行为全部失明。
        int orbit = SatelliteUnits.orbitOf(u);
        return orbit == silicon.world.blocks.satellite.SatelliteConsole.ORBIT_LEO
                || orbit == silicon.world.blocks.satellite.SatelliteConsole.ORBIT_SSO;
    }

    /**
     * 将瞄准坐标截断到 LOIC 最大射程圆内（纯数学工具，供手动准星预览与测试共用，
     * 与 {@code Weapon.bullet()} 的 {@code scaleLife} 落点公式完全一致）。
     */
    public static Vec2 clampAimPoint(float originX, float originY, float aimX, float aimY, float maxRange, Vec2 out) {
        float dx = aimX - originX;
        float dy = aimY - originY;
        float dst2 = dx * dx + dy * dy;
        if (maxRange > 0f && dst2 > maxRange * maxRange) {
            float inv = maxRange / (float) Math.sqrt(dst2);
            return out.set(originX + dx * inv, originY + dy * inv);
        }
        return out.set(aimX, aimY);
    }

    /**
     * 玩家接管 LOIC 手动瞄准时，检测光标附近是否正指向一颗射程内的合法敌方低轨卫星（或沙盒靶标卫星）。
     * 因为卫星本身 targetable/hittable = false，命中判定和世界画面瞄准锁定共用本方法，保证"框住就能打中"。
     */
    public static Unit findAimedSatellite(Unit loic, float shootX, float shootY, float aimX, float aimY, float limit) {
        if (loic == null || !loic.isValid()) return null;
        Unit best = null;
        float bestCursorDst = Float.MAX_VALUE;
        for (Unit u : Groups.unit) {
            if (u == loic || !u.isValid() || u.team == Team.derelict) continue;
            if (!isLowOrbitSatellite(u)) continue;
            if (u.team == loic.team && !isSandboxTarget(u)) continue;
            if (!u.within(shootX, shootY, limit + u.hitSize() / 2f)) continue;
            float snap = Math.max(u.hitSize() * 0.5f + 16f, MANUAL_SAT_SNAP_RADIUS);
            float d = Mathf.dst(aimX, aimY, u.x, u.y);
            if (d <= snap && d < bestCursorDst) {
                bestCursorDst = d;
                best = u;
            }
        }
        return best;
    }

    /** 检查该 LOIC 当前上行链路是否畅通（未绑定编码默认畅通；绑定编码则要求活源或 18s 通信星应急维持期） */
    public static boolean hasLoicUplink(Unit unit) {
        if (unit == null) return false;
        SatelliteManager.SatelliteRecord rec = SatelliteManager.recordOf(unit.id);
        if (rec == null || rec.code == null || rec.code.isEmpty()) {
            // 仅沙盒自测模式放行无绑定编码的 LOIC，正式对战禁止借解绑绕过上行失联
            return SatelliteManager.testSatelliteAvailable();
        }
        return silicon.world.blocks.signal.SignalChannel.hasUplink(unit.team, rec.code);
    }

    /** 检查地面坐标 (tx, ty) 是否处于该 LOIC 对应信道的强干扰保护穹顶内（≥ LOIC_JAM_THRESHOLD） */
    public static boolean isGroundJammedFor(SatelliteManager.SatelliteRecord rec, float tx, float ty) {
        if (rec != null && rec.channel >= 1 && rec.channel <= silicon.world.blocks.signal.SignalJammer.CHANNEL_MAX) {
            return silicon.world.blocks.signal.SignalChannel.jammerAt(rec.channel, tx, ty) >= LOIC_JAM_THRESHOLD;
        }
        float maxJam = 0f;
        for (int ch = 1; ch <= silicon.world.blocks.signal.SignalJammer.CHANNEL_MAX; ch++) {
            float j = silicon.world.blocks.signal.SignalChannel.jammerAt(ch, tx, ty);
            if (j > maxJam) maxJam = j;
        }
        return maxJam >= LOIC_JAM_THRESHOLD;
    }

    /** SEAD 反防空优先等级（值越小优先级越高：定位器 0 > 干扰器 1 > 反星塔 2 > 信号源 3 > 其它 4） */
    public static int seadBuildingRank(Building b) {
        if (b instanceof silicon.world.blocks.signal.SatelliteLocator.SatelliteLocatorBuild lb && lb.reporting && lb.enabled) {
            return 0;
        }
        if (b instanceof silicon.world.blocks.signal.SignalJammer.SignalJammerBuild jb && jb.jamming()) {
            return 1;
        }
        if (b instanceof silicon.world.blocks.defense.AsatInterceptor.AsatInterceptorBuild) {
            return 2;
        }
        if (b instanceof silicon.world.blocks.signal.SignalSource.SignalSourceBuild) {
            return 3;
        }
        return 4;
    }

    /** 判断建筑是否属于低价值被动结构（墙体/普通传送带/导管等），避免离子炮优先浪费在杂物上 */
    public static boolean isLowValueBuilding(Building b) {
        if (b == null || b.block == null) return true;
        if (b instanceof silicon.world.blocks.distribution.ItemTransferHub.ItemTransferHubBuild) return false;
        if (b.block instanceof silicon.world.blocks.power.GeneratorPump) return false;
        if (b.block instanceof Turret) return false;
        if (b.block instanceof PowerGenerator) return false;
        if (b.block instanceof CoreBlock) return false;
        if (b.block instanceof StorageBlock) return false;
        Category cat = b.block.category;
        return cat == Category.defense || cat == Category.distribution || cat == Category.liquid;
    }

    /**
     * 按当前指定的优先目标种类对敌方地面建筑分级（值越小优先级越高）：
     * <ul>
     *   <li>0~3：命中当前优先种类（按威胁/价值细分子级）；</li>
     *   <li>{@link #RANK_FALLBACK}（4）：其它功能建筑；</li>
     *   <li>{@link #RANK_LOW_VALUE}（5）：墙体/传送带/导管等低价值兜底目标。</li>
     * </ul>
     */
    public static int buildingRank(Building b, int priority) {
        if (b == null || b.block == null) return RANK_LOW_VALUE;
        int p = clampPriority(priority);
        switch (p) {
            case PRIO_SEAD: {
                int r = seadBuildingRank(b);
                if (r < 4) return r;
                return isLowValueBuilding(b) ? RANK_LOW_VALUE : RANK_FALLBACK;
            }
            case PRIO_TURRET: {
                if (b.block instanceof Turret || b.block.category == Category.turret) return 0;
                if (b.block.group == BlockGroup.projectors) return 1;
                return isLowValueBuilding(b) ? RANK_LOW_VALUE : RANK_FALLBACK;
            }
            case PRIO_POWER: {
                if (b.block instanceof PowerGenerator || (b.block.hasPower && b.block.outputsPower)) return 0;
                if (b.block instanceof PowerNode || b.block instanceof BeamNode || b.block.category == Category.power) return 1;
                return isLowValueBuilding(b) ? RANK_LOW_VALUE : RANK_FALLBACK;
            }
            case PRIO_INDUSTRY: {
                if (b.block instanceof UnitFactory || b.block instanceof Reconstructor || b.block.category == Category.units) return 0;
                if (b.block instanceof GenericCrafter || b.block.category == Category.crafting) return 1;
                if (b.block instanceof Drill || b.block.category == Category.production) return 2;
                return isLowValueBuilding(b) ? RANK_LOW_VALUE : RANK_FALLBACK;
            }
            case PRIO_CORE: {
                if (b.block instanceof CoreBlock) return 0;
                if (b instanceof silicon.world.blocks.satellite.SatelliteLauncher.SatelliteLauncherBuild
                        || b instanceof silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild) return 1;
                if (b.block instanceof StorageBlock
                        || b instanceof silicon.world.blocks.distribution.ItemTransferHub.ItemTransferHubBuild) return 2;
                return isLowValueBuilding(b) ? RANK_LOW_VALUE : RANK_FALLBACK;
            }
            case PRIO_NORMAL:
            case PRIO_ANTI_SAT:
            default:
                return isLowValueBuilding(b) ? RANK_LOW_VALUE : RANK_FALLBACK;
        }
    }

    /** 当前锁定的自动目标是否属于兜底/低优先目标（是则缩短复检周期至 15 tick，一旦高优先目标进入射程立刻换锁） */
    private static boolean isFallbackTarget(Teamc target, State s) {
        if (target == null || s == null || s.hasManualOrder()) return false;
        int prio = clampPriority(s.priority);
        if (prio == PRIO_ANTI_SAT && s.attackSats && target instanceof Building) {
            return true;
        }
        if (target instanceof Building b) {
            int rank = buildingRank(b, prio);
            if (isPreferredGroundPriority(prio)) return rank >= RANK_FALLBACK;
            return rank >= RANK_LOW_VALUE;
        }
        return false;
    }

    @Override
    public void update(Unit unit, WeaponMount mount) {
        State s = state(unit.id);
        boolean uplinkOk = hasLoicUplink(unit);
        s.uplinkLost = !uplinkOk;
        if (!uplinkOk) {
            // 失联停火：上行完全中断（含 18s 应急维持期结束）后停止索敌、开火并暂停回弹
            mount.target = null;
            mount.rotate = false;
            mount.shoot = false;
            super.update(unit, mount);
            return;
        }

        if (unit.isPlayer()) {
            // 玩家接管模式（原版单位控制体验）：彻底交出瞄准与开火扳机，清除旧 AI 锁定，
            // 同步 unit.aimX/aimY/isShooting 到 mount
            mount.target = null;
            mount.aimX = unit.aimX();
            mount.aimY = unit.aimY();
            mount.shoot = unit.isShooting() && s.ammo >= 1f;
        } else if (!s.autoFire) {
            // 停火留弹模式：跳过自动索敌以节省开销，保持正常回弹
            mount.target = null;
            mount.rotate = false;
            mount.shoot = false;
            s.jammedBlocked = false;
        } else if (!SatelliteManager.isAuthority()) {
            // 非权威客机不自行运行敌我自主索敌（敌方客机无敌星名册，本地模拟会导致停火/失联的敌方 LOIC 产生幻影轰炸）。
            // 权威端开火结果与反星光束经单位同步及 sat-loic-beam 下发。
            mount.target = null;
            mount.rotate = false;
            mount.shoot = false;
        } else {
            // 无人接管模式：走自动索敌 + 指定优先种类 + 控制台手动优先打击流程
            boolean can = unit.canShoot();
            float mountX = unit.x + Angles.trnsx(unit.rotation - 90f, x, y);
            float mountY = unit.y + Angles.trnsy(unit.rotation - 90f, x, y);
            // 先校验现目标：若目标死亡/出界/受干扰或玩家切换了优先目标种类，立即清空并同帧重锁（消除空窗）
            if (mount.target != null && checkTarget(unit, mount.target, mountX, mountY, bullet.range)) {
                mount.target = null;
                mount.retarget = 0f;
            }
            if ((mount.retarget -= Time.delta) <= 0f) {
                mount.target = findTarget(unit, mountX, mountY, bullet.range, bullet.collidesAir, bullet.collidesGround);
                if (mount.target == null) {
                    mount.retarget = targetInterval;
                } else if (isFallbackTarget(mount.target, s)) {
                    // 仅锁到兜底目标时每 0.25s 复检，高优先目标进圈后第一时间切换
                    mount.retarget = Math.min(targetSwitchInterval, 15f);
                } else {
                    mount.retarget = targetSwitchInterval;
                }
            }
            boolean shoot = false;
            if (mount.target != null) {
                float targetSize = mount.target instanceof Sized sz ? sz.hitSize() / 2f : 0f;
                shoot = mount.target.within(mountX, mountY, bullet.range + Math.abs(shootY) + targetSize) && can;
                if (predictTarget) {
                    Vec2 to = Predict.intercept(unit, mount.target, bullet);
                    mount.aimX = to.x;
                    mount.aimY = to.y;
                } else {
                    mount.aimX = mount.target.x();
                    mount.aimY = mount.target.y();
                }
            }
            mount.rotate = shoot;
            mount.shoot = shoot && s.ammo >= 1f;
        }

        super.update(unit, mount);
        // 弹药恢复：连续累积，30 秒恰好回满 1 发（上行失联时已在上方提前返回暂停回弹）
        if (s.ammo < maxAmmo) {
            s.ammo = Math.min(maxAmmo, s.ammo + Time.delta * unit.reloadMultiplier / rechargeTicks);
        }
        // 诊断：确认武器更新确实被引擎调用（若此日志不出现，问题在 canShoot/武器挂载，而非索敌）
        if (debug && debugDue(unit.id)) {
            dbg(unit.id, "update", "player=" + unit.isPlayer()
                    + " ammo=" + f2(s.ammo) + " auto=" + s.autoFire + " sats=" + s.attackSats
                    + " prio=" + s.priority + " jammed=" + s.jammedBlocked
                    + " manualMode=" + s.manualMode()
                    + " canShoot=" + unit.canShoot() + " mountTarget=" + desc(mount.target)
                    + " reload=" + f2(mount.reload) + " mountShoot=" + mount.shoot
                    + " aim=(" + f0(mount.aimX) + "," + f0(mount.aimY) + ")"
                    + " hadTarget=" + debugHadTarget.get(unit.id, Boolean.FALSE));
        }
    }

    /**
     * 索敌：自己遍历，而不是用引擎的 `Units.closestTarget`。两个理由：
     * <ul>
     *   <li>引擎那个只认**敌方**——沙盒里没有第二个队，只打敌方等于一炮都打不出去；
     *       因此沙盒放宽到"靶标卫星"（判据统一在 {@link SatelliteManager#isSandboxTarget}，
     *       与反卫星拦截塔、卫星定位器完全一致——三处若各写一份，必然出现「自己真正的卫星被自己打」这类偏差）；</li>
     *   <li>需要在候选集层面就排除"普通空中单位"：对星开关打开 ≠ 兼职防空。</li>
     * </ul>
     * 若该 LOIC 带有控制台下发的<b>手动优先打击标定</b>（地面坐标或敌方低轨卫星）：
     * <ul>
     *   <li>点名敌星时：只打该颗卫星，射程外保持停火留弹；目标被摧毁/失效后自动清除标定并恢复常规索敌；</li>
     *   <li>标定地面区域时：优先打击标定坐标 14 格内的最近敌方建筑，卫星未飞抵时保持停火留弹；
     *       飞抵且该区域已无敌方建筑时自动清除标定并恢复常规索敌。</li>
     * </ul>
     */
    @Override
    protected Teamc findTarget(Unit unit, float x, float y, float range, boolean air, boolean ground) {
        State s = state(unit.id);
        s.jammedBlocked = false;
        SatelliteManager.SatelliteRecord rec = SatelliteManager.recordOf(unit.id);
        float limit = range + Math.abs(shootY);

        // —— 手动点名模式 1：指定敌方低轨卫星（不受地面干扰穹顶影响） ——
        if (s.hasManualUnit()) {
            Unit tu = Groups.unit.getByID(s.manualTargetUnitId);
            boolean validManualSat = tu != null && tu.isValid() && tu != unit
                    && tu.team != Team.derelict && isLowOrbitSatellite(tu)
                    && (tu.team != unit.team || isSandboxTarget(tu));
            if (!validManualSat) {
                s.clearManualTarget();
                silicon.world.blocks.satellite.SatelliteConsole.broadcastLoicTarget(unit.team, unit.id, s);
            } else {
                if (s.attackSats && tu.checkTarget(air, ground) && tu.within(x, y, limit + tu.hitSize() / 2f)) {
                    return tu;
                }
                return null;
            }
        }

        final float limit2 = limit * limit;
        final int prio = clampPriority(s.priority);

        // —— 手动点名模式 2：指定地面优先打击区（14 格半径，区内同样遵循优先目标种类，受干扰穹顶屏蔽不可锁定） ——
        if (s.hasManualGround()) {
            float tx = s.manualTargetX;
            float ty = s.manualTargetY;
            boolean anyInZone = false;
            Building bestInZone = null;
            int bestZoneRank = Integer.MAX_VALUE;
            float bestToMark2 = Float.MAX_VALUE;
            if (ground) {
                for (Building b : Groups.build) {
                    if (!b.isValid() || b.block == null || !b.block.targetable) continue;
                    if (b.team == Team.derelict || b.team == unit.team) continue;
                    if (!unit.type.targetUnderBlocks && b.block.underBullets) continue;
                    float halfHit = b.hitSize() * 0.5f;
                    float zoneR = MANUAL_ZONE_RADIUS + halfHit;
                    float dxm = b.x - tx;
                    if (dxm > zoneR || dxm < -zoneR) continue;
                    float dym = b.y - ty;
                    if (dym > zoneR || dym < -zoneR) continue;
                    float distToMark2 = dxm * dxm + dym * dym;
                    if (distToMark2 > zoneR * zoneR) continue;
                    anyInZone = true;
                    float reach = limit + halfHit;
                    float dx = b.x - x;
                    if (dx > reach || dx < -reach) continue;
                    float dy = b.y - y;
                    if (dy > reach || dy < -reach) continue;
                    if (dx * dx + dy * dy > reach * reach) continue;
                    int rank = buildingRank(b, prio);
                    if (rank > bestZoneRank || (rank == bestZoneRank && distToMark2 >= bestToMark2)) continue;
                    if (isGroundJammedFor(rec, b.x, b.y)) {
                        s.jammedBlocked = true;
                        continue;
                    }
                    bestZoneRank = rank;
                    bestToMark2 = distToMark2;
                    bestInZone = b;
                }
            }
            if (bestInZone != null) {
                s.jammedBlocked = false;
                s.lockedPriority = prio;
                return bestInZone;
            }
            if (!anyInZone && Mathf.dst2(x, y, tx, ty) <= limit2) {
                s.clearManualTarget();
                silicon.world.blocks.satellite.SatelliteConsole.broadcastLoicTarget(unit.team, unit.id, s);
            } else {
                return null;
            }
        }

        boolean sats = s.attackSats;

        // 先搜低轨敌星（反星优先时优先锁定敌方 LOIC 离子炮，其次普通低轨星；其余模式按最近距离）
        Unit bestSat = null;
        int bestSatRank = Integer.MAX_VALUE;
        float bestSatDst2 = Float.MAX_VALUE;
        if (sats) {
            for (Unit u : Groups.unit) {
                if (u == unit || u.team == Team.derelict) continue;
                if (!isLowOrbitSatellite(u) || !u.checkTarget(air, ground)) continue;
                if (u.team == unit.team && !isSandboxTarget(u)) continue;
                float reach = limit + u.hitSize() * 0.5f;
                float dx = u.x - x;
                if (dx > reach || dx < -reach) continue;
                float dy = u.y - y;
                if (dy > reach || dy < -reach) continue;
                float d2 = dx * dx + dy * dy;
                if (d2 > reach * reach) continue;
                int satRank = (prio == PRIO_ANTI_SAT && u.type == SatelliteUnits.ionLeo) ? 0 : 1;
                if (satRank > bestSatRank || (satRank == bestSatRank && d2 >= bestSatDst2)) continue;
                bestSatRank = satRank;
                bestSatDst2 = d2;
                bestSat = u;
            }
        }
        if (prio == PRIO_ANTI_SAT && bestSat != null) {
            s.lockedPriority = prio;
            return bestSat;
        }

        // 地面建筑：跳过处于强干扰保护穹顶（≥ 22）下的敌方建筑；按指定优先目标种类分级择优（功能建筑 > 墙体/物流）
        Building bestGround = null;
        float bestGroundDst2 = Float.MAX_VALUE;
        int bestGroundRank = Integer.MAX_VALUE;
        if (ground) {
            for (Building b : Groups.build) {
                if (!b.isValid() || b.block == null || !b.block.targetable) continue;
                if (b.team == Team.derelict || b.team == unit.team) continue;
                if (!unit.type.targetUnderBlocks && b.block.underBullets) continue;
                float reach = limit + b.hitSize() * 0.5f;
                float dx = b.x - x;
                if (dx > reach || dx < -reach) continue;
                float dy = b.y - y;
                if (dy > reach || dy < -reach) continue;
                float d2 = dx * dx + dy * dy;
                if (d2 > reach * reach) continue;
                int rank = buildingRank(b, prio);
                if (rank > bestGroundRank || (rank == bestGroundRank && d2 >= bestGroundDst2)) continue;
                if (isGroundJammedFor(rec, b.x, b.y)) {
                    s.jammedBlocked = true;
                    continue;
                }
                bestGroundRank = rank;
                bestGroundDst2 = d2;
                bestGround = b;
            }
        }

        Teamc best;
        if (isPreferredGroundPriority(prio)) {
            if (bestGround != null && bestGroundRank < RANK_FALLBACK) {
                best = bestGround;
            } else if (bestSat != null && (bestGround == null || bestGroundRank >= RANK_LOW_VALUE || bestSatDst2 < bestGroundDst2)) {
                best = bestSat;
            } else {
                best = bestGround != null ? bestGround : bestSat;
            }
        } else {
            if (bestGround != null && bestSat != null) {
                // 常规模式下，低轨敌星优先于墙体/传送带等低价值杂物，与功能建筑按距离竞争
                if (bestGroundRank >= RANK_LOW_VALUE) {
                    best = bestSat;
                } else {
                    best = bestSatDst2 < bestGroundDst2 ? bestSat : bestGround;
                }
            } else {
                best = bestGround != null ? bestGround : bestSat;
            }
        }

        if (best != null) {
            s.jammedBlocked = false;
            s.lockedPriority = prio;
        }

        if (debug) {
            int buildings = 0, satellites = 0;
            for (Building b : Groups.build) {
                if (b.team == Team.derelict || b.team == unit.team) continue;
                if (Mathf.dst2(x, y, b.x, b.y) <= limit2) buildings++;
            }
            for (Unit u : Groups.unit) {
                if (u == unit || !isLowOrbitSatellite(u)) continue;
                if (Mathf.dst2(x, y, u.x, u.y) <= limit2) satellites++;
            }
            boolean had = best != null;
            debugHadTarget.put(unit.id, had);
            dbg(unit.id, "findTarget", "picked=" + desc(best)
                    + " prio=" + prio + " rank=" + bestGroundRank + " jammed=" + s.jammedBlocked
                    + " limit=" + f2(limit) + " range=" + f2(range)
                    + " inRangeBuildings=" + buildings + " inRangeSats=" + satellites);
        }
        return best;
    }

    /** 沙盒中的己方靶标卫星是唯一允许的同队 LOIC 目标（判据统一在 SatelliteManager）。 */
    private static boolean isSandboxTarget(Unit u) {
        return SatelliteManager.isSandboxTarget(u);
    }

    /**
     * 目标<b>失效判定</b>，与自定义索敌对称。
     * <p>
     * <b>语义务必看清</b>：引擎在 {@code Weapon.update()} 里的用法是
     * <pre>
     * if(mount.target != null &amp;&amp; checkTarget(unit, mount.target, mountX, mountY, bullet.range)){
     *     mount.target = null;   // 返回 true = 失效 = 清空目标
     * }
     * </pre>
     * 也就是说本方法返回 {@code true} 表示"该目标应被清除"。基类实现走
     * {@code Units.invalidateTarget}，会把沙盒己方建筑与 {@code targetable=false} 的卫星判为失效。
     * <p>
     * 这里改为按本武器的实际目标类型判断：**仍在射程内且类型合法就返回 false（保留）**，
     * 只有真的不可用（实体消失、被拆、越界、开关关闭或与手动点名目标冲突）才返回 true。
     */
    @Override
    protected boolean checkTarget(Unit unit, Teamc target, float x, float y, float range) {
        boolean invalid = checkTargetRaw(unit, target, x, y, range);
        // 诊断：这一步返回 true 会导致 Weapon.update 立刻清空目标（此前语义写反就是在这里静默失败）
        if (debug && invalid) {
            dbg(unit.id, "checkTarget", "REJECTED " + desc(target) + " range=" + f2(range));
        }
        return invalid;
    }

    /** 失效判定的实际逻辑（与诊断分离，便于阅读） */
    private boolean checkTargetRaw(Unit unit, Teamc target, float x, float y, float range) {
        State s = state(unit.id);
        float limit = range + Math.abs(shootY);

        if (s.hasManualUnit()) {
            if (!(target instanceof Unit u) || u.id != s.manualTargetUnitId) return true;
        } else if (s.hasManualGround()) {
            if (!(target instanceof Building b)) return true;
            if (Mathf.dst(s.manualTargetX, s.manualTargetY, b.x, b.y) > MANUAL_ZONE_RADIUS + b.hitSize() / 2f) {
                return true;
            }
        } else if (s.lockedPriority >= 0 && s.lockedPriority != clampPriority(s.priority)) {
            // 玩家切换了优先目标种类：立即判旧目标失效以便同帧重新择优
            return true;
        }

        if (target instanceof Building b) {
            if (!b.isValid() || b.block == null || !b.block.targetable || b.team == Team.derelict) return true;
            // 与 findTarget 对称：建筑永远只打敌方（不使用沙盒放宽）
            if (b.team == unit.team) return true;
            if (!unit.type.targetUnderBlocks && b.block.underBullets) return true;
            if (isGroundJammedFor(SatelliteManager.recordOf(unit.id), b.x, b.y)) {
                s.jammedBlocked = true;
                return true;
            }
            return !b.within(x, y, limit + b.hitSize() / 2f);
        }
        if (target instanceof Unit u) {
            if (!u.isValid() || u.team == Team.derelict) return true;
            if (!isLowOrbitSatellite(u)) return true;
            if (!s.attackSats) return true;
            // 与 findTarget 对称：同队只有靶标卫星在沙盒中放行，LOIC/普通卫星永远拒绝。
            if (u.team == unit.team && !isSandboxTarget(u)) return true;
            return !u.within(x, y, limit + u.hitSize() / 2f);
        }
        return true;
    }

    /**
     * 子弹出膛方向：直接取「枪口 → 目标」。
     * <p>
     * <b>必须覆写</b>：本武器刻意不转向（{@code rotate = false}），而引擎的默认实现
     * （{@code Weapon.bulletRotation}）在武器偏移为 0 时会退化成「单位朝向」——
     * 把 {@code bulletX/bulletY == 单位位置} 代入后，
     * <pre>
     * Angles.angle(bulletX, bulletY, aimX, aimY) + (unit.rotation - unit.angleTo(aimX, aimY))
     * </pre>
     * 两项相消，结果就是 {@code unit.rotation}（卫星的**轨迹切线**）。
     * 于是同轨道的卫星（切线相同）全部朝同一方向开火，与各自的目标无关 ——
     * 这正是实测到的「指向同一个方向而非同一个目标」。
     * <p>
     * 这里直接返回枪口到目标的绝对角度，不依赖单位朝向，也不需要武器转向时间。
     */
    @Override
    protected float bulletRotation(Unit unit, WeaponMount mount, float bulletX, float bulletY) {
        return Angles.angle(bulletX, bulletY, mount.aimX, mount.aimY);
    }

    /** 开火：先扣弹药；无人接管时受"自动发射"开关约束，玩家亲自接管开火仅受弹药约束 */
    @Override
    protected void shoot(Unit unit, WeaponMount mount, float shootX, float shootY, float rotation) {
        State s = state(unit.id);
        if (!hasLoicUplink(unit)) {
            s.uplinkLost = true;
            return;
        }
        boolean manualPlayer = unit.isPlayer();
        boolean blocked = (!manualPlayer && !s.autoFire) || s.ammo < 1f;
        dbg(unit.id, "shoot", "entered player=" + manualPlayer
                + " pos=(" + f0(shootX) + "," + f0(shootY) + ") aim=(" + f0(mount.aimX) + "," + f0(mount.aimY) + ")"
                + " rot=" + f0(rotation)
                + " ammo=" + f2(s.ammo) + " auto=" + s.autoFire
                + " blocked=" + blocked + " target=" + desc(mount.target));
        if (blocked) return;

        // 先判定目标是否为低轨卫星（反星打击不受地面干扰穹顶阻断）
        Unit target = null;
        if (manualPlayer) {
            // 用 this.shootY（枪口偏移字段），避免被同名形参 shootY（世界 Y 坐标）遮蔽导致射程膨胀到全图
            target = findAimedSatellite(unit, shootX, shootY, mount.aimX, mount.aimY, bullet.range + Math.abs(this.shootY));
        } else if (mount.target instanceof Unit u && isLowOrbitSatellite(u)) {
            target = u;
        }
        // 对地开火前检查地面强干扰保护穹顶（被干扰区拒止，不扣弹药、不开火）
        if (target == null) {
            SatelliteManager.SatelliteRecord rec = SatelliteManager.recordOf(unit.id);
            float checkX = mount.target instanceof Building b ? b.x : mount.aimX;
            float checkY = mount.target instanceof Building b ? b.y : mount.aimY;
            // 子弹开启 scaleLife 会被截断在射程圆内，干扰穹顶检测必须使用截断后的实际弹着点
            Vec2 clamped = clampAimPoint(shootX, shootY, checkX, checkY, bullet.range, arc.util.Tmp.v1);
            if (isGroundJammedFor(rec, clamped.x, clamped.y)) {
                s.jammedBlocked = true;
                return;
            }
        }
        s.ammo -= 1f;

        if (target != null) {
            if (!SatelliteManager.isAuthority()) return;
            // 定制 LOIC 离子束发射音效（权威端播放一次；客机统一由 sat-loic-beam 收包播放，避免接管客机双响）
            SiliconSounds.playOrFallback("loic-beam", mindustry.gen.Sounds.shootForeshadow,
                    shootX, shootY, Mathf.random(0.95f, 1.05f), 0.9f);
            float hitX = target.x, hitY = target.y;
            float beamRot = Angles.angle(shootX, shootY, hitX, hitY);
            // 卫星目标不生成可碰撞子弹：权威端本地播放（非无头）并向可见远端客机广播特效包，避免因 unitDeath 竞态丢光束
            playLoicBeamFx(shootX, shootY, hitX, hitY, beamRot);
            if (mindustry.Vars.net != null && mindustry.Vars.net.server() && Groups.player != null) {
                String pkt = Math.round(shootX) + "," + Math.round(shootY) + "|"
                        + Math.round(hitX) + "," + Math.round(hitY);
                for (mindustry.gen.Player p : Groups.player) {
                    if (p != null && p != mindustry.Vars.player && p.con != null
                            && canPlayerSeeLoicEvent(p, unit, target, shootX, shootY, hitX, hitY)) {
                        Call.clientPacketReliable(p.con, "sat-loic-beam", pkt);
                    }
                }
            }
            float beforeHealth = target.health;
            target.health -= bullet.damage;
            target.hitTime = 1f;
            if (debug) {
                dbg(unit.id, "satelliteDamage", "target=" + desc(target)
                        + " hp=" + f2(beforeHealth) + "->" + f2(Math.max(0f, target.health)));
            }
            if (target.health <= 0f && target.isValid()) target.kill();
            if (target.isValid()) {
                SatelliteAlerts.onSatelliteDamaged(target, bullet.damage, Time.time);
            } else {
                // 严禁向 Call.effect 传 null Color（TypeIO.writeColor 会对 null 抛 NPE 导致服务端断链），
                // 并按迷雾与情报可见性逐连接下发爆炸特效，避免跨迷雾暴露未探测击杀位置。
                if (!mindustry.Vars.headless
                        && (mindustry.Vars.player == null
                        || canTeamSeeLoicEvent(mindustry.Vars.player.team(), unit, target, shootX, shootY, hitX, hitY))) {
                    Fx.blastExplosion.at(hitX, hitY);
                    Fx.sparkExplosion.at(hitX, hitY);
                }
                if (mindustry.Vars.net != null && mindustry.Vars.net.server() && Groups.player != null) {
                    for (mindustry.gen.Player p : Groups.player) {
                        if (p != null && p != mindustry.Vars.player && p.con != null
                                && canPlayerSeeLoicEvent(p, unit, target, shootX, shootY, hitX, hitY)) {
                            Call.effect(p.con, Fx.blastExplosion, hitX, hitY, 0f, Color.white);
                            Call.effect(p.con, Fx.sparkExplosion, hitX, hitY, 0f, Color.white);
                        }
                    }
                }
                if (s.manualTargetUnitId == target.id) {
                    s.clearManualTarget();
                    silicon.world.blocks.satellite.SatelliteConsole.broadcastLoicTarget(unit.team, unit.id, s);
                }
            }
            return;
        }
        // 对地发射音效与子弹生成
        SiliconSounds.playOrFallback("loic-beam", mindustry.gen.Sounds.shootForeshadow,
                shootX, shootY, Mathf.random(0.95f, 1.05f), 0.9f);
        super.shoot(unit, mount, shootX, shootY, rotation);
        // 无人接管的 LOIC 在客机端跳过自主索敌（mount.shoot=false），需由服务器同步对地视觉弹道与落点特效
        if (mindustry.Vars.net != null && mindustry.Vars.net.server() && Groups.player != null) {
            mindustry.gen.Player controller = unit.isPlayer() ? unit.getPlayer() : null;
            float ax = mount.aimX, ay = mount.aimY;
            Vec2 clamped = clampAimPoint(shootX, shootY, ax, ay, bullet.range, arc.util.Tmp.v1);
            String pkt = unit.id + "|" + unit.team.id + "|"
                    + Math.round(shootX) + "," + Math.round(shootY) + "|"
                    + Math.round(clamped.x) + "," + Math.round(clamped.y);
            for (mindustry.gen.Player p : Groups.player) {
                if (p == null || p == mindustry.Vars.player || p.con == null) continue;
                // 接管该 LOIC 的远端客机自己已执行 super.shoot()，跳过以避免双子弹与双音效
                if (p == controller) continue;
                if (canPlayerSeeLoicEvent(p, unit, null, shootX, shootY, clamped.x, clamped.y)) {
                    Call.clientPacketReliable(p.con, "sat-loic-ground", pkt);
                }
            }
        }
    }

    /** 判断某玩家是否可见此次 LOIC 开火/命中事件（己方、被击方、定位器已上报、无迷雾或任一端点在视野内） */
    private static boolean canPlayerSeeLoicEvent(
            mindustry.gen.Player p, Unit shooter, Unit targetSat,
            float sx, float sy, float hx, float hy) {
        return p != null && canTeamSeeLoicEvent(p.team(), shooter, targetSat, sx, sy, hx, hy);
    }

    private static boolean canTeamSeeLoicEvent(
            Team viewer, Unit shooter, Unit targetSat,
            float sx, float sy, float hx, float hy) {
        if (viewer == null) return true;
        if (shooter != null && shooter.team == viewer) return true;
        if (targetSat != null && targetSat.team == viewer) return true;
        if (mindustry.Vars.state == null || !mindustry.Vars.state.rules.fog) return true;
        if (shooter != null && SatelliteIntel.isReported(viewer, shooter, Time.time)) return true;
        if (targetSat != null && SatelliteIntel.isReported(viewer, targetSat, Time.time)) return true;
        if (mindustry.Vars.fogControl == null) return false;
        return mindustry.Vars.fogControl.isVisibleTile(viewer, mindustry.core.World.toTile(sx), mindustry.core.World.toTile(sy))
                || mindustry.Vars.fogControl.isVisibleTile(viewer, mindustry.core.World.toTile(hx), mindustry.core.World.toTile(hy));
    }

    /** 客机复现服务器同步的 LOIC 自动对地打击视觉弹道与音效 */
    public static void playLoicGroundShotFx(int unitId, int teamId, float shootX, float shootY, float aimX, float aimY) {
        if (mindustry.Vars.headless) return;
        Unit u = Groups.unit != null ? Groups.unit.getByID(unitId) : null;
        if (u != null && u.isLocal()) return;
        LoicWeapon weapon = null;
        if (SatelliteUnits.ionLeo != null && SatelliteUnits.ionLeo.weapons != null) {
            for (int i = 0; i < SatelliteUnits.ionLeo.weapons.size; i++) {
                if (SatelliteUnits.ionLeo.weapons.get(i) instanceof LoicWeapon lw) {
                    weapon = lw;
                    break;
                }
            }
        }
        if (weapon == null || weapon.bullet == null) return;
        Team team = (u != null && u.team != null)
                ? u.team
                : (teamId >= 0 && teamId < Team.all.length ? Team.get(teamId) : Team.derelict);
        float rot = Angles.angle(shootX, shootY, aimX, aimY);
        float range = Math.max(1f, weapon.bullet.range);
        float lifeScl = weapon.bullet.scaleLife
                ? Mathf.clamp(Mathf.dst(shootX, shootY, aimX, aimY) / range, 0.01f, 1f) : 1f;
        SiliconSounds.playOrFallback("loic-beam", mindustry.gen.Sounds.shootForeshadow,
                shootX, shootY, Mathf.random(0.95f, 1.05f), 0.9f);
        if (weapon.bullet.shootEffect != null) weapon.bullet.shootEffect.at(shootX, shootY, rot);
        if (weapon.bullet.smokeEffect != null) weapon.bullet.smokeEffect.at(shootX, shootY, rot);
        weapon.bullet.create(u, team, shootX, shootY, rot, 1f, lifeScl);
    }

    /** 播放 LOIC 反星轨道离子束与命中特效（仅客户端/听服本地） */
    public static void playLoicBeamFx(float shootX, float shootY, float hitX, float hitY, float beamRot) {
        if (mindustry.Vars.headless) return;
        SatelliteUnits.ionShootFx.at(shootX, shootY, beamRot);
        SatelliteUnits.ionOrbitalBeamFx.at(shootX, shootY, beamRot, new float[]{hitX, hitY});
        SatelliteUnits.ionHitFx.at(hitX, hitY, beamRot);
        Fx.shockwave.at(hitX, hitY);
    }

    // ————— 诊断辅助 —————

    private static String f0(float v) { return String.valueOf((int) v); }
    private static String f2(float v) { return String.valueOf(Math.round(v * 100f) / 100f); }

    /** 目标的可读描述（诊断日志用） */
    private static String desc(Object t) {
        if (t == null) return "null";
        if (t instanceof Building b) return "Building(" + b.block.name + ",team=" + b.team + ",hp=" + (int) b.health + ")";
        if (t instanceof Unit u) return "Unit(" + u.type.name + ",id=" + u.id + ",team=" + u.team + ")";
        return t.getClass().getSimpleName();
    }

    /** 是否已就绪（弹药 ≥ 1 且开启自动发射）——UI 与调试用 */
    public static boolean ready(Unit unit) {
        State s = state(unit.id);
        return s.autoFire && s.ammo >= 1f;
    }

    // ————————————————— 诊断插桩 —————————————————
    //
    // 开火链路连续多次判断失误（hasAmmo 门控、沙盒放宽、checkTarget 语义），
    // 所以这里留下可开关的运行时日志：打开后能一次性区分
    //   「武器根本没被更新」/「更新了但索敌为空」/「有目标但被校验清掉」/「校验通过却没进 shoot」
    // 这四种完全不同的故障。默认关闭，避免刷屏。
    //
    // 输出**不走引擎日志**：last_log.txt 每次启动都会被清空重写，一次没进图的启动就会把
    // 上一次的现场冲掉（已实际踩到）。这里直接追加写独立文件，除非手工删除否则不会丢。

    /**
     * 诊断开关（默认关闭，可在设置里按需打开）。
     * <p>
     * 仅在开启时才向数据目录写入 {@code silicon-loic-diag.log}，避免正式游玩时产生无意义的磁盘写入。
     */
    public static boolean debug = false;

    /** 诊断文件行数上限（防无限增长；达到后停写并留一行标记） */
    private static final int DIAG_MAX_LINES = 600;
    private static int diagLines = 0;
    private static boolean diagLimitHit = false;

    /** 独立诊断文件（追加写，不经引擎日志系统，避免被 last_log.txt 覆盖） */
    private static final String DIAG_FILE = "silicon-loic-diag.log";

    /** 诊断输出节流（每颗卫星每 N tick 最多一条） */
    private static final int DEBUG_INTERVAL = 60;
    private static final ObjectMap<Integer, Integer> debugTick = new ObjectMap<>();

    /** 诊断是否已被启用过一次（用于只写一次"诊断已启动"标记） */
    private static boolean diagAnnounced = false;

    /** 该卫星本轮是否应当输出诊断（按 tick 节流；返回 true 时已累计计数） */
    private static boolean debugDue(int unitId) {
        int t = debugTick.get(unitId, 0) + 1;
        if (t >= DEBUG_INTERVAL) {
            debugTick.put(unitId, 0);
            return true;
        }
        debugTick.put(unitId, t);
        return false;
    }

    /**
     * 追加一行诊断到独立文件。
     * <p>
     * 用 {@code arc.Files} 的相对路径落在游戏数据目录（与 mods 同级），便于直接查看；
     * 写失败绝不影响游戏逻辑（整段包在 try 里，异常直接吞掉）。
     */
    private static void diagLine(String text) {
        if (diagLimitHit) return;
        try {
            // 用 java.io.FileWriter 显式 flush：arc 的 Fi.writeString 受缓冲影响，
            // 之前的会话里出现过"世界已加载但文件仍是启动阶段内容"的假象。
            java.io.File target = mindustry.Vars.dataDirectory.child(DIAG_FILE).file();
            java.io.FileWriter fw = new java.io.FileWriter(target, true);
            fw.write(text + "\n");
            fw.flush();
            fw.close();
            if (++diagLines >= DIAG_MAX_LINES) {
                diagLimitHit = true;
                java.io.FileWriter end = new java.io.FileWriter(target, true);
                end.write("[diag-limit] reached " + DIAG_MAX_LINES + " lines\n");
                end.flush();
                end.close();
            }
        } catch (Throwable ignored) {
            // 诊断写失败不影响游戏
        }
    }

    /** 统一诊断输出（只在 debug 打开时写文件） */
    private static void dbg(int unitId, String stage, String detail) {
        if (!debug) return;
        if (!diagAnnounced) {
            diagAnnounced = true;
            diagLine("=== LOIC 诊断已启用 " + System.currentTimeMillis() + " ===");
        }
        diagLine("[" + stage + "] unit=" + unitId + " " + detail);
    }

    /** 上一次诊断时看到的目标（用于区分"从未找到过目标"与"目标被中途清掉"） */
    private static final ObjectMap<Integer, Boolean> debugHadTarget = new ObjectMap<>();

    /**
     * 世界加载探针：由 {@code WorldLoadEvent} 调用（仅在 {@link #debug} 开启时写盘）。
     * <p>
     * 用途：区分"世界根本没加载"与"加载了但没有卫星/武器未更新"。
     */
    public static void diagWorldLoaded() {
        if (!debug) return;
        int sats = 0;
        int armed = 0;
        try {
            for (Unit u : Groups.unit) {
                if (!SatelliteUnits.isSatellite(u)) continue;
                sats++;
                if (u.type != null && u.type.hasWeapons() && u.type.weapons.size > 0) armed++;
            }
        } catch (Throwable ignored) {
        }
        diagLine("[worldLoaded] t=" + System.currentTimeMillis() + " sats=" + sats + " armedTypes=" + armed
                + " debug=" + debug);
    }
}
