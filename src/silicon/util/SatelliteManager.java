package silicon.util;

import arc.Core;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.math.Angles;
import arc.math.Mathf;
import arc.struct.IntSeq;
import arc.struct.IntSet;
import arc.struct.ObjectIntMap;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import mindustry.content.Fx;
import mindustry.entities.Effect;
import mindustry.game.Gamemode;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Player;
import mindustry.gen.Sounds;
import mindustry.gen.Unit;
import mindustry.graphics.Layer;
import mindustry.graphics.Pal;
import mindustry.type.UnitType;
import mindustry.Vars;
import silicon.content.SatelliteUnits;
import silicon.world.blocks.satellite.SatelliteConsole;
import silicon.world.blocks.satellite.SatelliteLauncher;
import silicon.world.blocks.signal.SignalChannel;
import silicon.world.blocks.signal.SignalJammer;

/**
 * 卫星系统全局状态（按队伍）：
 * - 待发射卫星：由卫星发射中枢生产（每中枢同时 1 颗），生产完成后登记；燃料（石油）与缓冲电力（10000）均存储于中枢
 * - 在轨卫星：真实引擎单位（SatelliteUnits 四机型），由卫星控制台发射；**不是圆轨道**，而是
 *   「回绕扫描 + 正弦摆动」的星下点轨迹（见 {@link #scanXAt}/{@link #scanYAt}）：
 *   LEO/MEO 东西向匀速回绕（到头从另一侧进入）+ 南北正弦摆动，SSO 对偶（南北回绕 + 东西摆动 = 极轨），
 *   GEO 真定点（与时间无关）。正弦轴按该轨道覆盖半径内缩，回绕进出场按 {@link #WRAP_FADE} 淡入淡出；
 *   覆盖为星下点覆盖圆（半径随图幅短半轴等比缩放，250×250 基准 LEO 40 / MEO 60 / SSO 25 格，
 *   GEO 整图定点；轨道越高覆盖越大、强度越低）；
 *   只能被 scripted 伤害（unit.damage()，如 ASAT 拦截塔）击落，地面单位/炮塔对其完全失明
 * - 名册 SatelliteRecord（每星一条：unitId/编码/信道/轨道/相位）是卫星语义的唯一载体：
 *   编码决定其为哪条信号提供覆盖，信道在发射时从所选编码的信号源固化（源被拆不影响干扰判定），
 *   相位驱动确定性轨道（位置 = 相位 + 时间的纯函数）。名册由控制台存档块代存（无自定义实体组件），
 *   客机经 sat-state 广播镜像
 * - 在轨数量 = 存活名册条数（卫星可被击落，数量随之下降）；配对计数（中枢/控制台 1:1）只统计地面覆盖，
 *   卫星覆盖仅解锁"远方指派"——全图覆盖不再把所有中枢算进同一范围，消除 MULTI_HUB 自锁
 */
public class SatelliteManager {
    /** 发射结果 */
    public static final int LAUNCH_OK = 0;
    /** 无待发射卫星 */
    public static final int LAUNCH_NO_READY = 1;
    /** 燃料不足（石油少于该轨道需求） */
    public static final int LAUNCH_NO_FUEL = 2;
    /** 缓冲电力不足（< 10000） */
    public static final int LAUNCH_NO_POWER = 3;
    /** 轨道与卫星种类不匹配（信号卫星不能发 SSO） */
    public static final int LAUNCH_ORBIT_FORBIDDEN = 4;
    /** 未绑定卫星发射中枢（无信号/信号范围内无中枢/控制台不在信号范围内） */
    public static final int LAUNCH_NO_HUB = 5;
    /** 所选信号范围内存在多个卫星发射中枢 */
    public static final int LAUNCH_MULTI_HUB = 6;
    /** 所选信号范围内存在多个卫星控制台 */
    public static final int LAUNCH_MULTI_CONSOLE = 7;

    /**
     * 在轨卫星名册（按队伍）——权威端维护真值，客机经 sat-state 广播镜像。
     * 记录与卫星实体按 unitId 关联；编码为 null 的记录是"未绑定"兜底（读档名册丢失的
     * 卫星实体对账补建），仅提供覆盖强度、不参与任何编码绑定。
     */
    private static final ObjectMap<Team, Seq<SatelliteRecord>> satRecords = new ObjectMap<>();
    /** 已生产完成、待发射的中枢列表（按队伍）——仅主机使用。注意客机 updateTile 照常运行
     *  （v159 引擎的 Groups.build.update 不排除 net.client()），客机 register() 只写本端镜像、
     *  不参与权威判定（权威值以主机广播的 sat-state 为准） */
    private static final ObjectMap<Team, Seq<SatelliteLauncher.SatelliteLauncherBuild>> readyLaunchers = new ObjectMap<>();
    /** 客机端镜像的待发射数（主机广播 sat-state 填充；主机端直接用 readyLaunchers） */
    private static final ObjectIntMap<Team> readyMirror = new ObjectIntMap<>();
    /** 客机端镜像：待发射第一颗的种类 / 制造中种类（-1=无；主机端实时计算） */
    private static final ObjectIntMap<Team> readyTypeMirror = new ObjectIntMap<>();
    private static final ObjectIntMap<Team> producingTypeMirror = new ObjectIntMap<>();
    /** 状态广播字段分隔符（编码：teamId|sigC|testC|名册|readyC|readyType|producingType；
     *  名册条目 "unitId:code:channel:orbit:type:phaseBits"，条目间 ';'，空名册为空字段） */
    static final String SEP = "|";
    /** 每星信号强度（覆盖圆内、未被压制时的原始强度；多星按非相干功率合成 √(Σeᵢ²) 叠加）——轨道越高覆盖越大、强度越低：
     *  LEO 9.9 / MEO 8.58 / GEO 7.26 = 旧 15 标度值 ×6.6（与地面同一 0~99 标度；单星净空有效值 7.9/5.5/3.5，
     *  均超过转发阈值 3.3），SSO 特例 9.9（小覆盖强信号） */
    public static float satelliteStrength(int orbit) {
        switch (orbit) {
            case SatelliteConsole.ORBIT_MEO: return 8.58f;
            case SatelliteConsole.ORBIT_GEO: return 7.26f;
            default: return 9.9f; // LEO 与 SSO
        }
    }

    /** 自定义切入走廊（目标点过境航向：东北/东南/西北/西南） */
    public static final int CORRIDOR_NE = 0;
    public static final int CORRIDOR_SE = 1;
    public static final int CORRIDOR_NW = 2;
    public static final int CORRIDOR_SW = 3;
    public static final int CORRIDOR_COUNT = 4;
    /** 非 GEO 定制发射最小入轨飞临前置（秒）：禁止骑脸空降，保证敌方定位器/拦截塔有合理反应窗口 */
    public static final float MIN_LEAD_SEC = 8f;
    /** 高价值卫星被动自动电子诱饵（ECM 箔条）冷却时间（tick；45 秒） */
    public static final float ECM_COOLDOWN_TICKS = 45f * 60f;
    /** 被动电子诱饵触发后使锁定中的 ASAT 拦截塔失锁致盲时长（tick；3.5 秒） */
    public static final float ECM_BLIND_TICKS = 3.5f * 60f;

    /** 各轨道 TOT 标准入轨飞临前置时长（秒）：既不提前太久暴露，也留足合理飞临切入段 */
    public static float standardLeadSec(int orbit) {
        switch (orbit) {
            case SatelliteConsole.ORBIT_MEO: return 30f;
            case SatelliteConsole.ORBIT_SSO: return 16f;
            case SatelliteConsole.ORBIT_GEO: return 0f;
            default: return 20f; // LEO
        }
    }

    /** 立即发射+已选目标点时的默认上游入轨前置（秒），强制不小于 MIN_LEAD_SEC */
    public static float immediateLeadSec(int orbit) {
        if (orbit == SatelliteConsole.ORBIT_GEO) return 0f;
        return Math.max(MIN_LEAD_SEC, standardLeadSec(orbit) * 0.6f);
    }

    /** 统一计算当前计划时序下的飞临前置时长（秒），供预览、摘要与排程共用 */
    public static float plannedLeadSec(int orbit, int timingMode, float delaySec, float worldW, float worldH) {
        if (orbit == SatelliteConsole.ORBIT_GEO) return 0f;
        if (timingMode == SatelliteConsole.TIMING_TOT) {
            return solveTotSchedule(orbit, delaySec, worldW, worldH).leadSec;
        }
        if (timingMode == SatelliteConsole.TIMING_DELAY) {
            return standardLeadSec(orbit);
        }
        return immediateLeadSec(orbit);
    }

    /** 某颗在轨卫星是否具备被动自动电子诱饵（MEO / GEO / LOIC 具备，低成本 LEO 信号星不具备） */
    public static boolean hasPassiveEcm(SatelliteRecord r) {
        if (r == null) return false;
        return r.type == SatelliteLauncher.TYPE_ION
                || r.orbit == SatelliteConsole.ORBIT_MEO
                || r.orbit == SatelliteConsole.ORBIT_GEO;
    }

    /** 发射轨道定制计划（可选：为 null 或 !hasTarget 时走现版发射中枢就近入轨） */
    public static class LaunchPlan {
        public boolean hasTarget = false;
        public float targetX = Float.NaN;
        public float targetY = Float.NaN;
        public int corridor = CORRIDOR_NE;
        /** 入轨飞临前置（秒；<=0 时按 immediateLeadSec 自动选取） */
        public float leadSec = 0f;

        public LaunchPlan() {
        }

        public LaunchPlan(float targetX, float targetY, int corridor, float leadSec) {
            this.hasTarget = Float.isFinite(targetX) && Float.isFinite(targetY);
            this.targetX = targetX;
            this.targetY = targetY;
            this.corridor = clampCorridor(corridor);
            this.leadSec = leadSec;
        }

        /** 立即自定义发射规划（自动使用该轨道立即发射前置时长） */
        public static LaunchPlan immediate(float targetX, float targetY, int corridor) {
            return new LaunchPlan(targetX, targetY, corridor, 0f);
        }

        /** 指定过顶前置时长的自定义发射规划（定时/TOT 发射使用） */
        public static LaunchPlan custom(float targetX, float targetY, int corridor, float leadSec) {
            return new LaunchPlan(targetX, targetY, corridor, leadSec);
        }
    }

    /** 夹取过顶走廊编号到 [CORRIDOR_NE, CORRIDOR_SW] */
    public static int clampCorridor(int corridor) {
        return Math.max(CORRIDOR_NE, Math.min(CORRIDOR_SW, corridor));
    }

    /** TOT 准点抵顶可行性与倒计时解算结果 */
    public static class TotSchedule {
        public boolean feasible;
        public float launchWaitSec;
        public float leadSec;
        public float minFeasibleTotSec;
    }

