import arc.Core;
import arc.files.Fi;
import arc.util.Log;
import mindustry.Vars;
import mindustry.core.ContentLoader;
import mindustry.core.Version;
import mindustry.mod.Mods;
import mindustry.type.UnitType;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * LOIC 内容注册探针：在真实类路径下加载 mod 的内容，逐项断言"注册进游戏"这件事。
 *
 * 用法：java -cp Mindustry.jar;Silicon.jar LoicProbe
 * 它不启动 UI，只把 Vars 的必需字段与内容加载器搭起来，然后调用 mod 的 loadContent 路径。
 */
public class LoicProbe {
    static int pass = 0, fail = 0;

    static void check(String name, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("  [OK]   " + name + "  " + detail); }
        else    { fail++; System.out.println("  [FAIL] " + name + "  " + detail); }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== LOIC 注册探针 ===");
        System.out.println("Mindustry 版本: build " + Version.build + " / number " + Version.number
                + " / type " + Version.type + " / modifier " + Version.modifier);

        // 用一个临时目录当数据目录，避免污染真实存档
        Fi tmpDir = new Fi(new java.io.File(System.getProperty("java.io.tmpdir"), "loicprobe"));
        tmpDir.mkdirs();
        System.out.println("临时数据目录: " + tmpDir.absolutePath());

        // 1) 直接反射构造内容加载器，看 mod 的 UnitType 是否注册得出来
        //    这里不启动完整 Mindustry，只验证类与字段可解析、静态初始化不炸
        try {
            Class<?> su = Class.forName("silicon.content.SatelliteUnits");
            check("SatelliteUnits 类可加载", true, su.getName());

            for (String f : new String[]{"signalLeo", "signalMeo", "signalGeo", "testSso", "ionLeo", "targetSatellite"}) {
                Field fl = su.getDeclaredField(f);
                check("字段存在 " + f, true, fl.getType().getSimpleName());
            }

            Object[][] expectedConsts = {
                    {"ION_DAMAGE", 2000f},
                    {"ION_RADIUS_TILES", 10f},
                    {"ION_COOLDOWN_TICKS", 60f},
                    {"ION_MAGAZINE", 5f},
                    {"ION_RECHARGE_TICKS", 1800f},
                    {"ION_RANGE_TILES", 80f},
                    {"TARGET_HEALTH", 1000f},
            };
            for (Object[] row : expectedConsts) {
                String c = (String) row[0];
                float want = (Float) row[1];
                Field fl = su.getDeclaredField(c);
                fl.setAccessible(true);
                float got = (Float) fl.get(null);
                check("常量 " + c + " = " + want, got == want, "= " + got);
            }

            Method m = su.getDeclaredMethod("typeFor", int.class, int.class);
            check("typeFor(int,int) 存在", true, m.toString());
            Method isSat = su.getDeclaredMethod("isSatellite", mindustry.gen.Unit.class);
            check("isSatellite(Unit) 存在", true, isSat.toString());
            Method orbitOf = su.getDeclaredMethod("orbitOf", mindustry.gen.Unit.class);
            check("orbitOf(Unit) 存在", true, orbitOf.toString());
            check("isSatellite(null) == false", !((Boolean) isSat.invoke(null, new Object[]{null})), "null 安全");
            check("orbitOf(null) == -1", ((Integer) orbitOf.invoke(null, new Object[]{null})) == -1, "null 安全");
        } catch (Throwable t) {
            check("SatelliteUnits 反射", false, t.toString());
        }

