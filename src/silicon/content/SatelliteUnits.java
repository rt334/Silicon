package silicon.content;

import arc.Core;
import arc.graphics.Color;
import arc.graphics.Pixmap;
import arc.graphics.Texture;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.TextureRegion;
import arc.math.Angles;
import arc.math.Interp;
import arc.math.Mathf;
import arc.struct.ObjectMap;
import arc.util.Time;
import mindustry.Vars;
import mindustry.entities.Effect;
import mindustry.gen.Bullet;
import mindustry.gen.Unit;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.type.UnitType;
import mindustry.world.meta.Env;
import silicon.world.blocks.satellite.SatelliteConsole;
import silicon.util.LoicWeapon;
import silicon.util.OrbitSatelliteController;
import silicon.util.SatelliteManager;

/**
 * 卫星实体机型（按轨道一型，共 4 型）：卫星是真实引擎单位（UnitEntity），轨道运动由
 * OrbitSatelliteController 以"相位+时间的纯函数"驱动——控制器无状态，读档即续接。
 * <p>
 * 隔离旗标（全部为 v159.7 引擎现成字段，见各注释）：
 * - targetable/hittable = false：所有索敌查询（Units.java:156/304/326 的 targetable 过滤）
 *   与所有伤害路径（Damage.java 系列的 hittable 过滤）对卫星完全失明——地面单位无法攻击卫星，
 *   子弹直接穿透（UnitComp.collides() 就是 hittable()，只管命中事件，不管物理推挤）。
 * - physics = false：退出异步物理系统（PhysicsProcess.begin 的 type.physics 过滤）——
 *   单位间推挤由 layerFlying/layerGround 物理体实现，与 hittable 无关；不加此旗标卫星
 *   会被编入 flying 物理层与飞行单位互相推挤（实测过的坑）。
 * - playerControllable = true：可被玩家按 Ctrl 接管（原版 possess 流程；InputHandler.java:783 判定
 *   unit.isAI() && team 相同 && !dead && playerControllable()）。**两者缺一不可**——
 *   OrbitSatelliteController 继承 AIController，isAI() 才为真（UnitComp.java:494 是 instanceof 判定）。
 *   接管前后用的都是同一个 controller（见下方 controller 显式指定的说明），轨迹不中断；接管期间由
 *   update(Unit) 补位驱动（possess 会把 controller 换成 Player 对象本身）；applyMotion 每帧把 vel
 *   归零，玩家输入改不动轨迹——能进去看，推不动它。
 * - logicControllable = false：逻辑处理器不可操控。
 * - allowedInPayloads = false：不可被 payload 方块装载搬运。
 * - drawMinimap = false：小地图不画（MinimapRenderer.java:158 过滤）——敌方小地图看不到卫星过境
 *   （代价：己方小地图也无点，由世界内轨道绘制补偿）。
 * - useUnitCap = false：不占用队伍单位上限，且永远不会触发超限击杀（UnitComp.java:596 的
 *   count() > cap() 分支；原版 eta 机甲/导弹机型同款处理）——卫星是环境实体，不该挤占军队编制。
 * - immunities = 全部状态效果：不受 EMP/减速等影响。
 * - hitSize = 24：右下角悬停信息面板的触发窗 = PlacementFragment.hovered() → Units.closestOverlap(5f)
 *   + 单位 hitbox/2（arc QuadTree 按 hitbox 相交），7px 时窗口仅约 8.5px 且卫星持续移动，鼠标几乎
 *   无法命中导致面板弹不出/不显示名称；24px 使窗口达约 17px。战斗语义不受影响——索敌/伤害/碰撞
 *   均被 targetable/hittable/collides 隔离，命中窗只服务鼠标悬停/拾取类查询。
 * - uiIcon/fullIcon = 程序化生成图标（loadIcon 覆写）：无 sprite 机型原版 loadIcon 会落到 error
 *   白方块，悬停面板/单位图鉴观感异常；生成 32×32 环+核+板图标替代。
 * - 未来武器卫星（激光）的目标选择由控制器驱动并显式排除卫星类型，且 hittable=false 使任何
 *   流弹/激光扫过其他卫星时直接穿透——"不同轨道层卫星互不攻击"由代码保证并双重兜底。
 * <p>
 * 卫星的编码/信道/相位等自定义数据不随单位持久化（无自定义实体组件），由
 * SatelliteConsole 的存档块代存（见 SatelliteManager.restoreRecord）。
 * 唯一 scripted 伤害入口：直接 unit.damage()（ASAT 拦截塔等自定义逻辑使用）。
 */
