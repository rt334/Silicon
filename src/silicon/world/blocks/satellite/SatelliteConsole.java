package silicon.world.blocks.satellite;

import arc.Core;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.math.Mathf;
import arc.scene.ui.layout.Table;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Time;
import arc.util.io.Reads;
import arc.util.io.Writes;
import mindustry.Vars;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.graphics.Drawf;
import mindustry.world.Block;
import mindustry.world.meta.Stat;
import mindustry.world.meta.StatCat;
import silicon.content.SatelliteUnits;
import silicon.ui.SatelliteConsoleDialog;
import silicon.ui.SatelliteUiTheme;
import silicon.util.LoicWeapon;
import silicon.util.SatelliteLaunchVfx;
import silicon.util.SatelliteManager;
import silicon.world.blocks.signal.SignalChannel;
import silicon.world.blocks.signal.SignalSource;

/**
 * 卫星控制台（3×3）：卫星任务控制中心终端。
 * <p>
 * 不存储燃料与电力——燃料（石油）与缓冲电力（10000）均由绑定的卫星发射中枢提供；
 * 点击方块打开任务控制终端窗口（{@link SatelliteConsoleDialog}）：左侧实时轨道战术雷达，
 * 右侧分「发射」「在轨管理」「敌情防空」三页签。
 * 轨道影响中枢燃油需求（LEO 1000 / MEO 2500 / GEO 5000 / SSO 8000）；
 * 信号卫星仅可发射到 LEO/MEO/GEO，离子炮（LOIC）仅可发射到 LEO；SSO 供其他卫星类型使用。
 */
public class SatelliteConsole extends Block {
    /** 卫星种类：信号卫星（与发射中枢保持一致） */
    public static final int TYPE_SIGNAL = 0;

    // —— 发射轨道 ——
    public static final int ORBIT_LEO = 0, ORBIT_MEO = 1, ORBIT_GEO = 2, ORBIT_SSO = 3;
    public static final int ORBIT_COUNT = 4;
    /** 各轨道所需石油（单位）：LEO 1000 / MEO 2500 / GEO 5000 / SSO 8000 */
    public static final int[] ORBIT_FUEL = {1000, 2500, 5000, 8000};
    /** 最大轨道需求（中枢储油上限按此设计） */
    public static final int ORBIT_MAX_FUEL = 8000;

    // —— 发射时机模式（Phase 2A） ——
    /** 立即发射 */
    public static final int TIMING_IMMEDIATE = 0;
    /** 延时倒计时发射（T-N 秒后点火） */
    public static final int TIMING_DELAY = 1;
    /** 准点抵顶（TOT：指定 N 秒后精确过顶目标点，自动反推点火倒计时） */
    public static final int TIMING_TOT = 2;
    /** 定时/TOT 设定下限与上限（秒） */
    public static final float MIN_DELAY_SEC = 5f;
    public static final float MAX_DELAY_SEC = 600f;
    /** 定时发射前井口预热窗口（tick；5 秒） */
    public static final float PREHEAT_TICKS = 5f * 60f;
    /** 定时排程期间断电容忍上限（tick；3 秒，超时自动中止排程） */
    public static final float SCHEDULE_POWER_GRACE_TICKS = 3f * 60f;

    // —— 排程同步中止原因码（sat-schedule-sync） ——
    public static final int ABORT_NONE = 0;
    public static final int ABORT_MANUAL = 1;
    public static final int ABORT_DISABLED = 2;
    public static final int ABORT_POWER = 3;
    public static final int ABORT_SIGNAL_LOST = 4;
    public static final int ABORT_LAUNCH_FAIL = 5;
    public static final int ABORT_FIRED = 6;

    /**
     * 单台控制台在存档里代存的名册条数上限（写侧截断、读侧解析后丢弃超限项）。
     * 读写两侧必须用同一常量，且**读侧实际消费的字节数必须等于写侧写入的字节数**——
     * 详见 {@code SatelliteConsoleBuild.read()} 里关于 chunk 流对齐的说明。
     */
    public static final int ROSTER_MAX = 64;
    private static final String[] ORBIT_KEYS = {
            "block.silicon-satellite-console.orbit.leo",
            "block.silicon-satellite-console.orbit.meo",
            "block.silicon-satellite-console.orbit.geo",
            "block.silicon-satellite-console.orbit.sso"
    };

    /** 每队卫星控制台缓存（放置/拆除/换队/世界加载时标记失效，避免雷达与齐射按钮每帧全图扫 Groups.build） */
    private static final ObjectMap<Team, Seq<SatelliteConsoleBuild>> consoleCache = new ObjectMap<>();
    private static final Seq<SatelliteConsoleBuild> EMPTY_CONSOLES = new Seq<>(0);
    private static boolean cacheDirty = true;

    public static void markDirty() {
        cacheDirty = true;
    }

    private static void rebuildCache() {
        if (!cacheDirty) return;
        cacheDirty = false;
        consoleCache.clear();
        if (Groups.build == null) return;
        for (Building b : Groups.build) {
            if (b instanceof SatelliteConsoleBuild cb && !cb.removed) {
                consoleCache.get(cb.team, Seq::new).add(cb);
            }
        }
    }

    /** 某队全部存活卫星控制台（零分配只读视图；自愈剔除已移除/换队实例） */
    public static Seq<SatelliteConsoleBuild> allConsoles(Team team) {
        if (team == null) return EMPTY_CONSOLES;
        rebuildCache();
        Seq<SatelliteConsoleBuild> list = consoleCache.get(team);
        if (list == null) return EMPTY_CONSOLES;
        for (int i = list.size - 1; i >= 0; i--) {
            SatelliteConsoleBuild cb = list.get(i);
            if (cb.removed || !cb.isValid() || cb.team != team) {
                list.remove(i);
            }
        }
        return list;
    }

    private static void showToast(String msg, float duration) {
        if (!Vars.headless && Vars.ui != null && msg != null) {
            Vars.ui.showInfoToast(msg, duration);
        }
    }

    /** 轨道燃油需求（越界 clamp 到 LEO） */
    public static int fuelFor(int orbit) {
        return ORBIT_FUEL[Math.max(0, Math.min(ORBIT_COUNT - 1, orbit))];
    }

    /** 轨道显示名（低地球轨道 (LEO) 等，bundle） */
    public static String orbitName(int orbit) {
        return Core.bundle.get(ORBIT_KEYS[Math.max(0, Math.min(ORBIT_COUNT - 1, orbit))]);
    }

    /** 轨道短名（LEO / MEO / GEO / SSO） */
    public static String orbitKeyShort(int orbit) {
        switch (orbit) {
            case ORBIT_LEO: return "LEO";
            case ORBIT_MEO: return "MEO";
            case ORBIT_GEO: return "GEO";
            default: return "SSO";
        }
    }

    /** 卫星种类 × 轨道允许性：离子炮卫星限 LEO（"近地"就是它的约束）；信号卫星限 LEO/MEO/GEO（SSO 对信号卫星关闭） */
    public static boolean orbitAllowed(int type, int orbit) {
        if (type == SatelliteLauncher.TYPE_ION) return orbit == ORBIT_LEO;
        return orbit != ORBIT_SSO;
    }

    /**
     * 由主机回执覆盖本地开关状态。放在方块类上（而不是内部类里）：客机收到 `sat-loic-result` 时
     * 手边没有控制台实例，回执路径只需按 unitId 定位那份状态。
     */
    public static void applyLoicState(int unitId, int autoFire, int attackSats) {
        LoicWeapon.State s = LoicWeapon.state(unitId);
        s.autoFire = autoFire != 0;
        s.attackSats = attackSats != 0;
    }

    /** 客机收到主机下发的 LOIC 手动标定同步包时覆盖本地状态 */
    public static void applyLoicTarget(int unitId, int mode, float p1, float p2) {
        if (mode == LoicWeapon.MANUAL_GROUND) {
            LoicWeapon.setManualGround(unitId, p1, p2);
        } else if (mode == LoicWeapon.MANUAL_UNIT) {
            LoicWeapon.setManualUnit(unitId, Math.round(p1));
        } else {
            LoicWeapon.clearManualTarget(unitId);
        }
    }

