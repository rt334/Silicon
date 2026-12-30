package silicon.world.blocks.signal;

import arc.math.Mathf;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Time;
import mindustry.game.Team;
import mindustry.gen.Building;
import silicon.util.SatelliteManager;

/**
 * 信道信号统一计算（SINR 比值制）：
 * - 环境底噪/热噪声（含噪声系数）：固定底噪 N0，参与信噪比分母
 * - 同信道干扰（CCI）：最强源为目标，其余同信道源强度之和为干扰
 * - 邻信道干扰（ACI）：其他信道源强度 × ACIR 泄漏系数
 * - 同信道/全信道干扰器：干扰强度（与信号同模型衰减，0~99 标度）直接叠加；邻信道泄漏（ACIR_jam）
 * - 有效强度 = 信号功率 × 质量因子(SINR)：SINR = best / (N0 + 干扰总和)
 *   SINR ≤ 1（功率压不过噪声+干扰）→ 无信号；SINR ≥ SINR_REF → 满质量；中间平滑。
 *   干扰压的是信噪比（比值），不是从幅度扣功率——强信号天然抗弱干扰。
 */
public class SignalChannel {
    /** 底噪（强度域 0~99，含噪声系数；SINR 分母的固定项）——保持与原 15 标度相同的相对高度（MAX/30） */
    public static final float NOISE_FLOOR = 3.3f;
    /** SINR 参考阈值：SINR ≥ 此值（≈5.4dB）满质量——校准使 GEO 单星 3.48 / LEO 单星 7.92，
     *  与旧线性制的激活阈值（>0.5）与边缘绑定行为对齐 */
    public static final float SINR_REF = 3.5f;

    /** SINR → 质量因子：sinr ≤ 1 → 0（无信号）；sinr ≥ {@link #SINR_REF} → 1（满质量）；中间线性平滑。
     *  有效强度 = 信号功率 × 质量因子；eff > 0 ⟺ 信号功率 > 底噪+干扰（物理可检测的唯一定义） */
    public static float sinrQuality(float signal, float interference) {
        if (signal <= 0f) return 0f;
        float sinr = signal / Math.max(interference, 1e-4f);
        float q = (sinr - 1f) / (SINR_REF - 1f);
        return Math.max(0f, Math.min(1f, q));
    }

    /** 邻信道泄漏系数 ACIR：Δch=0 → 1（本信道），1 → 0.25，2 → 0.08，≥3 → 0（忽略） */
    public static float acir(int dch) {
        int d = Math.abs(dch);
        if (d == 0) return 1f;
        if (d == 1) return 0.25f;
        if (d == 2) return 0.08f;
        return 0f;
    }

    /** 干扰器邻信道泄漏系数（比发射器略大）：Δch=1 → 0.4，2 → 0.12，≥3 → 0 */
    public static float acirJam(int dch) {
        int d = Math.abs(dch);
        if (d == 0) return 1f;
        if (d == 1) return 0.4f;
        if (d == 2) return 0.12f;
        return 0f;
    }

    /**
     * (wx,wy) 处是否处于指定信号 name 的"信号范围"内。
     * 同一编码视为同一信号：在轨卫星的星下点覆盖圆（未被同信道干扰完全压制）、
     * 信号源自身覆盖、同编码激活中继器的级联延伸，三者广播的有效范围取并集。
     * 供卫星控制台 ↔ 卫星发射中枢绑定判定（控制台与中枢必须同处该信号范围内）。
     * 卫星层有上行门控（{@link #hasLiveSource}）：该编码的地面源全部消失后，
     * 在轨卫星停止广播该编码——删源即断链，重放同编码源即恢复。
     */
    public static boolean inSignalRange(Team team, String name, float wx, float wy) {
        if (name == null || name.isEmpty()) return false;
        // 在轨卫星：编码匹配的卫星，其星下点覆盖圆含该点且有效强度 > 0（同信道干扰可打断卫星绑定）。
        // 上行门控（含 18s 通信星应急维持期）：地面源全灭时若仍有通信星在轨，先维持 18 秒再静默
        if (hasUplink(team, name)) {
            for (SatelliteManager.SatelliteRecord r : SatelliteManager.satellites(team)) {
                if (r.code != null && name.equals(r.code) && SatelliteManager.satelliteEffAt(r, wx, wy) > 0f) {
                    return true;
                }
            }
        }
        return inGroundSignalRange(team, name, wx, wy);
    }

    /**
     * 仅地面覆盖（信号源 + 激活中继器），卫星覆盖不参与——**按 SINR 判定**：
     * 该编码在 (wx,wy) 处的有效强度 > 0（功率压得过底噪 + 干扰）才算"在范围内"。
     * 供卫星发射的 1:1 配对计数（hubsInSignal/consolesInSignal）与卫星控制台绑定使用：
     * 卫星覆盖只解锁"远方指派"，配对仍约束地面基建布局——否则全图覆盖会把所有中枢算进同一
     * "范围"，多中枢队伍永远 MULTI_HUB，发射能力被自己的卫星锁死。
     */
    public static boolean inGroundSignalRange(Team team, String name, float wx, float wy) {
        return groundEffAt(team, name, wx, wy) > 0f;
    }

    /** 地面有效强度探测缓冲（与覆盖绘制的静态缓冲分开，避免互相覆盖） */
    private static final float[] probeEff = new float[SignalJammer.CHANNEL_MAX + 1];
    private static final Building[] probeSrc = new Building[SignalJammer.CHANNEL_MAX + 1];

    /**
     * 指定编码**地面层**（信号源 + 已激活且绑定同编码的中继器）在 (wx,wy) 处的有效强度（SINR 比值制）：
     * 与 {@link #effectiveAll} 的按编码视图同一算法（信号 = 该编码最强的一路地面发射机，干扰 = 其余全部
     * 身份功率和 + 邻信道泄漏 + 干扰器），取各信道最大者。
     * <ul>
     *   <li>编码无存活地面源 → 0（与卫星上行门控同源：源全灭则该编码的地面链路不成立）；</li>
     *   <li>被禁用/断电的信号源功率为 0（{@link SignalSource.SignalSourceBuild#strengthAt}），
     *       已激活的中继器本身也是发射机 → 级联自然成立，不需要几何距离特判；</li>
     *   <li>中继器激活判定、卫星控制台绑定/配对、覆盖与频谱显示共用本方法或同一算法——
     *       所以"看得见的强度"就是"能否转发的强度"。</li>
     * </ul>
     */
    public static float groundEffAt(Team team, String code, float wx, float wy) {
        return groundEffAt(team, code, wx, wy, null);
    }

