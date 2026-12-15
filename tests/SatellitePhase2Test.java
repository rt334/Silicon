import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 卫星系统第二阶段核心规则单元测试（独立可编译，不参与模组构建）。
 *
 * 用法：javac --release 17 -encoding UTF-8 tests/SatellitePhase2Test.java && java -cp tests SatellitePhase2Test
 *
 * 覆盖（与模组源码严格对齐）：
 * 1. SatelliteIntel N:N 模型：同编码多发布者合并与去重、STALE_TICKS(180) 边界过期、
 *    单发布者 clearPublisher 隔离、MAX_ENTRIES(64) 上限、跨编码 getAllForTeam 去重、
 *    collectCodesForUnit、activePublisherCount、同帧缓存失效。
 * 2. SatelliteConsole.orbitAllowed(type, orbit) 完整矩阵、fuelFor 夹取、fuzzyMatch 边界。
 * 3. AsatInterceptor 锁定时间公式 × ORBIT_LOCK_FACTOR（{1.0, 1.5, 2.5, 1.0}）与扣电门控规则。
 * 4. SatelliteConsoleBuild v4 存档块读写字节级对称、v2/v3 旧档兼容、ROSTER_MAX(64) 超限
 *    条目全量消费以保证 chunk 流对齐、以及 restoreRecord 不可信字段夹取。
 */
public class SatellitePhase2Test {
    static int total = 0, pass = 0;

    static void check(String name, boolean ok, String detail) {
        total++;
        if (ok) {
            pass++;
            System.out.println("  [OK]   " + name);
        } else {
            System.out.println("  [FAIL] " + name + " -> " + detail);
        }
    }

    static boolean near(float a, float b) {
        return Math.abs(a - b) < 1e-4f;
    }

    // =========================================================================
    // 1) SatelliteIntel N:N 模型镜像（与 src/silicon/util/SatelliteIntel.java 对齐）
    // =========================================================================

    static final int STALE_TICKS = 180;
    static final int MAX_ENTRIES = 64;

    static class MockUnit {
        final int id;
        int team; // 0 = derelict, 1 = sharded, 2 = crux
        boolean valid = true;

        MockUnit(int id, int team) {
            this.id = id;
            this.team = team;
        }
    }

    static class IntelStore {
        static class Group {
            final Map<Long, List<MockUnit>> byPublisher = new LinkedHashMap<>();
            final Map<Long, Float> updatedAt = new LinkedHashMap<>();
            final List<MockUnit> merged = new ArrayList<>();
            float mergedAt = Float.NaN;

            void rebuild(float now) {
                if (mergedAt == now) return;
                mergedAt = now;
                merged.clear();
                List<Long> dead = null;
                for (Map.Entry<Long, List<MockUnit>> e : byPublisher.entrySet()) {
                    Float t = updatedAt.get(e.getKey());
                    if (t == null || now - t > STALE_TICKS) {
                        if (dead == null) dead = new ArrayList<>();
                        dead.add(e.getKey());
                        continue;
                    }
                    for (MockUnit u : e.getValue()) {
                        if (u == null || !u.valid || u.team == 0) continue;
                        if (merged.contains(u)) continue;
                        merged.add(u);
                        if (merged.size() >= MAX_ENTRIES) break;
                    }
                    if (merged.size() >= MAX_ENTRIES) break;
                }
                if (dead != null) {
                    for (Long id : dead) {
                        byPublisher.remove(id);
                        updatedAt.remove(id);
                    }
                }
            }
        }

        final Map<Integer, Map<String, Group>> map = new LinkedHashMap<>();

        void publish(int team, String code, long publisherId, List<MockUnit> units, float now) {
            if (team < 0 || code == null || code.isEmpty()) return;
            Map<String, Group> byCode = map.computeIfAbsent(team, k -> new LinkedHashMap<>());
            Group g = byCode.computeIfAbsent(code, k -> new Group());
            List<MockUnit> own = g.byPublisher.computeIfAbsent(publisherId, k -> new ArrayList<>());
            own.clear();
            int n = Math.min(units.size(), MAX_ENTRIES);
            for (int i = 0; i < n; i++) own.add(units.get(i));
            g.updatedAt.put(publisherId, now);
            g.mergedAt = Float.NaN;
        }

        List<MockUnit> get(int team, String code, float now) {
            if (team < 0 || code == null || code.isEmpty()) return List.of();
            Map<String, Group> byCode = map.get(team);
            if (byCode == null) return List.of();
            Group g = byCode.get(code);
            if (g == null) return List.of();
            g.rebuild(now);
            return g.merged;
        }

