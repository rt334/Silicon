import arc.Core;
import arc.math.Mathf;
import arc.math.geom.Vec2;
import arc.util.I18NBundle;
import arc.util.Time;
import arc.util.io.Reads;
import arc.util.io.Writes;
import mindustry.Vars;
import mindustry.content.Blocks;
import mindustry.content.Liquids;
import mindustry.core.ContentLoader;
import mindustry.core.GameState;
import mindustry.core.World;
import mindustry.game.Rules;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.net.Net;
import mindustry.world.Tile;
import mindustry.world.Tiles;
import mindustry.world.blocks.power.PowerGraph;
import silicon.content.SatelliteUnits;
import silicon.util.LoicWeapon;
import silicon.util.SatelliteIntel;
import silicon.util.SatelliteManager;
import silicon.util.SatelliteTrajectory;
import silicon.world.blocks.defense.AsatInterceptor;
import silicon.world.blocks.satellite.SatelliteConsole;
import silicon.world.blocks.satellite.SatelliteLauncher;
import silicon.world.blocks.signal.SatelliteLocator;
import silicon.world.blocks.signal.SignalChannel;
import silicon.world.blocks.signal.SignalDetector;
import silicon.world.blocks.signal.SignalJammer;
import silicon.world.blocks.signal.SignalRelay;
import silicon.world.blocks.signal.SignalSource;
import silicon.world.meta.Signal;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;

/**
 * Phase 2A（自定义落点/4走廊/GEO悬停/定时&TOT齐射/v6存档）与
 * Phase 2B（低微操 RTS 电子对抗：窄宽带干扰、定位器降级致盲、ASAT失锁+被动ECM诱饵、
 * LOIC 失联停火/18s应急维持/干扰穹顶屏蔽/3教范、信号源自动跳频同步卫星、检测器被动测向）
 * 全链路无头引擎单元测试。
 */
public class Phase2CounterplayAndOrbitTest {
    private static int passed = 0;
    private static int failed = 0;

    private static SignalSource blkSource;
    private static SignalRelay blkRelay;
    private static SignalJammer blkJammer;
    private static SignalDetector blkDetector;
    private static SatelliteLocator blkLocator;
    private static AsatInterceptor blkAsat;
    private static SatelliteLauncher blkLauncher;
    private static SatelliteConsole blkConsole;

    static void check(String name, boolean cond, String detail) {
        if (cond) {
            passed++;
            System.out.println("  [PASS] " + name + " (" + detail + ")");
        } else {
            failed++;
            System.err.println("  [FAIL] " + name + " (" + detail + ")");
        }
    }

    static void bootstrapWorld(int mapW, int mapH) {
        Vars.headless = true;
        if (Core.app == null) {
            Core.app = new arc.mock.MockApplication() {
                @Override public boolean isHeadless() { return true; }
                @Override public void post(Runnable r) { if (r != null) r.run(); }
            };
        }
        if (Core.audio == null) Core.audio = new arc.audio.Audio(true);
        if (Core.bundle == null) Core.bundle = I18NBundle.createEmptyBundle();
        if (Vars.net == null) Vars.net = new Net(null);
        if (Vars.state == null) Vars.state = new GameState();
        Vars.state.rules = new Rules();
        Vars.state.rules.infiniteResources = false;
        Vars.state.set(GameState.State.playing);

        if (Vars.content == null) {
            Vars.content = new ContentLoader();
            Vars.content.createBaseContent();
            SatelliteUnits.load();
            blkSource = new SignalSource("signal-source");
            blkRelay = new SignalRelay("signal-relay");
            blkJammer = new SignalJammer("signal-jammer");
            blkDetector = new SignalDetector("signal-detector");
            blkLocator = new SatelliteLocator("satellite-locator");
            blkAsat = new AsatInterceptor("asat-interceptor");
            blkLauncher = new SatelliteLauncher("satellite-launcher");
            blkConsole = new SatelliteConsole("satellite-console");
            for (mindustry.world.Block b : new mindustry.world.Block[]{
                    blkSource, blkRelay, blkJammer, blkDetector, blkLocator, blkAsat, blkLauncher, blkConsole}) {
                b.init();
            }
        }

        Groups.init();
        Groups.clear();
        Vars.world = new World();
        Tiles tiles = new Tiles(mapW, mapH);
        for (int x = 0; x < mapW; x++) {
            for (int y = 0; y < mapH; y++) {
                tiles.set(x, y, new Tile(x, y, Blocks.stone, Blocks.air, Blocks.air));
            }
        }
        Vars.world.tiles = tiles;
        SatelliteManager.reset();
        SatelliteIntel.clear();
        LoicWeapon.clear();
        SignalChannel.clearGrace();
        SignalSource.markDirty();
        SignalRelay.markDirty();
        SignalJammer.markDirty();
        SignalDetector.markDirty();
        Time.time = 1000f;
        Time.delta = 1f;
    }

