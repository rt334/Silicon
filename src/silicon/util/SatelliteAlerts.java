package silicon.util;

import arc.Core;
import arc.graphics.Color;
import arc.struct.IntFloatMap;
import arc.struct.LongMap;
import arc.struct.LongSeq;
import arc.struct.Seq;
import mindustry.Vars;
import mindustry.game.Team;
import mindustry.gen.Groups;
import mindustry.gen.Icon;
import mindustry.gen.Player;
import mindustry.gen.Tex;
import mindustry.gen.Unit;
import silicon.content.SatelliteUnits;
import silicon.ui.SatelliteUiTheme;
import silicon.world.blocks.satellite.SatelliteConsole;
import silicon.world.blocks.satellite.SatelliteLauncher;

/**
 * 轨道战术告警节流中心：
 * <ol>
 *   <li><b>敌方 LOIC 入侵告警</b>：友方定位器探测到敌方轨道离子炮（{@link SatelliteUnits#ionLeo}）时，
 *       按 {@code (viewerTeam, unitId)} 节流（默认 30 秒），向该队推送高优先级紧急消息；</li>
 *   <li><b>友方卫星受击告警</b>：己方在轨卫星受到反卫星拦截塔或敌方 LOIC 攻击且尚未坠毁时，
 *       按 {@code unitId} 节流（默认 15 秒），向该卫星所属队伍推送警告消息（坠毁已由
 *       {@link SatelliteManager#onUnitDestroyed} 播报）。</li>
 * </ol>
 * 仅在权威端触发，并通过 {@link MessageSystem} + {@link MessageSync} 同步给对应队伍的在线玩家；
 * 同时完整兼容专用无头服务器（{@code Tex.whiteui == null} 时跳过贴图染色，只填颜色字段供联网同步）。
 */
public final class SatelliteAlerts {
    /** 同一敌方 LOIC 对同一队伍的重复告警冷却（30 秒 = 1800 tick） */
    public static final float LOIC_ALERT_COOLDOWN = 30f * 60f;
    /** 同一友方卫星的受击告警冷却（15 秒 = 900 tick） */
    public static final float DAMAGE_ALERT_COOLDOWN = 15f * 60f;
    /** 同一信号编码进入 18s 应急维持窗口的告警冷却（20 秒 = 1200 tick） */
    public static final float GRACE_ALERT_COOLDOWN = 20f * 60f;

    /** (teamId << 32 | unitId) -> 上次触发敌方 LOIC 告警的时刻（tick） */
    private static final LongMap<Float> lastLoicAlert = new LongMap<>();
    /** unitId -> 上次触发友方卫星受击告警的时刻（tick） */
    private static final IntFloatMap lastDamageAlert = new IntFloatMap();
    /** teamId + ":" + code -> 上次触发应急维持告警的时刻（tick） */
    private static final arc.struct.ObjectMap<String, Float> lastGraceAlert = new arc.struct.ObjectMap<>();
    /** 清理 lastLoicAlert 时的复用键缓冲（LongMap 迭代中不可直接 remove） */
    private static final LongSeq forgetKeys = new LongSeq();
    /** 发射告警时复用敌方队伍去重表，避免临时分配 */
    private static final Seq<Team> notifiedEnemyTeams = new Seq<>();
    private static final Color HEADLESS_BG_EMERGENCY = new Color(0.85f, 0.22f, 0.22f, 0.9f);
    private static final Color HEADLESS_BG_WARNING = new Color(0.92f, 0.72f, 0.18f, 0.9f);
    private static final Color HEADLESS_BG_INFO = new Color(0.20f, 0.56f, 0.86f, 0.9f);
    private static final int LEVEL_INFO = 0;
    private static final int LEVEL_WARNING = 1;
    private static final int LEVEL_EMERGENCY = 2;

