package silicon.util;

import arc.math.Mathf;
import arc.util.Time;
import mindustry.Vars;
import mindustry.entities.units.AIController;
import mindustry.gen.Unit;
import silicon.world.blocks.satellite.SatelliteConsole;

/**
 * 卫星轨迹控制器：星下点位置是"存档相位（自累加）的纯函数"，每帧直接覆写、速度清零——
 * - 轨迹为拟真星下点模型（SatelliteManager.scanX/scanY）：
 *   LEO/MEO 沿经度东西向匀速回绕、纬度正弦摆动（真实 LEO 地面轨迹形态），
 *   SSO 沿纬度南北向回绕（极轨），GEO 定点悬停于发射方位角（地球静止）；
 *   波形按 (1+漂移比) 失谐推进 → 相邻两圈轨迹错开，轨迹族随时间铺满全图（含四角）。
 * - 相位自累加并存在名册里（存档字段），控制器本身无外部状态：读档后经 UnitType.aiController
 *   工厂重建（轨道参数来自机型），从存档相位精确续接，不跳位（也不依赖 Time.time 是否被重置）；
 * - 位置覆写 + 零速度 ⇒ 物理推挤被即刻清除（叠加 hittable=false 的零碰撞对，双保险）；
 * - unit.rotation 取轨迹切线方向（解析导数），纯装饰；GEO 定点不更新朝向。
 * <p>
 * <b>为什么继承 AIController</b>：引擎的 possess 判定（InputHandler.java:783）要求
 * {@code unit.isAI()}，而 {@code isAI()} 的实现是 {@code controller instanceof AIController}
 * （UnitComp.java:494）。原先本类只 implement UnitController，isAI() 恒假、玩家按 Ctrl 点不进来。
 * 继承后 isAI() 为真，possess 流程放行。
 * <p>
 * {@link #updateUnit()} 覆写且**不调 super**：AIController 的实现会依次跑 updateVisuals /
 * updateTargeting / updateMovement（作战单位的索敌与移动），卫星的运动完全由轨迹函数决定，
 * 不需要那三步，调了反而会引入多余的朝向与目标逻辑。
 * <p>
 * 目标选择（武器卫星）：显式排除卫星类型是层间互不攻击的代码保证——当前机型无武器。
 */
public class OrbitSatelliteController extends AIController {
    /** 本机型对应的发射轨道（SatelliteConsole.ORBIT_*），决定轨迹形态与覆盖半径 */
    public final int orbit;

    public OrbitSatelliteController(int orbit) {
        this.orbit = orbit;
    }

    // unit() / unit(Unit) 由父类 AIController 提供（AIController.java:439/447），不再自己持有引用

    @Override
    public void updateUnit() {
        // 不调 super，见类注释
        applyMotion(unit, orbit);
    }

    /**
     * 轨迹运动（静态方法，两个调用点共用同一套逻辑）：
     * <p>
     * ① **未被接管**：本控制器每帧走这里。引擎只在服务端/单机调用 controller.updateUnit()
     *    （UnitComp.java:838-841 的 {@code !net.client()} 守卫），客机靠单位同步 + 插值取位置。
     * <p>
     * ② **被玩家接管**：本控制器**依然在跑** —— 卫星的 controller 是显式指定的
     *    （见 SatelliteUnits 里 controller 字段的赋值），不走 UnitType.java:281 那个会在
     *    playerControllable=true 时返回 CommandAI 的默认工厂，所以 possess 前后是同一个控制器，
     *    轨迹自然连续。这里的静态形式保留下来是给需要"脱离 controller 也能驱动"的场景备用。
     * <p>
     * 位置是存档相位的纯函数；同时每帧清零速度——接管期间玩家输入（InputHandler 会对玩家单位
     * 调 moveAt 改 vel）会被立刻抹掉，所以看得见轨迹在走、但改不动它。
     */
    public static void applyMotion(Unit u, int orbit) {
        if (u == null) return;
        // 名册未就绪（读档时序/旧档名册丢失）：本帧悬停，节流触发全局对账补建记录后恢复运动
        SatelliteManager.SatelliteRecord rec = SatelliteManager.recordOf(u.id);
        if (rec == null) {
            SatelliteManager.reconcileMissing();
            return;
        }

        // 星下点轨迹（纯函数，输入只有存档相位）：GEO 定点悬停，其余沿主轴回绕 + 正弦摆动。
        // 相位是自累加的存档字段（+= delta/周期），因此位置与 Time.time 这类全局时钟无关——
        // 引擎读档不会重置 Time.time（arc Time.clear() 只清 runs），若用「相位 + 全局时钟/周期」
        // 结算，同一次会话内读档会多绕「存档时运行时长/周期」圈（实测踩坑）。
        if (rec.ecmCooldown > 0f) {
            rec.ecmCooldown = Math.max(0f, rec.ecmCooldown - Time.delta);
        }
        if (orbit != SatelliteConsole.ORBIT_GEO) {
            int dir = rec.orbitDir < 0 ? -1 : 1;
            rec.phase += dir * (Time.delta / SatelliteManager.orbitPeriod(orbit));
        }
        u.set(SatelliteManager.scanX(rec), SatelliteManager.scanY(rec));
        u.vel.set(0f, 0f);
        if (orbit == SatelliteConsole.ORBIT_GEO) return; // 定点：朝向不更新
        u.rotation = tangentAngle(
                orbit,
                SatelliteManager.scanU(rec),
                rec.waveOffset,
                rec.orbitDir,
                Vars.world.unitWidth(),
                Vars.world.unitHeight(),
                SatelliteManager.scanInset(orbit));
    }