    static Building place(mindustry.world.Block block, Team team, int tx, int ty) {
        Tile t = Vars.world.tile(tx, ty);
        t.setBlock(block, team, 0);
        Building b = t.build;
        if (b != null) {
            if (!b.isAdded()) b.add();
            b.placed();
            b.onProximityAdded();
            if (b.power != null) {
                PowerGraph g = new PowerGraph();
                g.add(b);
                b.power.status = 1f;
            }
        }
        return b;
    }

    static SignalSource.SignalSourceBuild placeSource(Team team, int tx, int ty, String code, int ch) {
        SignalSource.SignalSourceBuild sb = (SignalSource.SignalSourceBuild) place(blkSource, team, tx, ty);
        sb.signal = new Signal(code);
        sb.channel = ch;
        SignalSource.markDirty();
        return sb;
    }

    static SignalJammer.SignalJammerBuild placeJammer(Team team, int tx, int ty, int jamCh) {
        SignalJammer.SignalJammerBuild jb = (SignalJammer.SignalJammerBuild) place(blkJammer, team, tx, ty);
        jb.jamChannel = jamCh;
        SignalJammer.markDirty();
        return jb;
    }

    static void testCorridorsAndGeo() {
        System.out.println("[1] Phase 2A: 4 条解析走廊、逆行轨迹、8s 防贴脸下限与 GEO 任意悬停");
        bootstrapWorld(300, 300);
        float worldW = Vars.world.unitWidth(), worldH = Vars.world.unitHeight();
        float tx = 1640f, ty = 920f;
        SatelliteManager.OrbitSolution sol = new SatelliteManager.OrbitSolution();

        int[] movingOrbits = {SatelliteConsole.ORBIT_LEO, SatelliteConsole.ORBIT_MEO, SatelliteConsole.ORBIT_SSO};
        boolean allPass = true;
        float maxErr = 0f;
        for (int orb : movingOrbits) {
            float inset = SatelliteManager.scanInset(orb);
            float duPerSec = 60f / SatelliteManager.orbitPeriod(orb);
            for (int c = 0; c < SatelliteManager.CORRIDOR_COUNT; c++) {
                SatelliteManager.solveCorridor(orb, tx, ty, c, worldW, worldH, inset, 15f, sol);
                float uAtTarget = sol.uLaunch + sol.orbitDir * sol.leadSec * duPerSec;
                float px = SatelliteManager.scanXAt(orb, uAtTarget, sol.waveOffset, worldW, inset);
                float py = SatelliteManager.scanYAt(orb, uAtTarget, sol.waveOffset, worldH, inset);
                float err = Mathf.dst(px, py, tx, ty);
                if (err > maxErr) maxErr = err;
                if (err > 0.5f) allPass = false;
                boolean wantNeg = (orb == SatelliteConsole.ORBIT_SSO)
                        ? (c == SatelliteManager.CORRIDOR_SE || c == SatelliteManager.CORRIDOR_SW)
                        : (c == SatelliteManager.CORRIDOR_NW || c == SatelliteManager.CORRIDOR_SW);
                if ((sol.orbitDir < 0) != wantNeg) allPass = false;
            }
        }
        check("LEO/MEO/SSO × 4 走廊解析求解精准过顶 (<0.5px) 且顺逆行方向正确",
                allPass, "maxErr=" + maxErr + "px");

        // 8s 防贴脸下限校验
        SatelliteManager.solveCorridor(SatelliteConsole.ORBIT_LEO, tx, ty, SatelliteManager.CORRIDOR_NW,
                worldW, worldH, SatelliteManager.scanInset(SatelliteConsole.ORBIT_LEO), 1f, sol);
        check("防贴脸下限：请求 1s 前置被夹取至 >= 8s 且保留逆行 dir=-1",
                sol.leadSec >= SatelliteManager.MIN_LEAD_SEC - 1e-4f && sol.orbitDir == -1,
                "lead=" + sol.leadSec + " dir=" + sol.orbitDir);

        // 逆行轨迹采样与最近点命中校验
        SatelliteTrajectory.TrackHit hit = new SatelliteTrajectory.TrackHit();
        float du = 60f / SatelliteManager.orbitPeriod(SatelliteConsole.ORBIT_LEO);
        boolean hitOk = SatelliteTrajectory.nearestPointOnTrack(
                SatelliteConsole.ORBIT_LEO, sol.uLaunch, sol.waveOffset, sol.orbitDir,
                0f, sol.leadSec + 10f, du, worldW, worldH,
                SatelliteManager.scanInset(SatelliteConsole.ORBIT_LEO), tx, ty, 30f, hit);
        check("逆行轨迹 nearestPointOnTrack 精准命中自定义过顶目标点与时刻",
                hitOk && Math.abs(hit.tSec - sol.leadSec) < 1.0f && Mathf.dst(hit.x, hit.y, tx, ty) < 8f,
                "hit=" + hitOk + " tSec=" + hit.tSec + " lead=" + sol.leadSec);

        // GEO 任意悬停点 + 角落全图覆盖半径校验
        SatelliteManager.solveCorridor(SatelliteConsole.ORBIT_GEO, 120f, 120f, SatelliteManager.CORRIDOR_NE,
                worldW, worldH, 0f, 0f, sol);
        SatelliteManager.SatelliteRecord geoRec = new SatelliteManager.SatelliteRecord();
        geoRec.unitId = 901;
        geoRec.channel = 1;
        geoRec.orbit = SatelliteConsole.ORBIT_GEO;
        geoRec.code = "GEO1";
        geoRec.phase = sol.uLaunch;
        geoRec.type = SatelliteLauncher.TYPE_SIGNAL;
        geoRec.geoX = sol.geoX;
        geoRec.geoY = sol.geoY;
        float gx = SatelliteManager.geoX(geoRec, worldW, worldH);
        float gy = SatelliteManager.geoY(geoRec, worldW, worldH);
        float covR = SatelliteManager.coverageRadius(geoRec);
        float farCornerDst = Mathf.dst(gx, gy, worldW, worldH);
        check("GEO 自定义悬停点落位角落且 coverageRadius(rec) 仍覆盖最远对角",
                Math.abs(gx - 120f) < 1f && Math.abs(gy - 120f) < 1f && covR > farCornerDst,
                "pos=(" + gx + "," + gy + ") covR=" + covR + " farCorner=" + farCornerDst);
    }