    /** 诊断/测试用计数器：本局累计发出的敌方 LOIC 告警数、友方受击告警数与上行应急维持告警数 */
    private static int loicAlertCount = 0;
    private static int damageAlertCount = 0;
    private static int graceAlertCount = 0;

    private SatelliteAlerts() {
    }

    /** 换图/读档时重置所有冷却与计数（由 {@link SatelliteManager#reset()} 调用） */
    public static void clear() {
        lastLoicAlert.clear();
        lastDamageAlert.clear();
        lastGraceAlert.clear();
        loicAlertCount = 0;
        damageAlertCount = 0;
        graceAlertCount = 0;
    }

    /** 卫星坠毁时清理该单位在受击冷却表与敌方 LOIC 告警表中的全部记录 */
    public static void forgetUnit(int unitId) {
        lastDamageAlert.remove(unitId, -1f);
        if (lastLoicAlert.size > 0) {
            long targetLow = unitId & 0xffffffffL;
            forgetKeys.clear();
            for (LongMap.Entry<Float> e : lastLoicAlert) {
                if ((e.key & 0xffffffffL) == targetLow) {
                    forgetKeys.add(e.key);
                }
            }
            for (int i = 0; i < forgetKeys.size; i++) {
                lastLoicAlert.remove(forgetKeys.get(i));
            }
            forgetKeys.clear();
        }
    }

    public static int loicAlertCount() {
        return loicAlertCount;
    }

    public static int damageAlertCount() {
        return damageAlertCount;
    }

    public static int graceAlertCount() {
        return graceAlertCount;
    }

    /**
     * 某编码最后一个地面信号源失联并进入 18 秒通信星应急维持窗口时触发：
     * 按 (team, code) 节流向本队推送警告，提醒及时补建同编码地面源。
     *
     * @return 是否实际发出告警
     */
    public static boolean onUplinkGraceStarted(Team team, String code, float now) {
        if (team == null || code == null || code.isEmpty()) return false;
        if (!SatelliteManager.isAuthority()) return false;
        String key = team.id + ":" + code;
        Float prev = lastGraceAlert.get(key);
        if (prev != null && now >= prev && now - prev < GRACE_ALERT_COOLDOWN) return false;
        lastGraceAlert.put(key, now);
        graceAlertCount++;

        int sec = Math.max(1, Math.round(silicon.world.blocks.signal.SignalChannel.UPLINK_GRACE_TICKS / 60f));
        String title = bundleGet("signal.alert.grace.title", "信号源失联 · 应急维持");
        String content = bundleFormat("signal.alert.grace.body",
                "编码 {0} 地面信号源已全部损毁，通信卫星正在应急维持上行（剩余 {1} 秒），请尽快补建同编码信号源",
                code, sec);
        postAlert(team, LEVEL_WARNING, title, content, 0f, 0f, false, sec);
        return true;
    }

    /**
     * 定位器扫描到卫星列表时调用：检查是否存在敌方 LOIC 并按冷却节流告警。
     *
     * @return 本次实际发出的敌方 LOIC 告警数量
     */
    public static int onLocatorDetected(Team viewerTeam, Seq<Unit> detected, float now) {
        if (viewerTeam == null || detected == null || detected.isEmpty()) return 0;
        if (!SatelliteManager.isAuthority()) return 0;

        int emitted = 0;
        for (int i = 0; i < detected.size; i++) {
            Unit u = detected.get(i);
            if (u == null || !u.isValid()) continue;
            if (u.team == viewerTeam) continue;
            if (u.type != SatelliteUnits.ionLeo) continue;

            long key = (((long) viewerTeam.id) << 32) | (u.id & 0xffffffffL);
            Float prev = lastLoicAlert.get(key);
            if (prev != null && now >= prev && now - prev < LOIC_ALERT_COOLDOWN) continue;

            lastLoicAlert.put(key, now);
            loicAlertCount++;
            emitted++;

            final float wx = u.x, wy = u.y;
            String title = bundleGet("satellite.alert.hostileLoic.title", "敌方 LOIC 入侵");
            String content = bundleFormat("satellite.alert.hostileLoic.body",
                    "探测到 {0} 轨道离子炮 ({1}, {2})",
                    u.team.localized(), (int) (wx / 8f), (int) (wy / 8f));
            postAlert(viewerTeam, LEVEL_EMERGENCY, title, content, wx, wy, true, 16f);
        }
        return emitted;
    }