    /** 按轨道与期望过顶秒数求 TOT 排程（不依赖具体目标点，供控制台校验最小前置约束） */
    public static TotSchedule solveTotSchedule(int orbit, float totSec, float worldW, float worldH) {
        TotSchedule out = new TotSchedule();
        if (orbit == SatelliteConsole.ORBIT_GEO) {
            out.minFeasibleTotSec = SatelliteConsole.MIN_DELAY_SEC;
            out.feasible = totSec >= out.minFeasibleTotSec - 1e-3f;
            out.launchWaitSec = Math.max(0f, totSec);
            out.leadSec = 0f;
            return out;
        }
        out.minFeasibleTotSec = MIN_LEAD_SEC;
        if (totSec < MIN_LEAD_SEC - 1e-3f) {
            out.feasible = false;
            out.launchWaitSec = 0f;
            out.leadSec = MIN_LEAD_SEC;
            return out;
        }
        out.feasible = true;
        float stdLead = standardLeadSec(orbit);
        if (totSec > stdLead) {
            out.launchWaitSec = totSec - stdLead;
            out.leadSec = stdLead;
        } else {
            out.launchWaitSec = 0f;
            out.leadSec = totSec;
        }
        return out;
    }

    /** 目标点过境走廊与 TOT 准点抵顶的解析解（零分配复用输出） */
    public static class OrbitSolution {
        public float uHit;
        public float uLaunch;
        public float waveOffset;
        public byte orbitDir = 1;
        public float geoX = Float.NaN;
        public float geoY = Float.NaN;
        public float waitSec;
        public float leadSec;
    }

    /** 在轨卫星记录：卫星语义的自定义数据载体 */
    public static class SatelliteRecord {
        /** 卫星实体 id（名册与实体按此关联；实体 id 随存档持久化） */
        public int unitId;
        /** 携带的信号编码（null=未绑定兜底记录，不参与编码绑定） */
        public String code;
        /** 发射时固化的信道（从该编码的信号源解析；-1=无法解析/未绑定，此类卫星不可被信道干扰） */
        public int channel = -1;
        /** 发射轨道（SatelliteConsole.ORBIT_*），决定覆盖半径与轨道周期 */
        public int orbit;
        /** 卫星类型（SatelliteLauncher.TYPE_SIGNAL / TYPE_ION）：发射时由中枢的所选种类固化。
         *  与轨道**正交**，所以必须单独存——此前只能用"轨道==SSO"近似判断种类，会算错。 */
        public int type = SatelliteLauncher.TYPE_SIGNAL;
        /** 轨道相位（扫描进度 u；GEO 未自定义坐标时为定点方位角）——自累加存档字段，读档续接不跳位 */
        public float phase;
        /** v6: 正弦轴相位偏移（弧度 rad；0 = 现版默认波形） */
        public float waveOffset = 0f;
        /** v6: 主轴巡航方向（+1 顺行，-1 逆行；旧档默认 +1） */
        public byte orbitDir = 1;
        /** v6: GEO 自定义定点世界坐标（NaN = 回退现版图心小环） */
        public float geoX = Float.NaN;
        public float geoY = Float.NaN;
        /** v6: 被动自动电子诱饵剩余冷却（tick；0 = 就绪） */
        public float ecmCooldown = 0f;
        /**
         * LOIC 弹药（浮点，连续恢复）。只有 {@link SatelliteLauncher#TYPE_ION} 卫星有意义。
         * <p>
         * 存在这里而不是只放 {@code LoicWeapon.states}：那张表是纯内存的，读档后状态重建会让
         * 弹夹瞬间回满（可 SL 刷爆发）、手动关掉的「自动/对星」开关也会静默重置回全开。
         */
        public float loicAmmo = 5f;
        /** LOIC 自动发射开关（关掉即完全停火）。默认开。 */
        public boolean loicAutoFire = true;
        /** LOIC 是否攻击低轨卫星（关掉则只打地面建筑）。默认开。 */
        public boolean loicAttackSats = true;
        /** v6: LOIC 自动索敌优先策略（0=常规 / 1=反防空与电子战 SEAD / 2=优先反星） */
        public int loicPriority = LoicWeapon.PRIO_NORMAL;
        /** v5: LOIC 手动点名模式（0=无，1=地面坐标，2=敌星 unitId） */
        public int loicManualMode = LoicWeapon.MANUAL_NONE;
        /** v5: LOIC 手动标定地面坐标（世界像素） */
        public float loicManualX = Float.NaN;
        public float loicManualY = Float.NaN;
        /** v5: LOIC 手动点名敌方低轨卫星 unitId */
        public int loicManualUnitId = -1;
    }

    /** 本端是否为状态权威端（dedicated 服务器或 host，或单机）：只有权威端执行发射/生产登记 */
    public static boolean isAuthority() {
        return Vars.net.server() || !Vars.net.active();
    }

    /**
     * 沙盒自测放宽的**总开关**（仅沙盒模式为真）——反卫星拦截塔、卫星定位器与 LOIC 用它，
     * 以便单机沙盒里验证整条攻击/探测链路（沙盒没有第二个队，只打敌方则无法自测）。
     * <p>
     * <b>注意：这只是"允许放宽"，不等于"放宽一切同队卫星"。</b>必须再用
     * {@link #isSandboxTarget(Unit)} 判定具体对象——只有沙盒靶标卫星
     * （{@code silicon-satellite-target}，玩家手动放置的测试靶）才允许被本队设施当作目标。
     * 早先拦截塔与定位器直接拿本开关做判据，等于"沙盒里连自己真正的在轨卫星都打"：
     * 沙盒玩家一放下定位器，自己的卫星就被自家拦截塔锁上，实测中这是明确的误伤。
     */
    public static boolean testSatelliteAvailable() {
        return Vars.state != null && Vars.state.rules != null && Vars.state.rules.mode() == Gamemode.sandbox;
    }

    /**
     * 单个卫星是否属于"沙盒自测靶标"——定位器 / 拦截塔 / LOIC 三处放宽判据的唯一来源。
     * <p>
     * 只认 {@link SatelliteUnits#targetSatellite} 这一种机型：它是玩家在沙盒里手动放下的测试靶，
     * 不是玩家的在轨资产，打掉它不损失任何东西。自己发射的 LEO/MEO/GEO 卫星无论什么模式
     * 都不会被本队设施锁定。
     */
    public static boolean isSandboxTarget(Unit u) {
        return u != null
                && testSatelliteAvailable()
                && SatelliteUnits.targetSatellite != null
                && u.type == SatelliteUnits.targetSatellite;
    }

    private static final Color LAUNCH_FX_CYAN = Color.valueOf("6fd8ff");

    /**
     * 卫星发射辅助世界特效（配合 {@link SatelliteLaunchVfx} 方块五阶段主特效）：
     * 简洁干净的高速地面冲击环 + 发射井闪光 + 距离衰减震屏，不再用爆破黑烟遮挡运载火箭升空。
     */
    public static final Effect launchFx = new Effect(75f, 260f, e -> {
        Draw.z(Layer.effect);
        float f = e.fin();
        float fout = e.fout();
        arc.graphics.g2d.Lines.stroke(0.8f + 3.2f * fout);
        Draw.color(Pal.lightOrange, Color.white, fout * 0.5f);
        arc.graphics.g2d.Lines.circle(e.x, e.y, 8f + arc.math.Interp.pow3Out.apply(f) * 86f);
        arc.graphics.g2d.Lines.stroke(0.6f + 1.8f * fout);
        Draw.color(LAUNCH_FX_CYAN, fout * 0.85f);
        arc.graphics.g2d.Lines.circle(e.x, e.y, 12f + arc.math.Interp.pow2Out.apply(f) * 112f);
        if (f < 0.25f) {
            float fl = 1f - f / 0.25f;
            Draw.color(Color.white, fl * 0.7f);
            Fill.circle(e.x, e.y, 6f + (1f - fl) * 18f);
        }
        arc.graphics.g2d.Lines.stroke(1f);
        Draw.reset();
    });

    /** 世界卸载/重置时清空（ResetEvent：存档读入前、返回主菜单、新开局都会触发——
     *  名册在读档流程中由控制台存档块重建） */
    public static void reset() {
        satRecords.clear();
        readyLaunchers.clear();
        readyMirror.clear();
        readyTypeMirror.clear();
        producingTypeMirror.clear();
        SatelliteIntel.clear(); // 定位情报同样按世界生命周期清理（换图/读档后旧坐标无意义）
        LoicWeapon.clear();     // 清空旧局内存状态表（读档时后续由 SatelliteConsole v5 存档块恢复名册再懒加载）
        SatelliteAlerts.clear(); // 清空旧局告警节流冷却与计数
        SatelliteTrajectory.clearPins(); // 清空旧局钉选轨迹，避免跨图残留 unitId
        SignalChannel.clearGrace(); // 清空旧局 18s 上行应急维持窗口
    }

    /** 世界加载完成后对账（WorldLoadEvent + app.post 延迟一拍 + 控制器节流兜底）。
     *  <p>WorldLoadEvent 那次**不能剪除**记录：存档读入顺序是 map → entities，该事件在 map 结束时
     *  就触发，此刻单位实体还没读入，按 getByID 剪除会误杀刚从控制台恢复的名册（卫星冻结+无信号的
     *  读档 bug）。真正生效的对账走 {@code Core.app.post(() -> onWorldLoaded(true))}——那一拍 entities
     *  区域已读完，可以安全剪除死记录。 */
    public static void onWorldLoaded() {
        onWorldLoaded(false);
    }

