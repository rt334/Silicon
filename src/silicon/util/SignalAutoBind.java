package silicon.util;

import arc.math.Mathf;
import arc.struct.ObjectIntMap;
import arc.struct.ObjectSet;
import arc.struct.Seq;
import mindustry.Vars;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Call;
import silicon.world.blocks.defense.AsatInterceptor;
import silicon.world.blocks.satellite.SatelliteConsole;
import silicon.world.blocks.satellite.SatelliteLauncher;
import silicon.world.blocks.signal.SatelliteLocator;
import silicon.world.blocks.signal.SignalChannel;
import silicon.world.blocks.signal.SignalRelay;
import silicon.world.blocks.signal.SignalSource;
import silicon.world.meta.Signal;

/**
 * 信号自动绑定与防空阵地批量同步工具（纯逻辑与权威端配置下发）。
 * <p>
 * 放置未带蓝图配置的信号相关设施（定位器 / 反卫星拦截塔 / 卫星控制台 / 信号中继器）时，
 * 自动挑选最合理的同队存活信号编码并下发配置：
 * <ul>
 *   <li>反卫星拦截塔：优先绑定附近（80 格内，否则全图）最近的已绑定友方定位器编码，
 *       其次友方拦截塔编码，最后回退到覆盖当前位置的最强/最近存活信号源；</li>
 *   <li>卫星定位器：优先绑定附近（80 格内，否则全图）最近的已绑定友方拦截塔或定位器编码，
 *       最后回退到覆盖当前位置的最强/最近存活信号源；</li>
 *   <li>卫星控制台：优先绑定覆盖自身且恰有 1 台发射中枢配对的存活信号源（取信号最强），
 *       其次任意覆盖自身的存活信号源，最后回退到最近存活信号源；</li>
 *   <li>信号中继器：优先绑定当前位置有效入站强度（地面或卫星）高于 {@link SignalRelay#FORWARD_THRESHOLD}
 *       的最强存活信号编码（若无可达信号则保持未绑定）。</li>
 * </ul>
 * 蓝图/复制粘贴带配置（{@code placementConfig != null}）或读档时绝不覆盖既有配置。
 */
public final class SignalAutoBind {
    /** 优先就近匹配的防空协同半径（80 格 = 640 世界像素） */
    public static final float NEARBY_AA_RADIUS = 80f * 8f;

    private SignalAutoBind() {
    }

    /**
     * 权威端向建筑应用配置：先在本地应用，多人服务器再经 {@link NetSync#sendTeamConfig} 仅向同队客机同步
     * （避免 {@code Call.tileConfig(null, ...)} 向敌方泄漏本队信号编码与防空优先级）。
     */
    public static void applyConfig(Building b, Object value) {
        if (b == null || !b.isValid()) return;
        b.configured(null, value);
        if (Vars.net != null && Vars.net.server()) {
            NetSync.sendTeamConfig(b, value);
        }
    }

    /**
     * 建筑建造完成（{@code Block.placeEnded}）时的自动绑定入口。
     * 仅在权威端且未携带蓝图配置（{@code placementConfig == null}）且建筑当前未绑定信号时生效。
     */
    public static void autoBindOnPlace(Building b, Object placementConfig) {
        if (b == null || !b.isValid() || placementConfig != null) return;
        if (!SatelliteManager.isAuthority()) return;

        if (b instanceof AsatInterceptor.AsatInterceptorBuild ab) {
            if (isBlank(ab.selectedSignal)) {
                String code = pickForAsat(ab.team, ab.x, ab.y);
                if (code != null) applyConfig(ab, code);
            }
        } else if (b instanceof SatelliteLocator.SatelliteLocatorBuild lb) {
            if (isBlank(lb.selectedSignal)) {
                String code = pickForLocator(lb.team, lb.x, lb.y);
                if (code != null) applyConfig(lb, code);
            }
        } else if (b instanceof SatelliteConsole.SatelliteConsoleBuild cb) {
            if (isBlank(cb.selectedSignal)) {
                String code = pickForConsole(cb.team, cb.x, cb.y);
                if (code != null) applyConfig(cb, code);
            }
        } else if (b instanceof SignalRelay.SignalRelayBuild rb) {
            if (isBlank(rb.selectedSource)) {
                String code = pickForRelay(rb.team, rb.x, rb.y);
                if (code != null) applyConfig(rb, code);
            }
        }
    }