public class SatelliteUnits {
    public static UnitType signalLeo, signalMeo, signalGeo, testSso;
    /** 近地轨道离子炮（LOIC）专用机型：唯一挂武器的卫星，只在 LEO 使用 */
    public static UnitType ionLeo;
    /**
     * 靶标卫星：供 LOIC 与反卫星拦截塔验证整条攻击链路的测试靶标。
     * <p>
     * 它经 {@link #orbitSatellite(String, int)} 登记为 LEO 卫星机型，天然满足所有攻击侧的索敌条件：
     * <ul>
     *   <li>LOIC 的 {@code isLowOrbitSatellite()} 按机型取轨道（{@link #orbitOf}），本机型取 LEO，可被索敌；</li>
     *   <li>卫星定位器按 {@link #isSatellite} 探测 80 格内的在轨卫星，因此它也会被探测、被拦截塔锁定；</li>
     *   <li>血量 1000（见 {@link #TARGET_HEALTH}）：高于普通卫星的 400（2.5 倍），被离子炮一发击落。</li>
     * </ul>
     * <b>无需任何生成逻辑</b>：直接放置/刷出即可。缺名册的轨道卫星会被
     * {@code SatelliteManager.onWorldLoaded()} 的补建路径自动登记（控制器每 60 帧兜底触发一次），
     * 登记后即按 LEO 轨迹运动。
     */
    public static UnitType targetSatellite;

    /**
     * 靶标卫星血量：1000 —— LOIC 单发 2000，因此**一发即碎**，符合"靶子"的直觉；
     * 但仍高于普通卫星的 400（普通卫星被 ASAT 拦截塔两发击落，靶标需要略耐打一点才看得出命中）。
     */
    public static final float TARGET_HEALTH = 1000f;

    /**
     * 机型 → 轨道。卫星的识别与轨道查询**只能用机型**，不能用 controller。
     * <p>
     * <b>为什么不看 controller</b>：玩家按 Ctrl 接管卫星时，引擎会把 controller 替换成
     * {@code Player} 对象本身（PlayerComp.java:328 的 {@code unit.controller(this)}），
     * 所有 {@code controller() instanceof OrbitSatelliteController} 的判据在接管期间一律为 false。
     * 后果是接管中的卫星对定位器/反卫星塔/敌方 LOIC 全部隐身（而它自己的武器照常开火），
     * 同时本队轨道计数少 1、信号覆盖中断——直接可被当作玩法漏洞利用。
     * <p>
     * 机型不受接管影响（{@code unit.type} 全程不变），所以判据改到机型层。
     * 全部卫星机型都由 {@link #orbitSatellite(String, int)} 创建并在此登记。
     */
    private static final ObjectMap<UnitType, Integer> ORBIT_BY_TYPE = new ObjectMap<>();

    /** 是否为卫星单位（含 LOIC 与靶标）。接管前后结果一致。 */
    public static boolean isSatellite(Unit u){
        return u != null && u.type != null && ORBIT_BY_TYPE.containsKey(u.type);
    }

    /** 卫星机型对应的轨道（SatelliteConsole.ORBIT_*）；非卫星返回 -1。 */
    public static int orbitOf(Unit u){
        return u == null || u.type == null ? -1 : ORBIT_BY_TYPE.get(u.type, -1);
    }

    /** 是否允许向当前观察队伍展示 LOIC 的实时弹药/自动开火遥测弧（敌方不可窥探弹夹与火控状态） */
    public static boolean canShowLoicTelemetry(Unit u, mindustry.game.Team viewerTeam) {
        return u != null && (viewerTeam == null || u.team == viewerTeam);
    }

    public static void load() {
        // 名字不带 mod 前缀：MappableContent 构造时会经 content.transformName 无条件加 "silicon-" 前缀
        // （与 Blocks 同一惯例）；带前缀传入会变成 silicon-silicon-*，导致 bundle/贴图键全部落空
        signalLeo = orbitSatellite("satellite-leo", SatelliteConsole.ORBIT_LEO);
        signalMeo = orbitSatellite("satellite-meo", SatelliteConsole.ORBIT_MEO);
        signalGeo = orbitSatellite("satellite-geo", SatelliteConsole.ORBIT_GEO);
        // SSO（太阳同步/极轨）机型：轨道保留不动，机型也不改名。
        // 测试卫星**类型**已删除（不再可生产/发射），但 SSO 轨道与它的载体机型按原样保留。
        testSso = orbitSatellite("satellite-sso", SatelliteConsole.ORBIT_SSO);
        // 离子炮走**单位武器**：冷却、索敌、瞄准、开火与联机同步全部由引擎的 Weapon 处理，
        // 不需要另维护冷却表或自定义网络包（引擎的单位武器会自带建筑谓词，见 Weapon.findTarget）
        //
        // 但武器更新本身有个前提（核过源码，改这里之前先看）：
        //   WeaponsComp.update()（每单位每帧）→ mount.weapon.update(self(), mount)
        //   → Weapon.update() 里 `boolean can = unit.canShoot();`，而 can=false 时它是**整体 return**的
        //   → UnitComp.canShoot() = !disarmed && !(type.canBoost && isFlying())
        // 卫星是 flying=true 的单位，本行机型全都没设 canBoost（默认 false），所以 can 恒为 true、武器会更新，
        // LoicWeapon 的弹药恢复也在其中。**不要让卫星类型变成 canBoost**，也不要依赖「用状态效果停火」——
        // 那两件事都会让 can=false，武器更新被整个跳过（表现为弹药永不恢复、也不再开火）。
        // 需要停火请走控制台的「自动」开关（它只影响 LoicWeapon.shoot，不碰引擎这层）。
        ionLeo = orbitSatellite("satellite-loic", SatelliteConsole.ORBIT_LEO);
        // 允许玩家接管 LOIC 后把准星直接压在卫星脚下开炮（原版 aimDst 默认 hitSize/2 会把近距准星往外推）
        ionLeo.aimDst = 0f;
        ionLeo.weapons.add(ionWeapon());

        // 靶标卫星：放在 LEO（LOIC 的作战轨道），血量为 1000（普通卫星 400 的 2.5 倍）。
        // 注意不能设 hidden=true——沙盒单位面板与地图编辑器都用 !isHidden() 过滤，
        // 隐藏了就再也刷不出来，靶子也就没有意义了。
        targetSatellite = orbitSatellite("satellite-target", SatelliteConsole.ORBIT_LEO);
        targetSatellite.health = TARGET_HEALTH;
    }