    /** 同 {@link #groundEffAt(Team, String, float, float)}，支持排除指定建筑（中继器测自身入站强度时避免自激） */
    public static float groundEffAt(Team team, String code, float wx, float wy, Building exclude) {
        if (code == null || code.isEmpty() || team == null) return 0f;
        if (!hasUplink(team, code)) return 0f;
        // 廉价前置：该编码是否有任何地面发射机覆盖到本点（只做距离衰减，不算干扰）。
        // 没有 → 信号必为 0：远处空闲的中继器每 tick 调用时不必跑完整批算
        boolean inRange = false;
        for (SignalSource.SignalSourceBuild sb : SignalSource.allSources(team)) {
            if (sb == exclude) continue;
            if (sb.signal != null && code.equals(sb.signal.name) && sb.strengthAt(wx, wy) > 0f) {
                inRange = true;
                break;
            }
        }
        if (!inRange) {
            for (SignalRelay.SignalRelayBuild rb : SignalRelay.allRelays(team)) {
                if (rb == exclude) continue;
                boolean ok = relayAllowed(rb);
                if (ok && code.equals(rb.selectedSource) && rb.strengthAt(wx, wy) > 0f) {
                    inRange = true;
                    break;
                }
            }
        }
        if (!inRange) return 0f;
        effectiveAll(team, wx, wy, probeEff, probeSrc, null, null, code, exclude);
        float best = 0f;
        for (int ch = 1; ch <= SignalJammer.CHANNEL_MAX; ch++) {
            if (probeEff[ch] > best) best = probeEff[ch];
        }
        return best;
    }

    // —— 中继器有根传播缓存（防止自激锁死与双中继互馈环路） ——
    private static boolean filterRelaysBySet = false;
    private static arc.struct.ObjectSet<Building> allowedRelays = null;
    private static final ObjectMap<Team, arc.struct.ObjectSet<Building>> rootedRelayCache = new ObjectMap<>();
    private static final ObjectMap<Team, Long> rootedCacheTick = new ObjectMap<>();
    private static final ObjectMap<Team, Integer> rootedCacheRev = new ObjectMap<>();
    private static final arc.struct.ObjectSet<Building> relaxWork = new arc.struct.ObjectSet<>();
    private static final arc.struct.ObjectSet<Building> relaxTmp = new arc.struct.ObjectSet<>();

    private static boolean relayAllowed(SignalRelay.SignalRelayBuild rb) {
        if (filterRelaysBySet) return allowedRelays != null && allowedRelays.contains(rb);
        return rb.active;
    }

    /** 判定中继器是否从根发射机（供电信号源或在轨卫星）有根可达且入站信号大于转发阈值（每队每 tick/拓扑版本缓存一次） */
    public static boolean isRelayRooted(SignalRelay.SignalRelayBuild rb) {
        if (rb == null || !rb.isValid() || !rb.enabled || rb.power == null || rb.power.status <= 0.001f) return false;
        if (rb.selectedSource == null || rb.selectedSource.isEmpty()) return false;
        Team team = rb.team;
        if (team == null) return false;
        arc.struct.ObjectSet<Building> rooted = ensureRootedRelays(team);
        return rooted.contains(rb);
    }

    private static arc.struct.ObjectSet<Building> ensureRootedRelays(Team team) {
        long tickKey = Float.floatToRawIntBits(Time.time);
        int rev = topologyRevision();
        arc.struct.ObjectSet<Building> cached = rootedRelayCache.get(team);
        Long prevTick = rootedCacheTick.get(team);
        Integer prevRev = rootedCacheRev.get(team);
        if (cached != null && prevTick != null && prevTick == tickKey && prevRev != null && prevRev == rev) {
            return cached;
        }
        if (cached == null) {
            cached = new arc.struct.ObjectSet<>();
            rootedRelayCache.put(team, cached);
        }
        cached.clear();
        Seq<SignalRelay.SignalRelayBuild> relays = SignalRelay.allRelays(team);
        if (relays.size == 0) {
            rootedCacheTick.put(team, tickKey);
            rootedCacheRev.put(team, rev);
            return cached;
        }
        relaxWork.clear();
        // 迭代松弛：第 0 轮仅以信号源 + 卫星为发射体；每轮把所有入站 SINR > 阈值的未激活中继加入下一轮
        boolean prevFilter = filterRelaysBySet;
        arc.struct.ObjectSet<Building> prevAllowed = allowedRelays;
        filterRelaysBySet = true;
        allowedRelays = relaxWork;
        try {
            int maxIters = relays.size + 1;
            for (int iter = 0; iter < maxIters; iter++) {
                relaxTmp.clear();
                for (int i = 0; i < relays.size; i++) {
                    SignalRelay.SignalRelayBuild r = relays.get(i);
                    if (relaxWork.contains(r)) continue;
                    if (!r.enabled || r.power == null || r.power.status <= 0.001f) continue;
                    String code = r.selectedSource;
                    if (code == null || code.isEmpty()) continue;
                    float g = groundEffAt(team, code, r.x, r.y, r);
                    float s = SatelliteManager.satelliteStrengthAt(team, code, r.x, r.y);
                    float combined = (float) Math.sqrt((double) g * g + (double) s * s);
                    if (combined > SignalRelay.FORWARD_THRESHOLD) {
                        relaxTmp.add(r);
                    }
                }
                if (relaxTmp.isEmpty()) break;
                for (Building b : relaxTmp) {
                    relaxWork.add(b);
                }
            }
        } finally {
            filterRelaysBySet = prevFilter;
            allowedRelays = prevAllowed;
        }
        cached.addAll(relaxWork);
        relaxWork.clear();
        relaxTmp.clear();
        rootedCacheTick.put(team, tickKey);
        rootedCacheRev.put(team, rev);
        return cached;
    }

    // —— 卫星上行门控 & 18 秒通信星应急维持窗口（Phase 2B） ——

    /** 最后一个地面信号源被摧毁后，若有存活通信星在轨时的应急上行维持时长（tick；18 秒） */
    public static final float UPLINK_GRACE_TICKS = 18f * 60f;