    /**
     * 远程联机客机本地接管时的轨道预测：仅更新本地镜像坐标/朝向，由服务端每 30 tick 的 sat-state 校偏。
     * 不触发权威侧 reconcileMissing / ecmCooldown 维护。
     */
    public static void applyLocalClientPrediction(Unit u, int orbit) {
        if (u == null || Vars.world == null || Vars.world.unitWidth() <= 0f || Vars.world.unitHeight() <= 0f) return;
        SatelliteManager.SatelliteRecord rec = SatelliteManager.recordOf(u.id);
        if (rec == null) return;
        if (orbit != SatelliteConsole.ORBIT_GEO) {
            int dir = rec.orbitDir < 0 ? -1 : 1;
            rec.phase += dir * (Time.delta / SatelliteManager.orbitPeriod(orbit));
        }
        u.set(SatelliteManager.scanX(rec), SatelliteManager.scanY(rec));
        u.vel.set(0f, 0f);
        if (orbit == SatelliteConsole.ORBIT_GEO) return;
        u.rotation = tangentAngle(
                orbit,
                SatelliteManager.scanU(rec),
                rec.waveOffset,
                rec.orbitDir,
                Vars.world.unitWidth(),
                Vars.world.unitHeight(),
                SatelliteManager.scanInset(orbit));
    }

    /**
     * 星下点轨迹在进度 {@code u} 处的解析切线角（默认波偏 0、顺行 +1，向后兼容旧签名）。
     */
    public static float tangentAngle(int orbit, float u, float worldW, float worldH, float inset) {
        return tangentAngle(orbit, u, 0f, 1, worldW, worldH, inset);
    }

    /**
     * 广义星下点轨迹解析切线角（支持波偏 waveOffset 与顺/逆行方向 orbitDir）。
     * GEO 定点轨道返回 90°（正北）。
     */
    public static float tangentAngle(int orbit, float u, float waveOffset, int orbitDir,
                                     float worldW, float worldH, float inset) {
        if (orbit == SatelliteConsole.ORBIT_GEO) return 90f;
        float k = Mathf.PI2 * (1f + SatelliteManager.SCAN_DRIFT);
        float wave = k * u + waveOffset;
        float dir = orbitDir < 0 ? -1f : 1f;
        float dx, dy;
        if (orbit == SatelliteConsole.ORBIT_SSO) {
            float amp = Math.max(worldW / 2f - inset, SatelliteManager.SCAN_MARGIN);
            dx = amp * k * Mathf.cos(wave) * dir;
            dy = worldH * dir;
        } else {
            float amp = Math.max(worldH / 2f - inset, SatelliteManager.SCAN_MARGIN);
            dx = worldW * dir;
            dy = amp * k * Mathf.cos(wave) * dir;
        }
        // 注意：Arc 的 Mathf.atan2(x, y) 参数顺序与标准库 Math.atan2(y, x) 相反
        return Mathf.atan2(dx, dy) * Mathf.radDeg;
    }
}
