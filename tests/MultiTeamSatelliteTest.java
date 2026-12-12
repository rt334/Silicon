import arc.Core;
import arc.math.Mathf;
import arc.struct.Seq;
import arc.util.I18NBundle;
import arc.util.Time;
import mindustry.Vars;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.Liquids;
import mindustry.core.ContentLoader;
import mindustry.core.GameState;
import mindustry.core.World;
import mindustry.entities.units.WeaponMount;
import mindustry.game.Gamemode;
import mindustry.game.Rules;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Groups;
import mindustry.gen.Teamc;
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
import silicon.world.blocks.signal.SignalJammer;
import silicon.world.blocks.signal.SignalRelay;
import silicon.world.blocks.signal.SignalSource;
import silicon.world.meta.Signal;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 多队伍卫星与信号系统实测（直接链接真实模组类与 Mindustry v160.5 引擎类）：
 * 覆盖 3 个对抗队伍（sharded / crux / malis）+ derelict，验证：
 *  1. 同编码（"AAAA"）跨队完全隔离：信号源 / 中继 / 1:1 控制台-中枢绑定 / 卫星发射 / 在轨重绑；
 *  2. 跨队信号干扰器（SignalJammer）真实压制敌我同信道链路；
 *  3. 多队 LOIC 索敌与开火隔离：只打敌队建筑与敌队低轨星（LEO/SSO），绝不误伤己方/MEO/GEO/derelict，三队双向对称；
 *  4. 卫星定位器（SatelliteLocator）+ 反卫星拦截塔（AsatInterceptor）跨队情报隔离与真实击落；
 *  5. 敌星转友方时 SatelliteIntel 自动过滤，不再残留敌情列表；
 *  6. 建筑换队（changeTeam）实测：Launcher 迁移 readyLaunchers、Console/Locator/ASAT/Relay 清空绑定与活跃态、Source 切换分队缓存；
 *  7. 视距/情报边界防护：SatelliteTrajectory.canPreview、SatelliteUnits.canShowLoicTelemetry、Console.toggleLoic/retire 跨队拒绝；
 *  8. 沙盒模式多队放宽判据：isSandboxTarget 仅放行 targetSatellite，绝不误伤本队真卫星。
 */
public class MultiTeamSatelliteTest {
    private static int passed = 0;
    private static int failed = 0;

    private static SignalSource blkSource;
    private static SignalRelay blkRelay;
    private static SignalJammer blkJammer;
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