    /** (team, code) → 是否存在存活地面源；SignalSource.markDirty 时整体失效（增删/世界加载/编码下发） */
    private static final ObjectMap<Team, ObjectMap<String, Boolean>> liveSrcCache = new ObjectMap<>();
    /** (team, code) → 曾观测到存活地面源（仅失源瞬间触发 18s 应急窗口，避免从未建过源的编码凭空进入维持期） */
    private static final ObjectMap<Team, ObjectMap<String, Boolean>> hadSourceSeen = new ObjectMap<>();
    /** (team, code) → 应急维持截止时刻（Time.time；过期或通信星全灭后自动摘除） */
    private static final ObjectMap<Team, ObjectMap<String, Float>> uplinkGraceUntil = new ObjectMap<>();

    /** 失效上行门控缓存（信号源增删、世界加载、编码经 tileConfig 下发时调用） */
    public static void invalidateLiveSources() {
        liveSrcCache.clear();
    }

    /** 世界卸载/换图/单测重置时清空应急维持窗口表 */
    public static void clearGrace() {
        hadSourceSeen.clear();
        uplinkGraceUntil.clear();
        liveSrcCache.clear();
        rootedRelayCache.clear();
        rootedCacheTick.clear();
        rootedCacheRev.clear();
    }

    /** 显式记录某编码存在过活源（供单测或刚发射入轨时标记） */
    public static void markSourceSeen(Team team, String code) {
        if (team == null || code == null || code.isEmpty()) return;
        ObjectMap<String, Boolean> seen = hadSourceSeen.get(team);
        if (seen == null) {
            seen = new ObjectMap<>();
            hadSourceSeen.put(team, seen);
        }
        seen.put(code, Boolean.TRUE);
        ObjectMap<String, Float> g = uplinkGraceUntil.get(team);
        if (g != null) g.remove(code);
    }

    /** 地面信号源失联/被拆/换队/改名时调用：若该编码已无其他活源且仍有通信星在轨，立即锁定 18 秒应急维持截止时刻 */
    public static void onSourceLost(Team team, String oldCode) {
        onSourceLost(team, oldCode, Time.time);
    }

    /** 可传入显式时间戳的重载 */
    public static void onSourceLost(Team team, String oldCode, float now) {
        if (team == null || oldCode == null || oldCode.isEmpty()) return;
        invalidateLiveSources();
        if (hasLiveSource(team, oldCode)) return;
        ObjectMap<String, Boolean> seen = hadSourceSeen.get(team);
        if (seen == null || !Boolean.TRUE.equals(seen.get(oldCode))) return;
        if (!SatelliteManager.hasLiveCommSat(team, oldCode)) {
            ObjectMap<String, Float> g = uplinkGraceUntil.get(team);
            if (g != null) g.remove(oldCode);
            return;
        }
        ObjectMap<String, Float> gMap = uplinkGraceUntil.get(team);
        if (gMap == null) {
            gMap = new ObjectMap<>();
            uplinkGraceUntil.put(team, gMap);
        }
        if (gMap.get(oldCode) == null) {
            gMap.put(oldCode, now + UPLINK_GRACE_TICKS);
            silicon.util.SatelliteAlerts.onUplinkGraceStarted(team, oldCode, now);
        }
    }

    /**
     * 指定编码当前是否存在本队存活的地面信号源（删除最后一个该编码源 → false）。
     */
    public static boolean hasLiveSource(Team team, String code) {
        if (team == null || code == null || code.isEmpty()) return false;
        ObjectMap<String, Boolean> m = liveSrcCache.get(team);
        if (m == null) {
            m = new ObjectMap<>();
            liveSrcCache.put(team, m);
        }
        Boolean v = m.get(code);
        if (v != null) {
            if (v) markSourceSeen(team, code);
            return v;
        }
        boolean found = false;
        for (SignalSource.SignalSourceBuild sb : SignalSource.allSources(team)) {
            if (sb.signal != null && code.equals(sb.signal.name)) {
                found = true;
                break;
            }
        }
        m.put(code, found);
        if (found) markSourceSeen(team, code);
        return found;
    }

    /**
     * 指定编码当前上行链路是否可用：存在存活地面信号源，或虽失源但仍有存活通信星（TYPE_SIGNAL）
     * 且处于 18 秒应急维持窗口内。
     */
    public static boolean hasUplink(Team team, String code) {
        return hasUplink(team, code, Time.time);
    }

    /** 可传入显式时间戳的重载（便于无头单测精确验证 18 秒窗口边界） */
    public static boolean hasUplink(Team team, String code, float now) {
        if (team == null || code == null || code.isEmpty()) return false;
        if (hasLiveSource(team, code)) return true;
        boolean hasComm = SatelliteManager.hasLiveCommSat(team, code);
        ObjectMap<String, Float> gMap = uplinkGraceUntil.get(team);
        Float until = gMap == null ? null : gMap.get(code);
        if (until != null) {
            if (hasComm && now <= until && now >= until - UPLINK_GRACE_TICKS - 60f) {
                return true;
            }
            gMap.remove(code);
            ObjectMap<String, Boolean> seen = hadSourceSeen.get(team);
            if (seen != null) seen.remove(code);
            return false;
        }
        ObjectMap<String, Boolean> seen = hadSourceSeen.get(team);
        if (seen != null && Boolean.TRUE.equals(seen.get(code)) && hasComm) {
            if (gMap == null) {
                gMap = new ObjectMap<>();
                uplinkGraceUntil.put(team, gMap);
            }
            gMap.put(code, now + UPLINK_GRACE_TICKS);
            silicon.util.SatelliteAlerts.onUplinkGraceStarted(team, code, now);
            return true;
        }
        return false;
    }

    /** 指定编码当前应急维持剩余秒数（未处于应急窗口或已有地面活源时返回 0） */
    public static float graceRemainingSec(Team team, String code) {
        return graceRemainingSec(team, code, Time.time);
    }

    /** 可传入显式时间戳的重载（供 UI 与单测共用） */
    public static float graceRemainingSec(Team team, String code, float now) {
        if (team == null || code == null || code.isEmpty()) return 0f;
        if (hasLiveSource(team, code)) return 0f;
        if (!hasUplink(team, code, now)) return 0f;
        ObjectMap<String, Float> gMap = uplinkGraceUntil.get(team);
        Float until = gMap == null ? null : gMap.get(code);
        if (until == null) return 0f;
        return Math.max(0f, (until - now) / 60f);
    }