        void clearPublisher(int team, String code, long publisherId) {
            if (team < 0 || code == null || code.isEmpty()) return;
            Map<String, Group> byCode = map.get(team);
            if (byCode == null) return;
            Group g = byCode.get(code);
            if (g == null) return;
            g.byPublisher.remove(publisherId);
            g.updatedAt.remove(publisherId);
            g.mergedAt = Float.NaN;
            if (g.byPublisher.isEmpty()) byCode.remove(code);
            if (byCode.isEmpty()) map.remove(team);
        }

        void clearFrom(int team, String code) {
            Map<String, Group> byCode = map.get(team);
            if (byCode == null) return;
            if (code == null || code.isEmpty()) {
                map.remove(team);
                return;
            }
            byCode.remove(code);
            if (byCode.isEmpty()) map.remove(team);
        }

        List<MockUnit> getAllForTeam(int team, float now) {
            List<MockUnit> out = new ArrayList<>();
            Map<String, Group> byCode = map.get(team);
            if (byCode == null) return out;
            for (Group g : byCode.values()) {
                g.rebuild(now);
                for (MockUnit u : g.merged) {
                    if (!out.contains(u)) {
                        out.add(u);
                        if (out.size() >= MAX_ENTRIES) return out;
                    }
                }
            }
            return out;
        }

        List<String> collectCodesForUnit(int team, MockUnit unit, float now) {
            List<String> out = new ArrayList<>();
            Map<String, Group> byCode = map.get(team);
            if (byCode == null || unit == null) return out;
            for (Map.Entry<String, Group> e : byCode.entrySet()) {
                e.getValue().rebuild(now);
                if (e.getValue().merged.contains(unit)) out.add(e.getKey());
            }
            return out;
        }

        int activePublisherCount(int team, float now) {
            Map<String, Group> byCode = map.get(team);
            if (byCode == null) return 0;
            int c = 0;
            for (Group g : byCode.values()) {
                g.rebuild(now);
                c += g.byPublisher.size();
            }
            return c;
        }
    }

    static void testSatelliteIntel() {
        System.out.println("-- 1. SatelliteIntel N:N 合并 / 去重 / 过期 / 单发布者撤稿 --");
        IntelStore intel = new IntelStore();
        MockUnit u1 = new MockUnit(101, 2);
        MockUnit u2 = new MockUnit(102, 2);
        MockUnit u3 = new MockUnit(103, 2);
        MockUnit derelict = new MockUnit(104, 0);
        MockUnit dead = new MockUnit(105, 2);
        dead.valid = false;

        // 同编码双发布者：各自只覆盖自己那一格，读取合并去重
        intel.publish(1, "AAAA", 10L, List.of(u1, u2, derelict, dead), 100f);
        intel.publish(1, "AAAA", 20L, List.of(u2, u3), 150f);
        List<MockUnit> got = intel.get(1, "AAAA", 160f);
        check("N:N 同编码合并去重且过滤失效/废弃单位",
                got.size() == 3 && got.contains(u1) && got.contains(u2) && got.contains(u3),
                "size=" + got.size());

        // 过期边界：pub10 在 t=100 发布，now=280 (差值恰好 180) 仍有效；now=281 (>180) 仅 pub10 过期
        List<MockUnit> atEdge = intel.get(1, "AAAA", 280f);
        check("STALE_TICKS 边界 now-t==180 仍有效", atEdge.size() == 3, "size=" + atEdge.size());
        List<MockUnit> afterEdge = intel.get(1, "AAAA", 281f);
        check("STALE_TICKS 超时 now-t==181 仅剔除过期发布者",
                afterEdge.size() == 2 && !afterEdge.contains(u1) && afterEdge.contains(u2) && afterEdge.contains(u3),
                "size=" + afterEdge.size());
        check("过期后 activePublisherCount 降为 1", intel.activePublisherCount(1, 281f) == 1,
                "count=" + intel.activePublisherCount(1, 281f));

        // 单发布者撤稿：不伤同编码另一发布者，且同帧(mergedAt==now)缓存必须失效
        intel.publish(1, "AAAA", 10L, List.of(u1), 281f);
        check("同帧重新发布缓存失效", intel.get(1, "AAAA", 281f).size() == 3,
                "size=" + intel.get(1, "AAAA", 281f).size());
        intel.clearPublisher(1, "AAAA", 20L);
        List<MockUnit> afterClear = intel.get(1, "AAAA", 281f);
        check("clearPublisher 仅撤指定发布者且同帧生效",
                afterClear.size() == 1 && afterClear.contains(u1),
                "size=" + afterClear.size());

        // 跨编码聚合去重与来源反查
        intel.publish(1, "BBBB", 30L, List.of(u1, u3), 290f);
        List<MockUnit> all = intel.getAllForTeam(1, 300f);
        check("getAllForTeam 跨编码合并去重", all.size() == 2 && all.contains(u1) && all.contains(u3),
                "size=" + all.size());
        List<String> codesU1 = intel.collectCodesForUnit(1, u1, 300f);
        check("collectCodesForUnit 返回全部命中编码",
                codesU1.size() == 2 && codesU1.contains("AAAA") && codesU1.contains("BBBB"),
                "codes=" + codesU1);
        check("activePublisherCount 跨编码统计活跃发布者",
                intel.activePublisherCount(1, 300f) == 2,
                "count=" + intel.activePublisherCount(1, 300f));

        // MAX_ENTRIES(64) 上限截断
        List<MockUnit> many = new ArrayList<>();
        for (int i = 0; i < 90; i++) many.add(new MockUnit(1000 + i, 2));
        intel.publish(1, "CCCC", 40L, many, 300f);
        check("单编码发布截断至 MAX_ENTRIES=64",
                intel.get(1, "CCCC", 300f).size() == MAX_ENTRIES,
                "size=" + intel.get(1, "CCCC", 300f).size());
        check("跨编码聚合亦受 MAX_ENTRIES=64 上限保护",
                intel.getAllForTeam(1, 300f).size() == MAX_ENTRIES,
                "size=" + intel.getAllForTeam(1, 300f).size());

        // clearFrom 编码隔离与空值保护
        intel.clearFrom(1, "CCCC");
        check("clearFrom(team, code) 仅清理指定编码",
                intel.get(1, "CCCC", 300f).isEmpty() && intel.get(1, "BBBB", 300f).size() == 2,
                "BBBB=" + intel.get(1, "BBBB", 300f).size());
        intel.publish(1, "", 50L, List.of(u1), 300f);
        check("空编码发布直接忽略", intel.get(1, "", 300f).isEmpty(), "non-empty");
    }