    /**
     * 离子炮武器：**1 秒连射**、**5 发弹夹**、每 30 秒回 1 发；对地打建筑，也可打**低轨卫星**。
     * <p>
     * 索敌、弹药与两个开关（自动发射 / 攻击卫星）都在 {@link silicon.util.LoicWeapon} 里：
     * 引擎的武器没有"弹夹"概念（`reload` 只是开火间隔），所以那里用一张按 unitId 的状态表补上，
     * 并**重写** `findTarget` —— 不能在 `super.findTarget` 之后过滤，否则最近的若恰好是卫星且
     * "攻击卫星"关闭，会连更远的建筑一起漏掉。
     */
    /** 单次打击的中心伤害（溅射边缘由引擎按距离衰减） */
    public static final float ION_DAMAGE = 2000f;
    /** 溅射半径（格） */
    public static final float ION_RADIUS_TILES = 10f;
    /**
     * 武器索敌射程（格）。
     * <p>
     * 必须走 {@code rangeOverride}（见 {@link #ionWeapon()} 里的说明），直接赋 {@code range}
     * 会被引擎的 {@code calculateRange()} 覆盖成 {@code speed × lifetime}（135 格）。
     * <p>
     * 取 80 格：与反卫星拦截塔射程一致，形成"地面能打多远、天上就能打多远"的对称；
     * 悬停卫星时会画出这个范围（见 {@code SatelliteTrajectory}），便于判断能不能够到目标。
     */
    public static final float ION_RANGE_TILES = 80f;
    /** 开火间隔（tick）：1 秒 */
    public static final float ION_COOLDOWN_TICKS = 60f;
    /** 弹夹容量 */
    public static final float ION_MAGAZINE = 5f;
    /** 每恢复 1 发所需时间（tick）：30 秒 */
    public static final float ION_RECHARGE_TICKS = 30f * 60f;

    private static final Color ORBIT_COL_LEO = Color.valueOf("6fd8ff");
    private static final Color ORBIT_COL_MEO = Color.valueOf("7ef2a6");
    private static final Color ORBIT_COL_GEO = Color.valueOf("f2c968");
    private static final Color ORBIT_COL_SSO = Color.valueOf("c88cff");
    private static final Color ION_COL_CORE = Color.valueOf("ffe5b8");
    public static final Color ION_COL_MID = Color.valueOf("ff8a4c");
    private static final Color ION_COL_OUT = Color.valueOf("ff4238");
    private static final Color TARGET_COL = Color.valueOf("ff524d");

    /** LOIC 炮口离子脉冲特效 */
    public static final Effect ionShootFx = new Effect(24f, 64f, e -> {
        Draw.z(Layer.flyingUnit + 3f);
        float f = e.fin(), fout = e.fout();
        Draw.color(ION_COL_OUT, ION_COL_CORE, fout * 0.7f);
        Lines.stroke(0.8f + 2.2f * fout);
        Lines.circle(e.x, e.y, 4f + Interp.pow2Out.apply(f) * 18f);
        Drawf.tri(e.x, e.y, 6f * fout, 22f * (0.4f + 0.6f * fout), e.rotation);
        Draw.color(ION_COL_CORE, fout);
        Fill.circle(e.x, e.y, 4.5f * fout);
        Lines.stroke(1f);
        Draw.reset();
    });

    /** LOIC 轨道离子弹飞行尾迹 */
    public static final Effect ionTrailFx = new Effect(18f, 40f, e -> {
        Draw.z(Layer.effect);
        float fout = e.fout();
        Draw.color(ION_COL_OUT, ION_COL_MID, fout);
        Fill.circle(e.x, e.y, 2.8f * fout);
        Draw.color(ION_COL_CORE, fout * 0.85f);
        Fill.circle(e.x, e.y, 1.3f * fout);
        Draw.reset();
    });