    /** 解析指定编码当前所属的主信道（1~5，优先取发射中的地面源，其次取存活地面源，应急期回退该编码在轨卫星信道） */
    public static int channelForCode(Team team, String code) {
        if (team == null || code == null || code.isEmpty()) return -1;
        int fallback = -1;
        for (SignalSource.SignalSourceBuild sb : SignalSource.allSources(team)) {
            if (sb.signal != null && code.equals(sb.signal.name)) {
                if (sb.emitting()) return sb.channel;
                if (fallback < 0) fallback = sb.channel;
            }
        }
        if (fallback >= 1) return fallback;
        for (SatelliteManager.SatelliteRecord r : SatelliteManager.satellites(team)) {
            if (code.equals(r.code) && r.channel >= 1 && r.channel <= SignalJammer.CHANNEL_MAX) {
                return r.channel;
            }
        }
        return -1;
    }

    private static final float[] codeProbeEff = new float[SignalJammer.CHANNEL_MAX + 1];
    private static final Building[] codeProbeSrc = new Building[SignalJammer.CHANNEL_MAX + 1];
    private static final String[] codeProbeCode = new String[SignalJammer.CHANNEL_MAX + 1];

    /**
     * 查询指定编码在 (wx, wy) 处的有效可用强度（地面+卫星合成），并输出该编码主信道是否受到本地干扰压制。
     * 供定位器降距/致盲与反卫星拦截塔绑定信道质量评估共用，避免跨信道白嫖。
     */
    public static float codeUsableAt(Team team, String code, float wx, float wy, float[] outJam) {
        if (team == null || code == null || code.isEmpty()) {
            if (outJam != null && outJam.length > 0) outJam[0] = 0f;
            return 0f;
        }
        usableAll(team, wx, wy, codeProbeEff, codeProbeSrc, null, codeProbeCode, code);
        int bestCh = -1;
        float best = 0f;
        int jammedCh = -1;
        for (int c = 1; c <= SignalJammer.CHANNEL_MAX; c++) {
            if (codeProbeEff[c] > best) {
                best = codeProbeEff[c];
                bestCh = c;
            }
            if (jammedCh < 0 && lastUsableJammedCh[c]) {
                jammedCh = c;
            }
        }
        if (outJam != null && outJam.length > 0) {
            int reportCh = bestCh >= 1 ? bestCh : (jammedCh >= 1 ? jammedCh : channelForCode(team, code));
            outJam[0] = (reportCh >= 1 && reportCh <= SignalJammer.CHANNEL_MAX) ? jamA[reportCh] : 0f;
        }
        return best;
    }

    // —— 每信道批量计算（覆盖绘制用）：静态缓冲，一次遍历全部源按信道分摊 ——
    private static final float[] bestA = new float[SignalJammer.CHANNEL_MAX + 1];
    private static final Building[] bestSrcA = new Building[SignalJammer.CHANNEL_MAX + 1];
    private static final String[] bestIdA = new String[SignalJammer.CHANNEL_MAX + 1];
    /** 每信道最强身份对应的编码（"S"+编码 身份的第一个字符是 'S'；未绑定中继的 "R<pos>" 身份为 null） */
    private static final String[] bestCodeA = new String[SignalJammer.CHANNEL_MAX + 1];
    private static final float[] otherA = new float[SignalJammer.CHANNEL_MAX + 1];
    // 全局视图同码多源聚合表（每信道最多 32 个独立身份，避免 S_A → S_B → R_A 遍历顺序产生虚假自干扰）
    private static final int ID_CAP = 32;
    private static final float[] totalA = new float[SignalJammer.CHANNEL_MAX + 1];
    private static final int[] idCountA = new int[SignalJammer.CHANNEL_MAX + 1];
    private static final String[][] idKeysA = new String[SignalJammer.CHANNEL_MAX + 1][ID_CAP];
    private static final float[][] idMaxA = new float[SignalJammer.CHANNEL_MAX + 1][ID_CAP];
    private static final float[][] idSumA = new float[SignalJammer.CHANNEL_MAX + 1][ID_CAP];
    private static final Building[][] idSrcA = new Building[SignalJammer.CHANNEL_MAX + 1][ID_CAP];
    private static final float[] aciA = new float[SignalJammer.CHANNEL_MAX + 1];
    private static final float[] jamA = new float[SignalJammer.CHANNEL_MAX + 1];
    /** 指定编码视图：该编码在本信道的最强功率 / 其余全部身份的功率和 / 该编码最强那一台的建筑 */
    private static final float[] viewA = new float[SignalJammer.CHANNEL_MAX + 1];
    private static final float[] viewOtherA = new float[SignalJammer.CHANNEL_MAX + 1];
    private static final Building[] viewSrcA = new Building[SignalJammer.CHANNEL_MAX + 1];
    /** 本次 effectiveAll 中各信道是否"本队地面信号原本可达，但被干扰器压制到 ≤ 0"（零战争迷雾泄露） */
    private static final boolean[] groundJammedCh = new boolean[SignalJammer.CHANNEL_MAX + 1];
    /** 最近一次 usableAll 中各信道是否属于"受干扰盲区"（支持按单信道过滤查询） */
    private static final boolean[] lastUsableJammedCh = new boolean[SignalJammer.CHANNEL_MAX + 1];
    /** 最近一次 usableAll 中各信道的地面/卫星分量（供 H 键光标探针直接读取，零重复计算） */
    private static final float[] lastGroundEffCh = new float[SignalJammer.CHANNEL_MAX + 1];
    private static final float[] lastSatEffCh = new float[SignalJammer.CHANNEL_MAX + 1];
    /** 最近一次 usableAll 调用点位是否属于"本队信号被干扰压制致盲"的盲区（所有信道均无可用信号且至少一路因干扰归零） */
    private static boolean lastUsableJammed = false;

    /** 信号网拓扑版本号（源/中继/干扰器增删、信道/绑定变更时自增，供覆盖热力图即时刷新） */
    private static int topologyRev = 1;

    public static int topologyRevision() {
        return topologyRev;
    }

    public static void bumpRevision() {
        topologyRev++;
    }

    /** H 键覆盖视口预裁剪列表（一帧预筛一次，避免每格遍历全图建筑） */
    private static boolean overlayBoundsActive = false;
    private static Team overlayBoundsTeam = null;
    private static final Seq<SignalSource.SignalSourceBuild> overlaySources = new Seq<>();
    private static final Seq<SignalRelay.SignalRelayBuild> overlayRelays = new Seq<>();
    private static final Seq<SignalJammer.SignalJammerBuild> overlayJammers = new Seq<>();