    /** 为反卫星拦截塔挑选自动绑定信号编码 */
    public static String pickForAsat(Team team, float x, float y) {
        if (team == null) return null;
        // 1) 优先匹配最近已绑定存活编码的友方定位器（先 80 格内，再全图）
        String locNearby = nearestBoundLocatorCode(team, x, y, NEARBY_AA_RADIUS);
        if (locNearby != null) return locNearby;
        String locAny = nearestBoundLocatorCode(team, x, y, Float.POSITIVE_INFINITY);
        if (locAny != null) return locAny;

        // 2) 其次匹配最近已绑定存活编码的友方拦截塔（先 80 格内，再全图）
        String asatNearby = nearestBoundAsatCode(team, x, y, NEARBY_AA_RADIUS);
        if (asatNearby != null) return asatNearby;
        String asatAny = nearestBoundAsatCode(team, x, y, Float.POSITIVE_INFINITY);
        if (asatAny != null) return asatAny;

        // 3) 回退：覆盖当前位置的最强存活信号源，或最近存活信号源
        return strongestOrNearestLiveSource(team, x, y);
    }

    /** 为卫星定位器挑选自动绑定信号编码 */
    public static String pickForLocator(Team team, float x, float y) {
        if (team == null) return null;
        // 1) 优先匹配 80 格内最近的已绑定友方拦截塔，其次 80 格内最近友方定位器
        String asatNearby = nearestBoundAsatCode(team, x, y, NEARBY_AA_RADIUS);
        if (asatNearby != null) return asatNearby;
        String locNearby = nearestBoundLocatorCode(team, x, y, NEARBY_AA_RADIUS);
        if (locNearby != null) return locNearby;

        // 2) 全图最近友方拦截塔或定位器
        String asatAny = nearestBoundAsatCode(team, x, y, Float.POSITIVE_INFINITY);
        if (asatAny != null) return asatAny;
        String locAny = nearestBoundLocatorCode(team, x, y, Float.POSITIVE_INFINITY);
        if (locAny != null) return locAny;

        // 3) 回退：覆盖当前位置的最强存活信号源，或最近存活信号源
        return strongestOrNearestLiveSource(team, x, y);
    }

    /** 为卫星控制台挑选自动绑定信号编码（优先覆盖自身且 1:1 配对发射中枢的信号源） */
    public static String pickForConsole(Team team, float x, float y) {
        if (team == null) return null;
        Seq<SignalSource.SignalSourceBuild> sources = SignalSource.allSources(team);
        if (sources.isEmpty()) return null;

        String bestPaired = null;
        float bestPairedEff = 0f;
        String bestCovering = null;
        float bestCoveringEff = 0f;
        String nearest = null;
        float nearestDst2 = Float.MAX_VALUE;

        for (SignalSource.SignalSourceBuild sb : sources) {
            if (sb.signal == null || isBlank(sb.signal.name)) continue;
            String code = sb.signal.name;
            float eff = SignalChannel.groundEffAt(team, code, x, y);
            if (eff > 0f) {
                Seq<SatelliteLauncher.SatelliteLauncherBuild> hubs = SatelliteManager.hubsInSignal(team, code);
                if (hubs.size == 1 && eff > bestPairedEff) {
                    bestPairedEff = eff;
                    bestPaired = code;
                }
                if (eff > bestCoveringEff) {
                    bestCoveringEff = eff;
                    bestCovering = code;
                }
            }
            float d2 = Mathf.dst2(x, y, sb.x, sb.y);
            if (d2 < nearestDst2) {
                nearestDst2 = d2;
                nearest = code;
            }
        }
        if (bestPaired != null) return bestPaired;
        if (bestCovering != null) return bestCovering;
        return nearest;
    }