    /** 主机将某颗 LOIC 的手动点名打击标定同步广播给同队全部在线客机（不泄漏给敌队） */
    public static void broadcastLoicTarget(mindustry.game.Team team, int unitId, LoicWeapon.State s) {
        if (Vars.net == null || !Vars.net.server() || team == null || s == null) return;
        int mode = s.manualMode();
        String payload;
        if (mode == LoicWeapon.MANUAL_GROUND) {
            payload = unitId + "|" + LoicWeapon.MANUAL_GROUND + "|"
                    + Math.round(s.manualTargetX) + "|" + Math.round(s.manualTargetY);
        } else if (mode == LoicWeapon.MANUAL_UNIT) {
            payload = unitId + "|" + LoicWeapon.MANUAL_UNIT + "|" + s.manualTargetUnitId + "|0";
        } else {
            payload = unitId + "|" + LoicWeapon.MANUAL_NONE + "|0|0";
        }
        for (mindustry.gen.Player p : Groups.player) {
            if (p.con != null && p.team() == team) {
                Call.clientPacketReliable(p.con, "sat-loic-target", payload);
            }
        }
    }

    /** 客机收到主机下发的定时排程同步包时更新对应控制台的排程状态并给出中止提示 */
    public static void applyScheduleSync(String payload) {
        if (payload == null || Vars.world == null) return;
        try {
            String[] p = payload.split("\\|", -1);
            if (p.length < 12) return;
            String[] xy = p[0].split(",");
            if (xy.length != 2) return;
            mindustry.world.Tile tile = Vars.world.tile(
                    Integer.parseInt(xy[0].trim()), Integer.parseInt(xy[1].trim()));
            if (tile == null || !(tile.build instanceof SatelliteConsoleBuild cb)) return;
            if (Vars.player != null && cb.team != Vars.player.team()) return;
            float remTicks = Float.parseFloat(p[2].trim());
            float leadSec = Float.parseFloat(p[3].trim());
            float tx = Float.parseFloat(p[6].trim());
            float ty = Float.parseFloat(p[7].trim());
            float delaySec = Float.parseFloat(p[10].trim());
            cb.scheduleActive = Integer.parseInt(p[1].trim()) != 0;
            cb.scheduleRemainingTicks = Float.isFinite(remTicks) ? Math.max(0f, remTicks) : 0f;
            cb.scheduleLeadSec = Float.isFinite(leadSec) ? Math.max(0f, leadSec) : 0f;
            cb.scheduleOrbit = Mathf.clamp(Integer.parseInt(p[4].trim()), ORBIT_LEO, ORBIT_SSO);
            boolean hasTarget = Integer.parseInt(p[5].trim()) != 0;
            if (hasTarget && Float.isFinite(tx) && Float.isFinite(ty)) {
                float worldW = Math.max(8f, Vars.world.unitWidth());
                float worldH = Math.max(8f, Vars.world.unitHeight());
                cb.planHasTarget = true;
                cb.planTargetX = Mathf.clamp(tx, 0f, worldW);
                cb.planTargetY = Mathf.clamp(ty, 0f, worldH);
            } else {
                cb.planHasTarget = false;
            }
            cb.planCorridor = SatelliteManager.clampCorridor(Integer.parseInt(p[8].trim()));
            cb.planTimingMode = Mathf.clamp(Integer.parseInt(p[9].trim()), TIMING_IMMEDIATE, TIMING_TOT);
            cb.planDelaySec = Mathf.clamp(Float.isFinite(delaySec) ? delaySec : 30f, MIN_DELAY_SEC, MAX_DELAY_SEC);
            int abortCode = Integer.parseInt(p[11].trim());
            showAbortToastIfLocal(cb.team, abortCode);
        } catch (NumberFormatException ignored) {
        }
    }

    /** 本地同队玩家弹窗提示排程中止原因 */
    public static void showAbortToastIfLocal(mindustry.game.Team team, int abortCode) {
        if (Vars.headless || Vars.ui == null || abortCode == ABORT_NONE || abortCode == ABORT_FIRED) return;
        if (Vars.player != null && Vars.player.team() != team) return;
        String key;
        switch (abortCode) {
            case ABORT_MANUAL: key = "block.silicon-satellite-console.schedule.abort.manual"; break;
            case ABORT_DISABLED: key = "block.silicon-satellite-console.schedule.abort.disabled"; break;
            case ABORT_POWER: key = "block.silicon-satellite-console.schedule.abort.power"; break;
            case ABORT_SIGNAL_LOST: key = "block.silicon-satellite-console.schedule.abort.signal"; break;
            case ABORT_LAUNCH_FAIL: key = "block.silicon-satellite-console.schedule.abort.launchfail"; break;
            default: return;
        }
        Vars.ui.showInfoToast(Core.bundle.get(key), 3f);
    }

    /** 耗电（/秒，Mindustry 按 /60 tick 计）：100 电力/秒 */
    public static final float POWER_CONSUMPTION = 100f / 60f;

    /** 模糊匹配：query 的字符按顺序出现在 code 中（子序列匹配，忽略大小写）；空 query 匹配一切 */
    public static boolean fuzzyMatch(String code, String query) {
        int qi = 0;
        for (int i = 0; i < code.length() && qi < query.length(); i++) {
            if (Character.toUpperCase(code.charAt(i)) == Character.toUpperCase(query.charAt(qi))) qi++;
        }
        return qi == query.length();
    }

    public SatelliteConsole(String name) {
        super(name);
        buildType = SatelliteConsoleBuild::new;
        size = 3;
        solid = true;
        destructible = true;
        update = true;
        configurable = true;
        // 发射时顶部天线发出上行指令光束与波纹，留足裁剪边界
        clipSize = 240f;
        // 需要供电：100 电力/秒（选中面板显示原版电力条）
        consumePower(POWER_CONSUMPTION);
        // 卫星所属信号走原版 configure 机制同步（服务器 tileConfig 权威下发，各端 selectedSignal 一致）；
        // 编码格式统一走 Signal.isValidCode（与信号源/中继器同一校验，畸形串不进缓存与 UI）
        config(String.class, (SatelliteConsoleBuild b, String value) -> {
            if (value == null || value.isEmpty()) {
                b.selectedSignal = null;
            } else if (silicon.world.meta.Signal.isValidCode(value)) {
                b.selectedSignal = value;
            }
        });
        // 发射轨道同步
        config(Integer.class, (SatelliteConsoleBuild b, Integer v) ->
                b.selectedOrbit = Math.max(ORBIT_LEO, Math.min(ORBIT_SSO, v == null ? ORBIT_LEO : v)));
    }

    /** 图鉴自定义条目：各轨道所需发射燃油与配对规则 */
    public static final Stat statOrbitFuel = new Stat("silicon-orbit-fuel", StatCat.function);
    public static final Stat statPairing = new Stat("silicon-console-pairing", StatCat.function);

    @Override
    public void setStats() {
        super.setStats();
        stats.add(statOrbitFuel, Core.bundle.format("stat.silicon-orbit-fuel.value",
                ORBIT_FUEL[ORBIT_LEO], ORBIT_FUEL[ORBIT_MEO], ORBIT_FUEL[ORBIT_GEO], ORBIT_FUEL[ORBIT_SSO]));
        stats.add(statPairing, Core.bundle.get("stat.silicon-console-pairing.value"));
    }

    @Override
    public void placeEnded(mindustry.world.Tile tile, mindustry.gen.Unit builder, int rotation, Object config) {
        super.placeEnded(tile, builder, rotation, config);
        silicon.util.SignalAutoBind.autoBindOnPlace(tile.build, config);
    }

    public class SatelliteConsoleBuild extends Building {
        /** 卫星所属信号编码（4 位；null=无归属，全图信号保持蓝色） */
        public String selectedSignal = null;
        /** 发射轨道（默认 LEO） */
        public int selectedOrbit = ORBIT_LEO;
        /** 上次打开时停留的页签（发射 / 在轨管理 / 敌情防空），仅本地会话记住 */
        public int activeTab = SatelliteConsoleDialog.TAB_LAUNCH;
        /** 绑定状态缓存：信号范围内唯一中枢（多台/未绑定时为 null） */
        private SatelliteLauncher.SatelliteLauncherBuild boundHub = null;
        private int hubCount = 0;
        private int consoleCount = 0;
        private boolean consoleInRange = false;
        /** 上次收到 sat-launch 请求的时间（Time.millis() 毫秒；速率限制用，不落存档；用挂钟时间避免暂停时 Time.time 冻结） */
        public long lastLaunchRequest = Long.MIN_VALUE;
        /** 上次收到 sat-retire 请求的时间（Time.millis() 毫秒；与发射同一套限流，挡客机重放） */
        public long lastRetireRequest = Long.MIN_VALUE;
        /** 发射瞬间控制台顶部天线发出的轨道上行脉冲计时（纯视觉，不落存档） */
        public float uplinkPulse = -1f;
        /** 悬停/选中时节流刷新绑定中枢的时间戳（tick） */
        private float lastSelectRefresh = Float.NEGATIVE_INFINITY;