    /** 启用视口预裁剪：仅保留 15 格半径与 [minWx..maxWx, minWy..maxWy] 相交的本队源/中继与全局干扰器 */
    public static void setOverlayBounds(Team team, float minWx, float minWy, float maxWx, float maxWy) {
        float r = SignalSource.RADIUS * 8f;
        float x0 = minWx - r, y0 = minWy - r, x1 = maxWx + r, y1 = maxWy + r;
        overlaySources.clear();
        for (SignalSource.SignalSourceBuild sb : SignalSource.allSources(team)) {
            if (sb.x >= x0 && sb.x <= x1 && sb.y >= y0 && sb.y <= y1) overlaySources.add(sb);
        }
        overlayRelays.clear();
        for (SignalRelay.SignalRelayBuild rb : SignalRelay.allRelays(team)) {
            if (rb.active && rb.x >= x0 && rb.x <= x1 && rb.y >= y0 && rb.y <= y1) overlayRelays.add(rb);
        }
        overlayJammers.clear();
        for (SignalJammer.SignalJammerBuild jb : SignalJammer.allJammers()) {
            if (jb.jamming() && jb.x >= x0 && jb.x <= x1 && jb.y >= y0 && jb.y <= y1) overlayJammers.add(jb);
        }
        overlayBoundsTeam = team;
        overlayBoundsActive = true;
    }

    /** 关闭视口预裁剪（必须在绘制 finally 中调用，确保不影响非覆盖查询） */
    public static void clearOverlayBounds() {
        overlayBoundsActive = false;
        overlayBoundsTeam = null;
        overlaySources.clear();
        overlayRelays.clear();
        overlayJammers.clear();
    }

    /** 返回最近一次 {@link #usableAll} 采样点是否因干扰器压制而失去原本可达的本队信号 */
    public static boolean lastUsableJammed() {
        return lastUsableJammed;
    }

    /** 按信道过滤查询最近一次 {@link #usableAll} 是否处于受干扰盲区（filterChannel=0 表示全部信道） */
    public static boolean lastUsableJammed(int filterChannel) {
        if (filterChannel >= 1 && filterChannel <= SignalJammer.CHANNEL_MAX) {
            return lastUsableJammedCh[filterChannel];
        }
        return lastUsableJammed;
    }

    /** 返回最近一次 {@link #usableAll} 指定信道的地面有效强度分量 */
    public static float lastGroundEff(int ch) {
        return (ch >= 1 && ch <= SignalJammer.CHANNEL_MAX) ? lastGroundEffCh[ch] : 0f;
    }

    /** 返回最近一次 {@link #usableAll} 指定信道的卫星有效强度分量 */
    public static float lastSatEff(int ch) {
        return (ch >= 1 && ch <= SignalJammer.CHANNEL_MAX) ? lastSatEffCh[ch] : 0f;
    }

    /**
     * 单台干扰器按「同信道 + 邻信道泄漏（ACIR_jam）」累加进 out[1..CHANNEL_MAX]。
     * 卫星层与地面层共用本方法，避免两层各写一份导致口径分叉（曾出现地面求和/卫星取最大的不一致）。
     */
    private static void addJammer(int jamChannel, float j, float[] out) {
        if (jamChannel == SignalJammer.ALL) {
            for (int ch = 1; ch <= SignalJammer.CHANNEL_MAX; ch++) out[ch] += j;
            return;
        }
        int c = jamChannel;
        out[c] += j;
        if (c > 1) out[c - 1] += j * acirJam(1);
        if (c < SignalJammer.CHANNEL_MAX) out[c + 1] += j * acirJam(1);
        if (c > 2) out[c - 2] += j * acirJam(2);
        if (c < SignalJammer.CHANNEL_MAX - 1) out[c + 2] += j * acirJam(2);
    }

    /** 单信道干扰查询的静态缓冲（同一时刻只被 {@link #jammerAt} 使用，不与 effectiveAll 的批量缓冲冲突） */
    private static final float[] jamTmp = new float[SignalJammer.CHANNEL_MAX + 1];

    /**
     * 指定信道在 (wx,wy) 处的干扰总和（干扰器功率求和 + 邻信道泄漏；含全信道干扰器、不分队伍）。
     * <b>与 {@link #effectiveAll} 的 jamA 同一算法</b>——卫星层（{@link silicon.util.SatelliteManager#satelliteEffAt}）
     * 走本方法，地面层走批量版，两层口径必须一致：多台干扰器叠加压制，而不是只取最强一台。
     */
    public static float jammerAt(int channel, float wx, float wy) {
        if (channel < 1 || channel > SignalJammer.CHANNEL_MAX) return 0f;
        for (int ch = 1; ch <= SignalJammer.CHANNEL_MAX; ch++) jamTmp[ch] = 0f;
        for (SignalJammer.SignalJammerBuild jb : SignalJammer.allJammers()) {
            if (!jb.jamming()) continue; // 关闭或断电不发射干扰
            float j = SignalSource.strengthAt(jb.x, jb.y, wx, wy) * SignalJammer.strengthMultiplier(jb.jamChannel);
            if (j <= 0f) continue;
            addJammer(jb.jamChannel, j, jamTmp);
        }
        return jamTmp[channel];
    }

    /** 推荐最干净信道计算用静态缓冲（不与 effectiveAll 缓冲冲突） */
    private static final float[] cleanNoise = new float[SignalJammer.CHANNEL_MAX + 1];