    static void testTotSalvoAndPersistence() throws Exception {
        System.out.println("[2] Phase 2A: TOT 齐射规划、多台对齐、井口预热与 v6 存档/广播对称");
        bootstrapWorld(200, 200);
        float w = Vars.world.unitWidth(), h = Vars.world.unitHeight();

        SatelliteManager.TotSchedule badTot = SatelliteManager.solveTotSchedule(SatelliteConsole.ORBIT_LEO, 5f, w, h);
        SatelliteManager.TotSchedule goodTot = SatelliteManager.solveTotSchedule(SatelliteConsole.ORBIT_LEO, 45f, w, h);
        check("TOT 不可行时拒绝 (<8s)，可行时 launchWait + lead == totSec",
                !badTot.feasible && goodTot.feasible
                        && Math.abs(goodTot.launchWaitSec + goodTot.leadSec - 45f) < 0.01f,
                "bad=" + badTot.feasible + " good=(" + goodTot.launchWaitSec + "+" + goodTot.leadSec + ")");

        // 放置两套发射系统：信号 AAAA (Hub A + Console A) 与 BBBB (Hub B + Console B)
        placeSource(Team.sharded, 10, 10, "AAAA", 1);
        SatelliteLauncher.SatelliteLauncherBuild hubA = (SatelliteLauncher.SatelliteLauncherBuild) place(blkLauncher, Team.sharded, 12, 10);
        SatelliteConsole.SatelliteConsoleBuild conA = (SatelliteConsole.SatelliteConsoleBuild) place(blkConsole, Team.sharded, 16, 10);
        conA.selectedSignal = "AAAA";
        hubA.produced = true;
        hubA.lockedType = SatelliteLauncher.TYPE_SIGNAL;
        hubA.battery = SatelliteLauncher.LAUNCH_POWER;
        hubA.liquids.add(Liquids.oil, 5000f);

        placeSource(Team.sharded, 40, 10, "BBBB", 2);
        SatelliteLauncher.SatelliteLauncherBuild hubB = (SatelliteLauncher.SatelliteLauncherBuild) place(blkLauncher, Team.sharded, 42, 10);
        SatelliteConsole.SatelliteConsoleBuild conB = (SatelliteConsole.SatelliteConsoleBuild) place(blkConsole, Team.sharded, 46, 10);
        conB.selectedSignal = "BBBB";
        hubB.produced = true;
        hubB.lockedType = SatelliteLauncher.TYPE_SIGNAL;
        hubB.battery = SatelliteLauncher.LAUNCH_POWER;
        hubB.liquids.add(Liquids.oil, 5000f);

        boolean armedA = conA.armSchedule(true, 900f, 900f, SatelliteManager.CORRIDOR_NE,
                SatelliteConsole.TIMING_TOT, 45f, SatelliteConsole.ORBIT_LEO);
        SatelliteConsole.SatelliteConsoleBuild partner = conB.findActiveSalvoPartner();
        boolean synced = conB.syncToSalvo(partner);
        check("多台控制台「对齐齐射」自动复制目标点、错开走廊并同步过顶 ETA",
                armedA && partner == conA && synced
                        && conB.planHasTarget && Math.abs(conB.planTargetX - 900f) < 1f
                        && conB.planCorridor != conA.planCorridor
                        && conB.planTimingMode == SatelliteConsole.TIMING_TOT
                        && Math.abs(conB.planDelaySec - conA.scheduleArrivalRemainingSec()) < 0.2f,
                "armedA=" + armedA + " corrA=" + conA.planCorridor + " corrB=" + conB.planCorridor
                        + " eta=" + conB.planDelaySec);

        // 井口 5 秒预热窗口 + 倒计时归零自动点火
        conA.scheduleRemainingTicks = 4f * 60f;
        boolean preheat = conA.isPreheating();
        conA.scheduleRemainingTicks = 1f;
        conA.updateTile();
        check("定时排程最后 5s 触发井口预热，归零时自动点火发射入轨",
                preheat && !conA.scheduleActive && SatelliteManager.launchedCount(Team.sharded) == 1,
                "preheat=" + preheat + " active=" + conA.scheduleActive
                        + " launched=" + SatelliteManager.launchedCount(Team.sharded));

        // 控制台 v6 存档写入/读回字节级对称性（含逆行轨道/ECM冷却/LOIC教范/排程字段）
        SatelliteManager.SatelliteRecord launched = SatelliteManager.satellites(Team.sharded).first();
        launched.waveOffset = 1.2345f;
        launched.orbitDir = -1;
        launched.ecmCooldown = 1800f;
        launched.loicPriority = LoicWeapon.PRIO_SEAD;
        conA.setLaunchPlan(true, 640f, 720f, SatelliteManager.CORRIDOR_SW, SatelliteConsole.TIMING_TOT, 60f);
        conA.scheduleActive = true;
        conA.scheduleRemainingTicks = 900f;
        conA.scheduleLeadSec = 18f;
        conA.scheduleOrbit = SatelliteConsole.ORBIT_MEO;

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        conA.write(new Writes(new DataOutputStream(baos)));
        byte[] saved = baos.toByteArray();

        // 18 字段 encodeState/applyState 校验
        java.lang.reflect.Method encM = SatelliteManager.class.getDeclaredMethod("encodeState", Team.class);
        encM.setAccessible(true);
        String encoded = (String) encM.invoke(null, Team.sharded);
        SatelliteManager.reset();
        SatelliteManager.applyState(encoded);
        SatelliteManager.SatelliteRecord netRec = SatelliteManager.satellites(Team.sharded).first();
        check("v6 sat-state 编码/解码无损保留 waveOffset/orbitDir/ecmCooldown/loicPriority",
                netRec != null && Math.abs(netRec.waveOffset - 1.2345f) < 1e-4f
                        && netRec.orbitDir == -1
                        && Math.abs(netRec.ecmCooldown - 1800f) < 1f
                        && netRec.loicPriority == LoicWeapon.PRIO_SEAD,
                "dir=" + (netRec == null ? 0 : netRec.orbitDir) + " prio=" + (netRec == null ? -1 : netRec.loicPriority));

        // 读回 v6 存档块并校验剩余字节为 0（严格对齐）
        SatelliteManager.reset();
        SatelliteConsole.SatelliteConsoleBuild conRead = (SatelliteConsole.SatelliteConsoleBuild) place(blkConsole, Team.sharded, 70, 10);
        ByteArrayInputStream bais = new ByteArrayInputStream(saved);
        conRead.read(new Reads(new DataInputStream(bais)), conA.version());
        SatelliteManager.SatelliteRecord diskRec = SatelliteManager.satellites(Team.sharded).first();
        check("控制台 v6 存档读写完全对称且字节流精确消费 (available=0)",
                bais.available() == 0 && conRead.planHasTarget && conRead.scheduleActive
                        && conRead.planCorridor == SatelliteManager.CORRIDOR_SW
                        && Math.abs(conRead.scheduleRemainingTicks - 900f) < 1f
                        && diskRec != null && diskRec.orbitDir == -1 && diskRec.loicPriority == LoicWeapon.PRIO_SEAD,
                "leftBytes=" + bais.available() + " corr=" + conRead.planCorridor);
    }