        // —— 自定义目标点、4 走廊与定时/TOT 发射排程（Phase 2A，随 v6 存档持久化） ——
        /** 是否已指定目标点/定点悬停坐标 */
        public boolean planHasTarget = false;
        /** 目标点世界坐标（px） */
        public float planTargetX = 0f, planTargetY = 0f;
        /** 过顶走廊（0=NE / 1=SE / 2=NW / 3=SW） */
        public int planCorridor = SatelliteManager.CORRIDOR_NE;
        /** 发射时机模式（0=立即 / 1=延时倒计时 / 2=准点抵顶 TOT） */
        public int planTimingMode = TIMING_IMMEDIATE;
        /** 延时或 TOT 设定秒数（5..600） */
        public float planDelaySec = 30f;
        /** 定时发射排程是否处于武装倒计时状态 */
        public boolean scheduleActive = false;
        /** 距离实际点火发射剩余 tick */
        public float scheduleRemainingTicks = 0f;
        /** 点火后预计经过多少秒首次过顶目标点（用于 UI 显示 ETA 与同步齐射） */
        public float scheduleLeadSec = 0f;
        /** 排程锁定的发射轨道 */
        public int scheduleOrbit = ORBIT_LEO;
        /** 排程期间连续断电计时（不落存档，超时 3s 自动中止） */
        private float schedulePowerLostTicks = 0f;
        /** 是否已进入拆除流程（供控制台队伍缓存即时剔除） */
        public boolean removed = false;

        /** 触发控制台发射上行指令脉冲动画 */
        public void triggerUplinkPulse() {
            this.uplinkPulse = 0f;
        }

        /** 距离点火剩余秒数（未排程为 0） */
        public float scheduleRemainingSec() {
            return scheduleActive ? Math.max(0f, scheduleRemainingTicks / 60f) : 0f;
        }

        /** 距离首次过顶目标点的剩余秒数（用于多台控制台 TOT 同步齐射与 UI 展示） */
        public float scheduleArrivalRemainingSec() {
            return scheduleActive ? Math.max(0f, scheduleRemainingTicks / 60f + scheduleLeadSec) : 0f;
        }

        /** 是否处于最后 5 秒井口预热窗口 */
        public boolean isPreheating() {
            return scheduleActive && scheduleRemainingTicks > 0f && scheduleRemainingTicks <= PREHEAT_TICKS;
        }

        /** 设定发射目标点（自动夹取到当前地图边界） */
        public void setTargetPoint(float wx, float wy) {
            if (Float.isNaN(wx) || Float.isNaN(wy) || Float.isInfinite(wx) || Float.isInfinite(wy)) return;
            float w = Vars.world == null ? Math.max(8f, wx) : Math.max(8f, Vars.world.unitWidth());
            float h = Vars.world == null ? Math.max(8f, wy) : Math.max(8f, Vars.world.unitHeight());
            planHasTarget = true;
            planTargetX = Mathf.clamp(wx, 0f, w);
            planTargetY = Mathf.clamp(wy, 0f, h);
        }

        /** 清除自定义目标点（恢复标准默认轨） */
        public void clearTargetPoint() {
            planHasTarget = false;
        }

        /** 批量更新控制台发射规划参数 */
        public void setLaunchPlan(boolean hasTarget, float tx, float ty, int corridor, int timingMode, float delaySec) {
            if (hasTarget) {
                setTargetPoint(tx, ty);
            } else {
                planHasTarget = false;
            }
            planCorridor = SatelliteManager.clampCorridor(corridor);
            planTimingMode = Mathf.clamp(timingMode, TIMING_IMMEDIATE, TIMING_TOT);
            planDelaySec = Mathf.clamp(Float.isNaN(delaySec) ? 30f : delaySec, MIN_DELAY_SEC, MAX_DELAY_SEC);
        }

        /** 查找本队另一台已武装且带目标点的定时排程控制台（用于「对齐齐射」） */
        public SatelliteConsoleBuild findActiveSalvoPartner() {
            Seq<SatelliteConsoleBuild> consoles = allConsoles(team);
            SatelliteConsoleBuild best = null;
            float bestEta = Float.NEGATIVE_INFINITY;
            for (int i = 0; i < consoles.size; i++) {
                SatelliteConsoleBuild other = consoles.get(i);
                if (other == this || !other.scheduleActive || !other.planHasTarget) continue;
                float eta = other.scheduleArrivalRemainingSec();
                if (eta > 1f && eta > bestEta) {
                    bestEta = eta;
                    best = other;
                }
            }
            return best;
        }

        /**
         * 一键对齐本队另一台正在倒计时的 TOT 控制台：
         * 复制目标点、自动挑选尚未被同目标排程占用的走廊、将 TOT 秒数对齐到同一过顶时刻。
         */
        public boolean syncToSalvo(SatelliteConsoleBuild partner) {
            if (partner == null || !partner.scheduleActive || !partner.planHasTarget) return false;
            boolean[] used = new boolean[SatelliteManager.CORRIDOR_COUNT];
            Seq<SatelliteConsoleBuild> consoles = allConsoles(team);
            for (int i = 0; i < consoles.size; i++) {
                SatelliteConsoleBuild other = consoles.get(i);
                if (other == this || !other.scheduleActive || !other.planHasTarget) continue;
                if (Mathf.dst2(other.planTargetX, other.planTargetY, partner.planTargetX, partner.planTargetY) <= 64f * 64f) {
                    used[SatelliteManager.clampCorridor(other.planCorridor)] = true;
                }
            }
            int chosenCorridor = (SatelliteManager.clampCorridor(partner.planCorridor) + 1) % SatelliteManager.CORRIDOR_COUNT;
            for (int c = 0; c < SatelliteManager.CORRIDOR_COUNT; c++) {
                if (!used[c]) {
                    chosenCorridor = c;
                    break;
                }
            }
            setTargetPoint(partner.planTargetX, partner.planTargetY);
            planCorridor = chosenCorridor;
            planTimingMode = TIMING_TOT;
            planDelaySec = Mathf.clamp(partner.scheduleArrivalRemainingSec(), MIN_DELAY_SEC, MAX_DELAY_SEC);
            return true;
        }

        /** 构造排程同步包并向同队在线客机广播（不泄漏给敌队） */
        public String encodeScheduleSync(int abortCode) {
            return tileX() + "," + tileY() + "|"
                    + (scheduleActive ? 1 : 0) + "|"
                    + Math.round(scheduleRemainingTicks) + "|"
                    + Math.round(scheduleLeadSec * 10f) / 10f + "|"
                    + scheduleOrbit + "|"
                    + (planHasTarget ? 1 : 0) + "|"
                    + Math.round(planTargetX) + "|"
                    + Math.round(planTargetY) + "|"
                    + planCorridor + "|"
                    + planTimingMode + "|"
                    + Math.round(planDelaySec * 10f) / 10f + "|"
                    + abortCode;
        }

        public void broadcastScheduleSync(int abortCode) {
            if (Vars.net == null || !Vars.net.server() || Groups.player == null) return;
            String payload = encodeScheduleSync(abortCode);
            for (mindustry.gen.Player p : Groups.player) {
                if (p.con != null && p.team() == team) {
                    Call.clientPacketReliable(p.con, "sat-schedule-sync", payload);
                }
            }
        }

        @Override
        public void draw() {
            super.draw();
            boolean hasPow = power != null && power.status > 0.001f;
            boolean ready = boundHub != null && boundHub.isValid() && boundHub.produced;
            boolean producing = boundHub != null && boundHub.isValid() && !boundHub.produced && boundHub.progress > 0f;
            if (uplinkPulse >= 0f) {
                uplinkPulse += Time.delta;
                if (uplinkPulse >= SatelliteLaunchVfx.UPLINK_PULSE_TICKS) {
                    uplinkPulse = -1f;
                }
            }
            SatelliteLaunchVfx.drawConsoleOverlay(x, y, hasPow, enabled, ready, producing, uplinkPulse,
                    scheduleActive, isPreheating());
        }