    /**
     * @param pruneDead true 时剪除「名册有记录、但实体已不存在」的行。
     *                  只能在单位读入完成后调用（见 {@link #onWorldLoaded()}），否则会误杀。
     *                  实体被击落的正常路径由 {@link #onUnitDestroyed} 除名；这里是兜底：
     *                  存档 entity id 重复被引擎重新分配（SaveVersion.java:503-514）等异常情况下，
     *                  旧记录会永久残留并使 launchedCount 虚高。
     */
    public static void onWorldLoaded(boolean pruneDead) {
        // 只在权威端剪除：客机名册是广播镜像（applyState 每次整表替换，本就会清掉死行），
        // 而客机的单位是随后才陆续同步到的——抢在实体到位前剪除只会让覆盖显示短暂空窗。
        if (pruneDead && isAuthority()) {
            // 先快照键再改表（ObjectMap.keys() 是视图，迭代中 remove 不安全）
            Seq<Team> owners = new Seq<>();
            satRecords.each((t, l) -> owners.add(t));
            for (Team t : owners) {
                Seq<SatelliteRecord> list = satRecords.get(t);
                if (list == null) continue;
                for (int i = list.size - 1; i >= 0; i--) {
                    Unit su = Groups.unit.getByID(list.get(i).unitId);
                    // 只判 null 不够：存档 entity id 重复被引擎重新分配时（本方法注释里记的场景），
                    // 该 id 可能落到**别的单位**身上——那行记录既不会被剪除，覆盖判定还会改用那个单位的
                    // 位置（幽灵卫星覆盖 + launchedCount 虚高），且每 30 tick 广播给客机、不会自愈。
                    // 因此还要求该实体确实是卫星且仍归属本队（单位若被换队，旧队记录需摘除并由下方补建归入新队）。
                    if (su == null || !SatelliteUnits.isSatellite(su) || su.team != t) list.remove(i);
                }
                if (list.isEmpty()) satRecords.remove(t);
            }
        }
        // 补建名册只对权威端有意义：客机的名册完全由 sat-state 广播整表替换（applyState），
        // 客机自己补建会给已同步到的单位塞一批 code=null 的"未绑定"记录，在下一次广播到来前
        // 短暂显示蓝色未绑定覆盖、并让在轨计数虚高。
        if (isAuthority()) {
            for (Unit u : Groups.unit) {
                // 按机型取轨道的另一个原因：接管期间 controller 是 Player，拿不到 OrbitSatelliteController.orbit
                int orbit = SatelliteUnits.orbitOf(u);
                if (orbit >= 0 && recordOf(u.id) == null) {
                    SatelliteRecord r = new SatelliteRecord();
                    r.unitId = u.id;
                    r.code = null; // 未绑定：仅提供覆盖强度，不参与编码绑定
                    r.channel = -1;
                    r.orbit = orbit;
                    // 名册缺失时从实体机型恢复类型：控制器只保存 orbit，LOIC 的独立 UnitType 才是唯一可靠线索。
                    r.type = typeForUnit(u);
                    float cx = Vars.world.unitWidth() / 2f, cy = Vars.world.unitHeight() / 2f;
                    // 从当前位置近似续接轨迹：主轴对齐（EW=经度，SSO=纬度，GEO=定点方位角）
                    if (r.orbit == SatelliteConsole.ORBIT_GEO) {
                        r.phase = Mathf.atan2(u.x - cx, u.y - cy) / Mathf.PI2;
                        r.geoX = u.x;
                        r.geoY = u.y;
                    } else if (r.orbit == SatelliteConsole.ORBIT_SSO) {
                        r.phase = u.y / Vars.world.unitHeight();
                    } else {
                        r.phase = u.x / Vars.world.unitWidth();
                    }
                    satRecords.get(u.team, Seq::new).add(r);
                }
            }
        }
        // 向在场队伍广播（服务端；单机无客户端时为无害调用）
        Seq<Team> seen = new Seq<>();
        for (Player p : Groups.player) {
            if (p.con == null || seen.contains(p.team())) continue;
            seen.add(p.team());
            broadcastState(p.team());
        }
    }

    /** 对账节流计数（控制器兜底用） */
    private static int reconcileTick = 0;

    /** 控制器兜底：卫星实体找不到名册记录时调用（读档时序/旧档名册丢失），节流 60 帧做一次全局对账 */
    public static void reconcileMissing() {
        if (++reconcileTick < 60) return;
        reconcileTick = 0;
        onWorldLoaded();
    }

    /** 卫星实体被击落（UnitDestroyEvent；伤害仅可能来自 scripted 伤害）：名册除名并广播 */
    public static void onUnitDestroyed(Unit unit) {
        if (!SatelliteUnits.isSatellite(unit)) return;
        // 先快照键再改表（同 onWorldLoaded）
        Seq<Team> teams = new Seq<>();
        satRecords.each((t, l) -> teams.add(t));
        for (Team team : teams) {
            Seq<SatelliteRecord> list = satRecords.get(team);
            SatelliteRecord r = list.find(x -> x.unitId == unit.id);
            if (r != null) {
                // 所有击落来源统一从 UnitDestroyEvent 进入这里，避免只在某个攻击器的 shoot() 里播报而漏报。
                if (isAuthority()) {
                    String name = unit.type == null ? "Satellite" : unit.type.localizedName;
                    MessageSystem.instance.post(MessageSystem.info(
                            Core.bundle.get("satellite.destroyed.title"),
                            Core.bundle.format("satellite.destroyed", name), 8f).global(true));
                    Call.sendMessage(Core.bundle.format("satellite.destroyed", name));
                }
                list.remove(r);
                if (list.isEmpty()) satRecords.remove(team);
                broadcastState(team);
            }
        }
        // 状态表按 unitId 键，名册除名之后必须一并释放，否则已销毁的 LOIC/告警/敌情轨迹会永久累积
        LoicWeapon.forget(unit.id);
        SatelliteAlerts.forgetUnit(unit.id);
        SatelliteIntel.forgetUnit(unit.id);
    }

    /** 某队伍在轨卫星总数（存活名册条数；可被击落，随击落下降） */
    public static int launchedCount(Team team) {
        return satellites(team).size;
    }

    /** 某队伍指定种类在轨卫星数（协议兼容字段；
     *  客机 applyState 不消费此字段，仅用于广播串格式占位） */
    public static int launchedCount(Team team, int type) {
        int n = 0;
        // 按名册里固化的真实类型计数（此前用"轨道==SSO"近似，故不准）
        for (SatelliteRecord r : satellites(team)) {
            if (r.type == type) n++;
        }
        return n;
    }

    /** 某队伍全部在轨卫星记录（只读视图；权威端为真值，客机为广播镜像） */
    public static Seq<SatelliteRecord> satellites(Team team) {
        return satRecords.get(team, Seq::new);
    }

    /** 按卫星实体 id 查名册记录（跨队线性扫描，卫星数量级为个位数） */
    public static SatelliteRecord recordOf(int unitId) {
        for (Team team : satRecords.keys()) {
            for (SatelliteRecord r : satRecords.get(team)) {
                if (r.unitId == unitId) return r;
            }
        }
        return null;
    }

    /** 根据卫星实体机型恢复类型；名册缺失时用于读档对账。 */
    static int typeForUnit(Unit unit) {
        if (unit != null && unit.type == silicon.content.SatelliteUnits.ionLeo) {
            return SatelliteLauncher.TYPE_ION;
        }
        // testSso 机型（SSO 轨道载体）不再对应任何可生产类型：按信号卫星归属
        return SatelliteLauncher.TYPE_SIGNAL;
    }

    /**
     * 恢复一条名册记录（SatelliteConsole 存档块 v3 读入时调用；权威端与客机都用它引导）。
     * 按 unitId 去重：多台控制台写同一份全局快照，读档时先到先得、并集合并。
     * 实体对账在 onWorldLoaded 统一进行。
     */
    public static void restoreRecord(Team team, int unitId, int channel, int orbit, String code, float phase, int type,
                                     float loicAmmo, boolean loicAutoFire, boolean loicAttackSats) {
        restoreRecord(team, unitId, channel, orbit, code, phase, type,
                loicAmmo, loicAutoFire, loicAttackSats,
                LoicWeapon.MANUAL_NONE, Float.NaN, Float.NaN, -1);
    }

    /**
     * 恢复一条名册记录（SatelliteConsole 存档块 v5 读入时调用；含 LOIC 手动点名标定）。
     */
    public static void restoreRecord(Team team, int unitId, int channel, int orbit, String code, float phase, int type,
                                     float loicAmmo, boolean loicAutoFire, boolean loicAttackSats,
                                     int loicManualMode, float loicManualX, float loicManualY, int loicManualUnitId) {
        restoreRecord(team, unitId, channel, orbit, code, phase, type,
                loicAmmo, loicAutoFire, loicAttackSats,
                loicManualMode, loicManualX, loicManualY, loicManualUnitId,
                0f, (byte) 1, Float.NaN, Float.NaN, 0f, LoicWeapon.PRIO_NORMAL);
    }

    /**
     * 恢复一条名册记录（SatelliteConsole 存档块 v6 读入时调用；含自定义轨道参数、ECM 冷却与 LOIC 优先策略）。
     */
    public static void restoreRecord(Team team, int unitId, int channel, int orbit, String code, float phase, int type,
                                     float loicAmmo, boolean loicAutoFire, boolean loicAttackSats,
                                     int loicManualMode, float loicManualX, float loicManualY, int loicManualUnitId,
                                     float waveOffset, byte orbitDir, float geoX, float geoY,
                                     float ecmCooldown, int loicPriority) {
        if (recordOf(unitId) != null) return;
        SatelliteRecord r = new SatelliteRecord();
        r.unitId = unitId;
        String c = (code == null || code.isEmpty()) ? null : code;
        if (c != null && !silicon.world.meta.Signal.isValidCode(c)) c = null;
        r.code = c;
        r.channel = (channel == -1) ? -1 : Mathf.clamp(channel, 1, SignalJammer.CHANNEL_MAX);
        r.orbit = (orbit >= 0 && orbit < SatelliteConsole.ORBIT_COUNT) ? orbit : SatelliteConsole.ORBIT_LEO;
        r.type = SatelliteLauncher.isValidType(type) ? type : SatelliteLauncher.TYPE_SIGNAL;
        // 保留整数圈信息（不强制截断到 [0,1)）：避免波相位 (1+δ)*u 在读档瞬间因丢失整数圈导致正弦位置跳变！
        // 若超过极端大值再做安全归零。
        r.phase = (Float.isFinite(phase) && Math.abs(phase) < 1e6f) ? phase : 0f;
        r.waveOffset = Float.isFinite(waveOffset) ? normalizeRad(waveOffset) : 0f;
        r.orbitDir = (orbitDir < 0) ? (byte) -1 : (byte) 1;
        if (Float.isFinite(geoX) && Float.isFinite(geoY)) {
            r.geoX = geoX;
            r.geoY = geoY;
        } else {
            r.geoX = Float.NaN;
            r.geoY = Float.NaN;
        }
        r.ecmCooldown = Float.isFinite(ecmCooldown) ? Mathf.clamp(ecmCooldown, 0f, ECM_COOLDOWN_TICKS) : 0f;
        r.loicAmmo = Float.isFinite(loicAmmo) ? Mathf.clamp(loicAmmo, 0f, 999f) : 5f;
        r.loicAutoFire = loicAutoFire;
        r.loicAttackSats = loicAttackSats;
        r.loicPriority = LoicWeapon.clampPriority(loicPriority);
        if (loicManualMode == LoicWeapon.MANUAL_GROUND
                && Float.isFinite(loicManualX) && Float.isFinite(loicManualY)) {
            r.loicManualMode = LoicWeapon.MANUAL_GROUND;
            r.loicManualX = loicManualX;
            r.loicManualY = loicManualY;
            r.loicManualUnitId = -1;
        } else if (loicManualMode == LoicWeapon.MANUAL_UNIT && loicManualUnitId >= 0) {
            r.loicManualMode = LoicWeapon.MANUAL_UNIT;
            r.loicManualX = Float.NaN;
            r.loicManualY = Float.NaN;
            r.loicManualUnitId = loicManualUnitId;
        } else {
            r.loicManualMode = LoicWeapon.MANUAL_NONE;
            r.loicManualX = Float.NaN;
            r.loicManualY = Float.NaN;
            r.loicManualUnitId = -1;
        }
        satRecords.get(team, Seq::new).add(r);
    }