    static void testNarrowBroadJammerAndLocator() {
        System.out.println("[3] Phase 2B: 窄宽带干扰倍率与定位器受干扰降级/致盲");
        bootstrapWorld(120, 120);
        check("SignalJammer 窄带 1.35x / 宽带 0.75x 倍率常量正确",
                Math.abs(SignalJammer.strengthMultiplier(1) - 1.35f) < 1e-4f
                        && Math.abs(SignalJammer.strengthMultiplier(SignalJammer.ALL) - 0.75f) < 1e-4f,
                "narrow=" + SignalJammer.strengthMultiplier(1)
                        + " broad=" + SignalJammer.strengthMultiplier(SignalJammer.ALL));

        SignalJammer.SignalJammerBuild jb = placeJammer(Team.crux, 50, 50, 1);
        float narrowJam = SignalChannel.jammerAt(1, 52 * 8f, 50 * 8f);
        jb.jamChannel = SignalJammer.ALL;
        SignalJammer.markDirty();
        float broadJam = SignalChannel.jammerAt(1, 52 * 8f, 50 * 8f);
        float ratio = narrowJam / Math.max(0.001f, broadJam);
        check("实机干扰场强度比严格满足 1.35 / 0.75 = 1.80",
                Math.abs(ratio - (1.35f / 0.75f)) < 0.02f,
                "narrow=" + narrowJam + " broad=" + broadJam + " ratio=" + ratio);

        float fullRange = SatelliteLocator.computeEffectiveRangeTiles(0f, 0f);
        float blindRange = SatelliteLocator.computeEffectiveRangeTiles(0f, 15f);
        float midRange = SatelliteLocator.computeEffectiveRangeTiles(1.65f, 15f);
        float strongRange = SatelliteLocator.computeEffectiveRangeTiles(5.0f, 15f);
        check("SatelliteLocator 探测半径：无干扰 80t、致盲 0t、半衰减 ~60t、强信号 80t",
                Math.abs(fullRange - 80f) < 0.01f && blindRange == 0f
                        && midRange > 58f && midRange < 62f && Math.abs(strongRange - 80f) < 0.01f,
                "full=" + fullRange + " blind=" + blindRange + " mid=" + midRange + " strong=" + strongRange);
    }

