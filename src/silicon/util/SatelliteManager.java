package silicon.util;

import arc.Core;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.math.Angles;
import arc.math.Mathf;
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
        /** 轨道相位（rad，世界时间 0 时刻的轨道角）——保存时推进到当前时刻，读档续接不跳位 */
        public float phase;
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
                    if (!Vars.headless) {
                        MessageSystem.instance.post(MessageSystem.info(
                                Core.bundle.get("satellite.destroyed.title"),
                                Core.bundle.format("satellite.destroyed", name), 8f));
                    }
                    Call.sendMessage(Core.bundle.format("satellite.destroyed", name));
                }
                list.remove(r);
                if (list.isEmpty()) satRecords.remove(team);
                broadcastState(team);
            }
        }
        // 状态表按 unitId 键，名册除名之后必须一并释放，否则已销毁的 LOIC 记录会永久累积
        LoicWeapon.forget(unit.id);
        SatelliteAlerts.forgetUnit(unit.id);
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
        if (recordOf(unitId) != null) return;
        SatelliteRecord r = new SatelliteRecord();
        r.unitId = unitId;
        // 读档入口同样是"不可信数据"：SatelliteConsole.read 的注释承诺过"损坏/被篡改的存档不能让读档
        // 陷入长循环"，字段同样要夹取，否则畸形值会经 scanX/scanY → unit.set() 传播（phase = NaN/Inf
        // 会让该卫星覆盖永久为 0 且绘制异常），或让 code 里的分隔符打断 sat-state 广播串、把客机名册打空。
        String c = (code == null || code.isEmpty()) ? null : code;
        if (c != null && !silicon.world.meta.Signal.isValidCode(c)) c = null;
        r.code = c;
        r.channel = (channel == -1) ? -1 : Mathf.clamp(channel, 1, SignalJammer.CHANNEL_MAX);
        r.orbit = (orbit >= 0 && orbit < SatelliteConsole.ORBIT_COUNT) ? orbit : SatelliteConsole.ORBIT_LEO;
        // 类型**按有效性夹取**：只有信号卫星与离子炮是合法类型。旧存档里可能残留编号 1
        //（已删除的测试卫星）或越界值，一律归为信号卫星，避免在轨列表/武器判定/轨道允许性跟着错。
        r.type = SatelliteLauncher.isValidType(type) ? type : SatelliteLauncher.TYPE_SIGNAL;
        r.phase = (Float.isFinite(phase)) ? phase - (float) Math.floor(phase) : 0f;
        // LOIC 状态同样是不可信数据：夹取到合法区间，避免畸形存档把弹药搞成 NaN/负数（UI 与开火判定会跟着坏）
        r.loicAmmo = Float.isFinite(loicAmmo) ? Mathf.clamp(loicAmmo, 0f, 999f) : 5f;
        r.loicAutoFire = loicAutoFire;
        r.loicAttackSats = loicAttackSats;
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
     *  名册缺失（读档竞态、尚未登记）时按 1 处理，避免卫星在补建名册前隐形 */
    public static float presenceOf(int unitId) {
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

    /** 纯函数重载：指定图宽与正弦轴内缩的星下点 X（供轨迹采样、入轨计算与单测共用） */
    public static float scanXAt(int orbit, float u, float worldW, float inset) {
        if (orbit == SatelliteConsole.ORBIT_SSO) {
            float amp = Math.max(worldW / 2f - inset, SCAN_MARGIN);
            return worldW / 2f + amp * Mathf.sin((1f + SCAN_DRIFT) * u * Mathf.PI2);
        }
        return (u - (float) Math.floor(u)) * worldW;
    }

    /** 纯函数重载：指定图高与正弦轴内缩的星下点 Y（供轨迹采样、入轨计算与单测共用） */
    public static float scanYAt(int orbit, float u, float worldH, float inset) {
        if (orbit == SatelliteConsole.ORBIT_SSO) {
            return (u - (float) Math.floor(u)) * worldH;
        }
        float amp = Math.max(worldH / 2f - inset, SCAN_MARGIN);
        return worldH / 2f + amp * Mathf.sin((1f + SCAN_DRIFT) * u * Mathf.PI2);
    }

    /** GEO 定点悬停 X（纯函数：方位角 phase 对应的距图心 0.05 短半轴悬停点） */
    public static float geoX(float phase, float worldW, float worldH) {
        float az = phase * Mathf.PI2, r0 = Math.min(worldW, worldH) * 0.5f * 0.05f;
        return worldW * 0.5f + Mathf.cos(az) * r0;
    }

    /** GEO 定点悬停 Y（纯函数：方位角 phase 对应的距图心 0.05 短半轴悬停点） */
    public static float geoY(float phase, float worldW, float worldH) {
        float az = phase * Mathf.PI2, r0 = Math.min(worldW, worldH) * 0.5f * 0.05f;
        return worldH * 0.5f + Mathf.sin(az) * r0;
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

    /** 指定轨道与进度 u 的星下点 X：LEO/MEO = 经度回绕（东西向匀速），SSO = 正弦摆动（极轨，按覆盖半径内缩） */
    public static float scanXAt(int orbit, float u) {
        return scanXAt(orbit, u, Vars.world.unitWidth(), scanInset(orbit));
    }

    /** 指定轨道与进度 u 的星下点 Y：LEO/MEO = 正弦摆动（按覆盖半径内缩），SSO = 纬度回绕（南北向） */
    public static float scanYAt(int orbit, float u) {
        return scanYAt(orbit, u, Vars.world.unitHeight(), scanInset(orbit));
    }

    /** 卫星当前星下点 X（纯函数）：GEO = 定点悬停（发射方位角，距图心 0.05 短半轴），其余 = 扫描轨迹 */
    public static float scanX(SatelliteRecord r) {
        if (r.orbit == SatelliteConsole.ORBIT_GEO) {
            return geoX(r.phase, Vars.world.unitWidth(), Vars.world.unitHeight());
        }
        return scanXAt(r.orbit, scanU(r));
    }

    /** 卫星当前星下点 Y（纯函数）：GEO = 定点悬停，其余 = 扫描轨迹 */
    public static float scanY(SatelliteRecord r) {
        if (r.orbit == SatelliteConsole.ORBIT_GEO) {
            return geoY(r.phase, Vars.world.unitWidth(), Vars.world.unitHeight());
        }
        return scanYAt(r.orbit, scanU(r));
    }

    /** 保存用相位：GEO = 定点方位角，其余 = 当前扫描进度 u。两者都直接取 phase——
     *  相位本身就是累加器，「存档值 = 当前位置」，读档不需要任何时间换算。
     *  （旧档里存的是线性叠加了 Time.time 的旧语义 u，读入后会按新语义当作进度继续推进，
     *  位置依旧连续，只是与旧档保存瞬间的位置不同——一次性差异，之后完全确定。） */
    public static float phaseForSave(SatelliteRecord r) {
        return r.phase;
    }

    // —— 卫星信号语义（覆盖/强度/干扰）——

    /** 单条记录在 (wx,wy) 处的有效强度（SINR 比值制）：星下点覆盖圆内原始强度（LEO 9.9 / MEO 8.58 / GEO 7.26 / SSO 9.9）
     *  × 质量因子——SINR = raw / (底噪 + 其固化信道干扰)，SINR ≤ 1（功率压不过噪声+干扰）即无信号；
     *  信道未固化（-1，发射时编码无地面源）则不受信道干扰——"在轨广播"的物理化。
     *  供绑定判定（>0）、覆盖绘制聚合与叠星共用 */
    public static float satelliteEffAt(SatelliteRecord r, float wx, float wy) {
        float raw = satelliteRawAt(r, wx, wy);
        if (raw <= 0f) return 0f;
        float jam = r.channel >= 1 ? SignalJammer.strengthAt(r.channel, wx, wy) : 0f;
        return raw * SignalChannel.sinrQuality(raw, SignalChannel.NOISE_FLOOR + jam);
    }

    /** 单条记录在 (wx,wy) 处的原始强度（未折算干扰）：覆盖圆内为该轨道定值 × 存在度，圆外 0
     *  （存在度见 {@link #presence}：回绕进出场时强度同步淡出，避免"瞬移"与"图没了信号还在"）
     *  <p>
     *  <b>LOIC 不提供信号覆盖</b>：它是武器卫星，不参与通信。这里直接返回 0，于是覆盖绘制、
     *  强度聚合、中继器激活与绑定判定全部随之失效 —— 本方法是所有覆盖计算的唯一入口，
     *  在这一处收口即可保证"看不到覆盖圈"与"真的没有覆盖"始终一致。 */
    public static float satelliteRawAt(SatelliteRecord r, float wx, float wy) {
        Unit u = Groups.unit.getByID(r.unitId);
        if (u == null) return 0f;
        // 双保险：名册 type 与实体机型任一判定为 LOIC 即视为武器卫星。
        // 只看名册 type 不够——旧存档残留值、补建时序都可能让它不准，
        // 而机型是引擎里唯一可靠的线索（LOIC 有独立 UnitType）。
        if (r.type == SatelliteLauncher.TYPE_ION || u.type == SatelliteUnits.ionLeo) return 0f;
        if (!u.within(wx, wy, coverageRadius(r.orbit))) return 0f;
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
        // 上行门控：该编码的存活地面源全部消失 → 卫星停止广播（删源即断链：绑定该编码的
        // 中继器随之去活，覆盖绘制同步消失；重放同编码源自动恢复）。名册与编码固化不动。
        if (!silicon.world.blocks.signal.SignalChannel.hasLiveSource(team, code)) return 0f;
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
        satGroupCodes.clear();
        satGroupCount = 0;
        for (SatelliteRecord r : satellites(team)) {
            if (channelFilter >= 1 && r.channel != channelFilter) continue;
            if (r.code != null && !silicon.world.blocks.signal.SignalChannel.hasLiveSource(team, r.code)) continue;
            float e = satelliteEffAt(r, wx, wy);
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

    /** 某队伍正在制造的卫星种类（按生产锁定类型；-1=无）——客机读镜像，权威端扫描中枢生产状态 */
    public static int producingType(Team team) {
        if (!isAuthority()) return producingTypeMirror.get(team, -1);
        for (Building b : Groups.build) {
            if (b instanceof SatelliteLauncher.SatelliteLauncherBuild lb
                    && lb.team == team && !lb.produced && lb.progress > 0f) {
                return lb.lockedType;
            }
        }
        return -1;
    }

    /** 编码某队状态为广播串（teamId|sigC|名册|readyC|readyType|producingType；
     *  名册条目 = unitId:code:channel:orbit:type:phase[:ammoBits:auto:atk]——后三项仅 LOIC 卫星带） */
    static String encodeState(Team team) {
        // 广播前先把内存里的 LOIC 状态写回名册，保证客机镜像拿到的是最新弹药/开关值
        syncLoicIntoRecords();
        StringBuilder roster = new StringBuilder();
        for (SatelliteRecord r : satellites(team)) {
            if (roster.length() > 0) roster.append(';');
            roster.append(r.unitId).append(':')
                    .append(r.code == null ? "" : r.code).append(':')
                    .append(r.channel).append(':')
                    .append(r.orbit).append(':')
                    .append(r.type).append(':')
                    .append(Float.floatToIntBits(r.phase));
            // v4 追加 LOIC 三态（仅离子炮卫星），v5 追加手动优先打击标定（mode:p1:p2）
            if (r.type == SatelliteLauncher.TYPE_ION) {
                int p1 = 0, p2 = 0;
                if (r.loicManualMode == LoicWeapon.MANUAL_GROUND
                        && Float.isFinite(r.loicManualX) && Float.isFinite(r.loicManualY)) {
                    p1 = Float.floatToIntBits(r.loicManualX);
                    p2 = Float.floatToIntBits(r.loicManualY);
                } else if (r.loicManualMode == LoicWeapon.MANUAL_UNIT && r.loicManualUnitId >= 0) {
                    p1 = r.loicManualUnitId;
                }
                roster.append(':').append(Float.floatToIntBits(r.loicAmmo))
                        .append(':').append(r.loicAutoFire ? 1 : 0)
                        .append(':').append(r.loicAttackSats ? 1 : 0)
                        .append(':').append(r.loicManualMode)
                        .append(':').append(p1)
                        .append(':').append(p2);
            }
        }
        return team.id + SEP + launchedCount(team, SatelliteLauncher.TYPE_SIGNAL) + SEP
                + roster + SEP
                + readyCount(team) + SEP + readyType(team) + SEP + producingType(team);
    }

    /**
     * 把 {@link LoicWeapon} 的内存状态（含手动点名标定）写回名册记录。
     * <p>
     * 名册是存档与广播的唯一载体，而 LOIC 的弹药/开关/手动标定只活在内存表里；不同步就会出现
     * 「存档里记的是旧弹药、客机看到的是默认值或丢失标定」。
     * 调用点：广播前（{@link #encodeState}）与存档写前（{@code SatelliteConsole.write}）。
     */
    public static void syncLoicIntoRecords() {
        for (Team t : satRecords.keys()) {
            for (SatelliteRecord r : satRecords.get(t)) {
                LoicWeapon.State s = LoicWeapon.peekState(r.unitId);
                if (s == null) continue;
                r.loicAmmo = s.ammo;
                r.loicAutoFire = s.autoFire;
                r.loicAttackSats = s.attackSats;
                r.loicManualMode = s.manualMode();
                r.loicManualX = s.manualTargetX;
                r.loicManualY = s.manualTargetY;
                r.loicManualUnitId = s.manualTargetUnitId;
            }
        }
    }

    /**
     * 权威端广播某队卫星状态给同队所有已连接客户端（客机以 applyState 应用）。
     */
    public static void broadcastState(Team team) {
        if (!Vars.net.server()) return; // 仅服务器（host/dedicated）广播；单机无客户端
        String data = encodeState(team);
        for (Player p : Groups.player) {
            if (p.team() == team && p.con != null) {
                Call.clientPacketReliable(p.con, "sat-state", data);
            }
        }
    }

    /** 权威端周期广播所有在场队伍的卫星状态（控制台名称行保鲜；调用方按约 30 tick 周期） */
    public static void periodicBroadcastAll() {
        if (!Vars.net.server()) return;
        Seq<Team> seen = new Seq<>();
        for (Player p : Groups.player) {
            if (p.con == null || seen.contains(p.team())) continue;
            seen.add(p.team());
            broadcastState(p.team());
        }
    }

    /** 客户端应用主机广播的某队卫星状态（镜像；不修改权威端数据） */
    public static void applyState(String data) {
        String[] parts = data.split("\\" + SEP, -1);
        if (parts.length != 6) return;
        try {
            Team team = Team.get(Integer.parseInt(parts[0]));
            Seq<SatelliteRecord> list = satRecords.get(team, Seq::new);
            list.clear();
            if (!parts[2].isEmpty()) {
                for (String entry : parts[2].split(";")) {
                    String[] f = entry.split(":", -1);
                    // 兼容两种条目：6 字段（v3 及更早）与 9 字段（v4 起，末尾追加 LOIC 三态）
                    if (f.length < 6) continue; // unitId:code:channel:orbit:type:phase[:ammo:auto:atk]
                    SatelliteRecord r = new SatelliteRecord();
                    r.unitId = Integer.parseInt(f[0]);
                    r.code = f[1].isEmpty() ? null : f[1];
                    r.channel = Integer.parseInt(f[2]);
                    r.orbit = Integer.parseInt(f[3]);
                    r.type = Integer.parseInt(f[4]);
                    r.phase = Float.intBitsToFloat(Integer.parseInt(f[5]));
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
                    list.add(r);
                    // 客机镜像回写到内存状态表，让 UI（弹夹/开关/手动标定）与服务端一致
                    if (r.type == SatelliteLauncher.TYPE_ION) {
                        LoicWeapon.State s = LoicWeapon.state(r.unitId);
                        s.ammo = r.loicAmmo;
                        s.autoFire = r.loicAutoFire;
                        s.attackSats = r.loicAttackSats;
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
            readyMirror.put(team, Integer.parseInt(parts[3]));
            readyTypeMirror.put(team, Integer.parseInt(parts[4]));
            producingTypeMirror.put(team, Integer.parseInt(parts[5]));
        } catch (NumberFormatException ignored) {
        }
    }

    /** 指定信号"地面覆盖"范围内的本队卫星发射中枢（中枢位置处于该信号地面有效范围内）。
     *  卫星覆盖不参与配对计数——卫星只解锁绑定可达性，1:1 配对仍约束地面基建布局 */
    public static Seq<SatelliteLauncher.SatelliteLauncherBuild> hubsInSignal(Team team, String signal) {
        Seq<SatelliteLauncher.SatelliteLauncherBuild> out = new Seq<>();
        if (signal == null || signal.isEmpty()) return out;
        for (Building b : Groups.build) {
            if (b instanceof SatelliteLauncher.SatelliteLauncherBuild lb && lb.team == team
                    && SignalChannel.inGroundSignalRange(team, signal, lb.x, lb.y)) {
                out.add(lb);
            }
        }
        return out;
    }

    /** 指定信号"地面覆盖"范围内的本队卫星控制台数量（含自身；>1 即"存在多个控制台"） */
    public static int consolesInSignal(Team team, String signal) {
        int n = 0;
        if (signal == null || signal.isEmpty()) return 0;
        for (Building b : Groups.build) {
            if (b instanceof SatelliteConsole.SatelliteConsoleBuild cb && cb.team == team
                    && SignalChannel.inGroundSignalRange(team, signal, cb.x, cb.y)) {
                n++;
            }
        }
        return n;
    }

    /** 从所选编码的现存信号源解析信道（发射时固化；之后源信道变更/拆除都不影响本卫星） */
    static int resolveChannel(Team team, String code) {
        for (silicon.world.blocks.signal.SignalSource.SignalSourceBuild sb
                : silicon.world.blocks.signal.SignalSource.allSources(team)) {
            if (sb.signal != null && code.equals(sb.signal.name)) return sb.channel;
        }
        return -1;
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

    /**
     * 发射一颗卫星（权威端调用）：控制台与卫星发射中枢必须绑定——
     * 控制台须处于所选信号范围内（地面源或在轨卫星覆盖均可），且该信号"地面覆盖"范围内
     * 恰好一台中枢与一台控制台（1:1 配对；卫星覆盖不参与配对，避免全图短路自锁），
     * 由绑定的中枢扣除该轨道所需石油与缓冲电力（10000），生成卫星实体入轨并登记名册，并向全图播报。
     * @param signalName 卫星所属信号编码（4 位）
     * @param orbit 发射轨道（SatelliteConsole.ORBIT_*），决定燃油需求与覆盖半径
     * @param consoleX/consoleY 控制台世界坐标（像素）——判定控制台自身是否在该信号范围内
     * @return 发射结果（LAUNCH_*）
     */
    public static int launch(Team team, String signalName, int orbit, float consoleX, float consoleY) {
        // —— 绑定校验 ——
        if (signalName == null || signalName.isEmpty()) return LAUNCH_NO_HUB;
        if (!SignalChannel.inSignalRange(team, signalName, consoleX, consoleY)) return LAUNCH_NO_HUB;
        Seq<SatelliteLauncher.SatelliteLauncherBuild> hubs = hubsInSignal(team, signalName);
        if (hubs.isEmpty()) return LAUNCH_NO_HUB;
        if (hubs.size > 1) return LAUNCH_MULTI_HUB;
        if (consolesInSignal(team, signalName) > 1) return LAUNCH_MULTI_CONSOLE;
        SatelliteLauncher.SatelliteLauncherBuild launcher = hubs.first();
        // 用**生产时锁定的类型**，而不是当前选择：否则玩家能用 A 的配方生产完、切到 B 再发射。
        // 锁定发生在首次扣材料那一刻（见 SatelliteLauncherBuild.updateTile），切换选择器只影响下一颗。
        int type = launcher.lockedType;
        if (!SatelliteConsole.orbitAllowed(type, orbit)) return LAUNCH_ORBIT_FORBIDDEN;
        if (!launcher.produced) return LAUNCH_NO_READY;
        int fuel = SatelliteConsole.fuelFor(orbit);
        int reason = launcher.checkLaunchResources(fuel);
        if (reason != LAUNCH_OK) return reason;
        // 启动方块五阶段电影级发射动画（本地权威端立即播放，多人同步广播给全员客机）
        launcher.triggerLaunchAnim(type, orbit);
        int consoleTx = Math.round(consoleX / 8f), consoleTy = Math.round(consoleY / 8f);
        mindustry.world.Tile cTile = Vars.world != null ? Vars.world.tile(consoleTx, consoleTy) : null;
        if (cTile != null && cTile.build instanceof SatelliteConsole.SatelliteConsoleBuild cb && cb.team == team) {
            cb.triggerUplinkPulse();
        }
        if (Vars.net.server()) {
            // 敌方客户端只同步发射中枢升空特效（与 Call.effect(launchFx, launcher.x, launcher.y) 一致），
            // 不下发控制台坐标，防止泄露己方控制台位置。
            String fxPublic = launcher.tileX() + "," + launcher.tileY() + "|" + type + "|" + orbit;
            String fxTeam = fxPublic + "|" + consoleTx + "," + consoleTy;
            for (Player p : Groups.player) {
                if (p.con != null) {
                    Call.clientPacketReliable(p.con, "sat-launch-fx", p.team() == team ? fxTeam : fxPublic);
                }
            }
        }
        // 扣该轨道所需石油与缓冲电力，重置该中枢使其可再生产
        launcher.consumeLaunchResources(fuel);
        Seq<SatelliteLauncher.SatelliteLauncherBuild> list = readyLaunchers.get(team);
        if (list != null) list.remove(launcher);
        // —— 生成卫星实体并入册 ——
        SatelliteRecord rec = new SatelliteRecord();
        rec.code = signalName;
        rec.channel = resolveChannel(team, signalName);
        rec.orbit = orbit;
        rec.type = type; // 类型来自中枢的所选种类（与轨道正交，必须随名册一起持久化与广播）
        // 初始相位：取星下点轨迹上距中枢最近的点作为出生点（与发射特效、控制台预览 1:1 一致）；
        // GEO 定点于中枢方位角（距图心 0.05 短半轴的定点环，多颗自然散开）
        rec.phase = initialLaunchPhase(orbit, launcher.x, launcher.y);
        // 出生点直接落在轨道点上（相位此刻已确定）：否则出生那一帧卫星会停在发射中枢方块上。
        // 机型按「轨道 + 种类」选：离子炮卫星有独立机型（唯一挂武器的），不能与信号卫星共用。
        UnitType ut = SatelliteUnits.typeFor(orbit, type);
        Unit unit = ut.create(team);
        unit.set(scanX(rec), scanY(rec));
        unit.add();
        rec.unitId = unit.id;
        satRecords.get(team, Seq::new).add(rec);
        // 辅助世界级冲击波（与方块五阶段电影级主特效互补，去除杂乱的旧爆炸黑烟堆叠）
        Call.effect(Fx.launchAccelerator, launcher.x, launcher.y, 0f, null);
        Call.effect(Fx.bigShockwave, launcher.x, launcher.y, 0f, null);
        Call.effect(launchFx, launcher.x, launcher.y, 0f, null);
        // 发射升空定制音效（权威端本地播放，联机客机由 sat-launch-fx 同步触发，缺失时回退原版核心发射音）
        SiliconSounds.playOrFallback("satellite-launch", Sounds.coreLaunch, launcher.x, launcher.y, 1f, 1f);
        // 全图播报：xx队发射了一颗xx卫星到xx轨道
        String teamName = Core.bundle.get("team." + team.name + ".name", team.name);
        String typeKey;
        switch (type) {
            case SatelliteLauncher.TYPE_ION: typeKey = "block.silicon-satellite-console.type.short.ion"; break;
            default: typeKey = "block.silicon-satellite-console.type.short.signal"; break;
        }
        Call.sendMessage(Core.bundle.format("satellite.launch.message", teamName,
                Core.bundle.get(typeKey), SatelliteConsole.orbitName(orbit)));
        // 在轨/待发射变化 → 广播同队客户端（launch 仅在权威端被调用）
        broadcastState(team);
        return LAUNCH_OK;
    }
}