    // —— 星下点轨迹（拟真模型，确定性：位置 = 进度+时间的纯函数，读档/联机两端一致）——

    /** 地图短半轴（世界像素）：轨道飞行圆与覆盖圆共用的几何锚点 = min(宽,高)/2；
     *  无地图（菜单/预览期）回退 1000px，即 250×250 地图基准 */
    public static float mapHalfPx() {
        if (Vars.world == null || Vars.world.unitWidth() <= 0 || Vars.world.unitHeight() <= 0) return 1000f;
        return Math.min(Vars.world.unitWidth(), Vars.world.unitHeight()) / 2f;
    }

    /** 星下点覆盖半径（世界像素）：LEO/MEO/SSO 随地图短半轴等比缩放（×短半轴：LEO 0.32 / MEO 0.48 / SSO 0.20，
     *  250×250 地图即 40/60/25 格），轨迹全域扫描下覆盖几何在任何图幅恒定；
     *  GEO 定点全图——半径 = 图心到最远角点的距离 + 定点环偏移，单颗即恒定覆盖整个地图（弱强度、易被干扰压制） */
    public static float coverageRadius(int orbit) {
        float half = mapHalfPx();
        switch (orbit) {
            case SatelliteConsole.ORBIT_GEO:
                if (Vars.world == null || Vars.world.unitWidth() <= 0 || Vars.world.unitHeight() <= 0)
                    return 1.47f * half; // 无地图（菜单/预览期）按方形对角线回退
                float w = Vars.world.unitWidth() / 2f, h = Vars.world.unitHeight() / 2f;
                return (float)Math.sqrt(w * w + h * h) + 0.05f * half;
            case SatelliteConsole.ORBIT_MEO: return 0.48f * half;
            case SatelliteConsole.ORBIT_SSO: return 0.20f * half;
            default: return 0.32f * half;
        }
    }

    /** 扫描周期（tick/圈）：卫星沿主轴横穿全图一圈（回绕）的时长——LEO 90s / MEO 150s / SSO 70s；
     *  GEO 定点不用时基（占位 1：其星下点与时间无关） */
    public static float orbitPeriod(int orbit) {
        switch (orbit) {
            case SatelliteConsole.ORBIT_MEO: return 60f * 150f;
            case SatelliteConsole.ORBIT_SSO: return 60f * 70f;
            case SatelliteConsole.ORBIT_GEO: return 1f;
            default: return 60f * 90f;
        }
    }

    /** 轨迹漂移比（无理化）：波形相位按 (1+δ) 失谐推进，相邻两圈星下点错开 2πδ——
     *  轨迹族随时间铺满全图（含现行圆轨道永远扫不到的四角）；δ 取黄金比×0.1，永不严格重复 */
    public static final float SCAN_DRIFT = 0.0618034f;

    /** 轨迹边缘内缩（px）：正弦轴按该轨道的**覆盖半径**内缩，让覆盖圆尽量落在图内
     *  （旧值固定 8px 会让贴边时大半个圆跑到图外，"名义覆盖率"名不副实）；
     *  回绕轴不内缩——卫星本就该从图的一侧进场、另一侧离场，靠 {@link #WRAP_FADE} 淡入淡出衔接 */
    public static float scanInset(int orbit) {
        return Mathf.clamp(coverageRadius(orbit), 0f, mapHalfPx() * 0.8f);
    }

    /** 轨迹边缘内缩下限（px）：图幅很小时避免正弦轴被压成一条线 */
    public static final float SCAN_MARGIN = 8f;

    /** 回绕进出场淡入淡出比例（占一圈的比例）：相位落在 [0, WRAP_FADE] 与 [1-WRAP_FADE, 1) 时
     *  存在度线性升/降——卫星与其覆盖、信号强度同步淡入淡出，消除回绕瞬间的"瞬移"观感 */
    public static final float WRAP_FADE = 0.06f;

    /**
     * 卫星当前"存在度"（0~1）：回绕轴的进出场淡入淡出系数。GEO 定点恒为 1。
     * <p>同时作用于：卫星本体的绘制透明度、{@link #satelliteRawAt} 的原始强度
     * （因此覆盖显示与 SINR 判定同步变化，不会出现"图已经没了但信号还在"）。
     */
    public static float presence(int orbit, float u) {
        if (orbit == SatelliteConsole.ORBIT_GEO) return 1f;
        float f = u - (float) Math.floor(u);
        if (f < WRAP_FADE) return f / WRAP_FADE;
        if (f > 1f - WRAP_FADE) return (1f - f) / WRAP_FADE;
        return 1f;
    }

    /** 卫星**实体**的存在度（供绘制用）：按 unitId 查名册取该记录的存在度；
     *  纯客机仅查本队名册（敌星无权威相位同步，若查残留记录会冻结淡入淡出导致永久隐身）；
     *  名册缺失（读档竞态、尚未登记）时按 1 处理，避免卫星在补建名册前隐形 */
    public static float presenceOf(int unitId) {
        if (!isAuthority()) {
            Team pt = Vars.player != null ? Vars.player.team() : null;
            if (pt == null) return 1f;
            Seq<SatelliteRecord> list = satRecords.get(pt);
            if (list == null) return 1f;
            for (int i = 0; i < list.size; i++) {
                SatelliteRecord r = list.get(i);
                if (r.unitId == unitId) return presence(r.orbit, scanU(r));
            }
            return 1f;
        }
        SatelliteRecord r = recordOf(unitId);
        return r == null ? 1f : presence(r.orbit, scanU(r));
    }

    /** 扫描进度 u（1.0 = 沿主轴横穿全图一圈（回绕）；GEO 定点不使用本值）：
     *  相位是**自累加**的存档字段（{@link OrbitSatelliteController} 每帧 += delta/周期），
     *  所以位置是「存档值的纯函数」——与 Time.time 这类全局时钟无关，任何读档/重启都精确续接。
     *  位置/保存/发射初始化共用的唯一入口。 */
    public static float scanU(SatelliteRecord r) {
        return r.phase;
    }

    /** 将弧度归一化至 [-π, π] */
    public static float normalizeRad(float rad) {
        if (!Float.isFinite(rad)) return 0f;
        float r = rad % Mathf.PI2;
        if (r > Mathf.PI) r -= Mathf.PI2;
        if (r < -Mathf.PI) r += Mathf.PI2;
        return r;
    }

    /** 按记录计算覆盖半径：自定义定点 GEO 按距最远角点距离保证全图无盲区 */
    public static float coverageRadius(SatelliteRecord r) {
        if (r == null) return coverageRadius(SatelliteConsole.ORBIT_LEO);
        if (r.orbit == SatelliteConsole.ORBIT_GEO && Float.isFinite(r.geoX) && Float.isFinite(r.geoY)
                && Vars.world != null && Vars.world.unitWidth() > 0 && Vars.world.unitHeight() > 0) {
            float w = Vars.world.unitWidth(), h = Vars.world.unitHeight();
            float gx = geoX(r, w, h), gy = geoY(r, w, h);
            float dx = Math.max(gx, w - gx);
            float dy = Math.max(gy, h - gy);
            return (float) Math.sqrt(dx * dx + dy * dy) + 16f;
        }
        return coverageRadius(r.orbit);
    }

    /** 纯函数重载（默认波偏 0）：指定图宽与正弦轴内缩的星下点 X */
    public static float scanXAt(int orbit, float u, float worldW, float inset) {
        return scanXAt(orbit, u, 0f, worldW, inset);
    }

    /** 广义星下点 X（含正弦相位偏移 waveOffset）：LEO/MEO 主轴回绕，SSO 东西摆动 */
    public static float scanXAt(int orbit, float u, float waveOffset, float worldW, float inset) {
        if (orbit == SatelliteConsole.ORBIT_SSO) {
            float amp = Math.max(worldW / 2f - inset, SCAN_MARGIN);
            return worldW / 2f + amp * Mathf.sin((1f + SCAN_DRIFT) * u * Mathf.PI2 + waveOffset);
        }
        return (u - (float) Math.floor(u)) * worldW;
    }

    /** 纯函数重载（默认波偏 0）：指定图高与正弦轴内缩的星下点 Y */
    public static float scanYAt(int orbit, float u, float worldH, float inset) {
        return scanYAt(orbit, u, 0f, worldH, inset);
    }

    /** 广义星下点 Y（含正弦相位偏移 waveOffset）：SSO 主轴回绕，LEO/MEO 南北摆动 */
    public static float scanYAt(int orbit, float u, float waveOffset, float worldH, float inset) {
        if (orbit == SatelliteConsole.ORBIT_SSO) {
            return (u - (float) Math.floor(u)) * worldH;
        }
        float amp = Math.max(worldH / 2f - inset, SCAN_MARGIN);
        return worldH / 2f + amp * Mathf.sin((1f + SCAN_DRIFT) * u * Mathf.PI2 + waveOffset);
    }

    /** GEO 定点悬停 X（旧图心环纯函数） */
    public static float geoX(float phase, float worldW, float worldH) {
        float az = phase * Mathf.PI2, r0 = Math.min(worldW, worldH) * 0.5f * 0.05f;
        return worldW * 0.5f + Mathf.cos(az) * r0;
    }

    /** GEO 定点悬停 Y（旧图心环纯函数） */
    public static float geoY(float phase, float worldW, float worldH) {
        float az = phase * Mathf.PI2, r0 = Math.min(worldW, worldH) * 0.5f * 0.05f;
        return worldH * 0.5f + Mathf.sin(az) * r0;
    }

    /** GEO 记录悬停 X：优先采用自定义定点坐标，否则回退图心小环 */
    public static float geoX(SatelliteRecord r, float worldW, float worldH) {
        if (r != null && Float.isFinite(r.geoX) && Float.isFinite(r.geoY)) {
            float margin = Math.min(24f, Math.min(worldW, worldH) * 0.05f);
            return Mathf.clamp(r.geoX, margin, Math.max(margin, worldW - margin));
        }
        return geoX(r == null ? 0f : r.phase, worldW, worldH);
    }

    /** GEO 记录悬停 Y：优先采用自定义定点坐标，否则回退图心小环 */
    public static float geoY(SatelliteRecord r, float worldW, float worldH) {
        if (r != null && Float.isFinite(r.geoX) && Float.isFinite(r.geoY)) {
            float margin = Math.min(24f, Math.min(worldW, worldH) * 0.05f);
            return Mathf.clamp(r.geoY, margin, Math.max(margin, worldH - margin));
        }
        return geoY(r == null ? 0f : r.phase, worldW, worldH);
    }