    // =========================================================================
    // 2) orbitAllowed / fuelFor / fuzzyMatch（与 SatelliteConsole.java 对齐）
    // =========================================================================

    static final int TYPE_SIGNAL = 0, TYPE_ION = 2;
    static final int ORBIT_LEO = 0, ORBIT_MEO = 1, ORBIT_GEO = 2, ORBIT_SSO = 3;
    static final int ORBIT_COUNT = 4;
    static final int[] ORBIT_FUEL = {1000, 2500, 5000, 8000};

    static boolean orbitAllowed(int type, int orbit) {
        if (type == TYPE_ION) return orbit == ORBIT_LEO;
        return orbit != ORBIT_SSO;
    }

    static int fuelFor(int orbit) {
        return ORBIT_FUEL[Math.max(0, Math.min(ORBIT_COUNT - 1, orbit))];
    }

    static boolean fuzzyMatch(String code, String query) {
        int qi = 0;
        for (int i = 0; i < code.length() && qi < query.length(); i++) {
            if (Character.toUpperCase(code.charAt(i)) == Character.toUpperCase(query.charAt(qi))) qi++;
        }
        return qi == query.length();
    }

    static void testOrbitAndConsoleRules() {
        System.out.println("-- 2. SatelliteConsole orbitAllowed 矩阵 / fuelFor / fuzzyMatch --");
        // 信号卫星：LEO/MEO/GEO 允许，SSO 关闭
        check("信号星 LEO 允许", orbitAllowed(TYPE_SIGNAL, ORBIT_LEO), "");
        check("信号星 MEO 允许", orbitAllowed(TYPE_SIGNAL, ORBIT_MEO), "");
        check("信号星 GEO 允许", orbitAllowed(TYPE_SIGNAL, ORBIT_GEO), "");
        check("信号星 SSO 禁止（延后至第三阶段）", !orbitAllowed(TYPE_SIGNAL, ORBIT_SSO), "");

        // 离子炮（LOIC）：仅 LEO 允许
        check("LOIC LEO 允许", orbitAllowed(TYPE_ION, ORBIT_LEO), "");
        check("LOIC MEO 禁止", !orbitAllowed(TYPE_ION, ORBIT_MEO), "");
        check("LOIC GEO 禁止", !orbitAllowed(TYPE_ION, ORBIT_GEO), "");
        check("LOIC SSO 禁止", !orbitAllowed(TYPE_ION, ORBIT_SSO), "");

        // 燃油映射与越界夹取
        check("fuelFor 正常值 LEO/MEO/GEO/SSO",
                fuelFor(ORBIT_LEO) == 1000 && fuelFor(ORBIT_MEO) == 2500
                        && fuelFor(ORBIT_GEO) == 5000 && fuelFor(ORBIT_SSO) == 8000,
                "");
        check("fuelFor 负值与上越界夹取",
                fuelFor(-5) == 1000 && fuelFor(99) == 8000,
                "neg=" + fuelFor(-5) + " hi=" + fuelFor(99));

        // 模糊匹配
        check("fuzzyMatch 子序列忽略大小写",
                fuzzyMatch("A1B2", "") && fuzzyMatch("A1B2", "ab") && !fuzzyMatch("A1B2", "ba"),
                "");
    }