    static void testAsatPassiveEcmAndLoicCounterplay() {
        System.out.println("[4] Phase 2B: 高价值星被动 ECM 诱饵、18s 应急维持、LOIC 干扰穹顶与 SEAD 教范");
        bootstrapWorld(160, 160);

        // 18s 应急上行维持窗口（含信号中继器不断链续命与超期自动解绑回归）
        SignalSource.SignalSourceBuild src = placeSource(Team.sharded, 20, 20, "EMRG", 1);
        SignalRelay.SignalRelayBuild relay = (SignalRelay.SignalRelayBuild) place(blkRelay, Team.sharded, 22, 20);
        relay.selectedSource = "EMRG";
        Unit commSat = SatelliteUnits.signalMeo.spawn(Team.sharded, 20 * 8f, 20 * 8f);
        SatelliteManager.restoreRecord(Team.sharded, commSat.id, 1, SatelliteConsole.ORBIT_MEO,
                "EMRG", 0.25f, SatelliteLauncher.TYPE_SIGNAL, 5f, true, true);
        boolean liveBefore = SignalChannel.hasUplink(Team.sharded, "EMRG");
        // 摧毁地面信号源
        src.tile.remove();
        SignalSource.markDirty();
        relay.updateTile();
        boolean relayKeptInGrace = "EMRG".equals(relay.selectedSource) && relay.active;
        boolean inGrace = SignalChannel.hasUplink(Team.sharded, "EMRG");
        float graceSec = SignalChannel.graceRemainingSec(Team.sharded, "EMRG");
        Time.time += SignalChannel.UPLINK_GRACE_TICKS + 10f;
        boolean afterGrace = SignalChannel.hasUplink(Team.sharded, "EMRG");
        relay.updateTile();
        boolean relayClearedAfter = relay.selectedSource == null && !relay.active;
        check("地面最后信号源被毁后，通信星维持 18s 应急窗口（中继器保链激活）并在超期后失效解绑",
                liveBefore && inGrace && graceSec > 17f && relayKeptInGrace && !afterGrace && relayClearedAfter,
                "before=" + liveBefore + " inGrace=" + inGrace + " graceSec=" + graceSec
                        + " relayInGrace=" + relayKeptInGrace + " after=" + afterGrace + " relayCleared=" + relayClearedAfter);

        // 被动 ECM 诱饵资格与触发测试
        SatelliteManager.SatelliteRecord leoSig = new SatelliteManager.SatelliteRecord();
        leoSig.unitId = 10;
        leoSig.channel = 1;
        leoSig.orbit = SatelliteConsole.ORBIT_LEO;
        leoSig.code = "X";
        leoSig.type = SatelliteLauncher.TYPE_SIGNAL;
        SatelliteManager.SatelliteRecord meoRec = SatelliteManager.recordOf(commSat.id);
        check("高价值星被动 ECM 资格：LEO 信号星无、MEO/GEO/LOIC 有",
                !SatelliteManager.hasPassiveEcm(leoSig) && SatelliteManager.hasPassiveEcm(meoRec),
                "leo=" + SatelliteManager.hasPassiveEcm(leoSig) + " meo=" + SatelliteManager.hasPassiveEcm(meoRec));

        // 敌方 ASAT 锁定 sharded MEO 至 92% 时触发被动 ECM
        placeSource(Team.crux, 22, 22, "AA01", 2);
        AsatInterceptor.AsatInterceptorBuild asat = (AsatInterceptor.AsatInterceptorBuild) place(blkAsat, Team.crux, 24, 22);
        asat.selectedSignal = "AA01";
        arc.struct.Seq<Unit> intelList = new arc.struct.Seq<>();
        intelList.add(commSat);
        SatelliteIntel.publish(Team.crux, "AA01", 999L, intelList, Time.time);
        asat.target = commSat;
        asat.targetPos.set(commSat.x, commSat.y);
        asat.rotation = asat.angleTo(commSat);
        asat.shootWarmup = 1f;
        asat.lockTimer = asat.lockTime() * 0.92f;
        meoRec.ecmCooldown = 0f;
        // 推进真实炮塔帧，触发 >=90% 自动被动 ECM
        asat.updateTile();
        check("ASAT 锁定 >= 90% 时高价值星自动释放被动 ECM：清空锁定、致盲 3.5s 并进入 45s 冷却",
                asat.lockTimer == 0f && asat.ecmBlindTimer > 3.0f * 60f
                        && meoRec.ecmCooldown >= SatelliteManager.ECM_COOLDOWN_TICKS - 5f,
                "lock=" + asat.lockTimer + " blind=" + (asat.ecmBlindTimer / 60f)
                        + "s cd=" + (meoRec.ecmCooldown / 60f) + "s");

        // LOIC 干扰穹顶 + SEAD 建筑分级（值越小优先级越高：定位器 0 < 干扰器 1 < 反星塔 2 < 信号源 3 < 墙 4）
        placeJammer(Team.crux, 80, 80, 3); // 窄带 ch3: 中心 99 * 1.35 = 133.65 >= 22
        SatelliteManager.SatelliteRecord loicCh3 = new SatelliteManager.SatelliteRecord();
        loicCh3.channel = 3;
        loicCh3.type = SatelliteLauncher.TYPE_ION;
        boolean jammedCenter = LoicWeapon.isGroundJammedFor(loicCh3, 80 * 8f, 80 * 8f);
        boolean cleanFar = !LoicWeapon.isGroundJammedFor(loicCh3, 120 * 8f, 120 * 8f);
        SatelliteLocator.SatelliteLocatorBuild bLoc = (SatelliteLocator.SatelliteLocatorBuild) place(blkLocator, Team.crux, 90, 90);
        bLoc.reporting = true;
        Building bJam = placeJammer(Team.crux, 93, 90, 2);
        Building bAsat = place(blkAsat, Team.crux, 96, 90);
        Building bSrc = place(blkSource, Team.crux, 99, 90);
        Building bWall = place(Blocks.copperWall, Team.crux, 102, 90);
        boolean seadOrder = LoicWeapon.seadBuildingRank(bLoc) < LoicWeapon.seadBuildingRank(bJam)
                && LoicWeapon.seadBuildingRank(bJam) < LoicWeapon.seadBuildingRank(bAsat)
                && LoicWeapon.seadBuildingRank(bAsat) < LoicWeapon.seadBuildingRank(bSrc)
                && LoicWeapon.seadBuildingRank(bSrc) < LoicWeapon.seadBuildingRank(bWall);
        check("LOIC 敌方干扰穹顶屏蔽地面目标 (≥22) 且 SEAD 优先级顺序严格正确 (0<1<2<3<4)",
                jammedCenter && cleanFar && seadOrder,
                "jammed=" + jammedCenter + " farClean=" + cleanFar + " seadOrder=" + seadOrder);
    }