    /**
     * 解析求解目标点过境走廊（纯函数 O(1)，零迭代）：
     * 给定目标坐标 (targetX, targetY)、切入走廊 (NE/SE/NW/SW) 与入轨飞临前置时长 requestedLeadSec，
     * 精确求出波偏 waveOffset、巡航方向 orbitDir、过境相位 uHit 与入轨起始相位 uLaunch。
     */
    public static void solveCorridor(int orbit, float targetX, float targetY, int corridor,
                                     float worldW, float worldH, float inset, float requestedLeadSec,
                                     OrbitSolution out) {
        if (out == null) return;
        float w = Math.max(16f, worldW), h = Math.max(16f, worldH);
        if (orbit == SatelliteConsole.ORBIT_GEO) {
            float margin = Math.min(24f, Math.min(w, h) * 0.05f);
            out.geoX = Mathf.clamp(targetX, margin, Math.max(margin, w - margin));
            out.geoY = Mathf.clamp(targetY, margin, Math.max(margin, h - margin));
            out.uHit = Mathf.atan2(out.geoX - w * 0.5f, out.geoY - h * 0.5f) / Mathf.PI2;
            out.uLaunch = out.uHit;
            out.waveOffset = 0f;
            out.orbitDir = 1;
            out.leadSec = 0f;
            out.waitSec = 0f;
            return;
        }
        int c = Mathf.clamp(corridor, CORRIDOR_NE, CORRIDOR_SW);
        float k = Mathf.PI2 * (1f + SCAN_DRIFT);
        byte dir;
        boolean ascendingTheta;
        float uHit;
        float s;
        if (orbit == SatelliteConsole.ORBIT_SSO) {
            // SSO: y 为主轴 (dir=+1 向北, -1 向南), x 为正弦摆动
            dir = (c == CORRIDOR_NE || c == CORRIDOR_NW) ? (byte) 1 : (byte) -1;
            ascendingTheta = (c == CORRIDOR_NE || c == CORRIDOR_SW);
            uHit = Mathf.clamp(targetY / h, WRAP_FADE, 1f - WRAP_FADE);
            float amp = Math.max(w * 0.5f - inset, SCAN_MARGIN);
            s = Mathf.clamp((targetX - w * 0.5f) / amp, -1f, 1f);
        } else {
            // LEO / MEO: x 为主轴 (dir=+1 向东, -1 向西), y 为正弦摆动
            dir = (c == CORRIDOR_NE || c == CORRIDOR_SE) ? (byte) 1 : (byte) -1;
            ascendingTheta = (c == CORRIDOR_NE || c == CORRIDOR_SW);
            uHit = Mathf.clamp(targetX / w, WRAP_FADE, 1f - WRAP_FADE);
            float amp = Math.max(h * 0.5f - inset, SCAN_MARGIN);
            s = Mathf.clamp((targetY - h * 0.5f) / amp, -1f, 1f);
        }
        float asinS = (float) Math.asin(s);
        float theta = ascendingTheta ? asinS : (Mathf.PI - asinS);
        float waveOffset = normalizeRad(theta - k * uHit);
        float duPerSec = 60f / orbitPeriod(orbit);
        float lead = Math.max(MIN_LEAD_SEC, requestedLeadSec > 0f ? requestedLeadSec : immediateLeadSec(orbit));

        out.uHit = uHit;
        out.uLaunch = uHit - dir * lead * duPerSec;
        out.waveOffset = waveOffset;
        out.orbitDir = dir;
        out.geoX = Float.NaN;
        out.geoY = Float.NaN;
        out.leadSec = lead;
        out.waitSec = 0f;
    }

    /**
     * 解析求解 TOT（准点抵顶）发射计划：
     * 保证卫星在 totSec 秒整精准飞抵 (targetX, targetY)，同时避免过早入轨暴露。
     */
    public static void solveTotSchedule(int orbit, float targetX, float targetY, int corridor,
                                        float totSec, float worldW, float worldH, float inset,
                                        OrbitSolution out) {
        if (out == null) return;
        if (orbit == SatelliteConsole.ORBIT_GEO) {
            solveCorridor(orbit, targetX, targetY, corridor, worldW, worldH, inset, 0f, out);
            out.waitSec = Math.max(0f, totSec);
            out.leadSec = 0f;
            return;
        }
        float stdLead = standardLeadSec(orbit);
        float clampedTot = Math.max(MIN_LEAD_SEC, totSec);
        float waitSec;
        float actualLead;
        if (clampedTot > stdLead) {
            waitSec = clampedTot - stdLead;
            actualLead = stdLead;
        } else {
            waitSec = 0f;
            actualLead = clampedTot;
        }
        solveCorridor(orbit, targetX, targetY, corridor, worldW, worldH, inset, actualLead, out);
        out.waitSec = waitSec;
        out.leadSec = actualLead;
    }

    /**
     * 计算从参考坐标 (refX, refY)（通常为发射中枢）发射到指定轨道的初始入轨相位。
     * 实际发射（{@link #launch}）与控制台发射轨道预览共用本方法，保证预览与实飞 100% 一致。
     */
    public static float initialLaunchPhase(int orbit, float refX, float refY) {
        if (Vars.world == null || Vars.world.unitWidth() <= 0 || Vars.world.unitHeight() <= 0) return 0f;
        return initialLaunchPhase(orbit, refX, refY,
                Vars.world.unitWidth(), Vars.world.unitHeight(), scanInset(orbit));
    }

    /** 纯函数重载：供单测与无世界依赖计算复用 */
    public static float initialLaunchPhase(int orbit, float refX, float refY,
                                           float worldW, float worldH, float inset) {
        float cx = worldW * 0.5f, cy = worldH * 0.5f;
        if (orbit == SatelliteConsole.ORBIT_GEO) {
            return Mathf.atan2(refX - cx, refY - cy) / Mathf.PI2;
        }
        float best = 0f, bestD = Float.MAX_VALUE;
        for (int i = 0; i < 96; i++) {
            float u = i / 96f;
            float d = Mathf.dst(scanXAt(orbit, u, worldW, inset), scanYAt(orbit, u, worldH, inset), refX, refY);
            if (d < bestD) {
                bestD = d;
                best = u;
            }
        }
        return best;
    }

    /** 指定轨道与进度 u 的星下点 X（默认波偏 0） */
    public static float scanXAt(int orbit, float u) {
        return scanXAt(orbit, u, 0f, Vars.world.unitWidth(), scanInset(orbit));
    }

    /** 指定轨道、进度 u 与波偏的星下点 X */
    public static float scanXAt(int orbit, float u, float waveOffset) {
        return scanXAt(orbit, u, waveOffset, Vars.world.unitWidth(), scanInset(orbit));
    }

    /** 指定轨道与进度 u 的星下点 Y（默认波偏 0） */
    public static float scanYAt(int orbit, float u) {
        return scanYAt(orbit, u, 0f, Vars.world.unitHeight(), scanInset(orbit));
    }

    /** 指定轨道、进度 u 与波偏的星下点 Y */
    public static float scanYAt(int orbit, float u, float waveOffset) {
        return scanYAt(orbit, u, waveOffset, Vars.world.unitHeight(), scanInset(orbit));
    }

    /** 卫星当前星下点 X（纯函数）：GEO = 定点悬停（支持自定义坐标），其余 = 广义扫描轨迹 */
    public static float scanX(SatelliteRecord r) {
        if (r.orbit == SatelliteConsole.ORBIT_GEO) {
            return geoX(r, Vars.world.unitWidth(), Vars.world.unitHeight());
        }
        return scanXAt(r.orbit, scanU(r), r.waveOffset);
    }

    /** 卫星当前星下点 Y（纯函数）：GEO = 定点悬停（支持自定义坐标），其余 = 广义扫描轨迹 */
    public static float scanY(SatelliteRecord r) {
        if (r.orbit == SatelliteConsole.ORBIT_GEO) {
            return geoY(r, Vars.world.unitWidth(), Vars.world.unitHeight());
        }
        return scanYAt(r.orbit, scanU(r), r.waveOffset);
    }

    /** 保存用相位：GEO = 定点方位角，其余 = 当前扫描进度 u。两者都直接取 phase——
     *  相位本身就是累加器，「存档值 = 当前位置」，读档不需要任何时间换算。 */
    public static float phaseForSave(SatelliteRecord r) {
        return r.phase;
    }

    // —— 卫星信号语义（覆盖/强度/干扰）——

    /** 单条记录在 (wx,wy) 处的有效强度（SINR 比值制） */
    public static float satelliteEffAt(SatelliteRecord r, float wx, float wy) {
        float raw = satelliteRawAt(r, wx, wy);
        if (raw <= 0f) return 0f;
        float jam = r.channel >= 1 ? SignalJammer.strengthAt(r.channel, wx, wy) : 0f;
        return raw * SignalChannel.sinrQuality(raw, SignalChannel.NOISE_FLOOR + jam);
    }

    /** 单条记录在 (wx,wy) 处的有效强度（复用调用方已算出的同信道干扰值，避免重复全图扫干扰器） */
    public static float satelliteEffAt(SatelliteRecord r, float wx, float wy, float jam) {
        float raw = satelliteRawAt(r, wx, wy);
        if (raw <= 0f) return 0f;
        return raw * SignalChannel.sinrQuality(raw, SignalChannel.NOISE_FLOOR + Math.max(0f, jam));
    }

    /** 单条记录在 (wx,wy) 处的原始强度（未折算干扰）：覆盖圆内为该轨道定值 × 存在度，圆外 0 */
    public static float satelliteRawAt(SatelliteRecord r, float wx, float wy) {
        Unit u = Groups.unit.getByID(r.unitId);
        if (u == null) return 0f;
        if (r.type == SatelliteLauncher.TYPE_ION || u.type == SatelliteUnits.ionLeo) return 0f;
        if (!u.within(wx, wy, coverageRadius(r))) return 0f;
        return satelliteStrength(r.orbit) * presence(r.orbit, scanU(r));
    }

    /**
     * 多星叠加（非相干功率合成）：{@code total = √(Σ eᵢ²)}。
     * <p>选它的三个理由：
     * <ol>
     *   <li><b>与层间合成同一运算</b>——"卫星 × 地面"本来就是 {@code √(g² + s²)}，叠星用同一函数后
     *       整个模型可结合：把 N 颗卫星与地面源一起丢进同一个 √(Σ·²) 与"先叠星再叠地面"结果完全相同；</li>
     *   <li><b>物理正确</b>：多颗卫星是彼此独立的非相干发射源，功率（幅值平方）相加、幅值按平方根合成，
     *       不像线性叠加那样把 N 颗当成一个 N 倍功率的发射机，也不像对数叠加那样在强项上再做非线性压缩；</li>
     *   <li><b>尺度自洽</b>：N 颗同强度卫星 = {@code e·√N}（数量翻 4 倍强度才翻倍），单星语义完全不变
     *       （首星激活阈值不变），抗干扰裕度随 √N 单调增长且永不"白送"。</li>
     * </ol>
     * 对比同样 10 颗 LEO（单星有效 1.2）：RSS = 3.79；旧对数叠星 = 3.67（形状相近但小 N 时偏高）；
     * 线性叠加 = 12.0（明显失真）。
     *
     * @param sumSquares Σ eᵢ²（各星有效强度的平方和）
     */
    public static float stackEff(float sumSquares) {
        return (float) Math.sqrt(Math.max(0f, sumSquares));
    }

