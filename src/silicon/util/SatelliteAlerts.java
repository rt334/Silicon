package silicon.util;

import arc.Core;
import arc.graphics.Color;
import arc.struct.LongMap;
import arc.struct.IntFloatMap;
import arc.struct.Seq;
import mindustry.Vars;
import mindustry.game.Team;
import mindustry.gen.Icon;
import mindustry.gen.Tex;
import mindustry.gen.Unit;
import silicon.content.SatelliteUnits;
import silicon.ui.SatelliteUiTheme;
import silicon.world.blocks.satellite.SatelliteConsole;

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

    /** (teamId << 32 | unitId) -> 上次触发敌方 LOIC 告警的时刻（tick） */
    private static final LongMap<Float> lastLoicAlert = new LongMap<>();
    /** unitId -> 上次触发友方卫星受击告警的时刻（tick） */
    private static final IntFloatMap lastDamageAlert = new IntFloatMap();

    /** 诊断/测试用计数器：本局累计发出的敌方 LOIC 告警数与友方受击告警数 */
    private static int loicAlertCount = 0;
    private static int damageAlertCount = 0;

    private SatelliteAlerts() {
    }

    /** 换图/读档时重置所有冷却与计数（由 {@link SatelliteManager#reset()} 调用） */
    public static void clear() {
        lastLoicAlert.clear();
        lastDamageAlert.clear();
        loicAlertCount = 0;
        damageAlertCount = 0;
    }

    /** 卫星坠毁时清理该单位的冷却记录 */
    public static void forgetUnit(int unitId) {
        lastDamageAlert.remove(unitId, -1f);
    }

    public static int loicAlertCount() {
        return loicAlertCount;
    }

    public static int damageAlertCount() {
        return damageAlertCount;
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
            if (prev != null && now - prev < LOIC_ALERT_COOLDOWN) continue;

            lastLoicAlert.put(key, now);
            loicAlertCount++;
            emitted++;

            final float wx = u.x, wy = u.y;
            String title = bundleGet("satellite.alert.hostileLoic.title", "敌方 LOIC 入侵");
            String content = bundleFormat("satellite.alert.hostileLoic.body",
                    "探测到 {0} 轨道离子炮 ({1}, {2})",
                    u.team.localized(), (int) (wx / 8f), (int) (wy / 8f));
            postAlert(viewerTeam, true, title, content, wx, wy, 16f);
        }
        return emitted;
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
        if (now - prev < DAMAGE_ALERT_COOLDOWN) return false;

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
        postAlert(sat.team, false, title, content, wx, wy, 12f);
        return true;
    }

    /**
     * 向 {@link MessageSystem} 投递告警消息。
     * 兼容单机、房主、专用无头服务器（{@code Tex.whiteui == null}）与无 UI 单元测试。
     */
    private static void postAlert(Team targetTeam, boolean emergency, String title, String content,
                                  float wx, float wy, float lifeSeconds) {
        if (targetTeam == null) return;
        // 裸单测环境可能未初始化 Core.settings，避免 MessageSystem.trimOverflow 空指针
        if (Core.settings == null) return;

        MessageSystem.Message msg;
        if (Tex.whiteui != null) {
            msg = emergency
                    ? MessageSystem.emergency(title, content, lifeSeconds)
                    : MessageSystem.warning(title, content, lifeSeconds);
        } else {
            // 专用无头服务器：不调用 background(Color)（避免触碰 null 的 Tex.whiteui），
            // 直接写颜色字段，MessageSync 序列化发给在线客户端后由客户端本地着底色。
            Color bg = emergency ? new Color(0.85f, 0.22f, 0.22f, 0.9f) : new Color(0.92f, 0.72f, 0.18f, 0.9f);
            msg = MessageSystem.newMessage(title, content)
                    .priority(emergency ? MessageSystem.Priority.HIGH : MessageSystem.Priority.MEDIUM)
                    .titleColor(Color.white)
                    .life(lifeSeconds);
            msg.bubbleColor = bg;
            msg.overlayColor = bg;
            if (Icon.warning != null) msg.icon(Icon.warning);
        }
        msg.team(targetTeam);
        if (!Vars.headless) {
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