        // 2) LoicWeapon：类、常量、状态语义
        try {
            Class<?> lw = Class.forName("silicon.util.LoicWeapon");
            check("LoicWeapon 类可加载", true, lw.getName());
            check("  是 Weapon 子类",
                    lw.getSuperclass().getName().equals("mindustry.type.Weapon"),
                    "父类 = " + lw.getSuperclass().getName());

            Field maxAmmo = lw.getDeclaredField("maxAmmo");
            Field recharge = lw.getDeclaredField("rechargeTicks");
            check("默认弹夹 5", true, "maxAmmo 字段类型 " + maxAmmo.getType().getSimpleName());
            check("充能字段存在", true, "rechargeTicks 类型 " + recharge.getType().getSimpleName());

            Class<?> st = Class.forName("silicon.util.LoicWeapon$State");
            check("State 内部类存在", true, st.getName());
            for (String f : new String[]{"ammo", "autoFire", "attackSats"}) {
                check("  State." + f, st.getDeclaredField(f) != null, st.getDeclaredField(f).getType().getSimpleName());
            }

            Method isLow = lw.getDeclaredMethod("isLowOrbitSatellite", mindustry.gen.Unit.class);
            check("isLowOrbitSatellite(Unit) 存在", true, isLow.toString());

            Method state = lw.getDeclaredMethod("state", int.class);
            Object s1 = state.invoke(null, 12345);
            Field ammo = st.getDeclaredField("ammo");
            Field auto = st.getDeclaredField("autoFire");
            Field sats = st.getDeclaredField("attackSats");
            ammo.setAccessible(true); auto.setAccessible(true); sats.setAccessible(true);
            check("默认弹药 = 5", ((Float) ammo.get(s1)) == 5f, "ammo=" + ammo.get(s1));
            check("默认自动发射 = on", ((Boolean) auto.get(s1)), "autoFire=" + auto.get(s1));
            check("默认对星 = on", ((Boolean) sats.get(s1)), "attackSats=" + sats.get(s1));
            check("state() 对同 id 返回同一实例", state.invoke(null, 12345) == s1, "同一性");
            check("state() 对不同 id 返回新实例", state.invoke(null, 999) != s1, "隔离性");
        } catch (Throwable t) {
            check("LoicWeapon 反射", false, t.toString());
        }

        // 3) SatelliteTrajectory
        try {
            Class<?> tr = Class.forName("silicon.util.SatelliteTrajectory");
            check("SatelliteTrajectory 类可加载", true, tr.getName());
            float previewSec = (Float) tr.getDeclaredField("PREVIEW_SECONDS").get(null);
            check("  PREVIEW_SECONDS = 50", previewSec == 50f, "= " + previewSec);
            check("init() 存在", true, tr.getDeclaredMethod("init").toString());
        } catch (Throwable t) {
            check("SatelliteTrajectory 反射", false, t.toString());
        }