    /** LOIC 命中爆炸：轨道离子冲击光柱 + 双层电磁环 + 高能火花 */
    public static final Effect ionHitFx = new Effect(48f, 220f, e -> {
        Draw.z(Layer.effect + 1f);
        float f = e.fin(), fout = e.fout();
        // 垂直天基离子残影光柱
        if (f < 0.45f) {
            float bf = 1f - f / 0.45f;
            float w = 14f * bf;
            Draw.color(ION_COL_OUT, bf * 0.55f);
            Fill.rect(e.x, e.y + 90f, w * 1.9f, 180f);
            Draw.color(ION_COL_CORE, bf * 0.9f);
            Fill.rect(e.x, e.y + 90f, w * 0.65f, 180f);
        }
        // 双层扩散冲击环
        Draw.color(ION_COL_OUT, fout * 0.9f);
        Lines.stroke(1.2f + 4.0f * fout);
        Lines.circle(e.x, e.y, 8f + Interp.pow3Out.apply(f) * (ION_RADIUS_TILES * 8f));
        Draw.color(ION_COL_CORE, fout * 0.85f);
        Lines.stroke(0.8f + 2.0f * fout);
        Lines.circle(e.x, e.y, 4f + Interp.pow2Out.apply(f) * (ION_RADIUS_TILES * 5.2f));
        // 高能火花四射
        Angles.randLenVectors(e.id, 14, 10f + Interp.pow3Out.apply(f) * (ION_RADIUS_TILES * 7.2f), (vx, vy) -> {
            Draw.color(ION_COL_MID, ION_COL_CORE, fout);
            Lines.stroke(1.6f * fout);
            Lines.lineAngle(e.x + vx, e.y + vy, Mathf.angle(vx, vy), 5f + 7f * fout);
        });
        if (f < 0.35f) {
            float fl = 1f - f / 0.35f;
            Draw.color(ION_COL_CORE, fl * 0.9f);
            Fill.circle(e.x, e.y, 16f * fl);
        }
        Lines.stroke(1f);
        Draw.reset();
    });

    /** LOIC 轨道对星离子光束（e.data 传入目标坐标 float[]{tx, ty}） */
    public static final Effect ionOrbitalBeamFx = new Effect(26f, 960f, e -> {
        if (!(e.data instanceof float[] target) || target.length < 2) return;
        float tx = target[0], ty = target[1];
        float fout = e.fout();
        Draw.z(Layer.flyingUnit + 4f);
        Draw.color(ION_COL_OUT, fout * 0.65f);
        Lines.stroke(7.5f * fout);
        Lines.line(e.x, e.y, tx, ty);
        Draw.color(ION_COL_MID, fout * 0.9f);
        Lines.stroke(3.8f * fout);
        Lines.line(e.x, e.y, tx, ty);
        Draw.color(ION_COL_CORE, fout);
        Lines.stroke(1.8f * fout);
        Lines.line(e.x, e.y, tx, ty);
        Fill.circle(e.x, e.y, 5f * fout);
        Fill.circle(tx, ty, 8f * fout);
        Lines.stroke(1f);
        Draw.reset();
    });

    static silicon.util.LoicWeapon ionWeapon() {
        mindustry.entities.bullet.BulletType shot = new mindustry.entities.bullet.BulletType() {
            {
                damage = ION_DAMAGE;
                splashDamage = ION_DAMAGE;
                splashDamageRadius = ION_RADIUS_TILES * 8f;
                // 轨道离子弹从高空垂直投射：飞越中途墙体与单位，精准在瞄准点引爆并造成 10 格范围溅射；
                // 保持 collidesGround/collidesAir = true 以供地面与低轨卫星索敌及范围溅射伤害使用。
                collides = false;
                collidesTiles = false;
                collidesGround = true;   // 打地面目标（建筑与地面单位溅射）
                collidesAir = true;      // 也要能打低轨卫星（引擎的单位索敌靠 isFlying 放行）
                despawnHit = true;       // 抵达落点（生命周期结束）时触发命中与 10 格溅射
                scaleLife = true;        // 按「炮口→瞄准点」距离缩放飞行时间，实现指哪打哪
                speed = 12f;             // 从轨道砸下：够快，但保留可见的坠落过程
                // lifetime 严格等于 range / speed（640 / 12），配合 scaleLife 使落点与准星严丝合缝，
                // 超出 80 格射程时自动截断在最大射程边缘引爆（与原版炮兵单位手感一致）。
                lifetime = (ION_RANGE_TILES * 8f) / speed;
                // ★ 索敌射程必须用 rangeOverride，**不能**直接赋给 range：
                //   BulletType.init()（引擎 BulletType.java:854）与 afterPatch()（:402）都会
                //   无条件执行 `range = calculateRange()`，把直接赋给 range 的值覆盖掉；
                //   而 calculateRange() 的第一行就是 `if(rangeOverride > 0) return rangeOverride`。
                rangeOverride = ION_RANGE_TILES * 8f;
                range = ION_RANGE_TILES * 8f;
                shootEffect = ionShootFx;
                smokeEffect = mindustry.content.Fx.shootBigSmoke2;
                trailEffect = ionTrailFx;
                trailInterval = 1.5f;
                hitEffect = ionHitFx;
                despawnEffect = ionHitFx;
                hitShake = 5.5f;
            }

            @Override
            public void draw(Bullet b) {
                float rot = b.rotation();
                float backX = b.x - Angles.trnsx(rot, 16f);
                float backY = b.y - Angles.trnsy(rot, 16f);
                Draw.z(Layer.bullet + 1f);
                Draw.color(ION_COL_OUT, 0.55f);
                Lines.stroke(6.5f);
                Lines.line(backX, backY, b.x, b.y);
                Draw.color(ION_COL_MID, 0.92f);
                Lines.stroke(3.4f);
                Lines.line(backX, backY, b.x, b.y);
                Draw.color(ION_COL_CORE, 1f);
                Lines.stroke(1.6f);
                Lines.line(backX, backY, b.x, b.y);
                Drawf.tri(b.x, b.y, 6f, 11f, rot);
                Fill.circle(b.x, b.y, 3.2f);
                Lines.stroke(1f);
                Draw.reset();
            }
        };
        return new silicon.util.LoicWeapon("silicon-ion-cannon") {{
            reload = ION_COOLDOWN_TICKS;
            maxAmmo = ION_MAGAZINE;
            rechargeTicks = ION_RECHARGE_TICKS;
            bullet = shot;
            rotate = false;    // 不需要转向表现（伤害直接落在目标上）
            mirror = false;
            shootCone = 360f;  // 不限制射界：目标可能在任意方向
            x = 0f;
            y = 0f;
            // 开火音效改由 LoicWeapon.shoot 统一播放定制的 loic-beam.ogg（兼顾对地与对星两条开火路径）
            shootSound = mindustry.gen.Sounds.none;
            // ★ 玩家接管手操 + 未接管自动索敌双模式：
            //   controllable = true 使原版 Unit.aim() / Unit.controlWeapons() 与多人 clientSnapshot
            //   在玩家接管 LOIC 时直接驱动准星与开火（手感与原版单位控制完全一致）；
            //   未接管时（!unit.isPlayer()）由 LoicWeapon.update() 内部接管常规索敌与控制台点名打击。
            controllable = true;
            autoTarget = false;
        }};
    }