    /** 为信号中继器挑选自动绑定信号编码（仅当该编码在当前位置的有效入站强度超过转发阈值） */
    public static String pickForRelay(Team team, float x, float y) {
        if (team == null) return null;
        Seq<SignalSource.SignalSourceBuild> sources = SignalSource.allSources(team);
        if (sources.isEmpty()) return null;

        String bestCode = null;
        float bestEff = SignalRelay.FORWARD_THRESHOLD;
        ObjectSet<String> seen = new ObjectSet<>();
        for (SignalSource.SignalSourceBuild sb : sources) {
            if (sb.signal == null || isBlank(sb.signal.name)) continue;
            String code = sb.signal.name;
            if (!seen.add(code)) continue;
            float gEff = SignalChannel.groundEffAt(team, code, x, y);
            float sEff = SatelliteManager.satelliteStrengthAt(team, code, x, y);
            float eff = (float) Math.sqrt((double) gEff * gEff + (double) sEff * sEff);
            if (eff > bestEff) {
                bestEff = eff;
                bestCode = code;
            }
        }
        return bestCode;
    }

    /** 控制台「防空一键同步」默认目标编码：优先控制台自身存活绑定（含 18s 应急维持期） → 现有防空网众数编码 → 首个存活信号源 */
    public static String preferredAirDefenseCode(Team team, SatelliteConsole.SatelliteConsoleBuild console) {
        if (team == null) return null;
        if (console != null && !isBlank(console.selectedSignal)
                && SignalChannel.hasUplink(team, console.selectedSignal)) {
            return console.selectedSignal;
        }
        ObjectIntMap<String> freq = new ObjectIntMap<>();
        String bestCode = null;
        int bestCount = 0;
        Seq<SatelliteLocator.SatelliteLocatorBuild> locators = SatelliteLocator.allLocators(team);
        for (int i = 0; i < locators.size; i++) {
            String code = locators.get(i).selectedSignal;
            if (isBlank(code) || !SignalChannel.hasUplink(team, code)) continue;
            int c = freq.get(code, 0) + 1;
            freq.put(code, c);
            if (c > bestCount) {
                bestCount = c;
                bestCode = code;
            }
        }
        Seq<AsatInterceptor.AsatInterceptorBuild> asats = AsatInterceptor.allInterceptors(team);
        for (int i = 0; i < asats.size; i++) {
            String code = asats.get(i).selectedSignal;
            if (isBlank(code) || !SignalChannel.hasUplink(team, code)) continue;
            int c = freq.get(code, 0) + 1;
            freq.put(code, c);
            if (c > bestCount) {
                bestCount = c;
                bestCode = code;
            }
        }
        if (bestCode != null) return bestCode;
        Seq<SignalSource.SignalSourceBuild> sources = SignalSource.allSources(team);
        for (SignalSource.SignalSourceBuild sb : sources) {
            if (sb.signal != null && !isBlank(sb.signal.name)) return sb.signal.name;
        }
        return null;
    }

    /**
     * 批量将本队定位器与反卫星拦截塔绑定到指定有效上行信号编码（权威端执行，兼容 18s 应急维持窗口）。
     *
     * @param onlyUnbound true = 仅绑定未绑定或原绑定已失效的空闲设施；false = 统一全队所有定位器与拦截塔
     * @return 实际发生变更的设施数量
     */
    public static int batchBindAirDefense(Team team, String code, boolean onlyUnbound) {
        if (team == null || !Signal.isValidCode(code) || !SignalChannel.hasUplink(team, code)) return 0;
        int changed = 0;
        Seq<SatelliteLocator.SatelliteLocatorBuild> locators = SatelliteLocator.allLocators(team);
        for (int i = 0; i < locators.size; i++) {
            SatelliteLocator.SatelliteLocatorBuild lb = locators.get(i);
            boolean hasLive = !isBlank(lb.selectedSignal) && SignalChannel.hasUplink(team, lb.selectedSignal);
            if (onlyUnbound && hasLive) continue;
            if (!code.equals(lb.selectedSignal)) {
                applyConfig(lb, code);
                changed++;
            }
        }
        Seq<AsatInterceptor.AsatInterceptorBuild> asats = AsatInterceptor.allInterceptors(team);
        for (int i = 0; i < asats.size; i++) {
            AsatInterceptor.AsatInterceptorBuild ab = asats.get(i);
            boolean hasLive = !isBlank(ab.selectedSignal) && SignalChannel.hasUplink(team, ab.selectedSignal);
            if (onlyUnbound && hasLive) continue;
            if (!code.equals(ab.selectedSignal)) {
                applyConfig(ab, code);
                changed++;
            }
        }
        return changed;
    }