    /**
     * 指定编码的卫星信号在 (wx,wy) 处的有效强度（SINR 比值制）：覆盖该点且编码匹配的卫星
     * 各自按信噪比折算有效强度（{@link #satelliteEffAt}），再按非相干功率合成
     * {@link #stackEff  √(Σ eᵢ²)}——底噪已在每星质量因子内，不再末尾扣减。
     * 干扰压制语义：该编码功率 ≤ 底噪+同信道干扰（SINR ≤ 1）即无信号；随 SINR 升至 3.5 达满质量。
     * 净空单星有效强度：LEO 7.92 / MEO 5.49 / GEO 3.48，均超过中继器激活阈值（>3.3），
     * 单星即可让覆盖圆内的中继器转发；叠星按 √N 提升抗干扰裕度。
     * code 必须 non-null（中继器按编码判定；全量聚合在绘制层内联，共用 {@link #stackEff}）。
     */
    public static float satelliteStrengthAt(Team team, String code, float wx, float wy) {
        if (code == null || code.isEmpty()) return 0f;
        // 上行门控（含 18s 通信星应急维持期）：地面源全灭且应急窗口结束后卫星停止广播
        if (!silicon.world.blocks.signal.SignalChannel.hasUplink(team, code)) return 0f;
        float sumSq = 0f;
        for (SatelliteRecord r : satellites(team)) {
            if (r.code == null || !code.equals(r.code)) continue;
            float e = satelliteEffAt(r, wx, wy);
            if (e <= 0f) continue;
            sumSq += e * e;
        }
        return stackEff(sumSq);
    }

    // —— 覆盖显示用的「按编码分组取最强」缓冲（静态复用，避免每格分配）——
    private static final Seq<String> satGroupCodes = new Seq<>();
    private static final Seq<float[]> satGroupAcc = new Seq<>();
    private static int satGroupCount = 0;

    /**
     * (wx,wy) 处有效强度最高的**单个编码**（仅供覆盖显示：格子上的数字必须等于某个编码真实可用的强度，
     * 不能是跨编码求和）。
     * <ul>
     *   <li>逐编码分组：同编码按非相干功率合成 {@link #stackEff √(Σeᵢ²)}，取各组最大值；</li>
     *   <li>判定/绑定仍走 {@link #satelliteStrengthAt}（中继、控制台按自己绑定的编码）；</li>
     *   <li>未绑定记录（code == null，读档名册丢失的兜底）作为独立一组参与，出参编码为 null，
     *       绘制端据此走蓝色渐变；</li>
     *   <li>上行门控与逐编码一致：编码无存活地面源时该组不计入。</li>
     * </ul>
     *
     * @param codeOut 出参（可为 null）：最强组的编码（null = 未绑定组）；无覆盖时不被写入
     * @return 最强组的叠加强度（无覆盖为 0）
     */
    public static float bestSatelliteAt(Team team, float wx, float wy, String[] codeOut) {
        return bestSatelliteAt(team, wx, wy, codeOut, -1);
    }

    /**
     * 同上，可限定信道（{@code channelFilter >= 1} 时只统计固化信道等于该值的卫星；-1 = 不限）。
     * 频谱面板"无编码视图"（检测器）逐信道取最强编码时用它。
     */
    public static float bestSatelliteAt(Team team, float wx, float wy, String[] codeOut, int channelFilter) {
        return bestSatelliteAt(team, wx, wy, codeOut, channelFilter, null);
    }

    /** 同上，支持传入已预计算的按信道干扰数组 {@code jamByChannel[1..CHANNEL_MAX]}（覆盖热路径免重复扫干扰器） */
    public static float bestSatelliteAt(Team team, float wx, float wy, String[] codeOut,
                                        int channelFilter, float[] jamByChannel) {
        satGroupCodes.clear();
        satGroupCount = 0;
        for (SatelliteRecord r : satellites(team)) {
            if (channelFilter >= 1 && r.channel != channelFilter) continue;
            if (r.code != null && !silicon.world.blocks.signal.SignalChannel.hasUplink(team, r.code)) continue;
            float e = (jamByChannel != null && r.channel >= 1 && r.channel < jamByChannel.length)
                    ? satelliteEffAt(r, wx, wy, jamByChannel[r.channel])
                    : satelliteEffAt(r, wx, wy);
            if (e <= 0f) continue;
            int idx = -1;
            for (int i = 0; i < satGroupCount; i++) {
                String c = satGroupCodes.get(i);
                if (c == null ? r.code == null : c.equals(r.code)) {
                    idx = i;
                    break;
                }
            }
            if (idx < 0) {
                idx = satGroupCount++;
                if (idx < satGroupCodes.size) {
                    satGroupCodes.set(idx, r.code);
                } else {
                    satGroupCodes.add(r.code);
                }
                while (satGroupAcc.size <= idx) satGroupAcc.add(new float[1]);
                satGroupAcc.get(idx)[0] = 0f;
            }
            float[] acc = satGroupAcc.get(idx);
            acc[0] += e * e; // 非相干功率合成：累加平方
        }
        float best = 0f;
        for (int i = 0; i < satGroupCount; i++) {
            float v = stackEff(satGroupAcc.get(i)[0]);
            if (v > best) {
                best = v;
                if (codeOut != null) codeOut[0] = satGroupCodes.get(i);
            }
        }
        return best;
    }

    /** 某队伍待发射卫星数（客机读广播镜像，权威端读登记列表） */
    public static int readyCount(Team team) {
        if (!isAuthority()) return readyMirror.get(team, 0);
        Seq<SatelliteLauncher.SatelliteLauncherBuild> list = readyLaunchers.get(team);
        return list == null ? 0 : list.size;
    }

    /** 中枢生产完成时登记（权威端调用）；登记变化向同队客机广播 */
    public static void addReady(SatelliteLauncher.SatelliteLauncherBuild launcher) {
        readyLaunchers.get(launcher.team, Seq::new).add(launcher);
        broadcastState(launcher.team);
    }

    /** 中枢拆除/重置时移除登记（权威端调用）；登记变化向同队客机广播 */
    public static void removeReady(SatelliteLauncher.SatelliteLauncherBuild launcher) {
        Seq<SatelliteLauncher.SatelliteLauncherBuild> list = readyLaunchers.get(launcher.team);
        if (list != null) list.remove(launcher);
        broadcastState(launcher.team);
    }

    /** 某队伍待发射第一颗卫星种类（按生产锁定类型；-1=无）——客机读镜像，权威端读登记列表 */
    public static int readyType(Team team) {
        if (!isAuthority()) return readyTypeMirror.get(team, -1);
        Seq<SatelliteLauncher.SatelliteLauncherBuild> list = readyLaunchers.get(team);
        return list == null || list.isEmpty() ? -1 : list.get(0).lockedType;
    }

    /** 某队伍正在制造的卫星种类（按生产锁定类型；-1=无）——客机读镜像，权威端读按队缓存 */
    public static int producingType(Team team) {
        if (!isAuthority()) return producingTypeMirror.get(team, -1);
        Seq<SatelliteLauncher.SatelliteLauncherBuild> hubs = SatelliteLauncher.allLaunchers(team);
        for (int i = 0; i < hubs.size; i++) {
            SatelliteLauncher.SatelliteLauncherBuild lb = hubs.get(i);
            if (!lb.produced && lb.progress > 0f) {
                return lb.lockedType;
            }
        }
        return -1;
    }

    /** 编码某队状态为广播串（v6：每条名册统一带轨道参数/ECM/LOIC 状态，向后兼容旧段数解析） */
    static String encodeState(Team team) {
        syncLoicIntoRecords();
        StringBuilder roster = new StringBuilder();
        for (SatelliteRecord r : satellites(team)) {
            if (roster.length() > 0) roster.append(';');
            int p1 = 0, p2 = 0;
            if (r.type == SatelliteLauncher.TYPE_ION) {
                if (r.loicManualMode == LoicWeapon.MANUAL_GROUND
                        && Float.isFinite(r.loicManualX) && Float.isFinite(r.loicManualY)) {
                    p1 = Float.floatToIntBits(r.loicManualX);
                    p2 = Float.floatToIntBits(r.loicManualY);
                } else if (r.loicManualMode == LoicWeapon.MANUAL_UNIT && r.loicManualUnitId >= 0) {
                    p1 = r.loicManualUnitId;
                }
            }
            roster.append(r.unitId).append(':')
                    .append(r.code == null ? "" : r.code).append(':')
                    .append(r.channel).append(':')
                    .append(r.orbit).append(':')
                    .append(r.type).append(':')
                    .append(Float.floatToIntBits(r.phase)).append(':')
                    .append(Float.floatToIntBits(r.loicAmmo)).append(':')
                    .append(r.loicAutoFire ? 1 : 0).append(':')
                    .append(r.loicAttackSats ? 1 : 0).append(':')
                    .append(r.loicManualMode).append(':')
                    .append(p1).append(':')
                    .append(p2).append(':')
                    .append(Float.floatToIntBits(r.waveOffset)).append(':')
                    .append(r.orbitDir < 0 ? -1 : 1).append(':')
                    .append(Float.isFinite(r.geoX) ? Float.floatToIntBits(r.geoX) : Float.floatToIntBits(Float.NaN)).append(':')
                    .append(Float.isFinite(r.geoY) ? Float.floatToIntBits(r.geoY) : Float.floatToIntBits(Float.NaN)).append(':')
                    .append(Float.floatToIntBits(r.ecmCooldown)).append(':')
                    .append(r.loicPriority);
        }
        return team.id + SEP + launchedCount(team, SatelliteLauncher.TYPE_SIGNAL) + SEP
                + roster + SEP
                + readyCount(team) + SEP + readyType(team) + SEP + producingType(team);
    }

    /** 把 {@link LoicWeapon} 的内存状态（含手动点名标定与目标策略）写回名册记录 */
    public static void syncLoicIntoRecords() {
        for (Team t : satRecords.keys()) {
            for (SatelliteRecord r : satRecords.get(t)) {
                LoicWeapon.State s = LoicWeapon.peekState(r.unitId);
                if (s == null) continue;
                r.loicAmmo = s.ammo;
                r.loicAutoFire = s.autoFire;
                r.loicAttackSats = s.attackSats;
                r.loicPriority = s.priority;
                r.loicManualMode = s.manualMode();
                r.loicManualX = s.manualTargetX;
                r.loicManualY = s.manualTargetY;
                r.loicManualUnitId = s.manualTargetUnitId;
            }
        }
    }

    /** 权威端广播某队卫星状态给同队所有已连接客户端 */
    public static void broadcastState(Team team) {
        if (!Vars.net.server()) return;
        String data = encodeState(team);
        for (Player p : Groups.player) {
            if (p.team() == team && p.con != null) {
                Call.clientPacketReliable(p.con, "sat-state", data);
            }
        }
    }