    /**
     * 按轨道与种类取机型。
     * <p>
     * 离子炮卫星必须有独立机型：机型是**按轨道共享**的（信号卫星共用同一批），
     * 把武器加在通用机型上会让所有 LEO 卫星都变成炮。
     */
    public static UnitType typeFor(int orbit, int type) {
        if (type == silicon.world.blocks.satellite.SatelliteLauncher.TYPE_ION) return ionLeo;
        switch (orbit) {
            case SatelliteConsole.ORBIT_MEO: return signalMeo;
            case SatelliteConsole.ORBIT_GEO: return signalGeo;
            case SatelliteConsole.ORBIT_SSO: return testSso;
            default: return signalLeo;
        }
    }

    /** 程序化 UI 图标缓存（32×32：太阳能板横条 + 本体环 + 核心）——无 sprite 机型原版 loadIcon
     *  会把 uiIcon 落到 error 白方块，右下角悬停面板/单位图鉴观感异常；四个机型共用一个 */
    private static TextureRegion satelliteIcon;

    static TextureRegion satelliteIcon() {
        if (satelliteIcon != null) return satelliteIcon;
        Pixmap px = new Pixmap(32, 32);
        // 太阳能板横条（中段被本体环覆盖，两侧留出板翼）
        px.fillRect(2, 15, 28, 2, Color.gray.rgba());
        // 本体环 + 核心
        px.drawCircle(16, 16, 8, Color.white.rgba());
        px.fillCircle(16, 16, 4, Color.lightGray.rgba());
        Texture tex = new Texture(px);
        px.dispose();
        return satelliteIcon = new TextureRegion(tex);
    }