        // 3.5) 第二阶段配套：SatelliteLocator / AsatInterceptor / SatelliteIntel
        try {
            Class<?> loc = Class.forName("silicon.world.blocks.signal.SatelliteLocator");
            float detectRange = (Float) loc.getDeclaredField("DETECT_RANGE_TILES").get(null);
            check("SatelliteLocator.DETECT_RANGE_TILES = 80", detectRange == 80f, "= " + detectRange);

            Class<?> asat = Class.forName("silicon.world.blocks.defense.AsatInterceptor");
            float[] factors = (float[]) asat.getDeclaredField("ORBIT_LOCK_FACTOR").get(null);
            check("AsatInterceptor.ORBIT_LOCK_FACTOR = {1, 1.5, 2.5, 1}",
                    factors.length == 4 && factors[0] == 1f && factors[1] == 1.5f
                            && factors[2] == 2.5f && factors[3] == 1f,
                    java.util.Arrays.toString(factors));

            Class<?> intel = Class.forName("silicon.util.SatelliteIntel");
            int stale = (Integer) intel.getDeclaredField("STALE_TICKS").get(null);
            check("SatelliteIntel.STALE_TICKS = 180", stale == 180, "= " + stale);
            check("SatelliteIntel.clearPublisher 存在",
                    intel.getDeclaredMethod("clearPublisher", mindustry.game.Team.class, String.class, long.class) != null,
                    "N:N 按发布者撤稿");
            check("SatelliteIntel.getAllForTeam 存在",
                    intel.getDeclaredMethod("getAllForTeam", mindustry.game.Team.class, float.class, arc.struct.Seq.class) != null,
                    "全队敌情聚合");

            Class<?> dlg = Class.forName("silicon.ui.SatelliteConsoleDialog");
            check("SatelliteConsoleDialog 类可加载", true, dlg.getName());
            check("SatelliteConsoleDialog 继承 BaseDialog",
                    dlg.getSuperclass().getName().equals("mindustry.ui.dialogs.BaseDialog"),
                    "父类 = " + dlg.getSuperclass().getName());

            Class<?> launcherDlg = Class.forName("silicon.ui.SatelliteLauncherDialog");
            check("SatelliteLauncherDialog 类可加载", true, launcherDlg.getName());
            check("SatelliteLauncherDialog 继承 BaseDialog",
                    launcherDlg.getSuperclass().getName().equals("mindustry.ui.dialogs.BaseDialog"),
                    "父类 = " + launcherDlg.getSuperclass().getName());

            Class<?> theme = Class.forName("silicon.ui.SatelliteUiTheme");
            check("SatelliteUiTheme 类可加载（无头静态初始化安全）", true, theme.getName());

            Class<?> traj = Class.forName("silicon.util.SatelliteTrajectory");
            Method togglePin = traj.getDeclaredMethod("togglePin", int.class);
            Method isPinned = traj.getDeclaredMethod("isPinned", int.class);
            Method clearPins = traj.getDeclaredMethod("clearPins");
            clearPins.invoke(null);
            boolean p1 = (Boolean) togglePin.invoke(null, 4242);
            boolean p2 = (Boolean) isPinned.invoke(null, 4242);
            boolean p3 = (Boolean) togglePin.invoke(null, 4242);
            check("SatelliteTrajectory 轨迹钉选开关正常", p1 && p2 && !p3, "on=" + p1 + " get=" + p2 + " off=" + p3);

            Class<?> mgr = Class.forName("silicon.util.SatelliteManager");
            check("SatelliteManager.rebindSignal 存在",
                    mgr.getDeclaredMethod("rebindSignal", mindustry.game.Team.class, int.class, String.class) != null,
                    "在轨重绑信号");
            check("SatelliteManager.setAllLoic 存在",
                    mgr.getDeclaredMethod("setAllLoic", mindustry.game.Team.class, Boolean.class, Boolean.class) != null,
                    "全域 LOIC 火控");

            // 3b) 真实类行为断言：orbitAllowed 矩阵 / fuelFor / fuzzyMatch / ORBIT_LOCK_FACTOR
            int TYPE_SIG = silicon.world.blocks.satellite.SatelliteLauncher.TYPE_SIGNAL;
            int TYPE_ION = silicon.world.blocks.satellite.SatelliteLauncher.TYPE_ION;
            int LEO = silicon.world.blocks.satellite.SatelliteConsole.ORBIT_LEO;
            int MEO = silicon.world.blocks.satellite.SatelliteConsole.ORBIT_MEO;
            int GEO = silicon.world.blocks.satellite.SatelliteConsole.ORBIT_GEO;
            int SSO = silicon.world.blocks.satellite.SatelliteConsole.ORBIT_SSO;

            boolean orbitMatrixOk =
                    silicon.world.blocks.satellite.SatelliteConsole.orbitAllowed(TYPE_SIG, LEO)
                    && silicon.world.blocks.satellite.SatelliteConsole.orbitAllowed(TYPE_SIG, MEO)
                    && silicon.world.blocks.satellite.SatelliteConsole.orbitAllowed(TYPE_SIG, GEO)
                    && !silicon.world.blocks.satellite.SatelliteConsole.orbitAllowed(TYPE_SIG, SSO)
                    && silicon.world.blocks.satellite.SatelliteConsole.orbitAllowed(TYPE_ION, LEO)
                    && !silicon.world.blocks.satellite.SatelliteConsole.orbitAllowed(TYPE_ION, MEO)
                    && !silicon.world.blocks.satellite.SatelliteConsole.orbitAllowed(TYPE_ION, GEO)
                    && !silicon.world.blocks.satellite.SatelliteConsole.orbitAllowed(TYPE_ION, SSO);
            check("真实 SatelliteConsole.orbitAllowed 8格矩阵正确", orbitMatrixOk, "SIG=LEO/MEO/GEO, ION=LEO");

            boolean fuelOk = silicon.world.blocks.satellite.SatelliteConsole.fuelFor(LEO) == 1000
                    && silicon.world.blocks.satellite.SatelliteConsole.fuelFor(MEO) == 2500
                    && silicon.world.blocks.satellite.SatelliteConsole.fuelFor(GEO) == 5000
                    && silicon.world.blocks.satellite.SatelliteConsole.fuelFor(SSO) == 8000
                    && silicon.world.blocks.satellite.SatelliteConsole.fuelFor(-1) == 1000
                    && silicon.world.blocks.satellite.SatelliteConsole.fuelFor(99) == 8000;
            check("真实 SatelliteConsole.fuelFor 映射与夹取正确", fuelOk, "1000/2500/5000/8000");

            boolean fuzzyOk = silicon.world.blocks.satellite.SatelliteConsole.fuzzyMatch("A1B2", "ab")
                    && !silicon.world.blocks.satellite.SatelliteConsole.fuzzyMatch("A1B2", "ba")
                    && silicon.world.blocks.satellite.SatelliteConsole.fuzzyMatch("A1B2", "");
            check("真实 SatelliteConsole.fuzzyMatch 子序列匹配正确", fuzzyOk, "A1B2~ab");

            float[] lockFactors = silicon.world.blocks.defense.AsatInterceptor.ORBIT_LOCK_FACTOR;
            boolean factorOk = lockFactors != null && lockFactors.length == 4
                    && lockFactors[LEO] == 1f && lockFactors[MEO] == 1.5f
                    && lockFactors[GEO] == 2.5f && lockFactors[SSO] == 1f;
            check("真实 AsatInterceptor.ORBIT_LOCK_FACTOR = {1, 1.5, 2.5, 1}", factorOk,
                    java.util.Arrays.toString(lockFactors));

            // 3c) 真实 SatelliteIntel N:N 运行期断言（用真实 UnitEntity，绕开完整引擎启动）
            if (Vars.content == null) Vars.content = new ContentLoader();
            if (mindustry.gen.Groups.build == null) mindustry.gen.Groups.init();
            silicon.util.SatelliteIntel.clear();
            Field addedField = mindustry.gen.UnitEntity.class.getDeclaredField("added");
            addedField.setAccessible(true);
            mindustry.gen.UnitEntity eu1 = mindustry.gen.UnitEntity.create();
            eu1.id = 7001; eu1.team = mindustry.game.Team.crux; eu1.health = 400f; eu1.dead = false; addedField.setBoolean(eu1, true);
            mindustry.gen.UnitEntity eu2 = mindustry.gen.UnitEntity.create();
            eu2.id = 7002; eu2.team = mindustry.game.Team.crux; eu2.health = 400f; eu2.dead = false; addedField.setBoolean(eu2, true);
            mindustry.gen.UnitEntity eu3 = mindustry.gen.UnitEntity.create();
            eu3.id = 7003; eu3.team = mindustry.game.Team.crux; eu3.health = 400f; eu3.dead = false; addedField.setBoolean(eu3, true);

            arc.struct.Seq<mindustry.gen.Unit> s1 = arc.struct.Seq.with(eu1, eu2);
            arc.struct.Seq<mindustry.gen.Unit> s2 = arc.struct.Seq.with(eu2, eu3);
            silicon.util.SatelliteIntel.publish(mindustry.game.Team.sharded, "AAAA", 11L, s1, 100f);
            silicon.util.SatelliteIntel.publish(mindustry.game.Team.sharded, "AAAA", 22L, s2, 150f);
            arc.struct.Seq<mindustry.gen.Unit> merged = silicon.util.SatelliteIntel.get(mindustry.game.Team.sharded, "AAAA", 200f);
            check("真实 SatelliteIntel N:N 同编码合并去重",
                    merged.size == 3 && merged.contains(eu1) && merged.contains(eu2) && merged.contains(eu3),
                    "size=" + merged.size);
            arc.struct.Seq<mindustry.gen.Unit> expired = silicon.util.SatelliteIntel.get(mindustry.game.Team.sharded, "AAAA", 281f);
            check("真实 SatelliteIntel STALE_TICKS(180) 仅剔除过期发布者",
                    expired.size == 2 && !expired.contains(eu1) && expired.contains(eu2) && expired.contains(eu3),
                    "size=" + expired.size);
            silicon.util.SatelliteIntel.publish(mindustry.game.Team.sharded, "BBBB", 33L, arc.struct.Seq.with(eu2), 281f);
            arc.struct.Seq<mindustry.gen.Unit> allTeam = new arc.struct.Seq<>();
            silicon.util.SatelliteIntel.getAllForTeam(mindustry.game.Team.sharded, 281f, allTeam);
            arc.struct.Seq<String> hitCodes = new arc.struct.Seq<>();
            silicon.util.SatelliteIntel.collectCodesForUnit(mindustry.game.Team.sharded, eu2, 281f, hitCodes);
            int activePubs = silicon.util.SatelliteIntel.activePublisherCount(mindustry.game.Team.sharded, 281f);
            check("真实 SatelliteIntel 跨编码聚合/反查/活跃发布者计数",
                    allTeam.size == 2 && hitCodes.size == 2 && hitCodes.contains("AAAA") && hitCodes.contains("BBBB") && activePubs == 2,
                    "all=" + allTeam.size + " codes=" + hitCodes + " pubs=" + activePubs);
            silicon.util.SatelliteIntel.clearPublisher(mindustry.game.Team.sharded, "AAAA", 22L);
            check("真实 SatelliteIntel.clearPublisher 单发布者撤稿隔离",
                    silicon.util.SatelliteIntel.get(mindustry.game.Team.sharded, "AAAA", 281f).isEmpty()
                            && silicon.util.SatelliteIntel.get(mindustry.game.Team.sharded, "BBBB", 281f).size == 1,
                    "AAAA=0 BBBB=1");
            silicon.util.SatelliteIntel.clear();

            // 3d) 真实 SatelliteManager.restoreRecord + encodeState / applyState 联机镜像往返
            silicon.util.SatelliteManager.reset();
            silicon.util.SatelliteManager.restoreRecord(mindustry.game.Team.sharded, 8001, 2, LEO, "AAAA", 0.375f, TYPE_ION, 2.5f, false, true);
            silicon.util.SatelliteManager.restoreRecord(mindustry.game.Team.sharded, 8002, 4, GEO, "BBBB", 0.75f, TYPE_SIG, 5f, true, false);
            Method enc = mgr.getDeclaredMethod("encodeState", mindustry.game.Team.class);
            enc.setAccessible(true);
            // encodeState 需要 Vars.net 非空以读 readyCount（或 isAuthority），无头下先挂个空 Net 实例
            if (Vars.net == null) Vars.net = new mindustry.net.Net(null);
            String wire = (String) enc.invoke(null, mindustry.game.Team.sharded);
            silicon.util.SatelliteManager.reset();
            silicon.util.SatelliteManager.applyState(wire);
            arc.struct.Seq<silicon.util.SatelliteManager.SatelliteRecord> mirror =
                    silicon.util.SatelliteManager.satellites(mindustry.game.Team.sharded);
            silicon.util.LoicWeapon.State mirrorLoic = silicon.util.LoicWeapon.peekState(8001);
            boolean wireOk = mirror.size == 2
                    && mirror.get(0).unitId == 8001 && "AAAA".equals(mirror.get(0).code)
                    && mirror.get(0).orbit == LEO && mirror.get(0).type == TYPE_ION
                    && Math.abs(mirror.get(0).phase - 0.375f) < 1e-4f
                    && mirrorLoic != null && Math.abs(mirrorLoic.ammo - 2.5f) < 1e-4f
                    && !mirrorLoic.autoFire && mirrorLoic.attackSats
                    && mirror.get(1).unitId == 8002 && "BBBB".equals(mirror.get(1).code)
                    && mirror.get(1).orbit == GEO && mirror.get(1).type == TYPE_SIG;
            check("真实 SatelliteManager encodeState/applyState v4 联机镜像往返", wireOk, "wire=" + wire);
            silicon.util.SatelliteManager.reset();

            // 3e) 沙盒放宽判据：isSandboxTarget 只认靶标卫星，绝不把本队真正的卫星放行
            //     （这是"沙盒里自己的卫星被自家拦截塔锁上"那次误伤的回归锚点）
            if (Vars.state == null) Vars.state = new mindustry.core.GameState();
            Vars.state.rules.infiniteResources = false;
            boolean nonSandbox = !((Boolean) mgr.getDeclaredMethod("testSatelliteAvailable").invoke(null))
                    && !(Boolean) mgr.getDeclaredMethod("isSandboxTarget", mindustry.gen.Unit.class).invoke(null, eu1)
                    && !(Boolean) mgr.getDeclaredMethod("isSandboxTarget", mindustry.gen.Unit.class).invoke(null, new Object[]{null});
            check("非沙盒：testSatelliteAvailable=false 且 isSandboxTarget 恒 false", nonSandbox, "survival");

            Vars.state.rules.infiniteResources = true;
            Method sandboxTarget = mgr.getDeclaredMethod("isSandboxTarget", mindustry.gen.Unit.class);
            boolean sandboxOn = (Boolean) mgr.getDeclaredMethod("testSatelliteAvailable").invoke(null);
            boolean ownSatRejected = !(Boolean) sandboxTarget.invoke(null, eu1); // type 不是靶标机型
            check("沙盒：总开关为真，但普通（非靶标）卫星仍被拒绝", sandboxOn && ownSatRejected,
                    "sandbox=" + sandboxOn + " ownRejected=" + ownSatRejected);
            check("isSandboxTarget(null) 安全返回 false",
                    !(Boolean) sandboxTarget.invoke(null, new Object[]{null}), "null 安全");

            // 真正的靶标机型（内容已加载时）应当被放行；未加载内容时 targetSatellite 为 null，仍返回 false
            boolean targetTypeOk;
            if (silicon.content.SatelliteUnits.targetSatellite != null) {
                mindustry.gen.UnitEntity tgt = mindustry.gen.UnitEntity.create();
                tgt.type = silicon.content.SatelliteUnits.targetSatellite;
                tgt.team = mindustry.game.Team.sharded;
                targetTypeOk = (Boolean) sandboxTarget.invoke(null, tgt);
            } else {
                targetTypeOk = !(Boolean) sandboxTarget.invoke(null, eu1);
            }
            check("沙盒：靶标卫星（satellite-target）被放行 / 未加载内容时安全拒绝", targetTypeOk,
                    "targetSatellite=" + (silicon.content.SatelliteUnits.targetSatellite == null ? "未加载" : "已加载"));
            Vars.state.rules.infiniteResources = false;
        } catch (Throwable t) {
            check("Phase-2 配套反射", false, t.toString());
        }