    static void testAutoHopAndDetectorDf() throws Exception {
        System.out.println("[5] Phase 2B: 信号源自动跳频同步卫星 + 检测器被动测向 (±18° 零迷雾泄露)");
        bootstrapWorld(120, 120);

        SignalSource.SignalSourceBuild src = placeSource(Team.sharded, 40, 40, "HOP1", 1);
        src.autoHop = true;
        Unit sat = SatelliteUnits.signalLeo.spawn(Team.sharded, 40 * 8f, 40 * 8f);
        SatelliteManager.restoreRecord(Team.sharded, sat.id, 1, SatelliteConsole.ORBIT_LEO,
                "HOP1", 0.3f, SatelliteLauncher.TYPE_SIGNAL, 5f, true, true);

        // 在旁边放一台敌方窄带信道 1 干扰器
        SignalJammer.SignalJammerBuild enemyJam = placeJammer(Team.crux, 45, 40, 1);

        for (int i = 0; i < 35; i++) {
            src.updateTile();
        }
        SatelliteManager.SatelliteRecord satRec = SatelliteManager.recordOf(sat.id);
        check("信号源开启自动跳频受扰后自动切到干净信道、进入 12s 冷却并同步在轨卫星信道",
                src.channel != 1 && src.hopCooldown > 10f * 60f
                        && satRec != null && satRec.channel == src.channel,
                "newCh=" + src.channel + " satCh=" + (satRec == null ? -1 : satRec.channel)
                        + " cd=" + (src.hopCooldown / 60f) + "s");

        // SignalSource v2 存档读写 autoHop 校验
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        src.write(new Writes(new DataOutputStream(baos)));
        SignalSource.SignalSourceBuild srcRead = (SignalSource.SignalSourceBuild) place(blkSource, Team.sharded, 80, 80);
        srcRead.autoHop = false;
        ByteArrayInputStream bais = new ByteArrayInputStream(baos.toByteArray());
        srcRead.read(new Reads(new DataInputStream(bais)), src.version());
        check("SignalSource v2 存档无损持久化 autoHop 与信道",
                bais.available() == 0 && srcRead.autoHop && srcRead.channel == src.channel,
                "autoHop=" + srcRead.autoHop + " ch=" + srcRead.channel);

        // SignalDetector 被动测向（敌方干扰器在正东 +5 格）
        Vec2 dir = new Vec2();
        float dfStrength = SignalDetector.computeJammerBearing(Team.sharded, 40 * 8f, 40 * 8f, dir);
        float angleDeg = dir.angle();
        // 关闭干扰器后应清零
        enemyJam.enabled = false;
        Vec2 dirOff = new Vec2();
        float dfOff = SignalDetector.computeJammerBearing(Team.sharded, 40 * 8f, 40 * 8f, dirOff);
        check("SignalDetector 被动测向精准指向正东干扰源 (0°±1°) 且干扰停机时归零",
                dfStrength > SignalDetector.DF_TRIGGER_JAM
                        && Math.abs(dir.x - 1f) < 0.02f && Math.abs(dir.y) < 0.02f
                        && dfOff == 0f && dirOff.isZero(),
                "jam=" + dfStrength + " angle=" + angleDeg + " off=" + dfOff);
    }

    public static void main(String[] args) throws Exception {
        testCorridorsAndGeo();
        testTotSalvoAndPersistence();
        testNarrowBroadJammerAndLocator();
        testAsatPassiveEcmAndLoicCounterplay();
        testAutoHopAndDetectorDf();
        System.out.println("=== Phase 2 实测结果: 通过 " + passed + " / 失败 " + failed + " ===");
        if (failed > 0) System.exit(1);
    }
}