    /** periodicBroadcastAll 复用队伍去重缓冲，避免每 0.5 秒分配临时 Seq */
    private static final Seq<Team> broadcastSeenTeams = new Seq<>();
    /** applyState 客机清理已消失 ION 状态时的复用缓冲 */
    private static final IntSeq applyPrevIonIds = new IntSeq();
    private static final IntSet applyCurIonIds = new IntSet();

    /** 权威端周期广播所有在场队伍的卫星状态 */
    public static void periodicBroadcastAll() {
        if (Vars.net == null || !Vars.net.server() || Groups.player == null) return;
        broadcastSeenTeams.clear();
        for (Player p : Groups.player) {
            if (p.con == null || broadcastSeenTeams.contains(p.team())) continue;
            broadcastSeenTeams.add(p.team());
            broadcastState(p.team());
        }
        broadcastSeenTeams.clear();
    }

    /** 客户端应用主机广播的某队卫星状态（镜像；兼容 v3~v6 字段段数） */
    public static void applyState(String data) {
        if (data == null || data.isEmpty()) return;
        String[] parts = data.split("\\" + SEP, -1);
        if (parts.length != 6) return;
        try {
            int teamId = Integer.parseInt(parts[0]);
            if (teamId < 0 || teamId >= Team.all.length) return;
            Team team = Team.get(teamId);
            if (team == null) return;
            applyPrevIonIds.clear();
            applyCurIonIds.clear();
            // 纯客机切队后清除非本队残留记录，并先收集其 LOIC unitId 以便释放旧队的 LoicWeapon.State
            if (!isAuthority()) {
                for (ObjectMap.Entry<Team, Seq<SatelliteRecord>> e : satRecords) {
                    if (e.key != team && e.value != null) {
                        for (int i = 0; i < e.value.size; i++) {
                            SatelliteRecord old = e.value.get(i);
                            if (old.type == SatelliteLauncher.TYPE_ION) {
                                applyPrevIonIds.add(old.unitId);
                            }
                        }
                        e.value.clear();
                    }
                }
            }
            Seq<SatelliteRecord> list = satRecords.get(team, Seq::new);
            for (int i = 0; i < list.size; i++) {
                SatelliteRecord old = list.get(i);
                if (old.type == SatelliteLauncher.TYPE_ION) {
                    applyPrevIonIds.add(old.unitId);
                }
            }
            list.clear();
            if (!parts[2].isEmpty()) {
                for (String entry : parts[2].split(";")) {
                    String[] f = entry.split(":", -1);
                    if (f.length < 6) continue;
                    SatelliteRecord r = new SatelliteRecord();
                    r.unitId = Integer.parseInt(f[0]);
                    r.code = f[1].isEmpty() ? null : f[1];
                    r.channel = Integer.parseInt(f[2]);
                    r.orbit = Mathf.clamp(Integer.parseInt(f[3]), SatelliteConsole.ORBIT_LEO, SatelliteConsole.ORBIT_SSO);
                    r.type = SatelliteLauncher.normalizeType(Integer.parseInt(f[4]));
                    float phase = Float.intBitsToFloat(Integer.parseInt(f[5]));
                    r.phase = Float.isFinite(phase) ? phase : 0f;
                    if (f.length >= 9) {
                        float ammo = Float.intBitsToFloat(Integer.parseInt(f[6]));
                        r.loicAmmo = Float.isFinite(ammo) ? ammo : 5f;
                        r.loicAutoFire = Integer.parseInt(f[7]) != 0;
                        r.loicAttackSats = Integer.parseInt(f[8]) != 0;
                    }
                    if (f.length >= 12) {
                        int mMode = Integer.parseInt(f[9]);
                        int p1 = Integer.parseInt(f[10]);
                        int p2 = Integer.parseInt(f[11]);
                        if (mMode == LoicWeapon.MANUAL_GROUND) {
                            float mx = Float.intBitsToFloat(p1);
                            float my = Float.intBitsToFloat(p2);
                            if (Float.isFinite(mx) && Float.isFinite(my)) {
                                r.loicManualMode = LoicWeapon.MANUAL_GROUND;
                                r.loicManualX = mx;
                                r.loicManualY = my;
                                r.loicManualUnitId = -1;
                            }
                        } else if (mMode == LoicWeapon.MANUAL_UNIT && p1 >= 0) {
                            r.loicManualMode = LoicWeapon.MANUAL_UNIT;
                            r.loicManualUnitId = p1;
                        }
                    }
                    if (f.length >= 18) {
                        float wo = Float.intBitsToFloat(Integer.parseInt(f[12]));
                        r.waveOffset = Float.isFinite(wo) ? normalizeRad(wo) : 0f;
                        r.orbitDir = Integer.parseInt(f[13]) < 0 ? (byte) -1 : (byte) 1;
                        float gx = Float.intBitsToFloat(Integer.parseInt(f[14]));
                        float gy = Float.intBitsToFloat(Integer.parseInt(f[15]));
                        if (Float.isFinite(gx) && Float.isFinite(gy)) {
                            r.geoX = gx;
                            r.geoY = gy;
                        }
                        float ecm = Float.intBitsToFloat(Integer.parseInt(f[16]));
                        r.ecmCooldown = Float.isFinite(ecm) ? Mathf.clamp(ecm, 0f, ECM_COOLDOWN_TICKS) : 0f;
                        r.loicPriority = LoicWeapon.clampPriority(Integer.parseInt(f[17]));
                    }
                    list.add(r);
                    if (r.type == SatelliteLauncher.TYPE_ION) {
                        applyCurIonIds.add(r.unitId);
                        LoicWeapon.State s = LoicWeapon.state(r.unitId);
                        s.ammo = r.loicAmmo;
                        s.autoFire = r.loicAutoFire;
                        s.attackSats = r.loicAttackSats;
                        s.priority = r.loicPriority;
                        if (f.length >= 12) {
                            if (r.loicManualMode == LoicWeapon.MANUAL_GROUND) {
                                s.setManualGround(r.loicManualX, r.loicManualY);
                            } else if (r.loicManualMode == LoicWeapon.MANUAL_UNIT) {
                                s.setManualUnit(r.loicManualUnitId);
                            } else {
                                s.clearManualTarget();
                            }
                        }
                    }
                }
            }
            for (int i = 0; i < applyPrevIonIds.size; i++) {
                int oldId = applyPrevIonIds.get(i);
                if (!applyCurIonIds.contains(oldId)) {
                    LoicWeapon.forget(oldId);
                }
            }
            applyPrevIonIds.clear();
            applyCurIonIds.clear();
            readyMirror.put(team, Integer.parseInt(parts[3]));
            readyTypeMirror.put(team, Integer.parseInt(parts[4]));
            producingTypeMirror.put(team, Integer.parseInt(parts[5]));
        } catch (NumberFormatException ignored) {
            applyPrevIonIds.clear();
            applyCurIonIds.clear();
        }
    }

    /** 指定信号"地面覆盖"范围内的本队卫星发射中枢（中枢位置处于该信号地面有效范围内）。
     *  卫星覆盖不参与配对计数——卫星只解锁绑定可达性，1:1 配对仍约束地面基建布局 */
    public static Seq<SatelliteLauncher.SatelliteLauncherBuild> hubsInSignal(Team team, String signal) {
        Seq<SatelliteLauncher.SatelliteLauncherBuild> out = new Seq<>();
        if (signal == null || signal.isEmpty()) return out;
        Seq<SatelliteLauncher.SatelliteLauncherBuild> launchers = SatelliteLauncher.allLaunchers(team);
        for (int i = 0; i < launchers.size; i++) {
            SatelliteLauncher.SatelliteLauncherBuild lb = launchers.get(i);
            if (SignalChannel.inGroundSignalRange(team, signal, lb.x, lb.y)) {
                out.add(lb);
            }
        }
        return out;
    }

    /** 指定信号"地面覆盖"范围内的本队卫星控制台数量（含自身；>1 即"存在多个控制台"） */
    public static int consolesInSignal(Team team, String signal) {
        int n = 0;
        if (signal == null || signal.isEmpty()) return 0;
        Seq<SatelliteConsole.SatelliteConsoleBuild> consoles = SatelliteConsole.allConsoles(team);
        for (int i = 0; i < consoles.size; i++) {
            SatelliteConsole.SatelliteConsoleBuild cb = consoles.get(i);
            if (SignalChannel.inGroundSignalRange(team, signal, cb.x, cb.y)) {
                n++;
            }
        }
        return n;
    }

    /** 从所选编码的现存信号源解析信道（发射时固化；之后源信道变更/拆除都不影响本卫星） */
    static int resolveChannel(Team team, String code) {
        if (team == null || code == null || code.isEmpty()) return -1;
        return SignalChannel.channelForCode(team, code);
    }

    /**
     * 在轨重绑信号编码（权威端调用）：允许把已在轨的本队卫星重新指派到另一条**存活信号源**的编码
     * （或传空串解绑），并按新编码的当前信号源刷新其固化信道。
     * <p>
     * 为什么需要：原先编码发射时写死，地面信号源一旦被打掉并换了新编码，天上昂贵的卫星只能
     * 一直显示「(静默)」直到退役；在轨重绑让玩家可以在控制台把失联卫星切回可用网络。
     *
     * @return true = 已更新并广播；false = 目标不存在或新编码无效/无存活源
     */
    public static boolean rebindSignal(Team team, int unitId, String newCode) {
        if (!isAuthority() || team == null) return false;
        Seq<SatelliteRecord> list = satRecords.get(team);
        if (list == null) return false;
        SatelliteRecord target = list.find(r -> r.unitId == unitId);
        if (target == null) return false;
        if (newCode == null || newCode.isEmpty()) {
            // 禁止解绑 LOIC（否则会绕过地面信号源上行反制机制）
            if (target.type == SatelliteLauncher.TYPE_ION) return false;
            target.code = null;
            target.channel = -1;
        } else {
            if (!silicon.world.meta.Signal.isValidCode(newCode)) return false;
            if (!SignalChannel.hasLiveSource(team, newCode)) return false;
            target.code = newCode;
            target.channel = resolveChannel(team, newCode);
        }
        broadcastState(team);
        return true;
    }

    /**
     * 全域 LOIC 武器火控批处理（权威端调用）：一键切换本队全部在轨离子炮的「自动开火」或「对星」开关。
     *
     * @param autoFire   null = 保持不变，否则统一设为该值
     * @param attackSats null = 保持不变，否则统一设为该值
     * @return 受影响的 LOIC 数量
     */
    public static int setAllLoic(Team team, Boolean autoFire, Boolean attackSats) {
        if (!isAuthority() || team == null) return 0;
        int changed = 0;
        for (SatelliteRecord r : satellites(team)) {
            if (r.type != SatelliteLauncher.TYPE_ION) continue;
            LoicWeapon.State st = LoicWeapon.state(r.unitId);
            if (autoFire != null) {
                st.autoFire = autoFire;
                r.loicAutoFire = autoFire;
            }
            if (attackSats != null) {
                st.attackSats = attackSats;
                r.loicAttackSats = attackSats;
            }
            changed++;
        }
        if (changed > 0) broadcastState(team);
        return changed;
    }