        /**
         * 绑定信号自动失效 + 定时/TOT 发射排程权威计时。
         */
        @Override
        public void updateTile() {
            if (Vars.net != null && Vars.net.active() && !SatelliteManager.isAuthority()) {
                // 客机平滑递减展示倒计时，真正点火由主机权威执行并通过 sat-schedule-sync 对齐
                if (scheduleActive) {
                    scheduleRemainingTicks = Math.max(0f, scheduleRemainingTicks - Time.delta);
                }
                return;
            }
            if (selectedSignal != null && !selectedSignal.isEmpty() && !SignalChannel.hasUplink(team, selectedSignal)) {
                selectedSignal = null;
                if (Vars.net != null && Vars.net.server()) silicon.util.NetSync.sendTeamConfig(this, "");
                if (scheduleActive) {
                    cancelScheduleAuthority(ABORT_SIGNAL_LOST);
                }
            }
            if (!scheduleActive) return;

            if (!enabled) {
                cancelScheduleAuthority(ABORT_DISABLED);
                return;
            }
            if (power != null && power.status <= 0.001f) {
                schedulePowerLostTicks += Time.delta;
                if (schedulePowerLostTicks >= SCHEDULE_POWER_GRACE_TICKS) {
                    cancelScheduleAuthority(ABORT_POWER);
                }
                return;
            }
            schedulePowerLostTicks = 0f;
            scheduleRemainingTicks -= Time.delta;
            if (scheduleRemainingTicks <= 0f) {
                SatelliteManager.LaunchPlan plan = planHasTarget
                        ? SatelliteManager.LaunchPlan.custom(planTargetX, planTargetY, planCorridor, scheduleLeadSec)
                        : null;
                int launchOrbit = scheduleOrbit;
                scheduleActive = false;
                scheduleRemainingTicks = 0f;
                scheduleLeadSec = 0f;
                schedulePowerLostTicks = 0f;

                int result = SatelliteManager.launch(team, selectedSignal, launchOrbit, x, y, plan);
                if (result == SatelliteManager.LAUNCH_OK) {
                    broadcastScheduleSync(ABORT_FIRED);
                    if (!Vars.headless && Vars.ui != null && (Vars.player == null || Vars.player.team() == team)) {
                        Vars.ui.showInfoToast(Core.bundle.format("block.silicon-satellite-console.success",
                                SatelliteManager.launchedCount(team)), 3f);
                    }
                } else {
                    broadcastScheduleSync(ABORT_LAUNCH_FAIL);
                    if (!Vars.headless && Vars.ui != null && (Vars.player == null || Vars.player.team() == team)) {
                        Vars.ui.showInfoToast(Core.bundle.get(launchResultKey(result)), 3f);
                    }
                }
            }
        }

        @Override
        public void placed() {
            super.placed();
            removed = false;
            markDirty();
        }

        @Override
        public void onProximityAdded() {
            super.onProximityAdded();
            removed = false;
            markDirty();
        }

        @Override
        public void onRemoved() {
            removed = true;
            for (Seq<SatelliteConsoleBuild> list : consoleCache.values()) {
                list.remove(this, true);
            }
            markDirty();
            if (scheduleActive && SatelliteManager.isAuthority()) {
                cancelScheduleAuthority(ABORT_DISABLED);
            }
            super.onRemoved();
        }

        @Override
        public void changeTeam(mindustry.game.Team next) {
            if (scheduleActive && SatelliteManager.isAuthority()) {
                cancelScheduleAuthority(ABORT_DISABLED);
            }
            // 夺取/换队时清空旧队信号绑定与中枢配对缓存，防止跨队沿用旧绑定
            selectedSignal = null;
            boundHub = null;
            hubCount = 0;
            consoleCount = 0;
            consoleInRange = false;
            planHasTarget = false;
            scheduleActive = false;
            scheduleRemainingTicks = 0f;
            scheduleLeadSec = 0f;
            schedulePowerLostTicks = 0f;
            super.changeTeam(next);
            markDirty();
        }

        /** 当前绑定的唯一发射中枢（多台/未绑定返回 null） */
        public SatelliteLauncher.SatelliteLauncherBuild boundHub() {
            return boundHub;
        }

        /** 刷新绑定状态缓存（由打开中的终端节流调用） */
        public void refreshBinding() {
            consoleInRange = selectedSignal != null && !selectedSignal.isEmpty()
                    && SignalChannel.inSignalRange(team, selectedSignal, x, y);
            Seq<SatelliteLauncher.SatelliteLauncherBuild> hubs = SatelliteManager.hubsInSignal(team, selectedSignal);
            hubCount = hubs.size;
            boundHub = hubCount == 1 ? hubs.first() : null;
            consoleCount = SatelliteManager.consolesInSignal(team, selectedSignal);
        }

        /** 绑定状态错误键（null=绑定正常可发射） */
        public String bindingKey() {
            if (!consoleInRange || hubCount == 0) return "block.silicon-satellite-console.nohub";
            if (hubCount > 1) return "block.silicon-satellite-console.multihub";
            if (consoleCount > 1) return "block.silicon-satellite-console.multiconsole";
            return null;
        }

        /** 发射结果码 → 语言键 */
        public String launchResultKey(int result) {
            switch (result) {
                case SatelliteManager.LAUNCH_OK: return "block.silicon-satellite-console.success";
                case SatelliteManager.LAUNCH_NO_READY: return "block.silicon-satellite-console.noready";
                case SatelliteManager.LAUNCH_NO_FUEL: return "block.silicon-satellite-console.nofuel";
                case SatelliteManager.LAUNCH_NO_POWER: return "block.silicon-satellite-console.nopower";
                case SatelliteManager.LAUNCH_ORBIT_FORBIDDEN: return "block.silicon-satellite-console.orbitForbidden";
                case SatelliteManager.LAUNCH_NO_HUB: return "block.silicon-satellite-console.nohub";
                case SatelliteManager.LAUNCH_MULTI_HUB: return "block.silicon-satellite-console.multihub";
                case SatelliteManager.LAUNCH_MULTI_CONSOLE: return "block.silicon-satellite-console.multiconsole";
                default: return "block.silicon-satellite-console.fail";
            }
        }

        /** 根据当前发射时机模式决定立即发射还是武装定时/TOT 排程 */
        public void armOrLaunch() {
            if (planTimingMode == TIMING_IMMEDIATE) {
                launch();
            } else {
                armSchedule(planHasTarget, planTargetX, planTargetY, planCorridor, planTimingMode, planDelaySec, selectedOrbit);
            }
        }

        /** 武装定时/TOT 发射排程（客机发 sat-schedule 请求，主机权威落盘并同队广播） */
        public boolean armSchedule(boolean hasTarget, float tx, float ty, int corridor,
                                   int timingMode, float delaySec, int orbit) {
            if (!enabled) {
                if (!Vars.headless && Vars.ui != null) {
                    Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                }
                return false;
            }
            int effOrbit = Mathf.clamp(orbit, ORBIT_LEO, ORBIT_SSO);
            int effCorridor = SatelliteManager.clampCorridor(corridor);
            int effMode = timingMode == TIMING_TOT ? TIMING_TOT : TIMING_DELAY;
            float effDelay = Mathf.clamp(Float.isNaN(delaySec) ? 30f : delaySec, MIN_DELAY_SEC, MAX_DELAY_SEC);

            float launchWaitSec;
            float leadSec;
            if (effMode == TIMING_TOT && hasTarget) {
                float w = Vars.world == null ? 2400f : Vars.world.unitWidth();
                float h = Vars.world == null ? 2400f : Vars.world.unitHeight();
                SatelliteManager.TotSchedule tot = SatelliteManager.solveTotSchedule(effOrbit, effDelay, w, h);
                if (!tot.feasible) {
                    if (!Vars.headless && Vars.ui != null) {
                        Vars.ui.showInfoToast(Core.bundle.format("block.silicon-satellite-console.schedule.tooShort",
                                (int) Math.ceil(tot.minFeasibleTotSec)), 3f);
                    }
                    return false;
                }
                launchWaitSec = tot.launchWaitSec;
                leadSec = tot.leadSec;
            } else {
                launchWaitSec = effDelay;
                leadSec = hasTarget ? (effOrbit == ORBIT_GEO ? 0f : SatelliteManager.standardLeadSec(effOrbit)) : 0f;
            }

            if (Vars.net != null && Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-schedule", tileX() + "," + tileY() + "|1|" + effOrbit + "|"
                        + (hasTarget ? 1 : 0) + "|" + Math.round(tx) + "|" + Math.round(ty) + "|"
                        + effCorridor + "|" + effMode + "|" + Math.round(effDelay * 10f) / 10f);
                return true;
            }