    // =========================================================================
    // 3) AsatInterceptor 锁定时间 × 轨道系数 & 电力扣除门控
    // =========================================================================

    static final float LOCK_MIN = 30f;
    static final float LOCK_MAX = 120f;
    static final float QUALITY_REF = 40f;
    static final float[] ORBIT_LOCK_FACTOR = {1f, 1.5f, 2.5f, 1f};
    static final float POWER_PER_SHOT = 10000f;

    static float computeQuality(float bestEff) {
        return Math.max(0f, Math.min(1f, bestEff / QUALITY_REF));
    }

    static float lockTime(float quality, int orbit) {
        float factor = (orbit >= 0 && orbit < ORBIT_LOCK_FACTOR.length) ? ORBIT_LOCK_FACTOR[orbit] : 1f;
        return (LOCK_MIN + (LOCK_MAX - LOCK_MIN) * (1f - quality)) * factor;
    }

    static boolean canAffordShot(float batteryStored, float internalCharge) {
        return batteryStored + internalCharge >= POWER_PER_SHOT;
    }

    /** 返回扣电后的 [remainingBattery, remainingCharge] */
    static float[] deductShotPower(float batteryStored, float internalCharge) {
        float need = POWER_PER_SHOT;
        float useBat = Math.min(batteryStored, need);
        batteryStored -= useBat;
        need -= useBat;
        if (need > 0f) internalCharge = Math.max(0f, internalCharge - need);
        return new float[]{batteryStored, internalCharge};
    }

    static void testAsatLockAndPower() {
        System.out.println("-- 3. AsatInterceptor 锁定时间×轨道系数 & 电力门控 --");
        // quality = 1.0（满信号 ≥ 40）→ 基准 30t
        check("满信号 LEO 锁定 30t (0.5s)", near(lockTime(1f, ORBIT_LEO), 30f), "got=" + lockTime(1f, ORBIT_LEO));
        check("满信号 MEO 锁定 45t (0.75s)", near(lockTime(1f, ORBIT_MEO), 45f), "got=" + lockTime(1f, ORBIT_MEO));
        check("满信号 GEO 锁定 75t (1.25s)", near(lockTime(1f, ORBIT_GEO), 75f), "got=" + lockTime(1f, ORBIT_GEO));
        check("满信号 SSO 锁定 30t (0.5s)", near(lockTime(1f, ORBIT_SSO), 30f), "got=" + lockTime(1f, ORBIT_SSO));

        // quality = 0.0（无信号）→ 基准 120t
        check("无信号 LEO 锁定 120t (2.0s)", near(lockTime(0f, ORBIT_LEO), 120f), "got=" + lockTime(0f, ORBIT_LEO));
        check("无信号 MEO 锁定 180t (3.0s)", near(lockTime(0f, ORBIT_MEO), 180f), "got=" + lockTime(0f, ORBIT_MEO));
        check("无信号 GEO 锁定 300t (5.0s)", near(lockTime(0f, ORBIT_GEO), 300f), "got=" + lockTime(0f, ORBIT_GEO));
        check("非卫星/越界轨道回退系数 1.0", near(lockTime(0.5f, -1), 75f), "got=" + lockTime(0.5f, -1));

        // qualityRef 归一化
        check("quality 归一化 20/40=0.5 且超限夹取到 1.0",
                near(computeQuality(20f), 0.5f) && near(computeQuality(80f), 1f) && near(computeQuality(-5f), 0f),
                "");

        // 电力门控（防纯发电网白嫖）与扣电顺序（先扣电网电池，差额扣内部蓄能）
        check("零电池且内部蓄能不足不可白嫖开火", !canAffordShot(0f, 9999f), "");
        check("电池+内部蓄能恰好达标允许开火", canAffordShot(6000f, 4000f), "");
        float[] afterMix = deductShotPower(6000f, 5000f);
        check("混合扣电优先扣电池再扣内部蓄能",
                near(afterMix[0], 0f) && near(afterMix[1], 1000f),
                "bat=" + afterMix[0] + " charge=" + afterMix[1]);
        float[] afterBat = deductShotPower(15000f, 3000f);
        check("电池充足时不扣内部蓄能",
                near(afterBat[0], 5000f) && near(afterBat[1], 3000f),
                "bat=" + afterBat[0] + " charge=" + afterBat[1]);
    }

