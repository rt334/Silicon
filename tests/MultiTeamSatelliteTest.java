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
            SatelliteUnits.ionLeo.weapons.each(w -> {
                w.init();
                if (w.bullet != null) w.bullet.init();
            });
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
        asatA.targetPriority = AsatInterceptor.PRIORITY_NEAREST; // 场景 4 验证最近敌星锁定与换队剔除；默认优先 LOIC 在场景 10 专项验证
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
        // 场景 8：LOIC 手动点名打击、定位器观测航向矢量外推与世界快捷钉选
        // ---------------------------------------------------------------------
        System.out.println("\n[8] LOIC 手动点名打击、定位器观测速度外推与快捷钉选");
        // 新建一台 sharded 控制台（场景 5 中旧 conA 已换队至 crux）用于验证手动点名接口
        SatelliteConsole.SatelliteConsoleBuild conA2 = placePowered(blkConsole, Team.sharded, 12, 12);
        satA_loic.set(80 * 8f, 95 * 8f);
        Building nearEnemyB = placePowered(Blocks.duo, Team.crux, 82, 95);           // 距 LOIC 仅 2 格（功能建筑）
        Building zonedEnemyB = placePowered(Blocks.duo, Team.crux, 105, 95);         // 距 LOIC 25 格，在标定区内
        LoicWeapon.state(satA_loic.id).autoFire = true;
        LoicWeapon.state(satA_loic.id).attackSats = true;

        boolean groundSet = conA2.setLoicManualGround(satA_loic.id, zonedEnemyB.x, zonedEnemyB.y);
        Teamc manualGroundPick = (Teamc) invokeProtected(loicW, "findTarget",
                new Class<?>[]{Unit.class, float.class, float.class, float.class, boolean.class, boolean.class},
                satA_loic, satA_loic.x, satA_loic.y, loicRange, true, true);
        boolean rejNear = (Boolean) invokeProtected(loicW, "checkTarget",
                new Class<?>[]{Unit.class, Teamc.class, float.class, float.class, float.class},
                satA_loic, nearEnemyB, satA_loic.x, satA_loic.y, loicRange);
        boolean accZoned = (Boolean) invokeProtected(loicW, "checkTarget",
                new Class<?>[]{Unit.class, Teamc.class, float.class, float.class, float.class},
                satA_loic, zonedEnemyB, satA_loic.x, satA_loic.y, loicRange);
        check("LOIC 手动地面标定：跳过更近敌建筑，精准锁定 14 格标定区内敌建筑",
                groundSet && manualGroundPick == zonedEnemyB && rejNear && !accZoned,
                "groundSet=" + groundSet + " pick=" + manualGroundPick + " rejNear=" + rejNear + " accZoned=" + accZoned);

        // 移出标定区射程但身旁仍有敌建筑：必须停火留弹（返回 null）
        satA_loic.set(10 * 8f, 10 * 8f);
        Building decoyNear = placePowered(Blocks.copperWall, Team.crux, 14, 10);
        Teamc holdWhileFar = (Teamc) invokeProtected(loicW, "findTarget",
                new Class<?>[]{Unit.class, float.class, float.class, float.class, boolean.class, boolean.class},
                satA_loic, satA_loic.x, satA_loic.y, loicRange, true, true);
        check("LOIC 手动地面标定：未飞抵标定区时保持停火留弹，不乱打路边敌建筑",
                holdWhileFar == null && LoicWeapon.state(satA_loic.id).hasManualGround(),
                "holdWhileFar=" + holdWhileFar);

        // 飞回标定区上空并摧毁区内目标：应自动结单清除标定并恢复自由索敌
        satA_loic.set(80 * 8f, 95 * 8f);
        zonedEnemyB.kill();
        Teamc afterClearPick = (Teamc) invokeProtected(loicW, "findTarget",
                new Class<?>[]{Unit.class, float.class, float.class, float.class, boolean.class, boolean.class},
                satA_loic, satA_loic.x, satA_loic.y, loicRange, true, true);
        check("LOIC 手动地面标定：覆盖区域清空后自动结单并恢复自由索敌",
                !LoicWeapon.state(satA_loic.id).hasManualOrder() && afterClearPick == nearEnemyB,
                "hasManual=" + LoicWeapon.state(satA_loic.id).hasManualOrder() + " pick=" + afterClearPick);

        // 跨队权限隔离：crux 控制台（conB）绝不能篡改或清除 sharded LOIC 的标定
        conA2.setLoicManualGround(satA_loic.id, 100 * 8f, 95 * 8f);
        boolean crossTeamSet = conB.setLoicManualGround(satA_loic.id, 20 * 8f, 20 * 8f);
        conB.clearLoicManualTarget(satA_loic.id);
        check("跨队隔离：敌方控制台无法改写或清除己方 LOIC 手动标定",
                !crossTeamSet && LoicWeapon.state(satA_loic.id).hasManualGround()
                        && Math.abs(LoicWeapon.state(satA_loic.id).manualTargetX - 100 * 8f) < 1f,
                "crossTeamSet=" + crossTeamSet + " tx=" + LoicWeapon.state(satA_loic.id).manualTargetX);
        conA2.clearLoicManualTarget(satA_loic.id);

        // 手动点名敌方低轨卫星（拒绝 MEO，自动开启对星，越界停火，击毁后自动结单）
        Unit enemyLeoClose = SatelliteUnits.signalLeo.create(Team.crux);
        enemyLeoClose.set(81 * 8f, 95 * 8f);
        enemyLeoClose.add();
        Unit enemyLeoMarked = SatelliteUnits.signalLeo.create(Team.crux);
        enemyLeoMarked.set(95 * 8f, 95 * 8f);
        enemyLeoMarked.add();
        Unit enemyMeoTest = SatelliteUnits.signalMeo.create(Team.crux);
        enemyMeoTest.set(85 * 8f, 95 * 8f);
        enemyMeoTest.add();
        // 手动点名敌星遵循迷雾边界，须先经友方定位器情报上报
        SatelliteIntel.publish(Team.sharded, srcA.signal.name, 88801L,
                Seq.with(enemyLeoClose, enemyLeoMarked, enemyMeoTest), Time.time);

        LoicWeapon.state(satA_loic.id).attackSats = false;
        boolean rejectMeo = conA2.setLoicManualUnit(satA_loic.id, enemyMeoTest.id);
        boolean acceptLeo = conA2.setLoicManualUnit(satA_loic.id, enemyLeoMarked.id);
        Teamc manualSatPick = (Teamc) invokeProtected(loicW, "findTarget",
                new Class<?>[]{Unit.class, float.class, float.class, float.class, boolean.class, boolean.class},
                satA_loic, satA_loic.x, satA_loic.y, loicRange, true, true);
        check("LOIC 手动点名敌星：拒绝 MEO，锁定指定低轨敌星并自动启用对星开关",
                !rejectMeo && acceptLeo && LoicWeapon.state(satA_loic.id).attackSats && manualSatPick == enemyLeoMarked,
                "rejectMeo=" + rejectMeo + " acceptLeo=" + acceptLeo + " pick=" + manualSatPick);

        // 点名敌星飞出射程：保持停火不打更近的 enemyLeoClose
        enemyLeoMarked.set(5 * 8f, 5 * 8f);
        Teamc holdOutOfRange = (Teamc) invokeProtected(loicW, "findTarget",
                new Class<?>[]{Unit.class, float.class, float.class, float.class, boolean.class, boolean.class},
                satA_loic, satA_loic.x, satA_loic.y, loicRange, true, true);
        check("LOIC 手动点名敌星：目标暂在射程外时保持停火留弹",
                holdOutOfRange == null && LoicWeapon.state(satA_loic.id).hasManualUnit(),
                "holdOutOfRange=" + holdOutOfRange);

        // 点名敌星被摧毁后自动结单并恢复打近敌
        enemyLeoMarked.kill();
        Teamc resumeAfterSatKill = (Teamc) invokeProtected(loicW, "findTarget",
                new Class<?>[]{Unit.class, float.class, float.class, float.class, boolean.class, boolean.class},
                satA_loic, satA_loic.x, satA_loic.y, loicRange, true, true);
        check("LOIC 手动点名敌星：目标被摧毁后自动结单并恢复自动索敌",
                !LoicWeapon.state(satA_loic.id).hasManualOrder() && resumeAfterSatKill != null,
                "hasManual=" + LoicWeapon.state(satA_loic.id).hasManualOrder() + " pick=" + resumeAfterSatKill);

        // 定位器观测速度外推：严格依赖本队定位器观测，不透视迷雾，支持回绕重置与过期剔除
        SatelliteIntel.clear();
        arc.math.geom.Vec2 obsVel = new arc.math.geom.Vec2();
        Seq<Unit> obsBatch = Seq.with(enemyLeoClose);
        // 设定匀速运动 (+4 px / 6 ticks = +40 px/s, -2 px / 6 ticks = -20 px/s)
        enemyLeoClose.set(400f, 300f);
        SatelliteIntel.publish(Team.sharded, "AAAA", 101L, obsBatch, 100f);
        enemyLeoClose.set(402f, 299f);
        SatelliteIntel.publish(Team.sharded, "AAAA", 101L, obsBatch, 103f); // dt=3 < MIN_SAMPLE_DT，不提前出速度
        boolean tooEarly = SatelliteIntel.getObservedVelocity(Team.sharded, enemyLeoClose, 103f, obsVel);
        enemyLeoClose.set(404f, 298f);
        SatelliteIntel.publish(Team.sharded, "AAAA", 101L, obsBatch, 106f); // dt=6 >= 4，输出准确速度
        boolean hasVel = SatelliteIntel.getObservedVelocity(Team.sharded, enemyLeoClose, 106f, obsVel);
        boolean velAccurate = hasVel && Math.abs(obsVel.x - 40f) < 0.1f && Math.abs(obsVel.y - (-20f)) < 0.1f;
        boolean fogBlocked = !SatelliteIntel.getObservedVelocity(Team.malis, enemyLeoClose, 106f, obsVel);
        check("定位器观测速度：准确估计速度 (+40,-20 px/s) 且严格隔离未探测队伍迷雾",
                !tooEarly && velAccurate && fogBlocked,
                "tooEarly=" + tooEarly + " vel=(" + obsVel.x + "," + obsVel.y + ") fogBlocked=" + fogBlocked);

        // 回绕跳变 (>160px) 必须重置轨迹防止虚假跨图箭头
        enemyLeoClose.set(10f, 298f);
        SatelliteIntel.publish(Team.sharded, "AAAA", 101L, obsBatch, 112f);
        boolean resetOnWrap = !SatelliteIntel.getObservedVelocity(Team.sharded, enemyLeoClose, 112f, obsVel);
        // 静止 GEO 卫星（位移 0）不输出抖动矢量
        Unit enemyGeo = SatelliteUnits.signalGeo.create(Team.crux);
        enemyGeo.set(600f, 600f);
        enemyGeo.add();
        Seq<Unit> geoBatch = Seq.with(enemyGeo);
        SatelliteIntel.publish(Team.sharded, "AAAA", 101L, geoBatch, 100f);
        SatelliteIntel.publish(Team.sharded, "AAAA", 101L, geoBatch, 110f);
        boolean geoSuppressed = !SatelliteIntel.getObservedVelocity(Team.sharded, enemyGeo, 110f, obsVel);
        // 过期 (>180t) 后必须停止外推
        boolean expiredBlocked = !SatelliteIntel.getObservedVelocity(Team.sharded, enemyLeoClose, 300f, obsVel);
        check("定位器观测速度：跨图回绕自动重置、静止 GEO 抑制箭头、过期立即停止外推",
                resetOnWrap && geoSuppressed && expiredBlocked,
                "resetOnWrap=" + resetOnWrap + " geoSuppressed=" + geoSuppressed + " expiredBlocked=" + expiredBlocked);

        // 射线-矩形裁剪与世界轨迹快捷钉选状态机
        float tClip = SatelliteIntel.clipRayToRect(900f, 500f, 200f, 0f, 1000f, 1000f);
        float tInside = SatelliteIntel.clipRayToRect(500f, 500f, 100f, -100f, 1000f, 1000f);
        SatelliteTrajectory.clearPins();
        boolean pinOn = SatelliteTrajectory.togglePin(satA_loic.id);
        boolean isPinned = SatelliteTrajectory.isPinned(satA_loic.id);
        boolean pinOff = SatelliteTrajectory.togglePin(satA_loic.id);
        check("雷达射线边界裁剪精度与世界画面快捷钉选切换正常",
                Math.abs(tClip - 0.5f) < 1e-4f && Math.abs(tInside - 1f) < 1e-4f
                        && pinOn && isPinned && !pinOff && !SatelliteTrajectory.isPinned(satA_loic.id),
                "tClip=" + tClip + " tInside=" + tInside + " pinOn=" + pinOn + " pinOff=" + pinOff);

        decoyNear.kill();
        nearEnemyB.kill();

        // ---------------------------------------------------------------------
        // 场景 9：玩家进入 LOIC 卫星后手动控制开炮位置（原版单位控制手感）
        // ---------------------------------------------------------------------
        System.out.println("\n[9] 玩家接管 LOIC 卫星手操瞄准、精准落点与对星开火");
        check("LOIC 武器开启原版可控 + scaleLife 精确射程校准 + 零最小瞄准距",
                loicW.controllable && !loicW.autoTarget
                        && loicW.bullet.scaleLife && loicW.bullet.despawnHit
                        && !loicW.bullet.collides && !loicW.bullet.collidesTiles
                        && Math.abs(loicW.bullet.speed * loicW.bullet.lifetime - loicRange) < 0.05f
                        && SatelliteUnits.ionLeo.aimDst == 0f,
                "ctrl=" + loicW.controllable + " scaleLife=" + loicW.bullet.scaleLife
                        + " prod=" + (loicW.bullet.speed * loicW.bullet.lifetime) + " range=" + loicRange);

        // clampAimPoint 射程内保持原坐标、超射程精确截断至 80 格边界
        arc.math.geom.Vec2 clampedIn = LoicWeapon.clampAimPoint(100f, 100f, 300f, 100f, loicRange, new arc.math.geom.Vec2());
        arc.math.geom.Vec2 clampedOut = LoicWeapon.clampAimPoint(100f, 100f, 1100f, 100f, loicRange, new arc.math.geom.Vec2());
        check("clampAimPoint 射程内不偏移、超射程精确截断至最大射程边缘",
                Math.abs(clampedIn.x - 300f) < 1e-3f && Math.abs(clampedIn.y - 100f) < 1e-3f
                        && Math.abs(clampedOut.x - (100f + loicRange)) < 1e-3f && Math.abs(clampedOut.y - 100f) < 1e-3f,
                "in=(" + clampedIn.x + "," + clampedIn.y + ") out=(" + clampedOut.x + "," + clampedOut.y + ")");

        // 模拟玩家 Ctrl 接管 LOIC（controller = Player）
        satA_loic.set(60 * 8f, 70 * 8f);
        mindustry.gen.Player testPlayer = mindustry.gen.Player.create();
        testPlayer.team(Team.sharded);
        testPlayer.unit(satA_loic);
        mindustry.entities.units.WeaponMount loicMount = satA_loic.mounts[0];
        LoicWeapon.State manualState = LoicWeapon.state(satA_loic.id);
        manualState.clearManualTarget();
        manualState.ammo = 5f;
        manualState.autoFire = true;
        manualState.attackSats = true;

        // 放一个极近敌方炮塔 (62, 70) 以及较远手操目标点 (80, 70)，中间隔墙验证轨道弹越墙直击瞄准点
        Building closeDistraction = placePowered(Blocks.duo, Team.crux, 62, 70);
        Building midWall = placePowered(Blocks.copperWall, Team.crux, 70, 70);
        float manualAimX = 80 * 8f;
        float manualAimY = 70 * 8f;

        // 1) 玩家不按开火键：即使 autoFire=true 且敌人就在脚下也必须保持停火
        loicMount.reload = 0f;
        loicMount.target = closeDistraction;
        satA_loic.aim(manualAimX, manualAimY, true);
        satA_loic.controlWeapons(true, false);
        int bulletsBeforeHold = Groups.bullet.size();
        Time.delta = 1f;
        loicW.update(satA_loic, loicMount);
        check("玩家接管 LOIC 且未按开火时保持停火并清除旧 AI 目标",
                satA_loic.isPlayer() && loicMount.target == null
                        && !loicMount.shoot && Groups.bullet.size() == bulletsBeforeHold
                        && Math.abs(manualState.ammo - 5f) < 1e-3f,
                "isPlayer=" + satA_loic.isPlayer() + " target=" + loicMount.target
                        + " bullets=" + (Groups.bullet.size() - bulletsBeforeHold) + " ammo=" + manualState.ammo);

        // 2) 关闭 autoFire 后玩家按下开火键：仍可按鼠标位置手动开炮，子弹精准落在瞄准点（飞越中途墙体）
        manualState.autoFire = false;
        loicMount.reload = 0f;
        satA_loic.aim(manualAimX, manualAimY, true);
        satA_loic.controlWeapons(true, true);
        Groups.bullet.clear();
        loicW.update(satA_loic, loicMount);
        mindustry.gen.Bullet fired = Groups.bullet.isEmpty() ? null : Groups.bullet.first();
        float landX = fired == null ? Float.NaN : fired.x + fired.vel.x * fired.lifetime;
        float landY = fired == null ? Float.NaN : fired.y + fired.vel.y * fired.lifetime;
        float landErr = fired == null ? Float.MAX_VALUE : Mathf.dst(landX, landY, manualAimX, manualAimY);
        check("玩家接管手操开火（即使关闭自动发射）发射轨道弹且落点与准星严丝合缝",
                fired != null && Math.abs(manualState.ammo - 4f) < 0.05f
                        && Math.abs(fired.rotation() - arc.math.Angles.angle(fired.x, fired.y, manualAimX, manualAimY)) < 1.5f
                        && landErr < 0.5f,
                "fired=" + (fired != null) + " ammo=" + manualState.ammo
                        + " land=(" + landX + "," + landY + ") aim=(" + manualAimX + "," + manualAimY + ") err=" + landErr);
        Groups.bullet.clear();

        // 3) 玩家把准星指向射程内敌方低轨卫星并开火：即使 attackSats=false 也能手动击落敌星（但绝不误吸附 MEO/友星）
        Unit manualEnemyLeo = SatelliteUnits.signalLeo.create(Team.crux);
        manualEnemyLeo.set(66 * 8f, 70 * 8f);
        manualEnemyLeo.add();
        Unit manualEnemyMeo = SatelliteUnits.signalMeo.create(Team.crux);
        manualEnemyMeo.set(64 * 8f, 74 * 8f);
        manualEnemyMeo.add();
        manualState.attackSats = false;
        Unit snapLeo = LoicWeapon.findAimedSatellite(satA_loic, satA_loic.x, satA_loic.y,
                manualEnemyLeo.x + 8f, manualEnemyLeo.y, loicRange);
        Unit snapMeo = LoicWeapon.findAimedSatellite(satA_loic, satA_loic.x, satA_loic.y,
                manualEnemyMeo.x, manualEnemyMeo.y, loicRange);
        loicMount.reload = 0f;
        satA_loic.aim(manualEnemyLeo.x + 6f, manualEnemyLeo.y, true);
        satA_loic.controlWeapons(true, true);
        loicW.update(satA_loic, loicMount);
        check("玩家手操瞄准射程内敌方低轨卫星时精准触发对星离子束并击毁敌星（拒绝 MEO）",
                snapLeo == manualEnemyLeo && snapMeo == null
                        && (!manualEnemyLeo.isValid() || manualEnemyLeo.dead)
                        && Math.abs(manualState.ammo - 3f) < 0.05f,
                "snapLeo=" + snapLeo + " snapMeo=" + snapMeo
                        + " alive=" + manualEnemyLeo.isValid() + " ammo=" + manualState.ammo);
        manualEnemyMeo.kill();

        // 4) 弹夹耗尽（ammo < 1）时玩家手动开火仍受弹药约束
        manualState.ammo = 0.4f;
        loicMount.reload = 0f;
        satA_loic.aim(manualAimX, manualAimY, true);
        satA_loic.controlWeapons(true, true);
        Groups.bullet.clear();
        loicW.update(satA_loic, loicMount);
        check("弹夹为空（<1发）时阻止玩家手操开火且不触发空转冷却",
                Groups.bullet.isEmpty() && loicMount.reload <= 0f && manualState.ammo < 1f,
                "bullets=" + Groups.bullet.size() + " reload=" + loicMount.reload + " ammo=" + manualState.ammo);

        // 5) 玩家退出接管后自动恢复 OrbitSatelliteController 自动索敌
        testPlayer.clearUnit();
        satA_loic.controller(new silicon.util.OrbitSatelliteController(SatelliteConsole.ORBIT_LEO));
        manualState.ammo = 5f;
        manualState.autoFire = true;
        loicMount.retarget = 0f;
        loicMount.reload = 0f;
        loicW.update(satA_loic, loicMount);
        check("玩家退出接管后自动恢复 AI 索敌并锁定附近敌方建筑",
                !satA_loic.isPlayer() && loicMount.target == closeDistraction,
                "isPlayer=" + satA_loic.isPlayer() + " target=" + loicMount.target);

        closeDistraction.kill();
        midWall.kill();
        Groups.bullet.clear();

        // ---------------------------------------------------------------------
        // 场景 10：Phase 2 收尾特性（ASAT 4 档优先级 + 敌方 LOIC/受击告警节流 + v5 手动标定持久化 + 自动绑定信号 + 批量防空同步）
        // ---------------------------------------------------------------------
        System.out.println("\n[10] ASAT 优先级、敌方 LOIC/友星受击告警、v5 标定持久化、自动绑定信号与批量防空同步");

        // 10a) ASAT 4 档目标优先级验证：优先 LOIC / 残血 / 最近 / 低轨
        AsatInterceptor.AsatInterceptorBuild prioAsat = placePowered(blkAsat, Team.sharded, 86, 100);
        prioAsat.selectedSignal = srcA.signal.name;
        Unit uGeoClose = SatelliteUnits.signalGeo.create(Team.crux);
        uGeoClose.set(90 * 8f, 100 * 8f); // 最近（4格），高轨 GEO，满血
        uGeoClose.health = 200f;
        uGeoClose.add();
        Unit uMeoLowHp = SatelliteUnits.signalMeo.create(Team.crux);
        uMeoLowHp.set(98 * 8f, 100 * 8f); // 较远（12格），中轨 MEO，残血 35
        uMeoLowHp.health = 35f;
        uMeoLowHp.add();
        Unit uLoicFar = SatelliteUnits.ionLeo.create(Team.crux);
        uLoicFar.set(106 * 8f, 100 * 8f); // 最远（20格），低轨 LOIC，高血 400
        uLoicFar.health = 400f;
        uLoicFar.add();
        Unit uLeoMid = SatelliteUnits.signalLeo.create(Team.crux);
        uLeoMid.set(94 * 8f, 100 * 8f); // 8格，低轨信号星，满血
        uLeoMid.health = 200f;
        uLeoMid.add();

        Seq<Unit> prioList = Seq.with(uGeoClose, uMeoLowHp, uLoicFar, uLeoMid);
        SatelliteIntel.publish(Team.sharded, srcA.signal.name, 99901, prioList, Time.time);

        java.lang.reflect.Method findTargetM = AsatInterceptor.AsatInterceptorBuild.class.getDeclaredMethod("findTarget");
        findTargetM.setAccessible(true);

        prioAsat.configured(null, Integer.valueOf(AsatInterceptor.PRIORITY_LOIC));
        findTargetM.invoke(prioAsat);
        check("ASAT 优先策略[优先LOIC]：忽略更近/残血目标，锁定敌方 LOIC",
                prioAsat.target == uLoicFar, "target=" + prioAsat.target);

        prioAsat.configured(null, Integer.valueOf(AsatInterceptor.PRIORITY_LOWEST_HP));
        findTargetM.invoke(prioAsat);
        check("ASAT 优先策略[残血优先]：锁定血量最低的 MEO 敌星",
                prioAsat.target == uMeoLowHp, "target=" + prioAsat.target);

        prioAsat.configured(null, Integer.valueOf(AsatInterceptor.PRIORITY_NEAREST));
        findTargetM.invoke(prioAsat);
        check("ASAT 优先策略[最近优先]：锁定距离最近的 GEO 敌星",
                prioAsat.target == uGeoClose, "target=" + prioAsat.target);

        prioAsat.configured(null, Integer.valueOf(AsatInterceptor.PRIORITY_LOW_ORBIT));
        findTargetM.invoke(prioAsat);
        check("ASAT 优先策略[低轨优先]：优先锁定低轨中的 LOIC 敌星",
                prioAsat.target == uLoicFar, "target=" + prioAsat.target);

        // 蓝图复合 config 往返
        Object bpCfg = prioAsat.config();
        AsatInterceptor.AsatInterceptorBuild prioClone = placePowered(blkAsat, Team.sharded, 86, 106);
        prioClone.configured(null, bpCfg);
        check("ASAT 蓝图复合配置同步信号编码与非默认目标优先级",
                srcA.signal.name.equals(prioClone.selectedSignal)
                        && prioClone.targetPriority == AsatInterceptor.PRIORITY_LOW_ORBIT,
                "cfg=" + bpCfg + " sig=" + prioClone.selectedSignal + " prio=" + prioClone.targetPriority);
        SatelliteIntel.clearPublisher(Team.sharded, srcA.signal.name, 99901);

        // 10b) 敌方 LOIC 入侵告警 & 友方卫星受击告警（含冷却节流与非 LOIC 静默）
        silicon.util.SatelliteAlerts.clear();
        int a1 = silicon.util.SatelliteAlerts.onLocatorDetected(Team.sharded, Seq.with(uGeoClose, uMeoLowHp), Time.time);
        int a2 = silicon.util.SatelliteAlerts.onLocatorDetected(Team.sharded, Seq.with(uLoicFar), Time.time);
        int a3 = silicon.util.SatelliteAlerts.onLocatorDetected(Team.sharded, Seq.with(uLoicFar), Time.time + 100f);
        int a4 = silicon.util.SatelliteAlerts.onLocatorDetected(Team.sharded, Seq.with(uLoicFar), Time.time + silicon.util.SatelliteAlerts.LOIC_ALERT_COOLDOWN + 1f);
        check("敌方 LOIC 入侵告警：普通敌星不误报、LOIC 首次触发、冷却内节流、冷却后可再次告警",
                a1 == 0 && a2 == 1 && a3 == 0 && a4 == 1 && silicon.util.SatelliteAlerts.loicAlertCount() == 2,
                "a1=" + a1 + " a2=" + a2 + " a3=" + a3 + " a4=" + a4);

        boolean d1 = silicon.util.SatelliteAlerts.onSatelliteDamaged(uLoicFar, 120f, Time.time);
        boolean d2 = silicon.util.SatelliteAlerts.onSatelliteDamaged(uLoicFar, 120f, Time.time + 60f);
        boolean d3 = silicon.util.SatelliteAlerts.onSatelliteDamaged(uLoicFar, 120f, Time.time + silicon.util.SatelliteAlerts.DAMAGE_ALERT_COOLDOWN + 1f);
        check("友方卫星受击告警：首次触发、15秒冷却内节流、冷却后再次触发",
                d1 && !d2 && d3 && silicon.util.SatelliteAlerts.damageAlertCount() == 2,
                "d1=" + d1 + " d2=" + d2 + " d3=" + d3);

        uGeoClose.kill();
        uMeoLowHp.kill();
        uLoicFar.kill();
        uLeoMid.kill();

        // 10c) v5 LOIC 手动点名标定持久化（encodeState / applyState 往返 + 懒加载 + 一键清除）
        conA2.setLoicManualGround(satA_loic.id, 432f, 654f);
        java.lang.reflect.Method encodeStateM = SatelliteManager.class.getDeclaredMethod("encodeState", Team.class);
        encodeStateM.setAccessible(true);
        String encodedV5 = (String) encodeStateM.invoke(null, Team.sharded);
        LoicWeapon.clear();
        SatelliteManager.applyState(encodedV5);
        LoicWeapon.State restoredSt = LoicWeapon.state(satA_loic.id);
        check("v5 sat-state 广播编码/解码无损保留 LOIC 地面手动标定坐标",
                restoredSt.hasManualGround()
                        && Math.abs(restoredSt.manualTargetX - 432f) < 0.01f
                        && Math.abs(restoredSt.manualTargetY - 654f) < 0.01f,
                "mode=" + restoredSt.manualMode() + " x=" + restoredSt.manualTargetX + " y=" + restoredSt.manualTargetY);

        int clearedCount = SatelliteManager.clearAllLoicTargets(Team.sharded);
        check("全域一键清除 LOIC 手动标定清空状态并同步名册",
                clearedCount == 1 && !LoicWeapon.state(satA_loic.id).hasManualOrder()
                        && SatelliteManager.recordOf(satA_loic.id).loicManualMode == LoicWeapon.MANUAL_NONE,
                "cleared=" + clearedCount + " mode=" + LoicWeapon.state(satA_loic.id).manualMode());

        // 10d) 放置自动绑定信号 + 蓝图不覆盖 + 防空一键同步（绑定空闲 / 全队统一 / 全队策略）
        SignalSource.SignalSourceBuild srcA3 = placeSource(Team.sharded, 108, 108, "9988", 4);

        SatelliteLocator.SatelliteLocatorBuild autoLoc = placePowered(blkLocator, Team.sharded, 104, 108);
        autoLoc.selectedSignal = srcA3.signal.name; // 已绑定到 9988

        AsatInterceptor.AsatInterceptorBuild autoAsat = placePowered(blkAsat, Team.sharded, 112, 108);
        autoAsat.selectedSignal = null;
        silicon.util.SignalAutoBind.autoBindOnPlace(autoAsat, null);
        check("放置未绑定 ASAT 时自动优先绑定附近友方定位器编码（9988）",
                "9988".equals(autoAsat.selectedSignal), "got=" + autoAsat.selectedSignal);

        AsatInterceptor.AsatInterceptorBuild bpAsat = placePowered(blkAsat, Team.sharded, 112, 114);
        bpAsat.selectedSignal = srcA.signal.name;
        silicon.util.SignalAutoBind.autoBindOnPlace(bpAsat, srcA.signal.name); // 蓝图带 config
        check("带蓝图配置放置 ASAT 时不覆盖既有信号绑定",
                srcA.signal.name.equals(bpAsat.selectedSignal), "got=" + bpAsat.selectedSignal);

        SignalRelay.SignalRelayBuild autoRelayNear = placePowered(blkRelay, Team.sharded, 110, 108);
        autoRelayNear.selectedSource = null;
        silicon.util.SignalAutoBind.autoBindOnPlace(autoRelayNear, null);
        SignalRelay.SignalRelayBuild autoRelayFar = placePowered(blkRelay, Team.sharded, 2, 115);
        autoRelayFar.selectedSource = null;
        silicon.util.SignalAutoBind.autoBindOnPlace(autoRelayFar, null);
        check("中继器放置自动绑定：覆盖内绑定最强可达信号（9988），无信号死角保持未绑定",
                "9988".equals(autoRelayNear.selectedSource) && autoRelayFar.selectedSource == null,
                "near=" + autoRelayNear.selectedSource + " far=" + autoRelayFar.selectedSource);

        // 批量防空同步：绑定空闲 vs 全队统一 vs 全队优先级
        AsatInterceptor.AsatInterceptorBuild idleAsat = placePowered(blkAsat, Team.sharded, 98, 108);
        idleAsat.selectedSignal = null;
        int idleBound = silicon.util.SignalAutoBind.batchBindAirDefense(Team.sharded, srcA.signal.name, true);
        check("防空一键同步[绑定空闲]：仅绑定未绑定设施，保留既有有效绑定（9988）",
                idleBound >= 1 && srcA.signal.name.equals(idleAsat.selectedSignal)
                        && "9988".equals(autoAsat.selectedSignal),
                "idleBound=" + idleBound + " idle=" + idleAsat.selectedSignal + " auto=" + autoAsat.selectedSignal);

        int allBound = silicon.util.SignalAutoBind.batchBindAirDefense(Team.sharded, srcA.signal.name, false);
        int prioChanged = silicon.util.SignalAutoBind.batchSetAsatPriority(Team.sharded, AsatInterceptor.PRIORITY_LOWEST_HP);
        check("防空一键同步[全队统一 + 拦截策略]：全队防空统一到目标编码且拦截塔统一为残血优先",
                allBound >= 2 && srcA.signal.name.equals(autoAsat.selectedSignal)
                        && srcA.signal.name.equals(autoLoc.selectedSignal)
                        && prioChanged >= 1 && autoAsat.targetPriority == AsatInterceptor.PRIORITY_LOWEST_HP
                        && prioAsat.targetPriority == AsatInterceptor.PRIORITY_LOWEST_HP,
                "allBound=" + allBound + " prioChanged=" + prioChanged);

        // ---------------------------------------------------------------------
        // 场景 11：信号系统四项修复（干扰器耗电/断电停用、零迷雾泄露盲区标记、定位器/拦截塔 H 键编码、中继 RSS 自动绑定）
        // ---------------------------------------------------------------------
        System.out.println("\n[11] 干扰器耗电、零迷雾盲区标记、防空设施 H 键单码视图与中继 RSS 自动绑定");

        // 11a) SignalJammer 耗电 200/s 且断电即停止干扰
        SignalSource.SignalSourceBuild srcJamTest = placeSource(Team.sharded, 15, 90, "J001", 5);
        SignalJammer.SignalJammerBuild jamPowerTest = placePowered(blkJammer, Team.crux, 25, 90);
        jamPowerTest.jamChannel = 5;
        SignalJammer.markDirty();
        float[] uEff = new float[SignalJammer.CHANNEL_MAX + 1];
        Building[] uSrc = new Building[SignalJammer.CHANNEL_MAX + 1];
        String[] uCode = new String[SignalJammer.CHANNEL_MAX + 1];

        // 有电：压制 (25, 90) 处的 J001（距离 10 格，raw≈18 被中心 99 干扰压死）并标记 lastUsableJammed=true
        SignalChannel.usableAll(Team.sharded, 25 * 8f, 90 * 8f, uEff, uSrc, null, uCode, "J001");
        boolean jammedWithPower = jamPowerTest.jamming() && uEff[5] <= 0f && SignalChannel.lastUsableJammed();

        // 在源自身位置 (15, 90)：强信号压过远端干扰，eff > 0 且 lastUsableJammed=false
        SignalChannel.usableAll(Team.sharded, 15 * 8f, 90 * 8f, uEff, uSrc, null, uCode, "J001");
        boolean strongNotJammed = uEff[5] > 0f && !SignalChannel.lastUsableJammed();

        // 零迷雾泄露：在敌方干扰器范围内 (32, 90)，但超出己方 J001 覆盖（距源 17 格 > 15 格）→ 不得标红
        SignalChannel.usableAll(Team.sharded, 32 * 8f, 90 * 8f, uEff, uSrc, null, uCode, "J001");
        boolean noFogLeak = uEff[5] <= 0f && !SignalChannel.lastUsableJammed();

        // 断电（power.status=0）：干扰器停止压制，(25, 90) 信号立即恢复且不再标红
        jamPowerTest.power.status = 0f;
        SignalChannel.usableAll(Team.sharded, 25 * 8f, 90 * 8f, uEff, uSrc, null, uCode, "J001");
        boolean unpoweredStopsJam = !jamPowerTest.jamming()
                && SignalChannel.jammerAt(5, 25 * 8f, 90 * 8f) == 0f
                && uEff[5] > 0f && !SignalChannel.lastUsableJammed();
        check("干扰器需供电(200/s)：有电时压制并标盲区、强区不标红、己方无信号处零迷雾泄露、断电立即停用恢复",
                Math.abs(SignalJammer.POWER_CONSUMPTION * 60f - 200f) < 1e-3f
                        && jammedWithPower && strongNotJammed && noFogLeak && unpoweredStopsJam,
                "jamPow=" + jammedWithPower + " strong=" + strongNotJammed
                        + " noFog=" + noFogLeak + " unpow=" + unpoweredStopsJam);
        jamPowerTest.kill();

        // 11b) SignalOverlay.codeOf 支持定位器与反卫星拦截塔
        autoLoc.selectedSignal = "J001";
        autoAsat.selectedSignal = "J001";
        AsatInterceptor.AsatInterceptorBuild unboundAsat = placePowered(blkAsat, Team.sharded, 30, 96);
        unboundAsat.selectedSignal = "";
        check("SignalOverlay.codeOf 识别定位器与反卫星拦截塔绑定编码，未绑定返回 null",
                "J001".equals(silicon.util.SignalOverlay.codeOf(autoLoc))
                        && "J001".equals(silicon.util.SignalOverlay.codeOf(autoAsat))
                        && silicon.util.SignalOverlay.codeOf(unboundAsat) == null,
                "loc=" + silicon.util.SignalOverlay.codeOf(autoLoc)
                        + " asat=" + silicon.util.SignalOverlay.codeOf(autoAsat)
                        + " unbound=" + silicon.util.SignalOverlay.codeOf(unboundAsat));

        // 11c) SignalAutoBind.pickForRelay 使用 RSS √(g² + s²) 判定，与中继激活阈值同口径
        // 地面源 R001 在 (15, 110) 信道 1，探测点 (28, 110) 距源 13 格 → gEff ≈ 2.52 < 3.3
        // 己方 GEO 卫星 R001 在信道 4（与信道 1 差 3 零邻道泄漏），配 14.8 格处 4 信道微干扰使 sEff ≈ 2.46 < 3.3
        // 两者单独均不足 3.3，但 RSS √(g² + s²) ≈ 3.52 > 3.3 → 必须自动选中 R001
        SignalSource.SignalSourceBuild srcRss = placeSource(Team.sharded, 15, 110, "R001", 1);
        Unit satRssGeo = SatelliteUnits.signalGeo.create(Team.sharded);
        satRssGeo.set(28 * 8f, 110 * 8f);
        satRssGeo.add();
        SatelliteManager.restoreRecord(Team.sharded, satRssGeo.id, 4, SatelliteConsole.ORBIT_GEO, "R001", 0.5f,
                SatelliteLauncher.TYPE_SIGNAL, 0f, false, false);
        SignalJammer.SignalJammerBuild jamRss = placePowered(blkJammer, Team.crux, 43, 110);
        jamRss.x = 28 * 8f + 14.8f * 8f;
        jamRss.y = 110 * 8f;
        jamRss.jamChannel = 4;
        SignalJammer.markDirty();
        float gRss = SignalChannel.groundEffAt(Team.sharded, "R001", 28 * 8f, 110 * 8f);
        float sRss = SatelliteManager.satelliteStrengthAt(Team.sharded, "R001", 28 * 8f, 110 * 8f);
        float combRss = (float) Math.sqrt((double) gRss * gRss + (double) sRss * sRss);
        String pickedRss = silicon.util.SignalAutoBind.pickForRelay(Team.sharded, 28 * 8f, 110 * 8f);
        check("SignalAutoBind.pickForRelay 使用 RSS 合成：单路均低于 3.3、合成 > 3.3 时正确选中 R001",
                gRss > 0f && gRss < SignalRelay.FORWARD_THRESHOLD
                        && sRss > 0f && sRss < SignalRelay.FORWARD_THRESHOLD
                        && combRss > SignalRelay.FORWARD_THRESHOLD
                        && "R001".equals(pickedRss),
                "g=" + gRss + " s=" + sRss + " rss=" + combRss + " picked=" + pickedRss);
        jamRss.kill();
        satRssGeo.kill();

        // ---------------------------------------------------------------------
        // 场景 12：H 键信号视角六项优化（滞回缩放、锁定/信道筛选、光标探针、3.3 中继阈值区分、视口预裁剪等价）
        // ---------------------------------------------------------------------
        System.out.println("\n[12] H 键信号视角：滞回缩放、锁定/信道筛选、光标探针与视口预裁剪");

        // 12a) 缩放滞回（560 / 640）避免 600px 阈值闪屏
        check("缩放滞回：数字模式下 639 保持数字、640 切范围；范围模式下 561 保持范围、560 退数字",
                !silicon.util.SignalOverlay.nextRangeMode(false, 600f)
                        && !silicon.util.SignalOverlay.nextRangeMode(false, 639f)
                        && silicon.util.SignalOverlay.nextRangeMode(false, 640f)
                        && silicon.util.SignalOverlay.nextRangeMode(true, 600f)
                        && silicon.util.SignalOverlay.nextRangeMode(true, 561f)
                        && !silicon.util.SignalOverlay.nextRangeMode(true, 560f),
                "hysteresis ok");

        // 12b) 编码解析优先级（锁定 > 配置面板 > 悬停 > 自动）与锁定/信道开关切换
        silicon.util.SignalOverlay.setLockedCode(null);
        silicon.util.SignalOverlay.setFilterChannel(0);
        silicon.util.SignalOverlay.toggleLockedCode("J001");
        boolean lockOn = "J001".equals(silicon.util.SignalOverlay.lockedCode());
        silicon.util.SignalOverlay.toggleLockedCode("J001");
        boolean lockOff = silicon.util.SignalOverlay.lockedCode() == null;
        silicon.util.SignalOverlay.toggleFilterChannel(5);
        boolean chOn = silicon.util.SignalOverlay.filterChannel() == 5;
        silicon.util.SignalOverlay.toggleFilterChannel(5);
        boolean chOff = silicon.util.SignalOverlay.filterChannel() == 0;
        check("编码优先级（锁定>配置>悬停>自动）与底部图例锁定/信道筛选开关正确",
                "LOCK".equals(silicon.util.SignalOverlay.resolveViewCode("LOCK", "CFG1", "HOV1"))
                        && "CFG1".equals(silicon.util.SignalOverlay.resolveViewCode(null, "CFG1", "HOV1"))
                        && "HOV1".equals(silicon.util.SignalOverlay.resolveViewCode(null, null, "HOV1"))
                        && silicon.util.SignalOverlay.resolveViewCode(null, null, null) == null
                        && lockOn && lockOff && chOn && chOff,
                "lock=" + lockOn + "/" + lockOff + " ch=" + chOn + "/" + chOff);

        // 12c) 光标探针：强区可中继、13 格弱边缘不可中继、单信道过滤隔离、干扰盲区识别
        silicon.util.SignalOverlay.ProbeResult pStrong = silicon.util.SignalOverlay.probeTile(
                Team.sharded, 15 * 8f, 90 * 8f, "J001", 0);
        boolean probeStrongOk = pStrong.totalEff > 90f && pStrong.channel == 5
                && "J001".equals(pStrong.code) && pStrong.relayCapable && !pStrong.jammed && pStrong.groundEff > 90f;

        silicon.util.SignalOverlay.ProbeResult pFilteredOut = silicon.util.SignalOverlay.probeTile(
                Team.sharded, 15 * 8f, 90 * 8f, "J001", 2);
        boolean probeFilterOk = pFilteredOut.totalEff == 0f && !pFilteredOut.jammed;

        silicon.util.SignalOverlay.ProbeResult pWeakEdge = silicon.util.SignalOverlay.probeTile(
                Team.sharded, 28 * 8f, 90 * 8f, "J001", 5);
        boolean probeWeakOk = pWeakEdge.totalEff > 0f && pWeakEdge.totalEff <= SignalRelay.FORWARD_THRESHOLD
                && !pWeakEdge.relayCapable && !pWeakEdge.jammed;

        SignalJammer.SignalJammerBuild jamProbe = placePowered(blkJammer, Team.crux, 25, 90);
        jamProbe.jamChannel = 5;
        SignalJammer.markDirty();
        silicon.util.SignalOverlay.ProbeResult pJammed = silicon.util.SignalOverlay.probeTile(
                Team.sharded, 25 * 8f, 90 * 8f, "J001", 5);
        boolean probeJamOk = pJammed.totalEff == 0f && pJammed.jammed && pJammed.interference > 50f;
        jamProbe.kill();

        check("光标探针：强区可中继、弱边缘(≤3.3)标弱信号、单信道筛选精准隔离、干扰盲区准确报干扰强度",
                probeStrongOk && probeFilterOk && probeWeakOk && probeJamOk,
                "strong=" + probeStrongOk + " filter=" + probeFilterOk
                        + " weak=" + probeWeakOk + " jam=" + probeJamOk);

        // 12d) 视口预裁剪与全量计算结果严格等价，且拓扑版本号在变更时递增
        int revBefore = SignalChannel.topologyRevision();
        SignalSource.markDirty();
        int revAfter = SignalChannel.topologyRevision();
        float[] fullEff = new float[SignalJammer.CHANNEL_MAX + 1];
        float[] cullEff = new float[SignalJammer.CHANNEL_MAX + 1];
        Building[] tmpSrc = new Building[SignalJammer.CHANNEL_MAX + 1];
        String[] tmpCode = new String[SignalJammer.CHANNEL_MAX + 1];
        SignalChannel.usableAll(Team.sharded, 15 * 8f, 90 * 8f, fullEff, tmpSrc, null, tmpCode, null);
        SignalChannel.setOverlayBounds(Team.sharded, 10 * 8f, 85 * 8f, 20 * 8f, 95 * 8f);
        try {
            SignalChannel.usableAll(Team.sharded, 15 * 8f, 90 * 8f, cullEff, tmpSrc, null, tmpCode, null);
        } finally {
            SignalChannel.clearOverlayBounds();
        }
        check("视口预裁剪与全量 SINR 计算结果严格一致且拓扑版本号随变动自增",
                revAfter > revBefore && Math.abs(fullEff[5] - cullEff[5]) < 1e-4f && cullEff[5] > 90f,
                "rev=" + revBefore + "->" + revAfter + " full=" + fullEff[5] + " cull=" + cullEff[5]);

        // ---------------------------------------------------------------------
        // 场景 13：信号方块蓝图往返、自定义编码恢复、最干净信道选取与中继上游/可达判定
        // ---------------------------------------------------------------------
        System.out.println("\n[13] 信号方块蓝图 config 往返、自定义编码、最干净信道与中继上游连线");

        // 13a) 蓝图/复制粘贴 config() 往返：SignalSource(channel) / SignalRelay(selectedSource) / SignalJammer(jamChannel)
        SignalSource.SignalSourceBuild srcBp = placeSource(Team.sharded, 5, 5, "SRC1", 4);
        SignalSource.SignalSourceBuild srcBpClone = placeSource(Team.sharded, 7, 5, "SRC2", 1);
        srcBpClone.configured(null, srcBp.config());

        SignalRelay.SignalRelayBuild relayBp = placePowered(blkRelay, Team.sharded, 9, 5);
        relayBp.configured(null, "SRC1");
        SignalRelay.SignalRelayBuild relayBpClone = placePowered(blkRelay, Team.sharded, 11, 5);
        relayBpClone.configured(null, relayBp.config());
        SignalRelay.SignalRelayBuild relayUnbound = placePowered(blkRelay, Team.sharded, 13, 5);
        relayUnbound.selectedSource = null;

        SignalJammer.SignalJammerBuild jamBp = placePowered(blkJammer, Team.sharded, 15, 5);
        jamBp.configured(null, Integer.valueOf(3));
        SignalJammer.SignalJammerBuild jamBpClone = placePowered(blkJammer, Team.sharded, 17, 5);
        jamBpClone.configured(null, jamBp.config());

        check("信号源/中继器/干扰器 config() 蓝图往返完整保留信道与绑定编码（未绑定中继返回 null）",
                Integer.valueOf(4).equals(srcBp.config()) && srcBpClone.channel == 4
                        && "SRC1".equals(relayBp.config()) && "SRC1".equals(relayBpClone.selectedSource)
                        && relayUnbound.config() == null
                        && Integer.valueOf(3).equals(jamBp.config()) && jamBpClone.jamChannel == 3,
                "srcCh=" + srcBpClone.channel + " relay=" + relayBpClone.selectedSource
                        + " unbound=" + relayUnbound.config() + " jamCh=" + jamBpClone.jamChannel);

        // 13b) 信号源自定义 4 位编码（合法生效并立即触发上行门控恢复，非法串被拒绝）
        srcBpClone.configured(null, "MAIN");
        boolean validApplied = srcBpClone.signal != null && "MAIN".equals(srcBpClone.signal.name)
                && SignalChannel.hasLiveSource(Team.sharded, "MAIN");
        srcBpClone.configured(null, "bad!"); // 非法编码不得覆盖
        boolean invalidRejected = srcBpClone.signal != null && "MAIN".equals(srcBpClone.signal.name);
        check("信号源支持自定义 4 位合法编码（如 MAIN）并拒绝非法输入",
                validApplied && invalidRejected,
                "applied=" + validApplied + " rejected=" + invalidRejected);

        // 13c) 最干净信道选取：干扰器压制信道 1、2 时，信道 5 零干扰（且排除自身）
        SignalSource.SignalSourceBuild srcClean = placeSource(Team.sharded, 60, 15, "CLN1", 1);
        SignalJammer.SignalJammerBuild jamC1 = placePowered(blkJammer, Team.crux, 62, 15);
        jamC1.jamChannel = 1;
        SignalJammer.SignalJammerBuild jamC2 = placePowered(blkJammer, Team.crux, 62, 17);
        jamC2.jamChannel = 2;
        SignalJammer.markDirty();
        int cleanest = SignalChannel.cleanestChannel(Team.sharded, srcClean.x, srcClean.y, srcClean);
        check("SignalChannel.cleanestChannel 避开 1/2 信道直接干扰与 3/4 邻道泄漏，精准推荐信道 5",
                cleanest == 5, "cleanest=" + cleanest);
        jamC1.kill();
        jamC2.kill();

        // 13d) 中继器可达性判定与上游发射机查找（先移除同信道干扰测试建筑，隔离校验 SRC1 可达性）
        srcBpClone.kill();
        jamBp.kill();
        jamBpClone.kill();
        float reachNear = SignalRelay.SignalRelayBuild.inboundCombinedAt(Team.sharded, "SRC1", 9 * 8f, 5 * 8f);
        float reachFar = SignalRelay.SignalRelayBuild.inboundCombinedAt(Team.sharded, "SRC1", 50 * 8f, 5 * 8f);
        Building upFound = silicon.util.SignalOverlay.findRelayUpstream(Team.sharded, relayBp);
        check("中继器入站合成可达判定准确且 findRelayUpstream 精准定位上游信号源",
                reachNear > SignalRelay.FORWARD_THRESHOLD && reachFar == 0f && upFound == srcBp,
                "near=" + reachNear + " far=" + reachFar + " up=" + upFound);

        srcBp.kill();
        srcClean.kill();
        relayBp.kill();
        relayBpClone.kill();
        relayUnbound.kill();

        // ---------------------------------------------------------------------
        // 汇总
        // ---------------------------------------------------------------------
        System.out.println("\n=== 多队伍实测结果: 通过 " + passed + " / 失败 " + failed + " ===");
        if (failed > 0) System.exit(1);
    }
}