    /**
     * 一键清除本队全部在轨 LOIC 的手动点名打击标定，恢复自由索敌（权威端调用）。
     *
     * @return 实际被清除标定的 LOIC 数量
     */
    public static int clearAllLoicTargets(Team team) {
        if (!isAuthority() || team == null) return 0;
        int cleared = 0;
        for (SatelliteRecord r : satellites(team)) {
            if (r.type != SatelliteLauncher.TYPE_ION) continue;
            LoicWeapon.State st = LoicWeapon.state(r.unitId);
            boolean had = st.hasManualOrder() || r.loicManualMode != LoicWeapon.MANUAL_NONE;
            st.clearManualTarget();
            r.loicManualMode = LoicWeapon.MANUAL_NONE;
            r.loicManualX = Float.NaN;
            r.loicManualY = Float.NaN;
            r.loicManualUnitId = -1;
            if (had) {
                SatelliteConsole.broadcastLoicTarget(team, r.unitId, st);
                cleared++;
            }
        }
        if (cleared > 0) broadcastState(team);
        return cleared;
    }

    /** 信号源自动跳频时，同步刷新同编码在轨卫星的下行信道（权威端调用） */
    public static void syncSatChannelForCode(Team team, String code, int newChannel) {
        if (!isAuthority() || team == null || code == null || code.isEmpty()) return;
        int ch = Mathf.clamp(newChannel, 1, SignalJammer.CHANNEL_MAX);
        boolean changed = false;
        for (SatelliteRecord r : satellites(team)) {
            if (code.equals(r.code) && r.channel != ch) {
                r.channel = ch;
                changed = true;
            }
        }
        if (changed) {
            SignalChannel.bumpRevision();
            broadcastState(team);
        }
    }

    /** 某编码下是否存在至少 1 颗本队在轨通信卫星（用于判定是否享受断链 18s 应急维持窗口） */
    public static boolean hasLiveCommSat(Team team, String code) {
        if (team == null || code == null || code.isEmpty()) return false;
        for (SatelliteRecord r : satellites(team)) {
            if (r.type != SatelliteLauncher.TYPE_SIGNAL) continue;
            if (!code.equals(r.code)) continue;
            Unit u = Groups.unit.getByID(r.unitId);
            if (u != null && u.isValid() && u.team == team) return true;
        }
        return false;
    }

    /** 切换单颗 LOIC 的目标优先策略（权威端调用） */
    public static boolean setLoicPriority(Team team, int unitId, int priority) {
        if (!isAuthority() || team == null) return false;
        SatelliteRecord rec = satellites(team).find(r -> r.unitId == unitId);
        if (rec == null || rec.type != SatelliteLauncher.TYPE_ION) return false;
        int p = LoicWeapon.clampPriority(priority);
        rec.loicPriority = p;
        LoicWeapon.state(unitId).priority = p;
        broadcastState(team);
        return true;
    }

    /** 批量设置本队全部在轨 LOIC 的目标优先策略（权威端调用） */
    public static int setAllLoicPriority(Team team, int priority) {
        if (!isAuthority() || team == null) return 0;
        int p = LoicWeapon.clampPriority(priority);
        int changed = 0;
        for (SatelliteRecord r : satellites(team)) {
            if (r.type != SatelliteLauncher.TYPE_ION) continue;
            r.loicPriority = p;
            LoicWeapon.state(r.unitId).priority = p;
            changed++;
        }
        if (changed > 0) broadcastState(team);
        return changed;
    }

    /** 发射一颗卫星（默认发射中枢就近入轨，向后兼容旧签名） */
    public static int launch(Team team, String signalName, int orbit, float consoleX, float consoleY) {
        return launch(team, signalName, orbit, consoleX, consoleY, null);
    }

    /**
     * 发射一颗卫星（支持自定义目标过境走廊、GEO 任意定点与 TOT 飞临前置；plan == null 时沿用就近入轨）。
     */
    public static int launch(Team team, String signalName, int orbit, float consoleX, float consoleY, LaunchPlan plan) {
        if (signalName == null || signalName.isEmpty()) return LAUNCH_NO_HUB;
        if (!SignalChannel.inSignalRange(team, signalName, consoleX, consoleY)) return LAUNCH_NO_HUB;
        Seq<SatelliteLauncher.SatelliteLauncherBuild> hubs = hubsInSignal(team, signalName);
        if (hubs.isEmpty()) return LAUNCH_NO_HUB;
        if (hubs.size > 1) return LAUNCH_MULTI_HUB;
        if (consolesInSignal(team, signalName) > 1) return LAUNCH_MULTI_CONSOLE;
        SatelliteLauncher.SatelliteLauncherBuild launcher = hubs.first();
        if (!launcher.produced) return LAUNCH_NO_READY;
        int type = launcher.lockedType;
        if (!SatelliteConsole.orbitAllowed(type, orbit)) return LAUNCH_ORBIT_FORBIDDEN;
        int fuel = SatelliteConsole.fuelFor(orbit);
        int reason = launcher.checkLaunchResources(fuel);
        if (reason != LAUNCH_OK) return reason;

        launcher.triggerLaunchAnim(type, orbit);
        int consoleTx = Math.round(consoleX / 8f), consoleTy = Math.round(consoleY / 8f);
        mindustry.world.Tile cTile = Vars.world != null ? Vars.world.tile(consoleTx, consoleTy) : null;
        if (cTile != null && cTile.build instanceof SatelliteConsole.SatelliteConsoleBuild cb && cb.team == team) {
            cb.triggerUplinkPulse();
        }
        boolean fogEnabled = Vars.state != null && Vars.state.rules.fog && Vars.fogControl != null;
        if (Vars.net.server()) {
            String fxTeam = launcher.tileX() + "," + launcher.tileY() + "|" + type + "|" + orbit + "|" + consoleTx + "," + consoleTy;
            for (Player p : Groups.player) {
                if (p == null || p.con == null) continue;
                if (p.team() == team) {
                    Call.clientPacketReliable(p.con, "sat-launch-fx", fxTeam);
                } else if (!fogEnabled || Vars.fogControl.isVisibleTile(p.team(), launcher.tileX(), launcher.tileY())) {
                    // 仅对迷雾可见的敌方观察者播放无敏感载荷/轨道的发射特效（绝不向迷雾外泄漏发射井坐标）
                    Call.clientPacketReliable(p.con, "sat-launch-fx", launcher.tileX() + "," + launcher.tileY() + "|-1|-1");
                }
            }
        }
        launcher.consumeLaunchResources(fuel);
        Seq<SatelliteLauncher.SatelliteLauncherBuild> list = readyLaunchers.get(team);
        if (list != null) list.remove(launcher);

        SatelliteRecord rec = new SatelliteRecord();
        rec.code = signalName;
        rec.channel = resolveChannel(team, signalName);
        rec.orbit = orbit;
        rec.type = type;

        if (plan != null && plan.hasTarget && Float.isFinite(plan.targetX) && Float.isFinite(plan.targetY)
                && Vars.world != null && Vars.world.unitWidth() > 0 && Vars.world.unitHeight() > 0) {
            OrbitSolution sol = new OrbitSolution();
            float reqLead = plan.leadSec > 0f ? plan.leadSec : immediateLeadSec(orbit);
            solveCorridor(orbit, plan.targetX, plan.targetY, plan.corridor,
                    Vars.world.unitWidth(), Vars.world.unitHeight(), scanInset(orbit), reqLead, sol);
            rec.phase = sol.uLaunch;
            rec.waveOffset = sol.waveOffset;
            rec.orbitDir = sol.orbitDir;
            rec.geoX = sol.geoX;
            rec.geoY = sol.geoY;
        } else {
            rec.phase = initialLaunchPhase(orbit, launcher.x, launcher.y);
            rec.waveOffset = 0f;
            rec.orbitDir = 1;
            rec.geoX = Float.NaN;
            rec.geoY = Float.NaN;
        }

        UnitType ut = SatelliteUnits.typeFor(orbit, type);
        Unit unit = ut.create(team);
        unit.set(scanX(rec), scanY(rec));
        unit.add();
        rec.unitId = unit.id;
        satRecords.get(team, Seq::new).add(rec);

        if (Vars.net != null && Vars.net.server() && Groups.player != null) {
            for (Player p : Groups.player) {
                if (p == null || p.con == null) continue;
                if (p.team() == team || !fogEnabled || Vars.fogControl.isVisibleTile(p.team(), launcher.tileX(), launcher.tileY())) {
                    Call.effect(p.con, Fx.launchAccelerator, launcher.x, launcher.y, 0f, Color.white);
                    Call.effect(p.con, Fx.bigShockwave, launcher.x, launcher.y, 0f, Color.white);
                    Call.effect(p.con, launchFx, launcher.x, launcher.y, 0f, Color.white);
                }
            }
            if (!Vars.headless && (Vars.player == null || Vars.player.team() == team
                    || !fogEnabled || Vars.fogControl.isVisibleTile(Vars.player.team(), launcher.tileX(), launcher.tileY()))) {
                Fx.launchAccelerator.at(launcher.x, launcher.y);
                Fx.bigShockwave.at(launcher.x, launcher.y);
                launchFx.at(launcher.x, launcher.y);
            }
        } else if (!Vars.headless) {
            Fx.launchAccelerator.at(launcher.x, launcher.y);
            Fx.bigShockwave.at(launcher.x, launcher.y);
            launchFx.at(launcher.x, launcher.y);
        }
        SiliconSounds.playOrFallback("satellite-launch", Sounds.coreLaunch, launcher.x, launcher.y, 1f, 1f);
        String teamName = Core.bundle.get("team." + team.name + ".name", team.name);
        String typeKey;
        switch (type) {
            case SatelliteLauncher.TYPE_ION: typeKey = "block.silicon-satellite-console.type.short.ion"; break;
            default: typeKey = "block.silicon-satellite-console.type.short.signal"; break;
        }
        String friendlyMsg = Core.bundle.format("satellite.launch.message", teamName,
                Core.bundle.get(typeKey), SatelliteConsole.orbitName(orbit));
        String hostileMsg = Core.bundle.format("satellite.launch.hostile.message", teamName);
        if (Groups.player != null) {
            for (Player p : Groups.player) {
                if (p == null) continue;
                p.sendMessage(p.team() == team ? friendlyMsg : hostileMsg);
            }
        }
        SatelliteAlerts.onSatelliteLaunched(team, type, orbit, launcher.x, launcher.y);
        broadcastState(team);
        return LAUNCH_OK;
    }
}