    /** 引导最小化无头 Mindustry 世界与模组方块/卫星内容 */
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
            blkLocator = new SatelliteLocator("satellite-locator");
            blkAsat = new AsatInterceptor("asat-interceptor");
            blkLauncher = new SatelliteLauncher("satellite-launcher");
            blkConsole = new SatelliteConsole("satellite-console");
            blkSource.init();
            blkRelay.init();
            blkJammer.init();
            blkLocator.init();
            blkAsat.init();
            blkLauncher.init();
            blkConsole.init();
            SatelliteUnits.signalLeo.init();
            SatelliteUnits.signalMeo.init();
            SatelliteUnits.signalGeo.init();
            SatelliteUnits.testSso.init();
            SatelliteUnits.ionLeo.init();
            SatelliteUnits.targetSatellite.init();
        }

        Groups.init();
        SatelliteManager.reset();
        SignalSource.markDirty();
        SignalRelay.markDirty();
        SignalJammer.markDirty();

        Vars.world = new World();
        Tiles tiles = new Tiles(mapW, mapH);
        for (int x = 0; x < mapW; x++) {
            for (int y = 0; y < mapH; y++) {
                tiles.set(x, y, new Tile(x, y, Blocks.stone.id, (short) 0, (short) 0));
            }
        }
        Vars.world.tiles = tiles;
        Vars.indexer = new mindustry.ai.BlockIndexer();
        Vars.controlPath = new mindustry.ai.ControlPathfinder();
        Vars.pathfinder = new mindustry.ai.Pathfinder();
        arc.Events.fire(new mindustry.game.EventType.WorldLoadEvent());
        Time.time = 1000f;
        Time.delta = 1f;
    }

    /** 在世界指定格放置真实建筑并接入满供电电网 */
    static <T extends Building> T placePowered(mindustry.world.Block block, Team team, int tx, int ty) {
        Tile tile = Vars.world.tile(tx, ty);
        tile.setBlock(block, team, 0);
        Building b = tile.build;
        if (b == null) throw new IllegalStateException("Failed to place " + block.name + " at " + tx + "," + ty);
        if (!b.isAdded()) b.add();
        if (b.power != null) {
            PowerGraph g = new PowerGraph();
            g.add(b);
            b.power.status = 1f;
        }
        return (T) b;
    }

    static SignalSource.SignalSourceBuild placeSource(Team team, int tx, int ty, String code, int channel) {
        SignalSource.SignalSourceBuild sb = placePowered(blkSource, team, tx, ty);
        sb.signal = new Signal(code);
        sb.channel = channel;
        SignalSource.markDirty();
        return sb;
    }

    static SatelliteLauncher.SatelliteLauncherBuild placeReadyLauncher(Team team, int tx, int ty, int lockedType, float oil) {
        SatelliteLauncher.SatelliteLauncherBuild lb = placePowered(blkLauncher, team, tx, ty);
        lb.selectedType = lockedType;
        lb.lockedType = lockedType;
        lb.produced = true;
        lb.battery = SatelliteLauncher.LAUNCH_POWER;
        lb.liquids.add(Liquids.oil, oil);
        SatelliteManager.addReady(lb);
        try {
            Field regField = SatelliteLauncher.SatelliteLauncherBuild.class.getDeclaredField("registered");
            regField.setAccessible(true);
            regField.setBoolean(lb, true);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return lb;
    }

    static void setField(Object target, String name, Object val) {
        try {
            Class<?> c = target.getClass();
            while (c != null) {
                try {
                    Field f = c.getDeclaredField(name);
                    f.setAccessible(true);
                    f.set(target, val);
                    return;
                } catch (NoSuchFieldException ignored) {
                    c = c.getSuperclass();
                }
            }
            throw new NoSuchFieldException(name);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static Object invokeProtected(Object target, String method, Class<?>[] types, Object... args) {
        try {
            Class<?> c = target.getClass();
            while (c != null) {
                try {
                    Method m = c.getDeclaredMethod(method, types);
                    m.setAccessible(true);
                    return m.invoke(target, args);
                } catch (NoSuchMethodException ignored) {
                    c = c.getSuperclass();
                }
            }
            throw new NoSuchMethodException(method);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== Silicon 模组多队伍实测（3 队对抗 + derelict）===");
        bootstrapWorld(120, 120);

        // ---------------------------------------------------------------------
        // 场景 1：sharded 与 crux 使用完全相同的信号编码 "AAAA"，验证信号/绑定/发射/重绑全隔离
        // ---------------------------------------------------------------------
        System.out.println("\n[1] 同编码 \"AAAA\" 跨队隔离与并发发射");
        SignalSource.SignalSourceBuild srcA = placeSource(Team.sharded, 20, 20, "AAAA", 1);
        SignalSource.SignalSourceBuild srcA2 = placeSource(Team.sharded, 20, 32, "A222", 2);
        SatelliteLauncher.SatelliteLauncherBuild hubA = placeReadyLauncher(Team.sharded, 24, 20, SatelliteLauncher.TYPE_ION, 5000f);
        SatelliteConsole.SatelliteConsoleBuild conA = placePowered(blkConsole, Team.sharded, 16, 20);
        conA.selectedSignal = "AAAA";
        conA.selectedOrbit = SatelliteConsole.ORBIT_LEO;

        // crux 在相邻同区域也放同名编码 "AAAA" 的源、中枢、控制台（刻意放在 A 的覆盖圈旁边甚至重叠位置！）
        SignalSource.SignalSourceBuild srcB = placeSource(Team.crux, 22, 24, "AAAA", 1);
        SatelliteLauncher.SatelliteLauncherBuild hubB = placeReadyLauncher(Team.crux, 26, 24, SatelliteLauncher.TYPE_SIGNAL, 5000f);
        SatelliteConsole.SatelliteConsoleBuild conB = placePowered(blkConsole, Team.crux, 18, 24);
        conB.selectedSignal = "AAAA";
        conB.selectedOrbit = SatelliteConsole.ORBIT_LEO;

        // malis 第三队放一个信号源 "CCCC" + 就绪 MEO 信号星 + LOIC
        SignalSource.SignalSourceBuild srcC = placeSource(Team.malis, 80, 80, "CCCC", 3);
        SatelliteLauncher.SatelliteLauncherBuild hubC = placeReadyLauncher(Team.malis, 84, 80, SatelliteLauncher.TYPE_SIGNAL, 6000f);
        SatelliteConsole.SatelliteConsoleBuild conC = placePowered(blkConsole, Team.malis, 76, 80);
        conC.selectedSignal = "CCCC";
        conC.selectedOrbit = SatelliteConsole.ORBIT_MEO;

        conA.refreshBinding();
        conB.refreshBinding();
        conC.refreshBinding();
        check("同编码重叠区 sharded 仅绑定己方中枢（无 MULTI_HUB）",
                conA.bindingKey() == null && conA.boundHub() == hubA,
                "binding=" + conA.bindingKey() + ", hub=" + (conA.boundHub() == hubA));
        check("同编码重叠区 crux 仅绑定己方中枢（无 MULTI_HUB）",
                conB.bindingKey() == null && conB.boundHub() == hubB,
                "binding=" + conB.bindingKey() + ", hub=" + (conB.boundHub() == hubB));
        check("malis 独立绑定己方中枢",
                conC.bindingKey() == null && conC.boundHub() == hubC,
                "binding=" + conC.bindingKey());
        check("sharded 对 crux 独有编码不误判 hasLiveSource",
                !SignalChannel.hasLiveSource(Team.sharded, "CCCC") && SignalChannel.hasLiveSource(Team.malis, "CCCC"),
                "sharded(CCCC)=false, malis(CCCC)=true");

        int resA = SatelliteManager.launch(Team.sharded, "AAAA", SatelliteConsole.ORBIT_LEO, conA.x, conA.y);
        int resB = SatelliteManager.launch(Team.crux, "AAAA", SatelliteConsole.ORBIT_LEO, conB.x, conB.y);
        int resC = SatelliteManager.launch(Team.malis, "CCCC", SatelliteConsole.ORBIT_MEO, conC.x, conC.y);
        check("三队并发发射均成功",
                resA == SatelliteManager.LAUNCH_OK && resB == SatelliteManager.LAUNCH_OK && resC == SatelliteManager.LAUNCH_OK,
                "resA=" + resA + " resB=" + resB + " resC=" + resC);
        check("三队在轨名册各自严格为 1 且互不串队",
                SatelliteManager.launchedCount(Team.sharded) == 1
                        && SatelliteManager.launchedCount(Team.crux) == 1
                        && SatelliteManager.launchedCount(Team.malis) == 1,
                "counts=" + SatelliteManager.launchedCount(Team.sharded) + "/"
                        + SatelliteManager.launchedCount(Team.crux) + "/"
                        + SatelliteManager.launchedCount(Team.malis));

        SatelliteManager.SatelliteRecord recA = SatelliteManager.satellites(Team.sharded).first();
        SatelliteManager.SatelliteRecord recB = SatelliteManager.satellites(Team.crux).first();
        SatelliteManager.SatelliteRecord recC = SatelliteManager.satellites(Team.malis).first();
        Unit satA_loic = Groups.unit.getByID(recA.unitId);
        Unit satB_leo = Groups.unit.getByID(recB.unitId);
        Unit satC_meo = Groups.unit.getByID(recC.unitId);

        check("sharded 发射为 LOIC、crux 为 LEO、malis 为 MEO 且队伍正确",
                satA_loic != null && satA_loic.type == SatelliteUnits.ionLeo && satA_loic.team == Team.sharded
                        && satB_leo != null && satB_leo.type == SatelliteUnits.signalLeo && satB_leo.team == Team.crux
                        && satC_meo != null && satC_meo.type == SatelliteUnits.signalMeo && satC_meo.team == Team.malis,
                "types=" + satA_loic.type.name + "/" + satB_leo.type.name + "/" + satC_meo.type.name);

        // 跨队在轨重绑必须被拒绝：sharded 无法重绑 crux 卫星，也不能把己星重绑到 malis 独有编码 "CCCC"
        check("rebindSignal 拒绝跨队操作敌星",
                !SatelliteManager.rebindSignal(Team.sharded, recB.unitId, "A222") && "AAAA".equals(recB.code),
                "crux code still=" + recB.code);
        check("rebindSignal 拒绝绑定他队独有编码",
                !SatelliteManager.rebindSignal(Team.sharded, recA.unitId, "CCCC") && "AAAA".equals(recA.code),
                "sharded code still=" + recA.code);
        check("rebindSignal 允许本队重绑到本队存活编码 A222",
                SatelliteManager.rebindSignal(Team.sharded, recA.unitId, "A222")
                        && "A222".equals(recA.code) && recA.channel == 2,
                "sharded code=" + recA.code + " ch=" + recA.channel);

        // ---------------------------------------------------------------------
        // 场景 2：跨队 SignalJammer 压制 + 同编码卫星覆盖分队隔离
        // ---------------------------------------------------------------------
        System.out.println("\n[2] 跨队干扰器压制与卫星覆盖隔离");
        satB_leo.set(60 * 8f, 60 * 8f);
        recB.phase = 0.5f; // presence = 1.0
        float cruxSatEffBefore = SatelliteManager.satelliteStrengthAt(Team.crux, "AAAA", 60 * 8f, 60 * 8f);
        float shardedSatEffOnCruxCode = SatelliteManager.satelliteStrengthAt(Team.sharded, "AAAA", 60 * 8f, 60 * 8f);
        check("crux 的 AAAA 卫星不给 sharded 的同名 AAAA 提供覆盖",
                cruxSatEffBefore > 5f && shardedSatEffOnCruxCode == 0f,
                "crux=" + cruxSatEffBefore + ", sharded=" + shardedSatEffOnCruxCode);

        // sharded 在 (60,60) 放一台 1 信道干扰器，应跨队压制 crux 的 1 信道卫星
        SignalJammer.SignalJammerBuild jamA = placePowered(blkJammer, Team.sharded, 60, 60);
        jamA.jamChannel = 1;
        SignalJammer.markDirty();
        float cruxSatEffJammed = SatelliteManager.satelliteStrengthAt(Team.crux, "AAAA", 60 * 8f, 60 * 8f);
        check("sharded 的 1 信道干扰器跨队完全压制 crux 的 1 信道卫星",
                cruxSatEffJammed == 0f,
                "jammedEff=" + cruxSatEffJammed);
        jamA.enabled = false;
        float cruxSatEffRestored = SatelliteManager.satelliteStrengthAt(Team.crux, "AAAA", 60 * 8f, 60 * 8f);
        check("关闭 sharded 干扰器后 crux 卫星信号立即恢复",
                cruxSatEffRestored > 5f,
                "restoredEff=" + cruxSatEffRestored);

        // ---------------------------------------------------------------------
        // 场景 3：多队 LOIC 索敌与伤害隔离（建筑 + 低轨星 + MEO/GEO/derelict + 己方）
        // ---------------------------------------------------------------------
        System.out.println("\n[3] 多队 LOIC 索敌、开火与火控开关隔离");
        LoicWeapon loicW = (LoicWeapon) SatelliteUnits.ionLeo.weapons.first();
        float loicRange = SatelliteUnits.ION_RANGE_TILES * 8f;

        // 把 sharded 的 LOIC 放在 (50,50)
        satA_loic.set(50 * 8f, 50 * 8f);
        // 放一个极近的己方建筑、一个极近的 derelict 建筑、一个较远的 crux 建筑
        Building ownWall = placePowered(Blocks.copperWall, Team.sharded, 51, 50);
        Building derelictWall = placePowered(Blocks.copperWall, Team.derelict, 52, 50);
        Building enemyWallB = placePowered(Blocks.copperWall, Team.crux, 58, 50);
        // 把 crux LEO 放在 55,50（在射程内），malis MEO 放在 53,50（更近，但是 MEO 不能打！）
        satB_leo.set(55 * 8f, 50 * 8f);
        satC_meo.set(53 * 8f, 50 * 8f);
        // 再放一颗己方 LEO 在极近位置 (50.5, 50)，LOIC 绝不能打己方卫星
        Unit ownLeo = SatelliteUnits.signalLeo.create(Team.sharded);
        ownLeo.set(50 * 8f + 4f, 50 * 8f);
        ownLeo.add();

        // 对星开启：55 格的 crux LEO 比 58 格的 crux 墙更近，且比 53 格的 MEO（不可打）与 51/52 格的友方/derelict（不可打）更合法
        LoicWeapon.state(satA_loic.id).attackSats = true;
        LoicWeapon.state(satA_loic.id).autoFire = true;
        Teamc picked1 = (Teamc) invokeProtected(loicW, "findTarget",
                new Class<?>[]{Unit.class, float.class, float.class, float.class, boolean.class, boolean.class},
                satA_loic, satA_loic.x, satA_loic.y, loicRange, true, true);
        check("sharded LOIC 忽略极近友方星/友方建筑/derelict/敌方MEO，精准锁定敌方 LEO",
                picked1 == satB_leo,
                "picked=" + picked1);

        // 校验 checkTarget 对己方星、derelict、MEO 均判无效（返回 true），对敌方 LEO 判有效（返回 false）
        boolean invOwn = (Boolean) invokeProtected(loicW, "checkTarget",
                new Class<?>[]{Unit.class, Teamc.class, float.class, float.class, float.class},
                satA_loic, ownLeo, satA_loic.x, satA_loic.y, loicRange);
        boolean invDerelict = (Boolean) invokeProtected(loicW, "checkTarget",
                new Class<?>[]{Unit.class, Teamc.class, float.class, float.class, float.class},
                satA_loic, derelictWall, satA_loic.x, satA_loic.y, loicRange);
        boolean invMeo = (Boolean) invokeProtected(loicW, "checkTarget",
                new Class<?>[]{Unit.class, Teamc.class, float.class, float.class, float.class},
                satA_loic, satC_meo, satA_loic.x, satA_loic.y, loicRange);
        boolean invEnemyLeo = (Boolean) invokeProtected(loicW, "checkTarget",
                new Class<?>[]{Unit.class, Teamc.class, float.class, float.class, float.class},
                satA_loic, satB_leo, satA_loic.x, satA_loic.y, loicRange);
        check("checkTarget 对友方/derelict/MEO 返回失效，对敌方 LEO 返回有效",
                invOwn && invDerelict && invMeo && !invEnemyLeo,
                "own=" + invOwn + " derelict=" + invDerelict + " meo=" + invMeo + " enemyLeo=" + invEnemyLeo);

        // 关闭对星开关：LOIC 必须跳过 crux LEO，转而锁定 crux 地面建筑（仍跳过友方墙和 derelict 墙）
        LoicWeapon.state(satA_loic.id).attackSats = false;
        Teamc picked2 = (Teamc) invokeProtected(loicW, "findTarget",
                new Class<?>[]{Unit.class, float.class, float.class, float.class, boolean.class, boolean.class},
                satA_loic, satA_loic.x, satA_loic.y, loicRange, true, true);
        check("关闭对星后 sharded LOIC 跳过敌星，精准锁定敌方地面建筑",
                picked2 == enemyWallB,
                "picked=" + picked2);

        // 反向对称：malis 放一颗 LOIC，验证它能锁定 sharded 的 LOIC 和 sharded 建筑，绝不打 malis 自己的 MEO
        Unit satC_loic = SatelliteUnits.ionLeo.create(Team.malis);
        satC_loic.set(50 * 8f, 54 * 8f);
        satC_loic.add();
        SatelliteManager.restoreRecord(Team.malis, satC_loic.id, 3, SatelliteConsole.ORBIT_LEO, "CCCC", 0.5f,
                SatelliteLauncher.TYPE_ION, 5f, true, true);
        LoicWeapon.state(satC_loic.id).attackSats = true;
        Teamc pickedC = (Teamc) invokeProtected(loicW, "findTarget",
                new Class<?>[]{Unit.class, float.class, float.class, float.class, boolean.class, boolean.class},
                satC_loic, satC_loic.x, satC_loic.y, loicRange, true, true);
        check("malis LOIC 可对称锁定最近敌方低轨星（sharded LOIC / ownLeo / crux LEO）",
                pickedC instanceof Unit && ((Unit) pickedC).team != Team.malis && LoicWeapon.isLowOrbitSatellite((Unit) pickedC),
                "pickedC=" + pickedC);

        // 控制台跨队火控与退役防护：crux 控制台试图开关 sharded 的 LOIC、或退役 sharded 卫星、或退役非卫星单位，必须全部被拦截
        LoicWeapon.state(satA_loic.id).autoFire = true;
        conB.toggleLoic(satA_loic.id, true);
        check("crux 控制台无法切换 sharded LOIC 开关",
                LoicWeapon.state(satA_loic.id).autoFire,
                "sharded autoFire=" + LoicWeapon.state(satA_loic.id).autoFire);
        SatelliteManager.setAllLoic(Team.crux, Boolean.FALSE, Boolean.FALSE);
        check("crux 全域 LOIC 批处理不影响 sharded / malis 的 LOIC",
                LoicWeapon.state(satA_loic.id).autoFire && LoicWeapon.state(satC_loic.id).autoFire,
                "sharded=" + LoicWeapon.state(satA_loic.id).autoFire + " malis=" + LoicWeapon.state(satC_loic.id).autoFire);
        conB.retire(satA_loic.id);
        check("crux 控制台无法退役 sharded 卫星",
                satA_loic.isValid() && !satA_loic.dead,
                "valid=" + satA_loic.isValid());

        // ---------------------------------------------------------------------
        // 场景 4：定位器 + 反卫星拦截塔跨队情报隔离、真实击落与敌星转友方过滤
        // ---------------------------------------------------------------------
        System.out.println("\n[4] 定位器与 ASAT 跨队情报隔离、真实击落与敌星转友方过滤");
        SatelliteLocator.SatelliteLocatorBuild locA = placePowered(blkLocator, Team.sharded, 50, 50);
        locA.selectedSignal = "AAAA";
        locA.reporting = true;
        // 推进 10 tick 触发探测
        for (int i = 0; i < 10; i++) {
            Time.time += 1f;
            locA.updateTile();
        }
        Seq<Unit> intelA = SatelliteIntel.get(Team.sharded, "AAAA", Time.time);
        Seq<Unit> intelB = SatelliteIntel.get(Team.crux, "AAAA", Time.time);
        check("sharded 定位器探测到 crux LEO + malis MEO + malis LOIC，但绝不包含己方卫星",
                intelA.contains(satB_leo) && intelA.contains(satC_meo) && intelA.contains(satC_loic)
                        && !intelA.contains(satA_loic) && !intelA.contains(ownLeo),
                "intelA.size=" + intelA.size);
        check("crux 同编码 AAAA 完全收不到 sharded 定位器的情报",
                intelB.isEmpty(),
                "intelB.size=" + intelB.size);

        // sharded 与 crux 各放一座绑定 "AAAA" 的 ASAT 拦截塔（asatA 中心在 54.5,50.5；把 satC_meo 放正上方使之严格最近）
        satC_meo.set(54 * 8f + 4f, 50 * 8f + 4f);
        AsatInterceptor.AsatInterceptorBuild asatA = placePowered(blkAsat, Team.sharded, 54, 50);
        asatA.selectedSignal = "AAAA";
        asatA.charge = blkAsat.powerPerShot * 2f;
        AsatInterceptor.AsatInterceptorBuild asatB = placePowered(blkAsat, Team.crux, 54, 52);
        asatB.selectedSignal = "AAAA";
        asatB.charge = blkAsat.powerPerShot * 2f;

        invokeProtected(asatA, "findTarget", new Class<?>[0]);
        invokeProtected(asatB, "findTarget", new Class<?>[0]);
        check("sharded ASAT 锁定情报内最近敌星（malis MEO），crux 同编码 ASAT 无目标",
                asatA.target == satC_meo && asatB.target == null,
                "asatA=" + asatA.target + " asatB=" + asatB.target);

        // 验证如果被上报的目标中途转为友方（satC_meo 改队到 sharded），SatelliteIntel 与 validateTarget 立刻将其过滤
        satC_meo.team = Team.sharded;
        Time.time += 1f;
        Seq<Unit> intelAAfterFlip = SatelliteIntel.get(Team.sharded, "AAAA", Time.time);
        boolean asatAStillValid = (Boolean) invokeProtected(asatA, "validateTarget", new Class<?>[0]);
        check("敌星转为友方后 SatelliteIntel 与 ASAT.validateTarget 立即剔除，防误击友星",
                !intelAAfterFlip.contains(satC_meo) && !asatAStillValid,
                "inIntel=" + intelAAfterFlip.contains(satC_meo) + " valid=" + asatAStillValid);
        // 恢复 satC_meo 回 malis，测试 onWorldLoaded(true) 清理错队记录
        satC_meo.team = Team.sharded;
        SatelliteManager.onWorldLoaded(true);
        check("卫星实体换队后 onWorldLoaded(true) 从旧队名册移除并迁入新队名册",
                SatelliteManager.satellites(Team.malis).find(r -> r.unitId == satC_meo.id) == null
                        && SatelliteManager.satellites(Team.sharded).find(r -> r.unitId == satC_meo.id) != null,
                "malisHas=" + (SatelliteManager.satellites(Team.malis).find(r -> r.unitId == satC_meo.id) != null)
                        + " shardedHas=" + (SatelliteManager.satellites(Team.sharded).find(r -> r.unitId == satC_meo.id) != null));
        satC_meo.team = Team.malis;
        SatelliteManager.onWorldLoaded(true);

        // sharded ASAT 重新索敌并连续开火击落 satB_leo（400 HP，armor=2，每发扣 198，3 发击落）
        satC_meo.set(110 * 8f, 110 * 8f); // 移出射程让 satB_leo 成为唯一最近敌星
        satC_loic.set(110 * 8f, 110 * 8f);
        for (int i = 0; i < 10; i++) {
            Time.time += 1f;
            locA.updateTile();
        }
        invokeProtected(asatA, "findTarget", new Class<?>[0]);
        check("sharded ASAT 锁定 crux LEO", asatA.target == satB_leo, "target=" + asatA.target);
        invokeProtected(asatA, "shoot", new Class<?>[]{mindustry.entities.bullet.BulletType.class}, asatA.peekAmmo());
        float hpAfter1 = satB_leo.health;
        for (int s = 0; s < 3 && satB_leo.isValid() && !satB_leo.dead; s++) {
            asatA.charge = blkAsat.powerPerShot;
            invokeProtected(asatA, "shoot", new Class<?>[]{mindustry.entities.bullet.BulletType.class}, asatA.peekAmmo());
        }
        if (!satB_leo.isValid() || satB_leo.dead) {
            SatelliteManager.onUnitDestroyed(satB_leo);
        }
        check("sharded ASAT 击落 crux LEO 且仅清理 crux 名册，不影响 sharded/malis",
                hpAfter1 < 400f && (!satB_leo.isValid() || satB_leo.dead)
                        && SatelliteManager.launchedCount(Team.crux) == 0
                        && SatelliteManager.launchedCount(Team.sharded) >= 1,
                "hpAfter1=" + hpAfter1 + " cruxCount=" + SatelliteManager.launchedCount(Team.crux));

        // ---------------------------------------------------------------------
        // 场景 5：建筑换队（changeTeam）全链路迁移与防残留实测
        // ---------------------------------------------------------------------
        System.out.println("\n[5] 建筑换队（changeTeam）迁移与防跨队残留");
        SatelliteLauncher.SatelliteLauncherBuild readyHub = placeReadyLauncher(Team.sharded, 35, 35, SatelliteLauncher.TYPE_ION, 3000f);
        int shardedReadyBefore = SatelliteManager.readyCount(Team.sharded);
        int cruxReadyBefore = SatelliteManager.readyCount(Team.crux);
        readyHub.changeTeam(Team.crux);
        check("已就绪发射中枢换队：旧队 readyCount -1，新队 readyCount +1 且 readyType 迁移正确",
                SatelliteManager.readyCount(Team.sharded) == shardedReadyBefore - 1
                        && SatelliteManager.readyCount(Team.crux) == cruxReadyBefore + 1
                        && SatelliteManager.readyType(Team.crux) == SatelliteLauncher.TYPE_ION,
                "sharded=" + SatelliteManager.readyCount(Team.sharded)
                        + " crux=" + SatelliteManager.readyCount(Team.crux)
                        + " cruxType=" + SatelliteManager.readyType(Team.crux));

        // 控制台 / 定位器 / ASAT / 中继器换队后必须立即清空旧队绑定、情报贡献与活跃态
        SignalRelay.SignalRelayBuild relayA = placePowered(blkRelay, Team.sharded, 21, 20);
        relayA.selectedSource = "AAAA";
        relayA.updateTile();
        boolean relayWasActive = relayA.active;
        relayA.changeTeam(Team.crux);
        check("中继器换队后立即停用、清空旧绑定并迁出旧队缓存",
                relayWasActive && !relayA.active && relayA.selectedSource == null
                        && !SignalRelay.allRelays(Team.sharded).contains(relayA)
                        && SignalRelay.allRelays(Team.crux).contains(relayA),
                "wasActive=" + relayWasActive + " nowActive=" + relayA.active + " src=" + relayA.selectedSource);

        conA.selectedSignal = "AAAA";
        conA.changeTeam(Team.crux);
        check("控制台换队后清空旧信号与 boundHub",
                conA.selectedSignal == null && conA.boundHub() == null,
                "sig=" + conA.selectedSignal);

        locA.changeTeam(Team.crux);
        check("定位器换队后撤回旧队情报并清空信号绑定",
                locA.selectedSignal == null && SatelliteIntel.get(Team.sharded, "AAAA", Time.time).isEmpty(),
                "sig=" + locA.selectedSignal + " oldIntel=" + SatelliteIntel.get(Team.sharded, "AAAA", Time.time).size);

        asatA.changeTeam(Team.crux);
        check("拦截塔换队后清空目标、锁定与旧信号绑定",
                asatA.target == null && asatA.selectedSignal == null && asatA.lockTimer == 0f,
                "sig=" + asatA.selectedSignal + " target=" + asatA.target);

        // ---------------------------------------------------------------------
        // 场景 6：轨迹悬停预览 & LOIC 弹药遥测的跨队信息防泄露
        // ---------------------------------------------------------------------
        System.out.println("\n[6] 轨迹预览与 LOIC 遥测跨队防泄露");
        check("SatelliteTrajectory.canPreview 仅允许己方预览，阻止敌方悬停偷窥航迹/射程",
                SatelliteTrajectory.canPreview(satA_loic, Team.sharded)
                        && !SatelliteTrajectory.canPreview(satA_loic, Team.crux)
                        && !SatelliteTrajectory.canPreview(satA_loic, Team.malis),
                "sharded=true, crux=false, malis=false");
        check("SatelliteUnits.canShowLoicTelemetry 仅允许己方看弹夹/火控弧，阻止敌方读取",
                SatelliteUnits.canShowLoicTelemetry(satA_loic, Team.sharded)
                        && !SatelliteUnits.canShowLoicTelemetry(satA_loic, Team.crux)
                        && !SatelliteUnits.canShowLoicTelemetry(satA_loic, Team.malis),
                "sharded=true, crux=false, malis=false");

        // ---------------------------------------------------------------------
        // 场景 7：沙盒模式多队边界（只放行己方 targetSatellite，绝不放行己方真卫星）
        // ---------------------------------------------------------------------
        System.out.println("\n[7] 沙盒模式多队靶标放宽边界");
        Vars.state.rules.infiniteResources = true;
        Unit ownTarget = SatelliteUnits.targetSatellite.create(Team.sharded);
        ownTarget.set(52 * 8f, 50 * 8f);
        ownTarget.add();
        check("沙盒模式：isSandboxTarget 放行己方靶标卫星，拒绝己方真 LEO 与 LOIC",
                SatelliteManager.isSandboxTarget(ownTarget)
                        && !SatelliteManager.isSandboxTarget(ownLeo)
                        && !SatelliteManager.isSandboxTarget(satA_loic),
                "target=true, ownLeo=false, ownLoic=false");

        // 沙盒中 sharded LOIC 应能锁定己方靶标卫星，但仍绝不锁定己方真 LEO（即便真 LEO 更近！）
        // 移至无敌方建筑的空域 (105, 10)（避免锁定场景 5 换队成 crux 的定位器）
        satA_loic.set(105 * 8f, 10 * 8f);
        ownLeo.set(105 * 8f + 2f, 10 * 8f);
        ownTarget.set(107 * 8f, 10 * 8f);
        LoicWeapon.state(satA_loic.id).attackSats = true;
        Teamc sandboxPick = (Teamc) invokeProtected(loicW, "findTarget",
                new Class<?>[]{Unit.class, float.class, float.class, float.class, boolean.class, boolean.class},
                satA_loic, satA_loic.x, satA_loic.y, loicRange, true, true);
        check("沙盒模式：sharded LOIC 跳过更近的己方真 LEO，仅锁定己方靶标卫星",
                sandboxPick == ownTarget,
                "sandboxPick=" + sandboxPick);
        Vars.state.rules.infiniteResources = false;

        // ---------------------------------------------------------------------
        // 汇总
        // ---------------------------------------------------------------------
        System.out.println("\n=== 多队伍实测结果: 通过 " + passed + " / 失败 " + failed + " ===");
        if (failed > 0) System.exit(1);
    }
}