    // =========================================================================
    // 4) SatelliteConsoleBuild v4 存档读写对称 & ROSTER_MAX=64 chunk 流对齐
    // =========================================================================

    static final int ROSTER_MAX = 64;
    static final int CHANNEL_MAX = 5;

    static class Record {
        int unitId, channel, orbit, type;
        String code;
        float phase, loicAmmo;
        boolean loicAutoFire, loicAttackSats;
    }

    static boolean isValidCode(String s) {
        if (s == null || s.length() != 4) return false;
        for (int i = 0; i < 4; i++) {
            char c = s.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9'))) return false;
        }
        return true;
    }

    static boolean isValidType(int t) {
        return t == TYPE_SIGNAL || t == TYPE_ION;
    }

    static Record clampRecord(int unitId, int channel, int orbit, String code, float phase, int type,
                              float loicAmmo, boolean loicAuto, boolean loicAtk) {
        Record r = new Record();
        r.unitId = unitId;
        String c = (code == null || code.isEmpty()) ? null : code;
        if (c != null && !isValidCode(c)) c = null;
        r.code = c;
        r.channel = (channel == -1) ? -1 : Math.max(1, Math.min(CHANNEL_MAX, channel));
        r.orbit = (orbit >= 0 && orbit < ORBIT_COUNT) ? orbit : ORBIT_LEO;
        r.type = isValidType(type) ? type : TYPE_SIGNAL;
        r.phase = Float.isFinite(phase) ? phase - (float) Math.floor(phase) : 0f;
        r.loicAmmo = Float.isFinite(loicAmmo) ? Math.max(0f, Math.min(999f, loicAmmo)) : 5f;
        r.loicAutoFire = loicAuto;
        r.loicAttackSats = loicAtk;
        return r;
    }