            refreshBinding();
            String err = bindingKey();
            if (err != null) {
                if (!Vars.headless && Vars.ui != null && (Vars.player == null || Vars.player.team() == team)) {
                    Vars.ui.showInfoToast(Core.bundle.get(err), 3f);
                }
                return false;
            }
            if (!orbitAllowed(boundType(), effOrbit)) {
                if (!Vars.headless && Vars.ui != null && (Vars.player == null || Vars.player.team() == team)) {
                    Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.orbitForbidden"), 3f);
                }
                return false;
            }

            setLaunchPlan(hasTarget, tx, ty, effCorridor, effMode, effDelay);
            scheduleActive = true;
            scheduleRemainingTicks = Math.max(1f, launchWaitSec * 60f);
            scheduleLeadSec = leadSec;
            scheduleOrbit = effOrbit;
            schedulePowerLostTicks = 0f;
            broadcastScheduleSync(ABORT_NONE);
            if (!Vars.headless && Vars.ui != null && (Vars.player == null || Vars.player.team() == team)) {
                Vars.ui.showInfoToast(Core.bundle.format("block.silicon-satellite-console.schedule.armed",
                        (int) Math.ceil(launchWaitSec)), 2.5f);
            }
            return true;
        }

        /** 取消当前定时发射排程（UI 按钮入口） */
        public void cancelSchedule() {
            if (Vars.net != null && Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-schedule", tileX() + "," + tileY() + "|0|0|0|0|0|0|0|0");
                return;
            }
            cancelScheduleAuthority(ABORT_MANUAL);
        }

        /** 权威端中止排程并向同队广播 */
        public void cancelScheduleAuthority(int abortCode) {
            if (!scheduleActive) return;
            scheduleActive = false;
            scheduleRemainingTicks = 0f;
            scheduleLeadSec = 0f;
            schedulePowerLostTicks = 0f;
            broadcastScheduleSync(abortCode);
            showAbortToastIfLocal(team, abortCode);
        }

        /** 控制台是否处于有效供电状态（无电力模块时视为供电正常） */
        public boolean isPowered() {
            return power == null || power.status > 0.001f;
        }

        /** 控制台是否同时满足已启用且有电 */
        public boolean isOperational() {
            return enabled && isPowered();
        }

        /** 发射卫星：本队可点发射。若设置了目标点则按自定义走廊/悬停点入轨；权威端直接执行，纯客机发包请求 */
        public void launch() {
            if (!isOperational()) {
                if (!Vars.headless && Vars.ui != null) {
                    Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                }
                return;
            }
            if (Vars.net != null && Vars.net.active() && !SatelliteManager.isAuthority()) {
                String sig = selectedSignal == null ? "" : selectedSignal;
                if (planHasTarget) {
                    Call.serverPacketReliable("sat-launch", tileX() + "," + tileY() + "|"
                            + sig + "|" + selectedOrbit + "|1|"
                            + Math.round(planTargetX) + "|" + Math.round(planTargetY) + "|" + planCorridor);
                } else {
                    Call.serverPacketReliable("sat-launch", tileX() + "," + tileY() + "|"
                            + sig + "|" + selectedOrbit);
                }
                return;
            }
            SatelliteManager.LaunchPlan plan = planHasTarget
                    ? SatelliteManager.LaunchPlan.immediate(planTargetX, planTargetY, planCorridor)
                    : null;
            doLaunch(selectedSignal, selectedOrbit, plan);
        }

        /** 权威端发射执行 + 结果提示（旧 2 参签名保兼容） */
        public void doLaunch(String signalName, int orbit) {
            doLaunch(signalName, orbit, null);
        }

        /** 权威端发射执行（支持自定义走廊/GEO 定点规划） */
        public void doLaunch(String signalName, int orbit, SatelliteManager.LaunchPlan plan) {
            int result = SatelliteManager.launch(team, signalName, orbit, x, y, plan);
            String key = launchResultKey(result);
            if (!Vars.headless && Vars.ui != null) {
                if (result == SatelliteManager.LAUNCH_OK) {
                    Vars.ui.showInfoToast(Core.bundle.format(key, SatelliteManager.launchedCount(team)), 3f);
                } else {
                    Vars.ui.showInfoToast(Core.bundle.get(key), 3f);
                }
            }
        }

        /** 切换单颗 LOIC 的优先目标种类（0=常规 / 1=反防空 / 2=反星 / 3=炮塔 / 4=电力 / 5=工业 / 6=核心） */
        public void setLoicPriority(int unitId, int priority) {
            if (!isValid() || dead()) return;
            if (!isOperational()) {
                if (!Vars.headless && Vars.ui != null) {
                    Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                }
                return;
            }
            int prio = LoicWeapon.clampPriority(priority);
            if (Vars.net != null && Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-loic-prio", tileX() + "," + tileY() + "|" + unitId + "|" + prio);
                LoicWeapon.state(unitId).priority = prio;
                return;
            }
            SatelliteManager.setLoicPriority(team, unitId, prio);
        }

        /** 批量切换本队全部 LOIC 的目标优先教范 */
        public void setAllLoicPriority(int priority) {
            if (!isOperational()) {
                if (!Vars.headless && Vars.ui != null) {
                    Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                }
                return;
            }
            int prio = LoicWeapon.clampPriority(priority);
            if (Vars.net != null && Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-loic-prio", tileX() + "," + tileY() + "|-1|" + prio);
                for (SatelliteManager.SatelliteRecord r : SatelliteManager.satellites(team)) {
                    if (r.type != SatelliteLauncher.TYPE_ION) continue;
                    LoicWeapon.state(r.unitId).priority = prio;
                }
                return;
            }
            SatelliteManager.setAllLoicPriority(team, prio);
        }