    /**
     * 卫星发射成功时按阵营定向推送消息面板通知：
     * <ul>
     *   <li><b>己方队伍</b>：推送含卫星类型、目标轨道与发射井坐标的入轨通知（客户端可点击跳转视角）；</li>
     *   <li><b>敌方各在场队伍</b>：仅推送迷雾告警（“探测到某队轨道发射活动”），绝不暴露卫星类型、轨道或坐标。</li>
     * </ul>
     */
    public static void onSatelliteLaunched(Team launchTeam, int type, int orbit, float wx, float wy) {
        if (launchTeam == null || !SatelliteManager.isAuthority()) return;

        String typeName = type == SatelliteLauncher.TYPE_ION
                ? bundleGet("block.silicon-satellite-console.type.short.ion", "LOIC")
                : bundleGet("block.silicon-satellite-console.type.short.signal", "SAT");
        String orbitName = Core.bundle != null ? SatelliteConsole.orbitName(orbit) : SatelliteConsole.orbitKeyShort(orbit);

        String friendlyTitle = bundleGet("satellite.alert.launch.friendly.title", "己方卫星入轨");
        String friendlyBody = bundleFormat("satellite.alert.launch.friendly.body",
                "已向 {1} 发射 {0} ({2}, {3})",
                typeName, orbitName, (int) (wx / 8f), (int) (wy / 8f));
        postAlert(launchTeam, LEVEL_INFO, friendlyTitle, friendlyBody, wx, wy, true, 10f);

        notifiedEnemyTeams.clear();
        if (Groups.player != null) {
            for (Player p : Groups.player) {
                if (p == null) continue;
                Team pt = p.team();
                if (pt != null && pt != launchTeam && pt != Team.derelict && !notifiedEnemyTeams.contains(pt)) {
                    notifiedEnemyTeams.add(pt);
                }
            }
        }
        if (Vars.player != null) {
            Team lt = Vars.player.team();
            if (lt != null && lt != launchTeam && lt != Team.derelict && !notifiedEnemyTeams.contains(lt)) {
                notifiedEnemyTeams.add(lt);
            }
        }

        if (notifiedEnemyTeams.size > 0) {
            String teamName = bundleGet("team." + launchTeam.name + ".name", launchTeam.name);
            String hostileTitle = bundleGet("satellite.alert.launch.hostile.title", "敌方轨道发射");
            String hostileBody = bundleFormat("satellite.alert.launch.hostile.body",
                    "探测到 {0} 队轨道发射活动", teamName);
            for (int i = 0; i < notifiedEnemyTeams.size; i++) {
                postAlert(notifiedEnemyTeams.get(i), LEVEL_WARNING, hostileTitle, hostileBody, 0f, 0f, false, 12f);
            }
            notifiedEnemyTeams.clear();
        }
    }