    /**
     * 计算 (wx, wy) 处外部干扰（异编码同信道 CCI + 邻信道泄漏 ACI + 干扰器）最低的信道（1~5）。
     * 若传入 {@code ignoreSelf}（如信号源自身），会排除其自身发射及同编码信号源造成的 CCI，
     * 精确反映“将该源切到某信道后将面对多少外部干扰”。同分时优先保留原信道或更小编号。
     */
    public static int cleanestChannel(Team team, float wx, float wy, Building ignoreSelf) {
        for (int ch = 1; ch <= SignalJammer.CHANNEL_MAX; ch++) cleanNoise[ch] = 0f;
        String ignoreCode = null;
        int preferCh = 1;
        if (ignoreSelf instanceof SignalSource.SignalSourceBuild sb) {
            if (sb.signal != null) ignoreCode = sb.signal.name;
            if (sb.channel >= 1 && sb.channel <= SignalJammer.CHANNEL_MAX) preferCh = sb.channel;
        }
        if (team != null) {
            for (SignalSource.SignalSourceBuild sb : SignalSource.allSources(team)) {
                if (sb == ignoreSelf) continue;
                float s = sb.strengthAt(wx, wy);
                if (s <= 0f) continue;
                boolean sameCode = ignoreCode != null && sb.signal != null && ignoreCode.equals(sb.signal.name);
                addExternalNoise(sb.channel, s, sameCode, cleanNoise);
            }
            for (SignalRelay.SignalRelayBuild rb : SignalRelay.allRelays(team)) {
                if (rb == ignoreSelf || !rb.active) continue;
                float s = rb.strengthAt(wx, wy);
                if (s <= 0f) continue;
                boolean sameCode = ignoreCode != null && ignoreCode.equals(rb.selectedSource);
                addExternalNoise(rb.signalChannel(), s, sameCode, cleanNoise);
            }
        }
        for (SignalJammer.SignalJammerBuild jb : SignalJammer.allJammers()) {
            if (jb == ignoreSelf || !jb.jamming()) continue;
            float j = SignalSource.strengthAt(jb.x, jb.y, wx, wy) * SignalJammer.strengthMultiplier(jb.jamChannel);
            if (j <= 0f) continue;
            addJammer(jb.jamChannel, j, cleanNoise);
        }
        int bestCh = preferCh;
        float bestNoise = cleanNoise[preferCh];
        for (int ch = 1; ch <= SignalJammer.CHANNEL_MAX; ch++) {
            if (cleanNoise[ch] + 1e-4f < bestNoise) {
                bestNoise = cleanNoise[ch];
                bestCh = ch;
            }
        }
        return bestCh;
    }

    /** 返回最近一次 {@link #cleanestChannel} 计算出的指定信道外部干扰值（不含底噪与被忽略源自身）。 */
    public static float lastCleanNoise(int ch) {
        return (ch >= 1 && ch <= SignalJammer.CHANNEL_MAX) ? cleanNoise[ch] : 0f;
    }

    private static void addExternalNoise(int ch, float s, boolean sameCode, float[] out) {
        if (ch < 1 || ch > SignalJammer.CHANNEL_MAX) return;
        if (!sameCode) out[ch] += s;
        if (ch > 1) out[ch - 1] += s * acir(1);
        if (ch < SignalJammer.CHANNEL_MAX) out[ch + 1] += s * acir(1);
        if (ch > 2) out[ch - 2] += s * acir(2);
        if (ch < SignalJammer.CHANNEL_MAX - 1) out[ch + 2] += s * acir(2);
    }

    /** 身份串 → 编码：源/中继的身份是 "S"+编码；"R<pos>"（未绑定中继）等无编码身份返回 null */
    static String codeOfId(String id) {
        return (id != null && id.length() > 1 && id.charAt(0) == 'S') ? id.substring(1) : null;
    }

    /** 将某源信号按信道分摊：本信道按身份计入 best/other，邻信道计入 ACI；
     *  viewId 非 null 时额外统计「该编码自身功率 / 其余身份功率和」（覆盖与频谱的按编码视图用） */
    private static void addSource(int ch, float s, String id, Building src, String viewId) {
        if (ch < 1 || ch > SignalJammer.CHANNEL_MAX) return;
        if (ch > 1) aciA[ch - 1] += s * acir(1);
        if (ch < SignalJammer.CHANNEL_MAX) aciA[ch + 1] += s * acir(1);
        if (ch > 2) aciA[ch - 2] += s * acir(2);
        if (ch < SignalJammer.CHANNEL_MAX - 1) aciA[ch + 2] += s * acir(2);
        // 全局视图：按身份聚合 max 与 sum（遍历结束后再用 totalA - sum(winner) 精确得到 CCI，消除虚假自干扰）
        totalA[ch] += s;
        if (viewId == null) {
            int n = idCountA[ch];
            int found = -1;
            for (int k = 0; k < n; k++) {
                if (id.equals(idKeysA[ch][k])) {
                    found = k;
                    break;
                }
            }
            if (found >= 0) {
                idSumA[ch][found] += s;
                if (s > idMaxA[ch][found]) {
                    idMaxA[ch][found] = s;
                    idSrcA[ch][found] = src;
                }
            } else if (n < ID_CAP) {
                idKeysA[ch][n] = id;
                idMaxA[ch][n] = s;
                idSumA[ch][n] = s;
                idSrcA[ch][n] = src;
                idCountA[ch] = n + 1;
            } else {
                // 超出槽位上限的极罕见场景回退到旧的单趟语义
                if (s > bestA[ch]) {
                    otherA[ch] += bestA[ch];
                    bestA[ch] = s;
                    bestIdA[ch] = id;
                    bestSrcA[ch] = src;
                    bestCodeA[ch] = codeOfId(id);
                } else {
                    otherA[ch] += s;
                }
            }
        }
        // 指定编码视图：本编码取最强（同码多台视为同一路信号），其余身份（含当前最强那一路）
        // 全部计入该编码面对的 CCI——这样显示出的强度就是该编码在该点真实可用的强度
        if (viewId != null) {
            if (id.equals(viewId)) {
                if (s > viewA[ch]) {
                    viewA[ch] = s;
                    viewSrcA[ch] = src;
                }
            } else {
                viewOtherA[ch] += s;
            }
        }
    }

    /**
     * 批量计算位置 (wx,wy) 所有信道（1~5）的有效信号强度。
     * 一次遍历全部信号源/中继器/干扰器，按信道分摊（含底噪/CCI/ACI/干扰器），
     * 结果写入 effOut[1..5] 与 srcOut[1..5]（最强同信道源，用于颜色）。
     * 比逐信道调用 effective 快约 5 倍（覆盖绘制用）。
     */
    public static void effectiveAll(Team team, float wx, float wy, float[] effOut, Building[] srcOut) {
        effectiveAll(team, wx, wy, effOut, srcOut, null, null, null);
    }

    /**
     * 同上，额外把每信道"底噪+干扰总和"（SINR 分母 I）写入 intOut[1..5]——
     * 频谱面板用它区分"本点干扰功率"与"可用有效强度"；传 null 等价于无干扰输出。
     */
    public static void effectiveAll(Team team, float wx, float wy, float[] effOut, Building[] srcOut, float[] intOut) {
        effectiveAll(team, wx, wy, effOut, srcOut, intOut, null, null);
    }