    /**
     * 批量设置本队全部反卫星拦截塔的目标优先级（权威端执行）。
     *
     * @return 实际发生变更的拦截塔数量
     */
    public static int batchSetAsatPriority(Team team, int priority) {
        if (team == null) return 0;
        int prio = AsatInterceptor.clampPriority(priority);
        int changed = 0;
        Seq<AsatInterceptor.AsatInterceptorBuild> asats = AsatInterceptor.allInterceptors(team);
        for (int i = 0; i < asats.size; i++) {
            AsatInterceptor.AsatInterceptorBuild ab = asats.get(i);
            if (ab.targetPriority != prio) {
                applyConfig(ab, Integer.valueOf(prio));
                changed++;
            }
        }
        return changed;
    }

    // ————— 内部查询辅助 —————

    private static String nearestBoundLocatorCode(Team team, float x, float y, float maxRadius) {
        float limit2 = Float.isInfinite(maxRadius) ? Float.MAX_VALUE : maxRadius * maxRadius;
        String best = null;
        float bestD2 = limit2;
        Seq<SatelliteLocator.SatelliteLocatorBuild> locators = SatelliteLocator.allLocators(team);
        for (int i = 0; i < locators.size; i++) {
            SatelliteLocator.SatelliteLocatorBuild lb = locators.get(i);
            if (isBlank(lb.selectedSignal) || !SignalChannel.hasUplink(team, lb.selectedSignal)) continue;
            float d2 = Mathf.dst2(x, y, lb.x, lb.y);
            if (d2 <= bestD2) {
                bestD2 = d2;
                best = lb.selectedSignal;
            }
        }
        return best;
    }

    private static String nearestBoundAsatCode(Team team, float x, float y, float maxRadius) {
        float limit2 = Float.isInfinite(maxRadius) ? Float.MAX_VALUE : maxRadius * maxRadius;
        String best = null;
        float bestD2 = limit2;
        Seq<AsatInterceptor.AsatInterceptorBuild> asats = AsatInterceptor.allInterceptors(team);
        for (int i = 0; i < asats.size; i++) {
            AsatInterceptor.AsatInterceptorBuild ab = asats.get(i);
            if (isBlank(ab.selectedSignal) || !SignalChannel.hasUplink(team, ab.selectedSignal)) continue;
            float d2 = Mathf.dst2(x, y, ab.x, ab.y);
            if (d2 <= bestD2) {
                bestD2 = d2;
                best = ab.selectedSignal;
            }
        }
        return best;
    }

    private static String strongestOrNearestLiveSource(Team team, float x, float y) {
        Seq<SignalSource.SignalSourceBuild> sources = SignalSource.allSources(team);
        if (sources.isEmpty()) return null;
        String bestCovering = null;
        float bestEff = 0f;
        String nearest = null;
        float nearestD2 = Float.MAX_VALUE;
        for (SignalSource.SignalSourceBuild sb : sources) {
            if (sb.signal == null || isBlank(sb.signal.name)) continue;
            String code = sb.signal.name;
            float eff = SignalChannel.groundEffAt(team, code, x, y);
            if (eff > bestEff) {
                bestEff = eff;
                bestCovering = code;
            }
            float d2 = Mathf.dst2(x, y, sb.x, sb.y);
            if (d2 < nearestD2) {
                nearestD2 = d2;
                nearest = code;
            }
        }
        return bestCovering != null ? bestCovering : nearest;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isEmpty();
    }
}