        /**
         * 切换单颗离子炮卫星的武器开关。权威端直接改；纯客机把期望的新状态打包发给主机，
         * 并本地乐观更新（主机回执 {@code sat-loic-result} 会再覆盖一次）。
         */
        public void toggleLoic(int unitId, boolean autoFire) {
            if (!isOperational()) {
                showToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return;
            }
            // 仅允许切换本队在轨 LOIC 的火控开关（防跨队/非离子炮误改）
            SatelliteManager.SatelliteRecord rec = SatelliteManager.satellites(team).find(r -> r.unitId == unitId);
            if (rec == null || rec.type != SatelliteLauncher.TYPE_ION) return;
            mindustry.gen.Unit su = Groups.unit.getByID(unitId);
            if (su != null && su.team != team) return;

            LoicWeapon.State s = LoicWeapon.state(unitId);
            boolean nextAuto = autoFire ? !s.autoFire : s.autoFire;
            boolean nextSats = autoFire ? s.attackSats : !s.attackSats;
            if (Vars.net != null && Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-loic", tileX() + "," + tileY() + "|" + unitId
                        + "|" + (nextAuto ? 1 : 0) + "|" + (nextSats ? 1 : 0));
                s.autoFire = nextAuto;
                s.attackSats = nextSats;
                return;
            }
            s.autoFire = nextAuto;
            s.attackSats = nextSats;
            rec.loicAutoFire = nextAuto;
            rec.loicAttackSats = nextSats;
            SatelliteManager.broadcastState(team);
        }

        /** 手动标定某颗 LOIC 的地面优先打击坐标（14 格半径）；权威端落盘并同步同队，客机发包请求 */
        public boolean setLoicManualGround(int unitId, float wx, float wy) {
            if (!isOperational()) {
                showToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return false;
            }
            SatelliteManager.SatelliteRecord rec = SatelliteManager.satellites(team).find(r -> r.unitId == unitId);
            if (rec == null || rec.type != SatelliteLauncher.TYPE_ION) return false;
            mindustry.gen.Unit su = Groups.unit.getByID(unitId);
            if (su != null && su.team != team) return false;
            if (Float.isNaN(wx) || Float.isNaN(wy) || Float.isInfinite(wx) || Float.isInfinite(wy)) return false;

            float worldW = Vars.world == null ? wx : Math.max(8f, Vars.world.unitWidth());
            float worldH = Vars.world == null ? wy : Math.max(8f, Vars.world.unitHeight());
            float cx = arc.math.Mathf.clamp(wx, 0f, worldW);
            float cy = arc.math.Mathf.clamp(wy, 0f, worldH);

            LoicWeapon.State s = LoicWeapon.state(unitId);
            if (Vars.net != null && Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-loic-target", tileX() + "," + tileY() + "|" + unitId + "|"
                        + LoicWeapon.MANUAL_GROUND + "|" + Math.round(cx) + "|" + Math.round(cy));
                s.setManualGround(cx, cy);
                return true;
            }
            s.setManualGround(cx, cy);
            rec.loicManualMode = LoicWeapon.MANUAL_GROUND;
            rec.loicManualX = cx;
            rec.loicManualY = cy;
            rec.loicManualUnitId = -1;
            broadcastLoicTarget(team, unitId, s);
            return true;
        }

        /** 手动点名某颗 LOIC 优先拦截指定敌方低轨卫星；若该 LOIC 未开启对星则同步启用 */
        public boolean setLoicManualUnit(int unitId, int targetUnitId) {
            if (!isOperational()) {
                showToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return false;
            }
            SatelliteManager.SatelliteRecord rec = SatelliteManager.satellites(team).find(r -> r.unitId == unitId);
            if (rec == null || rec.type != SatelliteLauncher.TYPE_ION) return false;
            mindustry.gen.Unit su = Groups.unit.getByID(unitId);
            if (su != null && su.team != team) return false;

            mindustry.gen.Unit tu = Groups.unit.getByID(targetUnitId);
            if (tu == null || !tu.isValid() || tu.id == unitId || !LoicWeapon.isLowOrbitSatellite(tu)) return false;
            if (tu.team == mindustry.game.Team.derelict) return false;
            if (tu.team == team) {
                if (!SatelliteManager.isSandboxTarget(tu)) return false;
            } else if (!silicon.util.SatelliteIntel.isReported(team, tu, Time.time)) {
                return false;
            }

            LoicWeapon.State s = LoicWeapon.state(unitId);
            if (Vars.net != null && Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-loic-target", tileX() + "," + tileY() + "|" + unitId + "|"
                        + LoicWeapon.MANUAL_UNIT + "|" + targetUnitId + "|0");
                s.setManualUnit(targetUnitId);
                s.attackSats = true;
                return true;
            }
            s.setManualUnit(targetUnitId);
            rec.loicManualMode = LoicWeapon.MANUAL_UNIT;
            rec.loicManualX = Float.NaN;
            rec.loicManualY = Float.NaN;
            rec.loicManualUnitId = targetUnitId;
            if (!s.attackSats) {
                s.attackSats = true;
                rec.loicAttackSats = true;
                SatelliteManager.broadcastState(team);
            }
            broadcastLoicTarget(team, unitId, s);
            return true;
        }

        /** 清除某颗 LOIC 的手动点名标定（恢复自由索敌） */
        public void clearLoicManualTarget(int unitId) {
            if (!isOperational()) {
                showToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return;
            }
            SatelliteManager.SatelliteRecord rec = SatelliteManager.satellites(team).find(r -> r.unitId == unitId);
            if (rec == null || rec.type != SatelliteLauncher.TYPE_ION) return;
            LoicWeapon.State s = LoicWeapon.state(unitId);
            if (Vars.net != null && Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-loic-target", tileX() + "," + tileY() + "|" + unitId + "|"
                        + LoicWeapon.MANUAL_NONE + "|0|0");
                s.clearManualTarget();
                return;
            }
            s.clearManualTarget();
            rec.loicManualMode = LoicWeapon.MANUAL_NONE;
            rec.loicManualX = Float.NaN;
            rec.loicManualY = Float.NaN;
            rec.loicManualUnitId = -1;
            broadcastLoicTarget(team, unitId, s);
        }

        /** 一键清除本队全部在轨 LOIC 的手动点名打击标定 */
        public void clearAllLoicTargets() {
            if (!isOperational()) {
                showToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return;
            }
            if (Vars.net != null && Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-loic-clear", tileX() + "," + tileY());
                for (SatelliteManager.SatelliteRecord r : SatelliteManager.satellites(team)) {
                    if (r.type != SatelliteLauncher.TYPE_ION) continue;
                    LoicWeapon.clearManualTarget(r.unitId);
                }
                return;
            }
            int cleared = SatelliteManager.clearAllLoicTargets(team);
            showToast(Core.bundle.format(
                    "block.silicon-satellite-console.ui.fcs.clearedToast", cleared), 2.5f);
        }

        /**
         * 防空一键同步：将本队空闲（或全部）定位器与反卫星拦截塔绑定到指定存活信号编码。
         */
        public void syncAirDefenseSignal(String code, boolean onlyUnbound) {
            if (!isOperational()) {
                showToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return;
            }
            String clean = code == null ? "" : code.trim();
            if (!silicon.world.meta.Signal.isValidCode(clean) || !SignalChannel.hasLiveSource(team, clean)) {
                showToast(Core.bundle.get("block.silicon-satellite-console.ui.threat.syncNoSignal"), 2.5f);
                return;
            }
            if (Vars.net != null && Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-aa-bind",
                        tileX() + "," + tileY() + "|" + clean + "|" + (onlyUnbound ? 1 : 0));
                return;
            }
            int changed = silicon.util.SignalAutoBind.batchBindAirDefense(team, clean, onlyUnbound);
            showToast(Core.bundle.format(
                    "block.silicon-satellite-console.ui.threat.syncBoundToast", changed, clean), 2.5f);
        }

        /**
         * 全队反卫星拦截塔一键切换目标优先策略（0=优先LOIC / 1=残血 / 2=最近 / 3=低轨）。
         */
        public void setAllAsatPriority(int priority) {
            if (!isOperational()) {
                showToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return;
            }
            int prio = silicon.world.blocks.defense.AsatInterceptor.clampPriority(priority);
            if (Vars.net != null && Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-aa-prio", tileX() + "," + tileY() + "|" + prio);
                return;
            }
            int changed = silicon.util.SignalAutoBind.batchSetAsatPriority(team, prio);
            showToast(Core.bundle.format(
                    "block.silicon-satellite-console.ui.threat.syncPrioToast",
                    changed,
                    Core.bundle.get(silicon.world.blocks.defense.AsatInterceptor.priorityShortKey(prio))), 2.5f);
        }

        /**
         * 全域 LOIC 一键火控：批量设置本队全部在轨离子炮的自动开火 / 对星开关。
         *
         * @param autoFire   null = 保持不变
         * @param attackSats null = 保持不变
         */
        public void setAllLoic(Boolean autoFire, Boolean attackSats) {
            if (!isOperational()) {
                showToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return;
            }
            if (Vars.net != null && Vars.net.active() && !SatelliteManager.isAuthority()) {
                int a = autoFire == null ? -1 : (autoFire ? 1 : 0);
                int s = attackSats == null ? -1 : (attackSats ? 1 : 0);
                Call.serverPacketReliable("sat-loic-all", tileX() + "," + tileY() + "|" + a + "|" + s);
                // 乐观更新本地镜像，待主机广播 sat-state 对齐
                for (SatelliteManager.SatelliteRecord r : SatelliteManager.satellites(team)) {
                    if (r.type != SatelliteLauncher.TYPE_ION) continue;
                    LoicWeapon.State st = LoicWeapon.state(r.unitId);
                    if (autoFire != null) st.autoFire = autoFire;
                    if (attackSats != null) st.attackSats = attackSats;
                }
                return;
            }
            SatelliteManager.setAllLoic(team, autoFire, attackSats);
        }

        /** 在轨重绑信号编码：将失联或需改频的在轨卫星切到另一条存活信号编码（空串=解绑） */
        public void rebindSatellite(int unitId, String newCode) {
            if (!isValid() || dead()) return;
            if (!isOperational()) {
                showToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return;
            }
            String clean = newCode == null ? "" : newCode.trim();
            if (Vars.net != null && Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-rebind", tileX() + "," + tileY() + "|" + unitId + "|" + clean);
                return;
            }
            boolean ok = SatelliteManager.rebindSignal(team, unitId, clean);
            if (ok) {
                showToast(Core.bundle.get(clean.isEmpty()
                        ? "block.silicon-satellite-console.ui.rebind.unbound"
                        : "block.silicon-satellite-console.ui.rebind.ok"), 2.5f);
            } else {
                showToast(Core.bundle.get("block.silicon-satellite-console.ui.rebind.fail"), 3f);
            }
        }

        /** 定位：把相机移到该卫星当前位置 */
        public void focusOn(SatelliteManager.SatelliteRecord r) {
            mindustry.gen.Unit u = Groups.unit.getByID(r.unitId);
            if (u == null) {
                showToast(Core.bundle.get("block.silicon-satellite-console.roster.missing"), 3f);
                return;
            }
            if (Vars.control == null || Vars.control.input == null) return;
            Vars.control.input.panCamera(new arc.math.geom.Vec2(u.x, u.y));
        }

        /** 退役：二次确认后主动击落本队一颗在轨卫星 */
        public void confirmRetire(SatelliteManager.SatelliteRecord r) {
            if (Vars.headless || Vars.ui == null) return;
            String name = typeShortName(r) + " · " + orbitKeyShort(r.orbit);
            String code = (r.code == null || r.code.isEmpty())
                    ? Core.bundle.get("block.silicon-satellite-console.nobind") : r.code;
            Vars.ui.showConfirm(
                    Core.bundle.get("block.silicon-satellite-console.roster.retire.title"),
                    Core.bundle.format("block.silicon-satellite-console.roster.retire.msg", name, code),
                    () -> retire(r.unitId));
        }

        /** 执行退役：权威端直接 kill；客机发 sat-retire 交主机校验并执行 */
        public void retire(int unitId) {
            if (!isOperational()) {
                showToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return;
            }
            if (Vars.net != null && Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-retire", tileX() + "," + tileY() + "|" + unitId);
                return;
            }
            mindustry.gen.Unit u = Groups.unit.getByID(unitId);
            if (u == null || u.team != team || !SatelliteUnits.isSatellite(u)) return;
            u.kill();
        }

        /** 在轨管理显示名：优先按实体机型识别靶标/SSO，旧存档类型再回退到 type 字段 */
        public String typeShortName(SatelliteManager.SatelliteRecord r) {
            mindustry.gen.Unit u = Groups.unit.getByID(r.unitId);
            if (u != null && u.type == SatelliteUnits.targetSatellite) {
                return Core.bundle.get("block.silicon-satellite-console.type.short.target");
            }
            if (u != null && u.type == SatelliteUnits.testSso) {
                return Core.bundle.get("block.silicon-satellite-console.type.short.sso");
            }
            return typeShortName(r.type);
        }

        /** 发射页与中枢选择器使用的可生产类型短名 */
        public String typeShortName(int type) {
            switch (type) {
                case SatelliteLauncher.TYPE_ION:
                    return Core.bundle.get("block.silicon-satellite-console.type.short.ion");
                default:
                    return Core.bundle.get("block.silicon-satellite-console.type.short.signal");
            }
        }

        /** 类型按钮真正控制的那一格：中枢当前的选择（未绑定时回退信号卫星） */
        public int currentSelectedType() {
            return boundHub == null ? TYPE_SIGNAL : boundHub.selectedType;
        }

        /**
         * 当前绑定中枢将要发射的卫星种类：已就绪或制造中取 {@code lockedType}，否则取 {@code selectedType}
         * （与 {@link SatelliteManager#launch} 实际校验的种类一致）。
         */
        public int boundType() {
            if (boundHub == null) return TYPE_SIGNAL;
            return (boundHub.produced || boundHub.progress > 0f) ? boundHub.lockedType : boundHub.selectedType;
        }

        /** 信号源列表签名（数量 + 编号 + 信道集合），用于检测列表变化 */
        public String sourceSignature() {
            StringBuilder sb = new StringBuilder();
            Seq<SignalSource.SignalSourceBuild> srcs = SignalSource.allSources(team);
            sb.append(srcs.size).append(':');
            for (SignalSource.SignalSourceBuild s : srcs) {
                sb.append(s.signal == null ? "----" : s.signal.name).append('#').append(s.channel).append(',');
            }
            return sb.toString();
        }

        /** 点击方块直接打开任务控制终端窗口 */
        @Override
        public void buildConfiguration(Table table) {
            table.clearChildren();
            table.top();
            if (Vars.control != null && Vars.control.input != null) {
                Vars.control.input.config.hideConfig();
            }
            if (silicon.util.WorldLaunchPicker.isActive()) return;
            openDialog();
        }

        /** 打开卫星任务控制终端窗口 */
        public void openDialog() {
            new SatelliteConsoleDialog(this).show();
        }

        /** 悬停/选中时节流刷新绑定关系，并在世界画面高亮 1:1 配对的发射中枢连线（仅同队可见） */
        @Override
        public void drawSelect() {
            super.drawSelect();
            if (Vars.player != null && Vars.player.team() != team) return;
            if (Time.time - lastSelectRefresh >= 15f || Time.time < lastSelectRefresh) {
                lastSelectRefresh = Time.time;
                refreshBinding();
            }
            if (boundHub != null && boundHub.isValid()) {
                Drawf.dashLine(SatelliteUiTheme.COL_CYAN, x, y, boundHub.x, boundHub.y);
                Drawf.select(boundHub.x, boundHub.y, boundHub.block.size * 4f + 2f, SatelliteUiTheme.COL_CYAN);
                Draw.reset();
            }
            if (scheduleActive && planHasTarget) {
                Drawf.dashLine(SatelliteUiTheme.COL_OK, x, y, planTargetX, planTargetY);
                Drawf.dashCircle(planTargetX, planTargetY, 18f, SatelliteUiTheme.COL_OK);
                Draw.reset();
            }
        }

        /** 悬停信息面板：同队显示当前信号编码、轨道、1:1 中枢绑定状态、定时倒计时与全队在轨/待发计数 */
        @Override
        public void display(Table table) {
            super.display(table);
            if (Vars.player != null && Vars.player.team() != team) return;
            refreshBinding();
            table.row();
            table.label(() -> {
                if (Time.time - lastSelectRefresh >= 20f || Time.time < lastSelectRefresh) {
                    lastSelectRefresh = Time.time;
                    refreshBinding();
                }
                String sig = (selectedSignal == null || selectedSignal.isEmpty())
                        ? Core.bundle.get("block.silicon-satellite-console.nobind")
                        : selectedSignal;
                String link = bindingKey() == null
                        ? "[#66e38f]" + Core.bundle.get("block.silicon-satellite-console.ui.link.ok") + "[]"
                        : "[#ff5a4a]" + Core.bundle.get("block.silicon-satellite-console.ui.link.err") + "[]";
                return Core.bundle.format("block.silicon-satellite-console.hover.link",
                        sig, orbitKeyShort(selectedOrbit), link);
            }).color(Color.lightGray).pad(2f).width(190f).wrap().left().row();
            table.label(() -> {
                if (!scheduleActive) return "";
                int rem = (int) Math.ceil(scheduleRemainingSec());
                int eta = (int) Math.ceil(scheduleArrivalRemainingSec());
                return scheduleLeadSec > 0.5f
                        ? "[#ffb35c]" + Core.bundle.format("block.silicon-satellite-console.hover.scheduleTot", rem, eta) + "[]"
                        : "[#ffb35c]" + Core.bundle.format("block.silicon-satellite-console.hover.schedule", rem) + "[]";
            }).color(Color.lightGray).pad(2f).width(190f).wrap().left().row();
            table.label(() -> Core.bundle.format("block.silicon-satellite-console.roster.summary",
                    SatelliteManager.launchedCount(team), SatelliteManager.readyCount(team)))
                    .color(Color.lightGray).pad(2f).width(190f).wrap().left();
        }

        /** 供蓝图/复制粘贴带走绑定的信号编码（轨道属于发射时的一次性选择，不进配置） */
        @Override
        public Object config() {
            return selectedSignal == null || selectedSignal.isEmpty() ? null : selectedSignal;
        }

        @Override
        public void write(Writes write) {
            super.write(write);
            write.str(selectedSignal == null ? "" : selectedSignal);
            write.i(selectedOrbit);
            // v2:追加本队卫星名册快照。卫星实体的编码/信道/相位无处随单位持久化（无自定义实体组件），
            // 由控制台代存——所有控制台写同一份全局快照，读侧按 unitId 去重并集，任一存活控制台即可恢复。
            // 相位在保存时推进到当前时刻（扫描进度 u，GEO 为定点方位角）：读档后 Time.time 归零，轨迹位置以存档进度续接，卫星不跳位
            // v3:每条追加 type（信号卫星/离子炮）——类型与轨道正交，光靠 orbit 推不出来
            // v4:每条追加 LOIC 三态（弹药/自动/对星）——此前只活在内存表里，读档弹夹瞬间回满、开关静默重置
            // 写前先把内存状态同步回名册，否则存进去的是名册里的旧值
            SatelliteManager.syncLoicIntoRecords();
            arc.struct.Seq<SatelliteManager.SatelliteRecord> list = SatelliteManager.satellites(team);
            // 条目数上限：与读侧的 ROSTER_MAX 必须是同一个常量（读侧还额外保证消费全部条目，见 read()）。
            int n = Math.min(list.size, ROSTER_MAX);
            write.i(n);
            for (int i = 0; i < n; i++) {
                SatelliteManager.SatelliteRecord r = list.get(i);
                write.i(r.unitId);
                write.i(r.channel);
                write.i(r.orbit);
                write.str(r.code == null ? "" : r.code);
                write.i(r.type);
                write.i(Float.floatToIntBits(SatelliteManager.phaseForSave(r)));
                // v4：LOIC 三态。顺序必须与 read 严格一致
                write.i(Float.floatToIntBits(r.loicAmmo));
                write.b((byte) (r.loicAutoFire ? 1 : 0));
                write.b((byte) (r.loicAttackSats ? 1 : 0));
                // v5：LOIC 手动优先打击标定（地面坐标 / 敌方低轨卫星 unitId）
                byte mMode = (byte) r.loicManualMode;
                write.b(mMode);
                if (mMode == LoicWeapon.MANUAL_GROUND) {
                    write.i(Float.floatToIntBits(r.loicManualX));
                    write.i(Float.floatToIntBits(r.loicManualY));
                } else if (mMode == LoicWeapon.MANUAL_UNIT) {
                    write.i(r.loicManualUnitId);
                }
                // v6：自定义波相/方向、GEO 定点悬停坐标、被动 ECM 冷却、LOIC 目标优先级
                write.i(Float.floatToIntBits(r.waveOffset));
                write.b((byte) (r.orbitDir < 0 ? -1 : 1));
                boolean hasGeo = !Float.isNaN(r.geoX) && !Float.isNaN(r.geoY);
                write.bool(hasGeo);
                if (hasGeo) {
                    write.i(Float.floatToIntBits(r.geoX));
                    write.i(Float.floatToIntBits(r.geoY));
                }
                write.i(Float.floatToIntBits(r.ecmCooldown));
                write.b((byte) r.loicPriority);
            }
            // v6：控制台自身的发射规划与定时/TOT 排程状态
            byte planFlags = (byte) ((planHasTarget ? 1 : 0) | (scheduleActive ? 2 : 0));
            write.b(planFlags);
            write.b((byte) planCorridor);
            write.b((byte) planTimingMode);
            write.i(Float.floatToIntBits(planDelaySec));
            if (planHasTarget) {
                write.i(Float.floatToIntBits(planTargetX));
                write.i(Float.floatToIntBits(planTargetY));
            }
            if (scheduleActive) {
                write.i(Float.floatToIntBits(scheduleRemainingTicks));
                write.i(Float.floatToIntBits(scheduleLeadSec));
                write.b((byte) scheduleOrbit);
            }
        }

        @Override
        public void read(Reads read, byte revision) {
            super.read(read, revision);
            String s = read.str();
            selectedSignal = (s == null || s.isEmpty() || !silicon.world.meta.Signal.isValidCode(s)) ? null : s;
            if (revision >= 1) {
                selectedOrbit = Math.max(ORBIT_LEO, Math.min(ORBIT_SSO, read.i()));
            }
            if (revision >= 2) {
                int n = Math.max(read.i(), 0);
                // 读侧必须把写入的 n 条**全部消费**，哪怕超过 ROSTER_MAX（保证 chunk 流对齐）。
                int restored = 0;
                for (int i = 0; i < n; i++) {
                    int unitId = read.i();
                    int channel = read.i();
                    int orbit = read.i();
                    String code = read.str();
                    int type = (revision >= 3) ? read.i() : TYPE_SIGNAL;
                    float phase = Float.intBitsToFloat(read.i());
                    float loicAmmo = 5f;
                    boolean loicAuto = true, loicAtk = true;
                    if (revision >= 4) {
                        loicAmmo = Float.intBitsToFloat(read.i());
                        loicAuto = read.b() != 0;
                        loicAtk = read.b() != 0;
                    }
                    int mMode = LoicWeapon.MANUAL_NONE;
                    float mX = Float.NaN, mY = Float.NaN;
                    int mUnitId = -1;
                    if (revision >= 5) {
                        mMode = read.b();
                        if (mMode == LoicWeapon.MANUAL_GROUND) {
                            mX = Float.intBitsToFloat(read.i());
                            mY = Float.intBitsToFloat(read.i());
                        } else if (mMode == LoicWeapon.MANUAL_UNIT) {
                            mUnitId = read.i();
                        } else {
                            mMode = LoicWeapon.MANUAL_NONE;
                        }
                    }
                    float waveOffset = 0f;
                    int orbitDir = 1;
                    float geoX = Float.NaN, geoY = Float.NaN;
                    float ecmCd = 0f;
                    int loicPrio = LoicWeapon.PRIO_NORMAL;
                    if (revision >= 6) {
                        waveOffset = Float.intBitsToFloat(read.i());
                        orbitDir = read.b() < 0 ? -1 : 1;
                        if (read.bool()) {
                            geoX = Float.intBitsToFloat(read.i());
                            geoY = Float.intBitsToFloat(read.i());
                        }
                        ecmCd = Float.intBitsToFloat(read.i());
                        loicPrio = LoicWeapon.clampPriority(read.b());
                    }
                    if (restored >= ROSTER_MAX) continue;
                    restored++;
                    // 纯客机进房快照包含敌队控制台：仍须消费完字节保持流对齐，但绝不写入客机 satRecords，
                    // 避免泄漏敌方名册及敌星相位冻结在进房时刻导致永远隐身（本队名册由 sat-state 下发）。
                    if (Vars.net != null && Vars.net.client()) continue;
                    SatelliteManager.restoreRecord(team, unitId, channel, orbit, code, phase, type,
                            loicAmmo, loicAuto, loicAtk, mMode, mX, mY, mUnitId,
                            waveOffset, (byte) orbitDir, geoX, geoY, ecmCd, loicPrio);
                }
            }
            if (revision >= 6) {
                byte planFlags = read.b();
                planHasTarget = (planFlags & 1) != 0;
                scheduleActive = (planFlags & 2) != 0;
                planCorridor = SatelliteManager.clampCorridor(read.b());
                planTimingMode = Mathf.clamp(read.b(), TIMING_IMMEDIATE, TIMING_TOT);
                float rawDelay = Float.intBitsToFloat(read.i());
                planDelaySec = Float.isFinite(rawDelay) ? Mathf.clamp(rawDelay, MIN_DELAY_SEC, MAX_DELAY_SEC) : 30f;
                if (planHasTarget) {
                    float rtx = Float.intBitsToFloat(read.i());
                    float rty = Float.intBitsToFloat(read.i());
                    if (Float.isFinite(rtx) && Float.isFinite(rty)) {
                        planTargetX = rtx;
                        planTargetY = rty;
                    } else {
                        planHasTarget = false;
                        planTargetX = 0f;
                        planTargetY = 0f;
                    }
                } else {
                    planTargetX = 0f;
                    planTargetY = 0f;
                }
                if (scheduleActive) {
                    float rem = Float.intBitsToFloat(read.i());
                    float lead = Float.intBitsToFloat(read.i());
                    scheduleOrbit = Mathf.clamp(read.b(), ORBIT_LEO, ORBIT_SSO);
                    if (Float.isFinite(rem) && Float.isFinite(lead)) {
                        scheduleRemainingTicks = Mathf.clamp(rem, 0f, MAX_DELAY_SEC * 60f);
                        scheduleLeadSec = Mathf.clamp(lead, 0f, MAX_DELAY_SEC);
                    } else {
                        scheduleActive = false;
                        scheduleRemainingTicks = 0f;
                        scheduleLeadSec = 0f;
                        scheduleOrbit = selectedOrbit;
                    }
                } else {
                    scheduleRemainingTicks = 0f;
                    scheduleLeadSec = 0f;
                    scheduleOrbit = selectedOrbit;
                }
                if (Vars.net != null && Vars.net.client()) {
                    planHasTarget = false;
                    planTargetX = 0f;
                    planTargetY = 0f;
                    scheduleActive = false;
                    scheduleRemainingTicks = 0f;
                    scheduleLeadSec = 0f;
                    scheduleOrbit = selectedOrbit;
                }
            }
        }

        @Override
        public byte version() {
            return 6;
        }
    }
}