    /**
     * 单点 5 信道的**最终可用度**（显示端唯一实现）：地面 SINR 有效强度 ⊕ 卫星层非相干功率合成。
     * H 覆盖、频谱面板（信号源/中继器/检测器）都调用它，所以 H 上显示的数字**必然**等于频谱里最高的那一行，
     * 不会出现"覆盖说 8、检测器说 12"这种两处各写一套算法导致的分叉。
     *
     * <p>卫星层口径（与判定端一致，细节见 {@code SatelliteManager}）：
     * <ul>
     *   <li>{@code scopeCode} 非 null（源/中继/控制台面板、鼠标悬停查看某个编码）→ 只叠该编码的卫星；</li>
     *   <li>{@code scopeCode} 为 null（检测器/自动）→ 逐信道跟随该信道地面最强编码；该信道没有地面信号时
     *       取该信道最强卫星编码（仍是单一编码；未绑定卫星给出 null 编码 → 调用方走蓝色渐变）。</li>
     * </ul>
     * 每格只算一个编码，跨编码求和会算出任何中继都拿不到的数值。
     *
     * @param effOut  出参：每信道最终可用度（含卫星合成）
     * @param srcOut  出参：每信道贡献来源建筑；卫星层主导（或该信道只有卫星）时为 null
     * @param codeOut 出参（**必须非 null**）：每信道最终归属编码（卫星主导时可为卫星编码；无信号为 null）
     * @param intOut  出参（可 null）：每信道 SINR 分母 I（地面部分，频谱"干扰"列用）
     */
    public static void usableAll(Team team, float wx, float wy, float[] effOut, Building[] srcOut,
                                 float[] intOut, String[] codeOut, String scopeCode) {
        effectiveAll(team, wx, wy, effOut, srcOut, intOut, codeOut, scopeCode);
        for (int ch = 1; ch <= SignalJammer.CHANNEL_MAX; ch++) {
            usableSatSq[ch] = 0f;
            lastUsableJammedCh[ch] = false;
            lastGroundEffCh[ch] = effOut[ch];
            lastSatEffCh[ch] = 0f;
        }
        boolean anyJammed = false;
        if (scopeCode != null) {
            for (silicon.util.SatelliteManager.SatelliteRecord r : silicon.util.SatelliteManager.satellites(team)) {
                if (!scopeCode.equals(r.code)) continue;
                // 上行门控（含 18s 通信星应急维持窗口）
                if (!hasUplink(team, r.code)) continue;
                int rc = r.channel;
                if (rc < 1 || rc > SignalJammer.CHANNEL_MAX) continue;
                float e = silicon.util.SatelliteManager.satelliteEffAt(r, wx, wy, jamA[rc]);
                if (e > 0f) {
                    usableSatSq[rc] += e * e;
                } else if (jamA[rc] > 0f && silicon.util.SatelliteManager.satelliteRawAt(r, wx, wy) > NOISE_FLOOR) {
                    lastUsableJammedCh[rc] = true;
                }
            }
        } else {
            // 自动：只累加"与本信道地面最强编码同名"的卫星（该信道没有地面信号的情况在下面单独取最强卫星编码）
            for (silicon.util.SatelliteManager.SatelliteRecord r : silicon.util.SatelliteManager.satellites(team)) {
                int rc = r.channel;
                if (rc < 1 || rc > SignalJammer.CHANNEL_MAX) continue;
                if (r.code == null || codeOut[rc] == null || !codeOut[rc].equals(r.code)) continue;
                if (!hasUplink(team, r.code)) continue; // 上行门控（含 18s 应急维持窗口）
                float e = silicon.util.SatelliteManager.satelliteEffAt(r, wx, wy, jamA[rc]);
                if (e > 0f) {
                    usableSatSq[rc] += e * e;
                } else if (jamA[rc] > 0f && silicon.util.SatelliteManager.satelliteRawAt(r, wx, wy) > NOISE_FLOOR) {
                    lastUsableJammedCh[rc] = true;
                }
            }
        }
        float maxEff = 0f;
        for (int ch = 1; ch <= SignalJammer.CHANNEL_MAX; ch++) {
            float s;
            if (scopeCode != null || codeOut[ch] != null) {
                s = silicon.util.SatelliteManager.stackEff(usableSatSq[ch]);
            } else {
                usableSatCode[0] = null;
                s = silicon.util.SatelliteManager.bestSatelliteAt(team, wx, wy, usableSatCode, ch, jamA);
                if (s > 0f) {
                    codeOut[ch] = usableSatCode[0]; // 只有卫星：归属该信道最强卫星编码（未绑定 = null）
                } else if (!lastUsableJammedCh[ch] && jamA[ch] > 0f && effOut[ch] <= 0f) {
                    // 自动模式且该信道无地面信号时，检查是否有原本可达的己方卫星被干扰压死
                    for (silicon.util.SatelliteManager.SatelliteRecord r : silicon.util.SatelliteManager.satellites(team)) {
                        if (r.channel != ch) continue;
                        if (r.code != null && !hasUplink(team, r.code)) continue;
                        if (silicon.util.SatelliteManager.satelliteRawAt(r, wx, wy) > NOISE_FLOOR) {
                            lastUsableJammedCh[ch] = true;
                            break;
                        }
                    }
                }
            }
            lastSatEffCh[ch] = s;
            if (s > 0f) {
                float g = effOut[ch];
                effOut[ch] = (float) Math.sqrt((double) g * g + (double) s * s);
                if (s > g) srcOut[ch] = null; // 卫星层主导：不画建筑专属色，调用方按 codeOut 上色
            }
            if (effOut[ch] > maxEff) maxEff = effOut[ch];
            if (effOut[ch] > 0f) {
                lastUsableJammedCh[ch] = false;
            } else if (groundJammedCh[ch]) {
                lastUsableJammedCh[ch] = true;
            }
            if (lastUsableJammedCh[ch]) anyJammed = true;
        }
        lastUsableJammed = anyJammed && maxEff <= 0f;
    }

    /** {@link #usableAll} 的卫星层累加缓冲（单线程渲染/游戏线程内串行使用） */
    private static final float[] usableSatSq = new float[SignalJammer.CHANNEL_MAX + 1];
    private static final String[] usableSatCode = new String[1];

