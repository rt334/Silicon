package silicon.world.blocks.satellite;

import arc.Core;
import arc.scene.ui.layout.Table;
import arc.struct.Seq;
import arc.util.Time;
import arc.util.io.Reads;
import arc.util.io.Writes;
import mindustry.Vars;
import mindustry.gen.Building;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.world.Block;
import silicon.content.SatelliteUnits;
import silicon.ui.SatelliteConsoleDialog;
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
        /** 上次收到 sat-launch 请求的时间（tick；速率限制用，不落存档） */
        public float lastLaunchRequest = Float.NEGATIVE_INFINITY;
        /** 上次收到 sat-retire 请求的时间（tick；与发射同一套限流，挡客机重放） */
        public float lastRetireRequest = Float.NEGATIVE_INFINITY;
        /** 发射瞬间控制台顶部天线发出的轨道上行脉冲计时（纯视觉，不落存档） */
        public float uplinkPulse = -1f;

        /** 触发控制台发射上行指令脉冲动画 */
        public void triggerUplinkPulse() {
            this.uplinkPulse = 0f;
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
            SatelliteLaunchVfx.drawConsoleOverlay(x, y, hasPow, enabled, ready, producing, uplinkPulse);
        }

        /**
         * 绑定信号自动失效：绑定的编码在本队已无任何存活信号源（源被拆掉/被打掉）时自动清除绑定，
         * 免得控制台一直挂着已经不存在的信号。判定用「编码是否还存在」而不是「是否在范围内」——
         * 源仍在但断电/超距/被干扰时保留绑定，交由绑定状态行红字提示。
         * 只在权威端判定，客机跟随 tileConfig 下发（避免网络延迟造成的误清）。
         */
        @Override
        public void updateTile() {
            if (selectedSignal == null || selectedSignal.isEmpty()) return;
            if (Vars.net.active() && !SatelliteManager.isAuthority()) return;
            if (!SignalChannel.hasLiveSource(team, selectedSignal)) {
                selectedSignal = null;
                configure("");
            }
        }

        @Override
        public void changeTeam(mindustry.game.Team next) {
            // 夺取/换队时清空旧队信号绑定与中枢配对缓存，防止跨队沿用旧绑定
            selectedSignal = null;
            boundHub = null;
            hubCount = 0;
            consoleCount = 0;
            consoleInRange = false;
            super.changeTeam(next);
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

        /** 发射卫星：本队可点发射。权威端（主机/单机）直接执行；纯客机发请求由主机执行并广播/反馈结果 */
        public void launch() {
            if (!enabled) {
                Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return;
            }
            if (Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-launch", tileX() + "," + tileY() + "|"
                        + (selectedSignal == null ? "" : selectedSignal) + "|" + selectedOrbit);
                return;
            }
            doLaunch(selectedSignal, selectedOrbit);
        }

        /** 权威端发射执行 + 结果提示 */
        public void doLaunch(String signalName, int orbit) {
            int result = SatelliteManager.launch(team, signalName, orbit, x, y);
            String key;
            switch (result) {
                case SatelliteManager.LAUNCH_OK: key = "block.silicon-satellite-console.success"; break;
                case SatelliteManager.LAUNCH_NO_READY: key = "block.silicon-satellite-console.noready"; break;
                case SatelliteManager.LAUNCH_NO_FUEL: key = "block.silicon-satellite-console.nofuel"; break;
                case SatelliteManager.LAUNCH_NO_POWER: key = "block.silicon-satellite-console.nopower"; break;
                case SatelliteManager.LAUNCH_ORBIT_FORBIDDEN: key = "block.silicon-satellite-console.orbitForbidden"; break;
                case SatelliteManager.LAUNCH_NO_HUB: key = "block.silicon-satellite-console.nohub"; break;
                case SatelliteManager.LAUNCH_MULTI_HUB: key = "block.silicon-satellite-console.multihub"; break;
                case SatelliteManager.LAUNCH_MULTI_CONSOLE: key = "block.silicon-satellite-console.multiconsole"; break;
                default: key = "block.silicon-satellite-console.fail"; break;
            }
            if (result == SatelliteManager.LAUNCH_OK) {
                Vars.ui.showInfoToast(Core.bundle.format(key, SatelliteManager.launchedCount(team)), 3f);
            } else {
                Vars.ui.showInfoToast(Core.bundle.get(key), 3f);
            }
        }

        /**
         * 切换单颗离子炮卫星的武器开关。权威端直接改；纯客机把期望的新状态打包发给主机，
         * 并本地乐观更新（主机回执 {@code sat-loic-result} 会再覆盖一次）。
         */
        public void toggleLoic(int unitId, boolean autoFire) {
            if (!enabled) {
                Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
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
            if (Vars.net.active() && !SatelliteManager.isAuthority()) {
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
            if (!enabled) {
                Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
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
            if (Vars.net.active() && !SatelliteManager.isAuthority()) {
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
            if (!enabled) {
                Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return false;
            }
            SatelliteManager.SatelliteRecord rec = SatelliteManager.satellites(team).find(r -> r.unitId == unitId);
            if (rec == null || rec.type != SatelliteLauncher.TYPE_ION) return false;
            mindustry.gen.Unit su = Groups.unit.getByID(unitId);
            if (su != null && su.team != team) return false;

            mindustry.gen.Unit tu = Groups.unit.getByID(targetUnitId);
            if (tu == null || !tu.isValid() || tu.id == unitId || !LoicWeapon.isLowOrbitSatellite(tu)) return false;
            if (tu.team == mindustry.game.Team.derelict) return false;
            if (tu.team == team && !SatelliteManager.isSandboxTarget(tu)) return false;

            LoicWeapon.State s = LoicWeapon.state(unitId);
            if (Vars.net.active() && !SatelliteManager.isAuthority()) {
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
            if (!enabled) {
                Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return;
            }
            SatelliteManager.SatelliteRecord rec = SatelliteManager.satellites(team).find(r -> r.unitId == unitId);
            if (rec == null || rec.type != SatelliteLauncher.TYPE_ION) return;
            LoicWeapon.State s = LoicWeapon.state(unitId);
            if (Vars.net.active() && !SatelliteManager.isAuthority()) {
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
            if (!enabled) {
                Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return;
            }
            if (Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-loic-clear", tileX() + "," + tileY());
                for (SatelliteManager.SatelliteRecord r : SatelliteManager.satellites(team)) {
                    if (r.type != SatelliteLauncher.TYPE_ION) continue;
                    LoicWeapon.clearManualTarget(r.unitId);
                }
                return;
            }
            int cleared = SatelliteManager.clearAllLoicTargets(team);
            if (!Vars.headless && Vars.ui != null) {
                Vars.ui.showInfoToast(Core.bundle.format(
                        "block.silicon-satellite-console.ui.fcs.clearedToast", cleared), 2.5f);
            }
        }

        /**
         * 防空一键同步：将本队空闲（或全部）定位器与反卫星拦截塔绑定到指定存活信号编码。
         */
        public void syncAirDefenseSignal(String code, boolean onlyUnbound) {
            if (!enabled) {
                Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return;
            }
            String clean = code == null ? "" : code.trim();
            if (!silicon.world.meta.Signal.isValidCode(clean) || !SignalChannel.hasLiveSource(team, clean)) {
                if (!Vars.headless && Vars.ui != null) {
                    Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.ui.threat.syncNoSignal"), 2.5f);
                }
                return;
            }
            if (Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-aa-bind",
                        tileX() + "," + tileY() + "|" + clean + "|" + (onlyUnbound ? 1 : 0));
                return;
            }
            int changed = silicon.util.SignalAutoBind.batchBindAirDefense(team, clean, onlyUnbound);
            if (!Vars.headless && Vars.ui != null) {
                Vars.ui.showInfoToast(Core.bundle.format(
                        "block.silicon-satellite-console.ui.threat.syncBoundToast", changed, clean), 2.5f);
            }
        }

        /**
         * 全队反卫星拦截塔一键切换目标优先策略（0=优先LOIC / 1=残血 / 2=最近 / 3=低轨）。
         */
        public void setAllAsatPriority(int priority) {
            if (!enabled) {
                Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return;
            }
            int prio = silicon.world.blocks.defense.AsatInterceptor.clampPriority(priority);
            if (Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-aa-prio", tileX() + "," + tileY() + "|" + prio);
                return;
            }
            int changed = silicon.util.SignalAutoBind.batchSetAsatPriority(team, prio);
            if (!Vars.headless && Vars.ui != null) {
                Vars.ui.showInfoToast(Core.bundle.format(
                        "block.silicon-satellite-console.ui.threat.syncPrioToast",
                        changed,
                        Core.bundle.get(silicon.world.blocks.defense.AsatInterceptor.priorityShortKey(prio))), 2.5f);
            }
        }

        /**
         * 全域 LOIC 一键火控：批量设置本队全部在轨离子炮的自动开火 / 对星开关。
         *
         * @param autoFire   null = 保持不变
         * @param attackSats null = 保持不变
         */
        public void setAllLoic(Boolean autoFire, Boolean attackSats) {
            if (!enabled) {
                Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return;
            }
            if (Vars.net.active() && !SatelliteManager.isAuthority()) {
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
            if (!enabled) {
                Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return;
            }
            String clean = newCode == null ? "" : newCode.trim();
            if (Vars.net.active() && !SatelliteManager.isAuthority()) {
                Call.serverPacketReliable("sat-rebind", tileX() + "," + tileY() + "|" + unitId + "|" + clean);
                return;
            }
            boolean ok = SatelliteManager.rebindSignal(team, unitId, clean);
            if (ok) {
                Vars.ui.showInfoToast(Core.bundle.get(clean.isEmpty()
                        ? "block.silicon-satellite-console.ui.rebind.unbound"
                        : "block.silicon-satellite-console.ui.rebind.ok"), 2.5f);
            } else {
                Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.ui.rebind.fail"), 3f);
            }
        }

        /** 定位：把相机移到该卫星当前位置 */
        public void focusOn(SatelliteManager.SatelliteRecord r) {
            mindustry.gen.Unit u = Groups.unit.getByID(r.unitId);
            if (u == null) {
                Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.roster.missing"), 3f);
                return;
            }
            if (Vars.control == null || Vars.control.input == null) return;
            Vars.control.input.panCamera(new arc.math.geom.Vec2(u.x, u.y));
        }

        /** 退役：二次确认后主动击落本队一颗在轨卫星 */
        public void confirmRetire(SatelliteManager.SatelliteRecord r) {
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
            if (!enabled) {
                Vars.ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                return;
            }
            if (Vars.net.active() && !SatelliteManager.isAuthority()) {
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
            openDialog();
        }

        /** 打开卫星任务控制终端窗口 */
        public void openDialog() {
            new SatelliteConsoleDialog(this).show();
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
            }
        }

        @Override
        public void read(Reads read, byte revision) {
            super.read(read, revision);
            String s = read.str();
            selectedSignal = s.isEmpty() ? null : s;
            if (revision >= 1) {
                selectedOrbit = Math.max(ORBIT_LEO, Math.min(ORBIT_SSO, read.i()));
            }
            if (revision >= 2) {
                int n = Math.max(read.i(), 0);
                // 读侧必须把写入的 n 条**全部消费**，哪怕超过 ROSTER_MAX：
                // 引擎的 SaveFileReader.readChunk 是 `int len = readInt(); runner.accept(input, len); return len;`
                // ——读完 runner 直接返回，不做任何「按声明长度补齐」的对齐；每个 tile 的 chunk 长度前缀
                // 靠写读两侧字节数严格相等才能对齐。若这里只读 64 条就把剩余条目留在流里，后续所有 tile
                // 的 chunk 前缀都会被当数据读，整档解析错位（读档失败/存档损坏）。
                // 因此超限的条目**解析但不恢复**：流位置与写侧一致，名册最多恢复 ROSTER_MAX 条。
                int restored = 0;
                for (int i = 0; i < n; i++) {
                    int unitId = read.i();
                    int channel = read.i();
                    int orbit = read.i();
                    String code = read.str();
                    // v3 起在该位置追加 type；旧档（revision < 3）没有这个字段，按信号卫星处理。
                    // 顺序必须与 write 严格一致：unitId → channel → orbit → code → **type** → phase
                    int type = (revision >= 3) ? read.i() : TYPE_SIGNAL;
                    float phase = Float.intBitsToFloat(read.i());
                    // v4 起在该位置追加 LOIC 三态；旧档没有，用默认值（满弹夹、两个开关都开）。
                    // 超限条目同样必须消费这些字节，见上面的 chunk 对齐说明。
                    float loicAmmo = 5f;
                    boolean loicAuto = true, loicAtk = true;
                    if (revision >= 4) {
                        loicAmmo = Float.intBitsToFloat(read.i());
                        loicAuto = read.b() != 0;
                        loicAtk = read.b() != 0;
                    }
                    // v5 起在该位置追加 LOIC 手动优先打击标定；超限条目同样必须消费全部字节保持 chunk 对齐。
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
                    if (restored >= ROSTER_MAX) continue;
                    restored++;
                    SatelliteManager.restoreRecord(team, unitId, channel, orbit, code, phase, type,
                            loicAmmo, loicAuto, loicAtk, mMode, mX, mY, mUnitId);
                }
            }
        }

        @Override
        public byte version() {
            return 5;
        }
    }
}