    /** 与 SatelliteConsoleBuild.write 完全一致的字段顺序（写侧最多 ROSTER_MAX，测试可指定 forceCount 模拟超限流） */
    static byte[] writeConsoleV4(String selectedSignal, int selectedOrbit, List<Record> list, int forceWriteCount, int sentinel)
            throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeUTF(selectedSignal == null ? "" : selectedSignal);
        out.writeInt(selectedOrbit);
        int n = forceWriteCount >= 0 ? forceWriteCount : Math.min(list.size(), ROSTER_MAX);
        out.writeInt(n);
        for (int i = 0; i < n; i++) {
            Record r = list.get(i);
            out.writeInt(r.unitId);
            out.writeInt(r.channel);
            out.writeInt(r.orbit);
            out.writeUTF(r.code == null ? "" : r.code);
            out.writeInt(r.type);
            out.writeInt(Float.floatToIntBits(r.phase));
            out.writeInt(Float.floatToIntBits(r.loicAmmo));
            out.writeByte(r.loicAutoFire ? 1 : 0);
            out.writeByte(r.loicAttackSats ? 1 : 0);
        }
        out.writeInt(sentinel); // 紧跟在控制台 chunk 之后的哨兵，用于证明字节流零错位
        out.flush();
        return baos.toByteArray();
    }

    /** 模拟 SatelliteConsoleBuild.write v5（含 LOIC 手动点名标定） */
    static byte[] writeConsoleV5(String selectedSignal, int selectedOrbit, List<Record> list,
                                 int[] modes, float[] mxs, float[] mys, int[] mUnitIds,
                                 int forceWriteCount, int sentinel) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeUTF(selectedSignal == null ? "" : selectedSignal);
        out.writeInt(selectedOrbit);
        int n = forceWriteCount >= 0 ? forceWriteCount : Math.min(list.size(), ROSTER_MAX);
        out.writeInt(n);
        for (int i = 0; i < n; i++) {
            Record r = list.get(i);
            out.writeInt(r.unitId);
            out.writeInt(r.channel);
            out.writeInt(r.orbit);
            out.writeUTF(r.code == null ? "" : r.code);
            out.writeInt(r.type);
            out.writeInt(Float.floatToIntBits(r.phase));
            out.writeInt(Float.floatToIntBits(r.loicAmmo));
            out.writeByte(r.loicAutoFire ? 1 : 0);
            out.writeByte(r.loicAttackSats ? 1 : 0);
            int mode = modes != null && i < modes.length ? modes[i] : 0;
            out.writeByte((byte) mode);
            if (mode == 1) {
                out.writeInt(Float.floatToIntBits(mxs[i]));
                out.writeInt(Float.floatToIntBits(mys[i]));
            } else if (mode == 2) {
                out.writeInt(mUnitIds[i]);
            }
        }
        out.writeInt(sentinel);
        out.flush();
        return baos.toByteArray();
    }

    static class ConsoleReadResult {
        String selectedSignal;
        int selectedOrbit;
        final List<Record> restored = new ArrayList<>();
        final List<Integer> manualModes = new ArrayList<>();
        final List<Float> manualXs = new ArrayList<>();
        final List<Float> manualYs = new ArrayList<>();
        final List<Integer> manualUnitIds = new ArrayList<>();
        int trailingSentinel;
    }

    /** 与 SatelliteConsoleBuild.read 完全一致的逻辑（支持 revision 2/3/4/5） */
    static ConsoleReadResult readConsole(byte[] bytes, byte revision) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        ConsoleReadResult res = new ConsoleReadResult();
        String s = in.readUTF();
        res.selectedSignal = s.isEmpty() ? null : s;
        if (revision >= 1) {
            res.selectedOrbit = Math.max(ORBIT_LEO, Math.min(ORBIT_SSO, in.readInt()));
        }
        if (revision >= 2) {
            int n = Math.max(in.readInt(), 0);
            int restoredCount = 0;
            for (int i = 0; i < n; i++) {
                int unitId = in.readInt();
                int channel = in.readInt();
                int orbit = in.readInt();
                String code = in.readUTF();
                int type = (revision >= 3) ? in.readInt() : TYPE_SIGNAL;
                float phase = Float.intBitsToFloat(in.readInt());
                float loicAmmo = 5f;
                boolean loicAuto = true, loicAtk = true;
                if (revision >= 4) {
                    loicAmmo = Float.intBitsToFloat(in.readInt());
                    loicAuto = in.readByte() != 0;
                    loicAtk = in.readByte() != 0;
                }
                int mMode = 0;
                float mx = Float.NaN, my = Float.NaN;
                int mUid = -1;
                if (revision >= 5) {
                    mMode = in.readByte();
                    if (mMode == 1) {
                        mx = Float.intBitsToFloat(in.readInt());
                        my = Float.intBitsToFloat(in.readInt());
                    } else if (mMode == 2) {
                        mUid = in.readInt();
                    } else {
                        mMode = 0;
                    }
                }
                if (restoredCount >= ROSTER_MAX) continue;
                restoredCount++;
                res.restored.add(clampRecord(unitId, channel, orbit, code, phase, type, loicAmmo, loicAuto, loicAtk));
                res.manualModes.add(mMode);
                res.manualXs.add(mx);
                res.manualYs.add(my);
                res.manualUnitIds.add(mUid);
            }
        }
        res.trailingSentinel = in.readInt();
        return res;
    }

    static void testSaveV4Symmetry() throws IOException {
        System.out.println("-- 4. SatelliteConsole v4 存档读写对称 & ROSTER_MAX chunk 对齐 --");
        final int SENTINEL = 0x51C0CAFE;

        // 4a) 正常 v4 往返（含 LOIC 非默认弹药与开关）
        Record r1 = new Record();
        r1.unitId = 501; r1.channel = 2; r1.orbit = ORBIT_LEO; r1.code = "AAAA"; r1.type = TYPE_ION;
        r1.phase = 0.375f; r1.loicAmmo = 2.45f; r1.loicAutoFire = false; r1.loicAttackSats = true;

        Record r2 = new Record();
        r2.unitId = 502; r2.channel = 5; r2.orbit = ORBIT_GEO; r2.code = "Z9X8"; r2.type = TYPE_SIGNAL;
        r2.phase = 0.8125f; r2.loicAmmo = 5f; r2.loicAutoFire = true; r2.loicAttackSats = false;

        byte[] v4Bytes = writeConsoleV4("AAAA", ORBIT_MEO, List.of(r1, r2), -1, SENTINEL);
        ConsoleReadResult res = readConsole(v4Bytes, (byte) 4);
        check("v4 往返后流尾哨兵精确对齐", res.trailingSentinel == SENTINEL,
                "got=0x" + Integer.toHexString(res.trailingSentinel));
        check("v4 控制台主配置（信号/轨道）无损恢复",
                "AAAA".equals(res.selectedSignal) && res.selectedOrbit == ORBIT_MEO,
                "sig=" + res.selectedSignal + " orbit=" + res.selectedOrbit);
        check("v4 名册条目 1（LOIC 三态 + 相位）无损恢复",
                res.restored.size() == 2
                        && res.restored.get(0).unitId == 501
                        && res.restored.get(0).type == TYPE_ION
                        && near(res.restored.get(0).phase, 0.375f)
                        && near(res.restored.get(0).loicAmmo, 2.45f)
                        && !res.restored.get(0).loicAutoFire
                        && res.restored.get(0).loicAttackSats,
                "");
        check("v4 名册条目 2（GEO 信号星）无损恢复",
                res.restored.get(1).unitId == 502
                        && res.restored.get(1).orbit == ORBIT_GEO
                        && "Z9X8".equals(res.restored.get(1).code)
                        && res.restored.get(1).channel == 5,
                "");

        // 4b) ROSTER_MAX=64 超限流：即使磁盘里写了 80 条，读侧必须消费全部 80 条（chunk 不错位），但只恢复 64 条
        List<Record> big = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            Record r = new Record();
            r.unitId = 1000 + i;
            r.channel = (i % 5) + 1;
            r.orbit = i % 3;
            r.code = "A00" + (i % 10);
            r.type = (i % 2 == 0) ? TYPE_SIGNAL : TYPE_ION;
            r.phase = (i * 0.01f) % 1f;
            r.loicAmmo = 3.5f;
            r.loicAutoFire = (i % 3 != 0);
            r.loicAttackSats = (i % 2 == 0);
            big.add(r);
        }
        byte[] overflowStream = writeConsoleV4("A000", ORBIT_LEO, big, 80, SENTINEL);
        ConsoleReadResult overRes = readConsole(overflowStream, (byte) 4);
        check("ROSTER_MAX 超限流（80 条）全量消费，后续 chunk 哨兵零错位",
                overRes.trailingSentinel == SENTINEL,
                "sentinel=0x" + Integer.toHexString(overRes.trailingSentinel));
        check("ROSTER_MAX 超限流仅恢复前 64 条",
                overRes.restored.size() == ROSTER_MAX && overRes.restored.get(63).unitId == 1063,
                "size=" + overRes.restored.size());

        // 4c) 畸形/不可信存档字段夹取
        Record bad = new Record();
        bad.unitId = 999; bad.channel = 99; bad.orbit = 77; bad.code = "bad|code"; bad.type = 1; // 旧测试星编号 1
        bad.phase = Float.NaN; bad.loicAmmo = Float.POSITIVE_INFINITY; bad.loicAutoFire = false; bad.loicAttackSats = false;
        ConsoleReadResult badRes = readConsole(writeConsoleV4("", 99, List.of(bad), -1, SENTINEL), (byte) 4);
        Record cr = badRes.restored.get(0);
        check("畸形存档字段夹取（轨道/编码/信道/类型/NaN 相位与弹药）",
                badRes.selectedSignal == null && badRes.selectedOrbit == ORBIT_SSO
                        && cr.code == null && cr.channel == CHANNEL_MAX && cr.orbit == ORBIT_LEO
                        && cr.type == TYPE_SIGNAL && near(cr.phase, 0f) && near(cr.loicAmmo, 5f)
                        && badRes.trailingSentinel == SENTINEL,
                "code=" + cr.code + " ch=" + cr.channel + " orbit=" + cr.orbit + " type=" + cr.type
                        + " phase=" + cr.phase + " ammo=" + cr.loicAmmo);

        // 4d) v3 旧档向下兼容（无 LOIC 三态字段，应默认 5.0/true/true 且对齐哨兵）
        ByteArrayOutputStream v3Out = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(v3Out);
        dos.writeUTF("BBBB");
        dos.writeInt(ORBIT_GEO);
        dos.writeInt(1);
        dos.writeInt(777);
        dos.writeInt(3);
        dos.writeInt(ORBIT_LEO);
        dos.writeUTF("BBBB");
        dos.writeInt(TYPE_ION);
        dos.writeInt(Float.floatToIntBits(0.25f));
        dos.writeInt(SENTINEL);
        dos.flush();
        ConsoleReadResult v3Res = readConsole(v3Out.toByteArray(), (byte) 3);
        check("v3 旧档读取兼容（LOIC 默认满弹全开 + 哨兵对齐）",
                v3Res.trailingSentinel == SENTINEL && v3Res.restored.size() == 1
                        && v3Res.restored.get(0).type == TYPE_ION
                        && near(v3Res.restored.get(0).loicAmmo, 5f)
                        && v3Res.restored.get(0).loicAutoFire && v3Res.restored.get(0).loicAttackSats,
                "sentinel=0x" + Integer.toHexString(v3Res.trailingSentinel));

        // 4e) v5 往返：地面点名 + 敌星点名 + 无标定，以及 v5 ROSTER_MAX 超限流全量消费对齐
        Record gRec = new Record();
        gRec.unitId = 601; gRec.channel = 1; gRec.orbit = ORBIT_LEO; gRec.code = "AAAA"; gRec.type = TYPE_ION;
        gRec.phase = 0.2f; gRec.loicAmmo = 3.2f; gRec.loicAutoFire = true; gRec.loicAttackSats = true;

        Record uRec = new Record();
        uRec.unitId = 602; uRec.channel = 2; uRec.orbit = ORBIT_LEO; uRec.code = "BBBB"; uRec.type = TYPE_ION;
        uRec.phase = 0.6f; uRec.loicAmmo = 1.5f; uRec.loicAutoFire = false; uRec.loicAttackSats = true;

        Record sRec = new Record();
        sRec.unitId = 603; sRec.channel = 3; sRec.orbit = ORBIT_GEO; sRec.code = "CCCC"; sRec.type = TYPE_SIGNAL;
        sRec.phase = 0.9f;

        byte[] v5Bytes = writeConsoleV5("AAAA", ORBIT_LEO, List.of(gRec, uRec, sRec),
                new int[]{1, 2, 0},
                new float[]{1234.5f, Float.NaN, Float.NaN},
                new float[]{567.25f, Float.NaN, Float.NaN},
                new int[]{-1, 8888, -1},
                -1, SENTINEL);
        ConsoleReadResult v5Res = readConsole(v5Bytes, (byte) 5);
        check("v5 往返（地面点名/敌星点名/普通星）哨兵与手动标定字段完全恢复",
                v5Res.trailingSentinel == SENTINEL
                        && v5Res.restored.size() == 3
                        && v5Res.manualModes.get(0) == 1 && near(v5Res.manualXs.get(0), 1234.5f) && near(v5Res.manualYs.get(0), 567.25f)
                        && v5Res.manualModes.get(1) == 2 && v5Res.manualUnitIds.get(1) == 8888
                        && v5Res.manualModes.get(2) == 0,
                "modes=" + v5Res.manualModes + " sentinel=0x" + Integer.toHexString(v5Res.trailingSentinel));

        int[] bigModes = new int[80];
        float[] bigXs = new float[80], bigYs = new float[80];
        int[] bigUids = new int[80];
        for (int i = 0; i < 80; i++) {
            bigModes[i] = i % 3;
            bigXs[i] = 100f + i;
            bigYs[i] = 200f + i;
            bigUids[i] = 5000 + i;
        }
        byte[] v5Over = writeConsoleV5("A000", ORBIT_LEO, big, bigModes, bigXs, bigYs, bigUids, 80, SENTINEL);
        ConsoleReadResult v5OverRes = readConsole(v5Over, (byte) 5);
        check("v5 ROSTER_MAX 超限流（80 条含变长手动标定）全量消费且哨兵零错位",
                v5OverRes.trailingSentinel == SENTINEL && v5OverRes.restored.size() == ROSTER_MAX,
                "size=" + v5OverRes.restored.size() + " sentinel=0x" + Integer.toHexString(v5OverRes.trailingSentinel));
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== Silicon 卫星第二阶段单元测试 ===");
        testSatelliteIntel();
        testOrbitAndConsoleRules();
        testAsatLockAndPower();
        testSaveV4Symmetry();

        System.out.println();
        System.out.println("== 结果: " + pass + "/" + total + " 通过 ==");
        if (pass != total) {
            System.out.println("有测试未通过");
            System.exit(1);
        } else {
            System.out.println("全部通过");
        }
    }
}