    static UnitType orbitSatellite(String name, int orbit) {
        // 匿名子类:实例初始化块集中赋值,再覆写 draw(双花括号写法会把方法吞进 init 块,编译不过)
        UnitType type = new UnitType(name) {
            {
                flying = true;
                health = 400f; // 只能被 scripted 伤害（ASAT 拦截塔）击落，血量即拦截成本
                armor = 2f;
                speed = 0f; // 位置由控制器直接覆写，不使用自身速度
                crashDamageMultiplier = 0f; // 坠毁不砸地面
                createWreck = false;

                // —— 环境旗标：必须显式放行全部环境 ——
                // UnitType 默认 envEnabled = Env.terrestrial / envDisabled = Env.scorching（UnitType.java:51-53），
                // 于是卫星在焦土图（Erekir 全部地图：Planets.java:56）与太空图（Planets.java:182，envEnabled 不含
                // Env.space）会被引擎「环境处死」——该路径不看 hittable/targetable/killable/useUnitCap
                // （UnitComp.java:751-753 → Units.unitEnvDeath → dead + Call.unitDestroy），
                // 表现为发射后一帧卫星消失、UnitDestroyEvent 连名册一起删（覆盖/信号全无）。
                // 卫星是轨道实体，与地面环境无关：取 any/none（原版 assembly-drone 同写法，UnitTypes.java:4617-4618）。
                envEnabled = Env.any;
                envDisabled = Env.none;

                // —— 索敌/伤害/物理全隔离（详见类注释）——
                targetable = false;
                hittable = false;
                physics = false; // 退出异步物理系统（PhysicsProcess.begin 按 type.physics 过滤）：
                                 // 单位间推挤在 layerFlying 物理体间发生，与 hittable 无关——
                                 // 不加此旗标卫星会被编入 flying 物理层，与飞行单位互相推挤
                killable = true; // 保留 scripted 击落能力
                playerControllable = true; // 允许玩家按 Ctrl 接管（原版 possess）；接管前后轨迹都由
                                           // OrbitSatelliteController.applyMotion 驱动，运动不中断
                logicControllable = false;
                allowedInPayloads = false;
                drawMinimap = false;
                useUnitCap = false; // 不占队伍单位上限 + 免疫超限击杀（UnitComp.java:596）
                // 悬停信息面板触发窗 = 5 + hitSize/2（见类注释）；仅影响鼠标悬停/拾取，不影响战斗
                hitSize = 24f;

                // 轨道控制器（按轨道携带周期/半径参数；无状态，读档经 type 工厂重建即续接）
                //
                // 必须显式指定 controller，不能只设 aiController —— 这是踩过的坑：
                // UnitType.java:281 的默认 controller 工厂是
                //     u -> !playerControllable || (u.team.isAI() && !u.team.rules().rtsAi)
                //          ? aiController.get() : new CommandAI();
                // aiController 只在该三元的第一个分支被引用。playerControllable=true 且队伍是玩家时
                // 走第二支，引擎直接给 new CommandAI()，aiController 根本不会被调用 —— 卫星失去唯一的
                // 运动驱动源，读档与刚发射的都静止不动。
                // 显式指定后 controller 与 playerControllable 解耦：无论是否被接管，卫星拿到的始终是
                // 这个控制器，轨迹连续（接管期间由 update 钩子补位驱动）。
                controller = u -> new OrbitSatelliteController(orbit);

                // 免疫全部状态效果（含本 mod 的卫星 buff——buff 只上玩家单位，这里只是防御性兜底）
                Vars.content.statusEffects().each(effect -> immunities.add(effect));

                // 未来激光卫星的攻击面：只打地面、永不索敌空中（含卫星）——层间隔离在机型层再锁一道
                targetAir = false;
                targetGround = true;
            }

            @Override
            public void update(Unit unit){
                // 玩家接管期间补位：possess 会把 controller 换成 Player 对象本身（判据是
                // UnitComp.java:950 的 isPlayer() = controller instanceof Player），此后
                // UnitComp.java:839-841 调的是 Player.updateUnit()，轨迹控制器不再被驱动，卫星原地冻结。
                // UnitType.update 由 UnitComp.java:654 无条件每帧调用、与 controller 无关，用它补位。
                // 判据 unit.getPlayer()（UnitComp.java:955）：只有真被接管时才补位 —— 未接管时
                // controller 仍是轨迹控制器、updateUnit 已在驱动，这里再跑会双倍累加相位。
                // !net.client() 保证相位只在服务端累加一次，客机仍旧靠单位同步取位置。
                if(!Vars.net.client()){
                    if(unit.getPlayer() != null){
                        OrbitSatelliteController.applyMotion(unit, orbit);
                    }
                }else if(unit.isLocal()){
                    // 远程客机接管卫星时 x/y/rotation 为 @SyncLocal：本地不推进则会原地冻结并把旧坐标回传服务端互相拉扯。
                    // 这里依据客机镜像名册做本地轨道推演（每 30 tick 由 sat-state 校偏）。
                    OrbitSatelliteController.applyLocalClientPrediction(unit, orbit);
                }
            }

            @Override
            public void load() {
                super.load();
                // 贴图名兜底：Mindustry 用「内容名」找贴图，而 mod 内容名会被加上 "<mod>-" 前缀
                // （MappableContent → ContentLoader.transformName），于是 sprites/units/satellite-leo.png
                // 与 silicon-satellite-leo.png 两种命名都要能命中。super.load() 已试过带前缀的内容名，
                // 这里再剥掉前缀试一次；两者都没有时 region.found() == false，交给 draw() 的程序化兜底。
                if (!region.found()) {
                    int i = name.indexOf('-');
                    if (i > 0) region = Core.atlas.find(name.substring(i + 1));
                }
            }

            @Override
            public void loadIcon() {
                super.loadIcon();
                // 有正式贴图时保留 atlas 图标；只有缺图时才使用程序化图标。
                // 旧实现无条件覆盖 uiIcon/fullIcon，导致右下角信息区永远显示同一枚程序化图标。
                if (region == null || !region.found()) {
                    uiIcon = fullIcon = satelliteIcon();
                }
            }

            @Override
            public void draw(Unit unit) {
                // 存在度：回绕进出场淡入淡出（与信号强度同一个系数，见 SatelliteManager.presence）
                float p = SatelliteManager.presenceOf(unit.id);
                if (p <= 0.004f) return;
                float prevZ = Draw.z();

                // 1) 高空轨道投影：按轨道高度区分偏移与透明度，增强"居高临下俯瞰地面"的立体感
                drawOrbitalShadow(unit, orbit, p);

                Draw.z(Layer.flyingUnit + 2.5f);
                // 无贴图兜底：程序化卫星造型（队色环+核心+太阳能板线）；
                // 交付 sprites/units/<机型名>.png 后自动切换为贴图绘制（load() 里的兜底负责命名兼容）
                if (!region.found()) {
                    drawFallback(unit, p);
                } else {
                    // 2) 移动轨道微推进尾焰（画在卫星本体之下，GEO 定点不画）
                    if (orbit != SatelliteConsole.ORBIT_GEO && unit.type != targetSatellite) {
                        drawIonThrusterGlow(unit, orbit, p);
                    }
                    Draw.color(1f, 1f, 1f, p);
                    Draw.rect(region, unit.x, unit.y, unit.rotation - 90f);
                    Draw.color();
                    // 3) 轨道角色实时状态光效（信号星呼吸信标 / LOIC 反应堆与5格弹药电容弧 / 靶标脉冲）
                    drawOrbitalTelemetry(unit, orbit, p);
                    // 4) 贴图不含队伍信息：外置四角战术队伍标框（画在 96×96 贴图半径 12px 之外，零遮挡）
                    drawTeamMarker(unit, p);
                }
                Draw.reset();
                Draw.z(prevZ);
            }

            void drawOrbitalShadow(Unit unit, int satOrbit, float alpha) {
                float off;
                float shadowAlpha;
                switch (satOrbit) {
                    case SatelliteConsole.ORBIT_GEO:
                        off = 20f;
                        shadowAlpha = 0.14f;
                        break;
                    case SatelliteConsole.ORBIT_MEO:
                        off = 15f;
                        shadowAlpha = 0.18f;
                        break;
                    default:
                        off = 10f;
                        shadowAlpha = 0.22f;
                        break;
                }
                Draw.z(Layer.flyingUnitLow - 1f);
                Draw.color(0f, 0f, 0f, shadowAlpha * alpha);
                Fill.circle(unit.x + off, unit.y - off, 9.5f);
                Draw.color(0f, 0f, 0f, shadowAlpha * 0.55f * alpha);
                Fill.circle(unit.x + off, unit.y - off, 13.5f);
                Draw.reset();
            }

            void drawIonThrusterGlow(Unit unit, int satOrbit, float alpha) {
                Color accent = accentFor(unit, satOrbit);
                float pulse = 0.72f + 0.28f * Mathf.sin(Time.time * 0.22f + unit.id * 0.7f);
                float backAngle = unit.rotation + 180f;
                float bx = unit.x + Angles.trnsx(backAngle, 9.5f);
                float by = unit.y + Angles.trnsy(backAngle, 9.5f);
                Draw.color(accent, alpha * 0.45f * pulse);
                Drawf.tri(bx, by, 4.2f, 8.5f * pulse, backAngle);
                Draw.color(Color.white, alpha * 0.55f * pulse);
                Drawf.tri(bx, by, 2.0f, 4.2f * pulse, backAngle);
                Draw.reset();
            }

            void drawOrbitalTelemetry(Unit unit, int satOrbit, float alpha) {
                float pulse = 0.5f + 0.5f * Mathf.sin(Time.time * 0.08f + unit.id * 1.13f);
                if (unit.type == ionLeo) {
                    // LOIC 离子炮：中枢反应堆脉动（敌我可见），外圈 5 段弹夹/火控遥测弧仅己方可见
                    mindustry.game.Team viewerTeam = Vars.player == null ? null : Vars.player.team();
                    boolean showTelemetry = canShowLoicTelemetry(unit, viewerTeam);
                    if (!showTelemetry) {
                        Draw.color(ION_COL_MID, alpha * (0.42f + 0.25f * pulse));
                        Fill.circle(unit.x, unit.y, 2.8f + 0.9f * pulse);
                        Draw.reset();
                        return;
                    }
                    LoicWeapon.State st = LoicWeapon.peekState(unit.id);
                    float ammo = st != null ? st.ammo : ION_MAGAZINE;
                    boolean autoFire = st == null || st.autoFire;
                    boolean canFireNow = unit.isPlayer() || autoFire;
                    float readyGlow = canFireNow && ammo >= 1f ? 0.55f + 0.35f * pulse : 0.2f;
                    Draw.color(ION_COL_MID, alpha * readyGlow);
                    Fill.circle(unit.x, unit.y, 2.8f + 0.9f * pulse);

                    int slots = Math.max(1, (int) ION_MAGAZINE);
                    float arcR = 19.8f;
                    float slotSpan = 1f / slots;
                    float gap = 0.032f;
                    for (int i = 0; i < slots; i++) {
                        float fill = Mathf.clamp(ammo - i, 0f, 1f);
                        float startDeg = 90f - i * (360f / slots) - (360f / slots) * (1f - gap);
                        float usableFrac = slotSpan - gap * 2f;
                        // 暗底槽
                        Draw.color(ION_COL_OUT, alpha * 0.20f);
                        Lines.stroke(1.4f);
                        Lines.arc(unit.x, unit.y, arcR, usableFrac, startDeg);
                        // 实弹/充能段
                        if (fill > 0.01f) {
                            Color c = !canFireNow ? Color.gray : (fill >= 0.999f ? ION_COL_CORE : ION_COL_MID);
                            Draw.color(c, alpha * (fill >= 0.999f ? 0.92f : 0.72f));
                            Lines.stroke(fill >= 0.999f ? 1.9f : 1.5f);
                            Lines.arc(unit.x, unit.y, arcR, usableFrac * fill, startDeg);
                        }
                    }
                    Lines.stroke(1f);
                    Draw.reset();
                    return;
                }

                if (unit.type == targetSatellite) {
                    // 沙盒靶标：向外扩散的标定测试脉冲环，便于测试时一眼定位
                    float cyc = (Time.time * 0.025f + unit.id * 0.17f) % 1f;
                    Draw.color(TARGET_COL, alpha * (1f - cyc) * 0.7f);
                    Lines.stroke(1.4f * (1f - cyc * 0.5f));
                    Lines.circle(unit.x, unit.y, 12f + cyc * 10f);
                    Lines.stroke(1f);
                    Draw.reset();
                    return;
                }

                // 信号卫星（LEO/MEO/GEO/SSO）：柔和呼吸下行信标微光
                Color accent = accentFor(unit, satOrbit);
                Draw.color(accent, alpha * (0.18f + 0.22f * pulse));
                Fill.circle(unit.x, unit.y, 3.0f + 1.2f * pulse);
                if (satOrbit == SatelliteConsole.ORBIT_GEO) {
                    // GEO 地球静止旗舰：缓慢扩张的金色下行覆盖涟漪
                    float cyc = (Time.time * 0.014f + unit.id * 0.31f) % 1f;
                    Draw.color(ORBIT_COL_GEO, alpha * (1f - cyc) * 0.45f);
                    Lines.stroke(1.1f);
                    Lines.circle(unit.x, unit.y, 13f + cyc * 9f);
                    Lines.stroke(1f);
                }
                Draw.reset();
            }

            Color accentFor(Unit unit, int satOrbit) {
                if (unit.type == ionLeo) return ION_COL_MID;
                if (unit.type == targetSatellite) return TARGET_COL;
                switch (satOrbit) {
                    case SatelliteConsole.ORBIT_MEO: return ORBIT_COL_MEO;
                    case SatelliteConsole.ORBIT_GEO: return ORBIT_COL_GEO;
                    case SatelliteConsole.ORBIT_SSO: return ORBIT_COL_SSO;
                    default: return ORBIT_COL_LEO;
                }
            }

            /**
             * 外置队伍战术标框：围绕 96×96 贴图外缘（半径 12px 之外，取 16.5px），
             * 四向弧段 + 短刻度不遮挡任何贴图像素，同时保留远距队伍辨识度。
             */
            void drawTeamMarker(Unit unit, float alpha) {
                Color tc = unit.team.color;
                float r = 16.5f;
                // 柔和外环底线
                Draw.color(tc, alpha * 0.32f);
                Lines.stroke(1.0f);
                Lines.circle(unit.x, unit.y, r);
                // 四向高亮战术弧段（每象限 44°）
                Draw.color(tc, alpha * 0.92f);
                Lines.stroke(1.6f);
                for (int q = 0; q < 4; q++) {
                    Lines.arc(unit.x, unit.y, r, 44f / 360f, q * 90f + 23f);
                }
                // 四向短刻度线：全部位于环外
                Lines.stroke(1.4f);
                Lines.line(unit.x - r - 3.2f, unit.y, unit.x - r - 0.6f, unit.y);
                Lines.line(unit.x + r + 0.6f, unit.y, unit.x + r + 3.2f, unit.y);
                Lines.line(unit.x, unit.y - r - 3.2f, unit.x, unit.y - r - 0.6f);
                Lines.line(unit.x, unit.y + r + 0.6f, unit.x, unit.y + r + 3.2f);
                Lines.stroke(1f);
                Draw.reset();
            }

            void drawFallback(Unit unit, float alpha) {
                // 视觉尺寸与 hitSize 解耦（hitSize=24 只为悬停窗口，造型保持小卫星观感）
                float r = 6.5f;
                Color tc = unit.team.color;
                // 太阳能板横线
                Draw.color(tc, alpha * 0.7f);
                Lines.stroke(1.2f);
                Lines.line(unit.x - r * 2f, unit.y, unit.x + r * 2f, unit.y);
                // 本体环
                Draw.color(tc, alpha);
                Lines.stroke(1.5f);
                Lines.circle(unit.x, unit.y, r);
                Lines.stroke(1f);
                Draw.reset();
            }
        };
        // 登记机型→轨道，供 isSatellite()/orbitOf() 使用（见 ORBIT_BY_TYPE 的注释：判据不能看 controller）
        ORBIT_BY_TYPE.put(type, orbit);
        return type;
    }
}