    /**
     * 卫星受到伤害但尚未被摧毁时调用：按冷却节流向该卫星所属队伍发出受击警告。
     *
     * @return 是否实际发出告警
     */
    public static boolean onSatelliteDamaged(Unit sat, float damage, float now) {
        if (sat == null || !sat.isValid() || sat.dead || sat.health <= 0f) return false;
        if (damage <= 0f || !SatelliteManager.isAuthority()) return false;
        if (!SatelliteUnits.isSatellite(sat)) return false;

        float prev = lastDamageAlert.get(sat.id, Float.NEGATIVE_INFINITY);
        if (now >= prev && now - prev < DAMAGE_ALERT_COOLDOWN) return false;

        lastDamageAlert.put(sat.id, now);
        damageAlertCount++;

        final float wx = sat.x, wy = sat.y;
        int orbit = SatelliteUnits.orbitOf(sat);
        String orbitTag = orbit >= 0 ? SatelliteConsole.orbitKeyShort(orbit) : "?";
        String typeName = sat.type == SatelliteUnits.ionLeo
                ? bundleGet("block.silicon-satellite-console.type.short.ion", "LOIC")
                : (sat.type != null ? sat.type.localizedName : "SAT");
        int hpPct = Math.max(1, Math.round(sat.healthf() * 100f));

        String title = bundleGet("satellite.alert.damaged.title", "友方卫星受击");
        String content = bundleFormat("satellite.alert.damaged.body",
                "[{0}] {1} 受到攻击，剩余耐久 {2}% ({3}, {4})",
                orbitTag, typeName, hpPct, (int) (wx / 8f), (int) (wy / 8f));
        postAlert(sat.team, LEVEL_WARNING, title, content, wx, wy, true, 12f);
        return true;
    }

    /**
     * 向 {@link MessageSystem} 投递告警消息。
     * 兼容单机、房主、专用无头服务器（{@code Tex.whiteui == null}）与无 UI 单元测试。
     */
    private static void postAlert(Team targetTeam, int level, String title, String content,
                                  float wx, float wy, boolean canPan, float lifeSeconds) {
        if (targetTeam == null) return;
        // 裸单测环境可能未初始化 Core.settings，避免 MessageSystem.trimOverflow 空指针
        if (Core.settings == null) return;

        MessageSystem.Message msg;
        if (Tex.whiteui != null) {
            if (level == LEVEL_EMERGENCY) {
                msg = MessageSystem.emergency(title, content, lifeSeconds);
            } else if (level == LEVEL_WARNING) {
                msg = MessageSystem.warning(title, content, lifeSeconds);
            } else {
                msg = MessageSystem.info(title, content, lifeSeconds);
            }
        } else {
            // 专用无头服务器：不调用 background(Color)（避免触碰 null 的 Tex.whiteui），
            // 直接写颜色字段，MessageSync 序列化发给在线客户端后由客户端本地着底色。
            Color bg = level == LEVEL_EMERGENCY ? HEADLESS_BG_EMERGENCY
                    : (level == LEVEL_WARNING ? HEADLESS_BG_WARNING : HEADLESS_BG_INFO);
            MessageSystem.Priority prio = level == LEVEL_EMERGENCY ? MessageSystem.Priority.HIGH
                    : (level == LEVEL_WARNING ? MessageSystem.Priority.MEDIUM : MessageSystem.Priority.LOW);
            msg = MessageSystem.newMessage(title, content)
                    .priority(prio)
                    .titleColor(Color.white)
                    .life(lifeSeconds);
            msg.bubbleColor = bg;
            msg.overlayColor = bg;
            if (level == LEVEL_INFO) {
                if (Icon.info != null) msg.icon(Icon.info);
            } else if (Icon.warning != null) {
                msg.icon(Icon.warning);
            }
        }
        msg.team(targetTeam);
        if (canPan && !Vars.headless) {
            msg.onClick(() -> SatelliteUiTheme.panToWorld(wx, wy));
        }
        MessageSystem.instance.post(msg);
    }

    private static String bundleGet(String key, String fallback) {
        return Core.bundle != null && Core.bundle.has(key) ? Core.bundle.get(key) : fallback;
    }

    private static String bundleFormat(String key, String fallback, Object... args) {
        if (Core.bundle != null && Core.bundle.has(key)) {
            return Core.bundle.format(key, args);
        }
        String s = fallback;
        for (int i = 0; i < args.length; i++) {
            s = s.replace("{" + i + "}", String.valueOf(args[i]));
        }
        return s;
    }
}