    /**
     * 全参数版：支持"按编码计算"。
     *
     * @param codeOut  出参（可 null）：每信道结果所属的编码——viewCode 为 null 时是该信道最强身份的编码
     *                 （未绑定中继等无编码身份为 null）；viewCode 非 null 时即 viewCode
     * @param viewCode 非 null/空时只算该编码：信号功率 = 该编码在本信道的最强一路（同码多台视为同一路），
     *                 干扰 = 其余全部身份功率和 + 邻信道泄漏 + 干扰器。
     *                 为 null 时沿用「本信道最强身份」语义（旧的全局视图）。
     *                 <p>判定端（中继激活/绑定）本来就是逐编码的（{@link #inSignalRange} 按名字匹配），
     *                 显示端用本参数对齐后，格子上的数字就是该编码真正可用的强度。
     */
    public static void effectiveAll(Team team, float wx, float wy, float[] effOut, Building[] srcOut,
                                    float[] intOut, String[] codeOut, String viewCode) {
        effectiveAll(team, wx, wy, effOut, srcOut, intOut, codeOut, viewCode, null);
    }

    /** 同上，支持排除指定建筑（中继器测自身入站强度时避免计入自身） */
    public static void effectiveAll(Team team, float wx, float wy, float[] effOut, Building[] srcOut,
                                    float[] intOut, String[] codeOut, String viewCode, Building exclude) {
        String viewId = (viewCode == null || viewCode.isEmpty()) ? null : "S" + viewCode;
        for (int ch = 1; ch <= SignalJammer.CHANNEL_MAX; ch++) {
            bestA[ch] = 0f;
            bestSrcA[ch] = null;
            bestIdA[ch] = null;
            bestCodeA[ch] = null;
            otherA[ch] = 0f;
            totalA[ch] = 0f;
            idCountA[ch] = 0;
            aciA[ch] = 0f;
            jamA[ch] = 0f;
            viewA[ch] = 0f;
            viewOtherA[ch] = 0f;
            viewSrcA[ch] = null;
        }
        boolean useCulled = !filterRelaysBySet && overlayBoundsActive && team == overlayBoundsTeam;
        // 信号源
        Seq<SignalSource.SignalSourceBuild> srcs = useCulled ? overlaySources : SignalSource.allSources(team);
        for (int idx = 0; idx < srcs.size; idx++) {
            SignalSource.SignalSourceBuild sb = srcs.get(idx);
            if (sb == exclude) continue;
            float s = sb.strengthAt(wx, wy);
            if (s <= 0f) continue;
            addSource(sb.channel, s, sb.signal.id, sb, viewId);
        }
        // 激活中继器（级联源；发射信道与所选信号源一致）
        Seq<SignalRelay.SignalRelayBuild> relays = useCulled ? overlayRelays : SignalRelay.allRelays(team);
        for (int idx = 0; idx < relays.size; idx++) {
            SignalRelay.SignalRelayBuild rb = relays.get(idx);
            if (rb == exclude || !relayAllowed(rb)) continue;
            // 有根传播松弛期间 relaxWork 中的中继已通过通电与入站校验，不能再被旧 active 状态门控
            float s = filterRelaysBySet
                    ? SignalSource.strengthAt(rb.x, rb.y, wx, wy)
                    : rb.strengthAt(wx, wy);
            if (s <= 0f) continue;
            // 身份串走缓存（见 SignalRelayBuild.cacheId / Signal.id）：热路径每格都要取，不能现拼
            String id = rb.cacheId();
            addSource(rb.signalChannel(), s, id, rb, viewId);
        }
        // 干扰器（全局：敌方干扰器同样压制本信道；同信道 + 邻信道泄漏）
        Seq<SignalJammer.SignalJammerBuild> jammers = useCulled ? overlayJammers : SignalJammer.allJammers();
        for (int idx = 0; idx < jammers.size; idx++) {
            SignalJammer.SignalJammerBuild jb = jammers.get(idx);
            if (!jb.jamming()) continue;
            float j = SignalSource.strengthAt(jb.x, jb.y, wx, wy) * SignalJammer.strengthMultiplier(jb.jamChannel);
            if (j <= 0f) continue;
            addJammer(jb.jamChannel, j, jamA);
        }
        // 每信道有效信号 = 信号功率 × 质量因子(SINR)：干扰压信噪比，不从幅度扣功率
        for (int ch = 1; ch <= SignalJammer.CHANNEL_MAX; ch++) {
            boolean byCode = viewId != null;
            if (!byCode && idCountA[ch] > 0) {
                int n = idCountA[ch];
                int win = 0;
                float winMax = idMaxA[ch][0];
                for (int k = 1; k < n; k++) {
                    if (idMaxA[ch][k] > winMax) {
                        winMax = idMaxA[ch][k];
                        win = k;
                    }
                }
                if (winMax >= bestA[ch]) {
                    bestA[ch] = winMax;
                    bestIdA[ch] = idKeysA[ch][win];
                    bestSrcA[ch] = idSrcA[ch][win];
                    bestCodeA[ch] = codeOfId(bestIdA[ch]);
                    otherA[ch] = Math.max(0f, totalA[ch] - idSumA[ch][win]);
                } else {
                    // 溢出槽位胜出：其余槽位总和计入 CCI
                    otherA[ch] = Math.max(0f, totalA[ch] - bestA[ch]);
                }
                // 释放临时引用防泄漏
                for (int k = 0; k < n; k++) {
                    idKeysA[ch][k] = null;
                    idSrcA[ch][k] = null;
                }
            }
            float sig = byCode ? viewA[ch] : bestA[ch];
            float baseI = NOISE_FLOOR + (byCode ? viewOtherA[ch] : otherA[ch]) + aciA[ch];
            float i = baseI + jamA[ch];
            effOut[ch] = sig * sinrQuality(sig, i);
            groundJammedCh[ch] = sig > 0f && effOut[ch] <= 0f && jamA[ch] > 0f
                    && sig * sinrQuality(sig, baseI) > 0f;
            if (!byCode && effOut[ch] <= 0f) {
                srcOut[ch] = null;
                if (codeOut != null) codeOut[ch] = null;
            } else {
                srcOut[ch] = byCode ? viewSrcA[ch] : bestSrcA[ch];
                if (codeOut != null) codeOut[ch] = byCode ? viewCode : bestCodeA[ch];
            }
            if (intOut != null) intOut[ch] = i;
        }
    }
}