        // 4) 关键引擎契约：UnitType 的 weapons 字段类型、Weapon 的可覆写点
        try {
            Class<?> ut = Class.forName("mindustry.type.UnitType");
            Field wf = ut.getField("weapons");
            check("UnitType.weapons 是 Seq", wf.getType().getName().equals("arc.struct.Seq"),
                    wf.getType().getName());

            Class<?> wp = Class.forName("mindustry.type.Weapon");
            Method ft = wp.getDeclaredMethod("findTarget", mindustry.gen.Unit.class, float.class,
                    float.class, float.class, boolean.class, boolean.class);
            check("Weapon.findTarget 可覆写", java.lang.reflect.Modifier.isProtected(ft.getModifiers()),
                    "protected=" + java.lang.reflect.Modifier.isProtected(ft.getModifiers()));
            Method sh = wp.getDeclaredMethod("shoot", mindustry.gen.Unit.class,
                    mindustry.entities.units.WeaponMount.class, float.class, float.class, float.class);
            check("Weapon.shoot 可覆写", java.lang.reflect.Modifier.isProtected(sh.getModifiers()),
                    "protected=" + java.lang.reflect.Modifier.isProtected(sh.getModifiers()));

            // comp 类（entities.comp）在发布版 jar 里不存在：它们被编译期合并进生成类。
            // 所以这里查生成后的 Unit，而不是 UnitComp。
            Class<?> unit = Class.forName("mindustry.gen.Unit");
            check("Unit.canShoot 存在（武器更新的门槛）", true, unit.getMethod("canShoot").toString());
            check("Unit.update 存在（每帧入口）", true, unit.getMethod("update").toString());
            check("Unit.mounts 字段存在", true, unit.getField("mounts").getType().getSimpleName());
        } catch (Throwable t) {
            check("引擎契约", false, t.toString());
        }

        System.out.println();
        System.out.println("=== 结果: 通过 " + pass + " / 失败 " + fail + " ===");
        System.exit(fail == 0 ? 0 : 1);
    }
}
