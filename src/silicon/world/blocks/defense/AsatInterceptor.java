package silicon.world.blocks.defense;

import arc.Core;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.math.Angles;
import arc.math.Interp;
import arc.math.Mathf;
import arc.math.geom.Vec2;
import arc.scene.ui.layout.Table;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Time;
import mindustry.Vars;
import mindustry.content.Fx;
import mindustry.entities.Effect;
import mindustry.entities.bullet.BulletType;
import mindustry.entities.part.DrawPart;
import mindustry.entities.part.RegionPart;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Groups;
import mindustry.gen.Posc;
import mindustry.gen.Sounds;
import mindustry.gen.Unit;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.graphics.Pal;
import mindustry.ui.Bar;
import mindustry.world.blocks.defense.turrets.Turret;
import mindustry.world.draw.DrawTurret;
import mindustry.world.meta.Stat;
import mindustry.world.meta.StatCat;
import mindustry.world.meta.StatUnit;
import silicon.content.SatelliteUnits;
import silicon.util.SatelliteIntel;
import silicon.util.SatelliteManager;
import silicon.util.SignalBindUI;
import silicon.world.blocks.satellite.SatelliteConsole;
import silicon.world.blocks.signal.SignalChannel;

/**
 * 反卫星拦截塔（2×2 炮塔）：打击 80 格内的敌方在轨卫星，目标来自**本队卫星定位器**的情报
 * （{@link SatelliteIntel}，按信号编码配对，需与定位器绑定同一编码）。
 * <p>
 * <b>它自己看不见卫星</b>：卫星单位 `targetable = false`，引擎索敌看不到它；`hittable = false`，
 * 常规伤害路径也碰不到它。所以目标只能来自外部情报——本队没有一座工作中的定位器时，
 * 这座炮塔只会转着炮管空等（面板上会直接说明原因）。
 * <p>
 * <b>四道门</b>，缺一不发：
 * <ol>
 *   <li>情报：本队绑定同一编码的定位器在工作（3 秒内刷新过）且该编码仍有存活信号源；</li>
 *   <li>射程：目标在 80 格内；</li>
 *   <li>锁定：持续瞄准 0.5~2 秒（乘目标轨道系数：LEO/SSO ×1.0、MEO ×1.5、GEO ×2.5），用时由**所在位置的信号可用度**决定
 *       （可用度取该点 5 信道的最高值，与 H 覆盖/频谱面板同一实现）——信号差的地方炮口压不下来；</li>
 *   <li>电力：电网电池存量 + 内部蓄能缓冲 ≥ {@link #powerPerShot}。</li>
 * </ol>
 * <b>不开子弹</b>：卫星 `hittable/targetable = false`，子弹会直接穿透，所以借用 {@link Turret}
 * 的外壳与节奏（炮管转向、装填条、射界、预热、逻辑控制），命中结算走 `unit.damage()`。
 * 为此覆写 {@code findTarget}（目标来自情报）、{@code validateTarget}（基类默认判卫星"失效"）、
 * {@code shoot}（不发子弹，扣电 + 结算伤害）。
 */
public class AsatInterceptor extends Turret {
    /** 每发伤害。200 × 2 发 = 400，正好两发击落一颗 */
    public float damagePerShot = 200f;
    /** 每发消耗的电力（从电网电池扣；无电池的纯发电网从内部蓄能扣） */
    public float powerPerShot = 10000f;
    /**
     * 内部蓄能充入速率（电力/秒，受 {@code power.status} 缩放）。
     * <p>
     * 只对**纯发电网（没有电池）**有意义：那种电网 {@code getBatteryStored()} 恒为 0，
     * 没有存量可扣，旧实现直接按供电状态放行（{@code return hasPower()}），
     * 于是给塔接一块太阳能板就能无限开火，每发 10000 电力的核心平衡成本被完全绕过。
     * <p>
     * 现在改成：电池存量不够一发时，从本塔的内部蓄能缓冲补差额，缓冲按本速率积累。
     * 取 600 电力/秒（与本塔 {@code consumePower(600/60)} 的额定功率一致）：
     * 纯发电网最快 10000/600 ≈ 16.7 秒一发，明显慢于有电池的电网，但仍可用。
     */
    public float chargeRate = 600f;
    /** 可用度满值时的锁定时间（tick），0.5 秒 */
    public float lockTimeMin = 30f;
    /** 可用度趋近 0 时的锁定时间（tick），2 秒 */
    public float lockTimeMax = 120f;
    /** 可用度归一化参考值：达到该可用度即按最快锁定 */
    public float qualityRef = 40f;

    /** 锁定/瞄准与热辐射色（原版暖橙红，与定位器的青蓝形成对照） */
    public static final Color LOCK_COLOR = Color.valueOf("ff6a3c");
    /** 轨道电磁弹芯高光色（白金暖光，贴合原版 Foreshadow 风格） */
    public static final Color BOLT_CORE = Color.valueOf("fff3d1");
    /** 取得新目标时锁定标记的持续时长（tick；60 tick = 1 秒） */
    public float acquireTicks = 36f;

    /** 目标优先级常量：0=优先LOIC（默认），1=残血优先，2=最近优先，3=低轨优先 */
    public static final int PRIORITY_LOIC = 0;
    public static final int PRIORITY_LOWEST_HP = 1;
    public static final int PRIORITY_NEAREST = 2;
    public static final int PRIORITY_LOW_ORBIT = 3;
    public static final int PRIORITY_COUNT = 4;

    public static int clampPriority(int p) {
        return (p >= 0 && p < PRIORITY_COUNT) ? p : PRIORITY_LOIC;
    }

    /** 每队与全图反卫星拦截塔缓存（建筑增删/换队/世界加载时失效重建，避免高频扫描全图 Groups.build） */
    private static final ObjectMap<Team, Seq<AsatInterceptorBuild>> interceptorCache = new ObjectMap<>();
    private static final Seq<AsatInterceptorBuild> allInterceptorCache = new Seq<>();
    private static final Seq<AsatInterceptorBuild> EMPTY_INTERCEPTORS = new Seq<>(0);
    private static boolean cacheDirty = true;

    public static void markDirty() {
        cacheDirty = true;
    }

    private static void rebuildCache() {
        if (!cacheDirty) return;
        cacheDirty = false;
        interceptorCache.clear();
        allInterceptorCache.clear();
        if (Groups.build == null) return;
        for (Building b : Groups.build) {
            if (b instanceof AsatInterceptorBuild ab && !ab.removed) {
                interceptorCache.get(ab.team, Seq::new).add(ab);
                allInterceptorCache.add(ab);
            }
        }
    }

    /** 某队全部存活反卫星拦截塔（零分配只读视图；自愈剔除已移除/换队实例） */
    public static Seq<AsatInterceptorBuild> allInterceptors(Team team) {
        if (team == null) return EMPTY_INTERCEPTORS;
        rebuildCache();
        Seq<AsatInterceptorBuild> list = interceptorCache.get(team);
        if (list == null) return EMPTY_INTERCEPTORS;
        for (int i = list.size - 1; i >= 0; i--) {
            AsatInterceptorBuild ab = list.get(i);
            if (ab.removed || !ab.isValid() || ab.team != team) {
                list.remove(i);
            }
        }
        return list;
    }

    /** 全图全部存活反卫星拦截塔（零分配只读视图；供 ECM 打断全部锁定塔使用） */
    public static Seq<AsatInterceptorBuild> allInterceptors() {
        rebuildCache();
        for (int i = allInterceptorCache.size - 1; i >= 0; i--) {
            AsatInterceptorBuild ab = allInterceptorCache.get(i);
            if (ab.removed || !ab.isValid()) {
                allInterceptorCache.remove(i);
            }
        }
        return allInterceptorCache;
    }

    public static String priorityKey(int p) {
        return "block.silicon-asat-interceptor.priority." + clampPriority(p);
    }

    public static String priorityShortKey(int p) {
        return "block.silicon-asat-interceptor.priority.short." + clampPriority(p);
    }

    /** 轨道低优先排序权重：LEO/SSO(低轨)=0，MEO(中轨)=1，GEO(高轨)=2，其它=3 */
    private static int orbitRank(Unit u) {
        int orbit = SatelliteUnits.orbitOf(u);
        if (orbit == silicon.world.blocks.satellite.SatelliteConsole.ORBIT_LEO
                || orbit == silicon.world.blocks.satellite.SatelliteConsole.ORBIT_SSO) return 0;
        if (orbit == silicon.world.blocks.satellite.SatelliteConsole.ORBIT_MEO) return 1;
        if (orbit == silicon.world.blocks.satellite.SatelliteConsole.ORBIT_GEO) return 2;
        return 3;
    }

    /**
     * 纯目标优先级比较器：返回负数表示 {@code a} 比 {@code b} 更优先被拦截。
     * 所有策略均带确定性次级条件与 {@code unitId} 兜底，防止多目标同分时抖动切换。
     */
    public static int compareTargets(Unit a, Unit b, float ox, float oy, int priority) {
        if (a == b) return 0;
        if (a == null) return 1;
        if (b == null) return -1;
        float da2 = Mathf.dst2(ox, oy, a.x, a.y);
        float db2 = Mathf.dst2(ox, oy, b.x, b.y);
        boolean aLoic = a.type == SatelliteUnits.ionLeo;
        boolean bLoic = b.type == SatelliteUnits.ionLeo;

        switch (clampPriority(priority)) {
            case PRIORITY_LOIC -> {
                if (aLoic != bLoic) return aLoic ? -1 : 1;
                int c = Float.compare(da2, db2);
                if (c != 0) return c;
            }
            case PRIORITY_LOWEST_HP -> {
                int c = Float.compare(a.health, b.health);
                if (c != 0) return c;
                c = Float.compare(da2, db2);
                if (c != 0) return c;
            }
            case PRIORITY_NEAREST -> {
                int c = Float.compare(da2, db2);
                if (c != 0) return c;
                c = Float.compare(a.health, b.health);
                if (c != 0) return c;
            }
            case PRIORITY_LOW_ORBIT -> {
                int c = Integer.compare(orbitRank(a), orbitRank(b));
                if (c != 0) return c;
                if (aLoic != bLoic) return aLoic ? -1 : 1;
                c = Float.compare(da2, db2);
                if (c != 0) return c;
            }
        }
        return Integer.compare(a.id, b.id);
    }

    /** 发射瞬间炮口爆燃 + 双侧等离子泄压 + 冲击环特效 */
    public static final Effect ASAT_MUZZLE_FX = new Effect(20f, 96f, e -> {
        float fout = e.fout();
        float fin = e.fin();
        Draw.z(Layer.bullet + 1f);

        // 炮口前方菱形激波焰（原版 Foreshadow / Lancer 风格）
        Draw.color(LOCK_COLOR, fout);
        Drawf.tri(e.x, e.y, 7.5f * fout, 22f * fout, e.rotation);
        Drawf.tri(e.x, e.y, 4.5f * fout, 9f * fout, e.rotation + 180f);
        // 双侧炮口制退泄压喷焰（±70°）
        Drawf.tri(e.x, e.y, 4.2f * fout, 13f * fout, e.rotation + 70f);
        Drawf.tri(e.x, e.y, 4.2f * fout, 13f * fout, e.rotation - 70f);

        Draw.color(BOLT_CORE, fout);
        Drawf.tri(e.x, e.y, 3.8f * fout, 14f * fout, e.rotation);
        Fill.circle(e.x, e.y, 3.8f * fout);

        // 扩张炮口冲击波环
        Lines.stroke(1.6f * fout);
        Draw.color(Pal.accent, fout * 0.85f);
        Lines.circle(e.x, e.y, 2.5f + 13f * Interp.pow2Out.apply(fin));

        // 泄压电火花
        Angles.randLenVectors(e.id, 8, 4f + 18f * Interp.pow2Out.apply(fin), e.rotation, 42f, (vx, vy) -> {
            Draw.color(Pal.accent, LOCK_COLOR, fin);
            Lines.stroke(1.1f * fout);
            Lines.lineAngle(e.x + vx, e.y + vy, Mathf.angle(vx, vy), 3.5f * fout);
        });

        Drawf.light(e.x, e.y, 44f * fout, LOCK_COLOR, 0.75f * fout);
        Draw.reset();
    });

    /**
     * 超高速反卫星电磁拦截弹轨迹特效：
     * - 前段（0..0.28）：肉眼清晰可见的白金高速穿甲拦截弹头拖曳尾焰直冲目标；
     * - 全程（0..1.00）：沿弹道逐节点点亮的 Foreshadow 风格电离激波环 + 渐变衰减电磁尾迹。
     * <p>
     * 需通过 {@code e.data} 传入目标世界坐标 {@link Vec2}。
     */
    public static final Effect ASAT_SHOT_FX = new Effect(34f, 1500f, e -> {
        if (!(e.data instanceof Vec2 dst)) return;
        float tx = dst.x;
        float ty = dst.y;
        float dist = Mathf.dst(e.x, e.y, tx, ty);
        if (dist < 1f) return;
        float ang = Angles.angle(e.x, e.y, tx, ty);
        float fin = e.fin();
        float fout = e.fout();

        // 弹头飞行进度（前 ~9.5 tick 疾驰抵靶，留足余韵展现轨迹与激波环）
        float flightFrac = Mathf.clamp(fin / 0.28f);
        float tipDist = dist * Interp.pow2Out.apply(flightFrac);
        float tipX = e.x + Angles.trnsx(ang, tipDist);
        float tipY = e.y + Angles.trnsy(ang, tipDist);

        Draw.z(Layer.bullet + 1f);

        // 1. 渐隐电磁电离尾迹（三层同心光束，从炮口延伸至弹头当前位置）
        float beamAlpha = Mathf.clamp(fout * 1.15f);
        Draw.blend(Blending.additive);
        Draw.color(LOCK_COLOR, 0.45f * beamAlpha);
        Lines.stroke(4.8f * fout);
        Lines.line(e.x, e.y, tipX, tipY);

        Draw.color(Pal.accent, 0.78f * beamAlpha);
        Lines.stroke(2.4f * fout);
        Lines.line(e.x, e.y, tipX, tipY);

        Draw.color(BOLT_CORE, 0.95f * beamAlpha);
        Lines.stroke(1.05f * fout);
        Lines.line(e.x, e.y, tipX, tipY);
        Draw.blend(Blending.normal);

        // 2. 沿弹道均匀分布的 Foreshadow 风格马赫电离环（随弹头掠过依次点亮并扩张消散）
        float spacing = 26f;
        int count = Math.min(32, Math.max(2, (int) (dist / spacing)));
        for (int i = 1; i < count; i++) {
            float nodeFrac = (float) i / count;
            if (flightFrac < nodeFrac) break;
            float age = Mathf.clamp((fin - nodeFrac * 0.28f) / Math.max(0.15f, 1f - nodeFrac * 0.28f));
            float nfout = 1f - age;
            if (nfout <= 0.01f) continue;
            float nx = Mathf.lerp(e.x, tx, nodeFrac);
            float ny = Mathf.lerp(e.y, ty, nodeFrac);
            float halfW = (2.8f + 4.8f * Interp.pow2Out.apply(age)) * nfout;
            float perp = ang + 90f;
            float px = Angles.trnsx(perp, halfW);
            float py = Angles.trnsy(perp, halfW);
            Draw.color(Pal.accent, LOCK_COLOR, age);
            Draw.alpha(nfout * 0.85f);
            Lines.stroke(1.4f * nfout);
            Lines.line(nx - px, ny - py, nx + px, ny + py);
            // 中心电离亮点
            Draw.color(BOLT_CORE, nfout * 0.75f);
            Fill.circle(nx, ny, 1.35f * nfout);
        }

        // 3. 飞行中的高速穿甲拦截弹头（可见箭形弹体 + 灼热尾锥 + 随行光源）
        if (flightFrac < 1f) {
            float dartAlpha = 1f - Mathf.clamp((flightFrac - 0.82f) / 0.18f);
            Draw.color(LOCK_COLOR, dartAlpha);
            Drawf.tri(tipX, tipY, 5.5f, 16f, ang);
            Drawf.tri(tipX, tipY, 5.5f, 22f, ang + 180f);
            Draw.color(BOLT_CORE, dartAlpha);
            Drawf.tri(tipX, tipY, 2.8f, 11f, ang);
            Drawf.tri(tipX, tipY, 2.8f, 14f, ang + 180f);
            Drawf.light(tipX, tipY, 34f, Pal.accent, 0.75f * dartAlpha);
        }

        Draw.reset();
    });

    /** 命中在轨卫星的破甲冲击波 + 十字星芒 + 溅射火花 */
    public static final Effect ASAT_HIT_FX = new Effect(26f, 120f, e -> {
        float fin = e.fin();
        float fout = e.fout();
        Draw.z(Layer.effect);

        // 双重扩张破甲冲击环
        Lines.stroke(2.2f * fout);
        Draw.color(LOCK_COLOR, fout);
        Lines.circle(e.x, e.y, 3f + 22f * Interp.pow3Out.apply(fin));
        Lines.stroke(1.2f * fout);
        Draw.color(Pal.accent, fout * 0.85f);
        Lines.circle(e.x, e.y, 2f + 13f * Interp.pow2Out.apply(fin));

        // 十字高能命中星芒
        Draw.color(BOLT_CORE, fout);
        for (int i = 0; i < 4; i++) {
            Drawf.tri(e.x, e.y, 3.6f * fout, 15f * fout, e.rotation + i * 90f + 45f);
        }

        // 金属破片与电弧火花
        Angles.randLenVectors(e.id, 12, 5f + 26f * Interp.pow2Out.apply(fin), (vx, vy) -> {
            Draw.color(BOLT_CORE, LOCK_COLOR, fin);
            Lines.stroke(1.3f * fout);
            Lines.lineAngle(e.x + vx, e.y + vy, Mathf.angle(vx, vy), 4.5f * fout);
        });

        Drawf.light(e.x, e.y, 48f * fout, LOCK_COLOR, 0.8f * fout);
        Draw.reset();
    });

    /** 击落卫星时的高空解体爆裂冲击波 */
    public static final Effect ASAT_KILL_FX = new Effect(44f, 180f, e -> {
        float fin = e.fin();
        float fout = e.fout();
        Draw.z(Layer.effect + 1f);

        Lines.stroke(3.2f * fout);
        Draw.color(LOCK_COLOR, fout);
        Lines.circle(e.x, e.y, 5f + 38f * Interp.pow3Out.apply(fin));
        Lines.stroke(1.8f * fout);
        Draw.color(Pal.accent, fout * 0.9f);
        Lines.circle(e.x, e.y, 3f + 24f * Interp.pow2Out.apply(fin));

        Draw.color(BOLT_CORE, fout);
        Fill.circle(e.x, e.y, 8f * fout * fout);
        for (int i = 0; i < 6; i++) {
            Drawf.tri(e.x, e.y, 4.5f * fout, 24f * fout, e.rotation + i * 60f);
        }

        Angles.randLenVectors(e.id, 18, 6f + 42f * Interp.pow2Out.apply(fin), (vx, vy) -> {
            Draw.color(Pal.accent, LOCK_COLOR, fin);
            Fill.circle(e.x + vx, e.y + vy, 2.2f * fout);
        });

        Drawf.light(e.x, e.y, 76f * fout, Pal.accent, 0.95f * fout);
        Draw.reset();
    });

    /**
     * 各轨道相对 LEO 的**锁定难度**："轨道越高越难被锁定"。
     * <p>
     * 下标即 {@link SatelliteConsole#ORBIT_LEO}..{@link SatelliteConsole#ORBIT_SSO}：
     * LEO 1.0 / MEO 1.5 / GEO 2.5 / SSO 1.0（SSO 与 LEO 同属低轨，只是倾角不同，因此同档）。
     * <p>
     * 这个系数与覆盖半径恰好**成反比**：LEO 覆盖最小但最好打，GEO 一颗覆盖全图却最难被击落——
     * 于是"高轨道更强的覆盖"要用"更难保护"来换，两种选择各有代价。
     */
    public static final float[] ORBIT_LOCK_FACTOR = {1f, 1.5f, 2.5f, 1f};

    public AsatInterceptor(String name) {
        super(name);
        // 引擎索敌全部关闭：卫星 targetable=false，Units.bestTarget/bestEnemy 永远看不到它们
        targetAir = false;
        targetGround = false;
        targetBlocks = false;
        // 射程单位是**世界像素**（1 格 = 8 像素）：这里取 80 格 = 640px。
        // 早先写成 80f 实际只有 10 格——卫星从头顶掠过时几乎来不及锁定，塔形同虚设。
        range = 80f * 8f;
        clipSize = range * 2f + 64f;
        reload = 180f;      // 3 秒/发 → 两发 6 秒
        shootCone = 8f;
        rotateSpeed = 4.2f;
        cooldownTime = 95f;
        shootWarmupSpeed = 0.08f;
        minWarmup = 0.85f;
        // 原版炮塔物理反馈参数：后坐力、炮口偏移、震动、热辐射与电磁轨炮音效
        recoil = 1.15f;
        recoilTime = 38f;
        recoilPow = 1.8f;
        shake = 3.2f;
        shootY = 7.5f;
        heatColor = Pal.turretHeat;
        outlineColor = Pal.darkerMetal;
        shootSound = Sounds.shootForeshadow;
        shootSoundVolume = 0.95f;
        // 原版多部件可动炮塔渲染：中央电磁轨炮管（发射后坐）+ 左右独立受光展开翼（瞄准预热展开 + 发射后坐）+ 克制原版热辐射槽
        drawer = new DrawTurret() {{
            parts.add(new RegionPart("-barrel") {{
                under = true;
                progress = PartProgress.recoil;
                moveY = -0.85f;
                heatColor = Pal.turretHeat;
                heatProgress = PartProgress.heat;
            }});
            parts.add(new RegionPart("-wing-l") {{
                mirror = false;
                under = true;
                progress = PartProgress.warmup;
                moveX = -1.05f;
                moveY = -0.55f;
                moveRot = 6.0f;
                heatColor = Pal.turretHeat;
                heatProgress = PartProgress.heat;
                moves.add(new DrawPart.PartMove(PartProgress.recoil, -0.35f, -0.5f, 2.5f));
            }});
            parts.add(new RegionPart("-wing-r") {{
                mirror = false;
                under = true;
                progress = PartProgress.warmup;
                moveX = 1.05f;
                moveY = -0.55f;
                moveRot = -6.0f;
                heatColor = Pal.turretHeat;
                heatProgress = PartProgress.heat;
                moves.add(new DrawPart.PartMove(PartProgress.recoil, 0.35f, -0.5f, -2.5f));
            }});
        }};
        // 面板保留（只读状态 + 信号绑定 + 目标优先级），情报不再按队伍自动共享：必须绑定与定位器相同的编码
        configurable = true;
        config(String.class, (AsatInterceptorBuild b, String value) -> {
            String prev = b.selectedSignal;
            if (value == null || value.isEmpty()) {
                b.selectedSignal = null;
            } else {
                // 支持蓝图复合格式 "CODE|PRIO"（或 "|PRIO"）以及旧版纯 "CODE"
                int sep = value.indexOf('|');
                if (sep >= 0) {
                    String codePart = value.substring(0, sep);
                    String prioPart = value.substring(sep + 1);
                    if (codePart.isEmpty()) {
                        b.selectedSignal = null;
                    } else if (silicon.world.meta.Signal.isValidCode(codePart)) {
                        b.selectedSignal = codePart;
                    }
                    try {
                        b.targetPriority = clampPriority(Integer.parseInt(prioPart));
                    } catch (NumberFormatException ignored) {
                    }
                } else if (silicon.world.meta.Signal.isValidCode(value)) {
                    b.selectedSignal = value;
                }
            }
            if (!java.util.Objects.equals(prev, b.selectedSignal)) {
                b.qualityTimer = 15;
                b.jammed = false;
                b.lockTimer = 0f;
            }
        });
        config(Integer.class, (AsatInterceptorBuild b, Integer prio) -> {
            if (prio != null) b.targetPriority = clampPriority(prio);
        });
        configClear((AsatInterceptorBuild b) -> {
            b.selectedSignal = null;
            b.targetPriority = PRIORITY_LOIC;
            b.qualityTimer = 15;
            b.jammed = false;
            b.lockTimer = 0f;
        });
        consumePower(600f / 60f);
    }

    @Override
    public void placeEnded(mindustry.world.Tile tile, Unit builder, int rotation, Object config) {
        super.placeEnded(tile, builder, rotation, config);
        silicon.util.SignalAutoBind.autoBindOnPlace(tile.build, config);
    }

    /**
     * 图鉴自定义条目。
     * <p>
     * 原版 Stat 没有「每发电力」「锁定时间」「目标来源」这三项，而它们恰好是本塔全部的可调旋钮——
     * 只写在文档里玩家看不到。这里注册三条 mod 私有条目（bundle 键 `stat.silicon-asat-*`）。
     */
    public static final Stat statPowerPerShot = new Stat("silicon-asat-power-per-shot", StatCat.function);
    public static final Stat statLockTime = new Stat("silicon-asat-lock-time", StatCat.function);
    public static final Stat statTargetSource = new Stat("silicon-asat-target-source", StatCat.function);

    /**
     * 图鉴：修正继承来的「对空 / 对地」两项。
     * <p>
     * {@code targetAir = targetGround = false} 的真实语义是「不参与引擎常规索敌」（索敌改由
     * {@code findTarget()} 走定位器情报），但基类 {@code Turret.setStats()} 会把它直译成
     * 「对空：否 / 对地：否」，对一座专职打卫星的塔是完全反向的描述。
     */
    @Override
    public void setStats() {
        super.setStats();
        stats.remove(Stat.targetsAir);
        stats.remove(Stat.targetsGround);
        stats.add(Stat.damage, damagePerShot);
        stats.add(statPowerPerShot, (int) powerPerShot);
        stats.add(statLockTime, Core.bundle.format("stat.silicon-asat-lock-time.value",
                lockTimeMin / 60f, lockTimeMax / 60f));
        stats.add(statTargetSource, Core.bundle.get("stat.silicon-asat-target-source.value"));
        stats.add(Stat.range, range / 8f, StatUnit.blocks);
    }

    /**
     * 状态条：内部蓄能与当前目标的锁定进度。
     * <p>
     * 蓄能条是纯发电网下唯一能看出「还要多久才能打下一发」的东西（面板里的数字要到打开配置才看得到）；
     * 锁定条解释「炮塔转着却不发射」——没有它玩家只能猜。
     */
    @Override
    public void setBars() {
        super.setBars();
        addBar("silicon-asat-charge", (AsatInterceptorBuild b) -> new Bar(
                () -> Core.bundle.format("bar.silicon-asat-charge", (int) b.storedPower(), (int) powerPerShot),
                () -> Pal.power,
                () -> Mathf.clamp(b.storedPower() / Math.max(powerPerShot, 1f))));
        addBar("silicon-asat-lock", (AsatInterceptorBuild b) -> b.target == null ? null : new Bar(
                () -> Core.bundle.format("bar.silicon-asat-lock", (int) (b.lockProgress() * 100f)),
                () -> LOCK_COLOR,
                b::lockProgress));
    }

    public class AsatInterceptorBuild extends TurretBuild {
        /** 绑定的信号编码（null = 未绑定，此时没有目标：情报不再按队伍自动共享） */
        public String selectedSignal = null;
        /** 目标优先策略（0=优先LOIC，1=残血，2=最近，3=低轨） */
        public int targetPriority = PRIORITY_LOIC;
        /** 已经锁定当前目标的时间（tick）；换目标或丢失即归零 */
        public float lockTimer = 0f;
        /** 最近一次"取得新目标"的时间（Time.time，单位 tick；绘制锁定标记用） */
        public float acquireAt = Float.NEGATIVE_INFINITY;
        /** 本次锁定周期是否已播放蓄能提示音（防重复触发） */
        private boolean chargeCuePlayed = false;
        /** 缓存的信号可用度（0~1，节流更新） */
        private float quality = 0f;
        private int qualityTimer = 15;
        /** 是否因绑定信道被本地干扰压制至 0 而失锁 */
        public boolean jammed = false;
        /** 被高价值卫星被动 ECM 诱饵干扰后的失锁盲区计时（tick） */
        public float ecmBlindTimer = 0f;

        private final float[] effBuf = new float[6];
        private final Building[] srcBuf = new Building[6];
        private final String[] codeBuf = new String[6];
        private final float[] jamProbe = new float[1];

        /** 供电是否充足（power.status：0=无电，1=满电）——与信号源/中继器同一判据 */
        private boolean hasPower() {
            return power != null && power.status > 0.001f;
        }

        /**
         * 本塔位置的信号可用度（0~1）：优先评估绑定信号编码所属信道的有效可用度（不再跨信道白嫖）；
         * 若该信道被本地干扰器压制到 0，则置 {@link #jammed} = true，锁定进度衰减且无法完成锁定。
         */
        public float signalQuality() {
            qualityTimer = 0;
            if (!hasPower()) {
                jammed = false;
                return 0f;
            }
            if (selectedSignal != null && !selectedSignal.isEmpty()) {
                float eff = SignalChannel.codeUsableAt(team, selectedSignal, x, y, jamProbe);
                jammed = jamProbe[0] > 0.01f && eff <= 0f;
                return Mathf.clamp(eff / qualityRef);
            }
            jammed = false;
            SignalChannel.usableAll(team, x, y, effBuf, srcBuf, null, codeBuf, null);
            float best = 0f;
            for (int ch = 1; ch <= 5; ch++) {
                best = Math.max(best, effBuf[ch]);
            }
            return Mathf.clamp(best / qualityRef);
        }

        /** 当前目标的轨道锁定系数（无目标/非卫星时按 1 处理） */
        public float orbitLockFactor() {
            if (target instanceof Unit u) {
                // 按机型取轨道：接管中的卫星 controller 是 Player，拿不到控制器上的 orbit
                int orbit = SatelliteUnits.orbitOf(u);
                if (orbit >= 0 && orbit < ORBIT_LOCK_FACTOR.length) return ORBIT_LOCK_FACTOR[orbit];
            }
            return 1f;
        }

        /** 当前所需锁定时间：可用度越高越快，再乘目标的轨道难度（越高轨道越难） */
        public float lockTime() {
            return (lockTimeMin + (lockTimeMax - lockTimeMin) * (1f - quality)) * orbitLockFactor();
        }

        /** 目标轨道短名：不需要了（面板不再显示诊断信息），保留此注释以免有人重新引入时忘了
         *  {@code SatelliteConsole.orbitKeyShort} 在它的内部类里、外部访问不到 */

        /** 情报里落在射程内的目标数（面板显示用） */
        public int inRange = 0;

        /**
         * 占位弹药类型：基类多处会 {@code peekAmmo()} 后直接取成员（`ammoReloadMultiplier()` 取
         * `reloadMultiplier`、战争迷雾下取 `rangeChange`），返回 null 会 NPE。本塔不发射子弹
         * （{@link #shoot} 已覆写、不调 super），所以这个占位弹只用于满足基类的取值路径。
         */
        static final BulletType PLACEHOLDER_AMMO = new BulletType() {{
            damage = 0f;
            speed = 0f;
            lifetime = 1f;
            collides = false;
            collidesAir = false;
            collidesGround = false;
            collidesTiles = false;
        }};

        /**
         * 本塔不消耗弹药——伤害是脚本结算的（卫星 {@code hittable = false}，子弹打不到它）。
         * <p>
         * <b>必须覆写</b>：基类 {@code hasAmmo()} 要求 {@code ammo} 序列非空，而该序列由
         * {@code ammoTypes} 填充——拦截塔一个弹药类型都没有，于是它**恒为 false**。而
         * {@code TurretBuild.updateTile()} 里是：
         * <pre>
         * if(hasAmmo()){
         *     if(timer(timerTarget, …)) findTarget();      // ← 覆写的索敌在这里
         *     if(validateTarget()){ … updateShooting() … } // ← 装填与开火也在这里
         * }
         * </pre>
         * 也就是说 {@code hasAmmo() == false} 会让**整块**被跳过：`target` 永远是 null，
         * 塔连转都不转——表现为"完全不能攻击"，且与电力、射程、情报都无关。
         */
        @Override
        public boolean hasAmmo() {
            return true;
        }

        @Override
        public BulletType peekAmmo() {
            return PLACEHOLDER_AMMO;
        }

        /** 锁定进度（0~1），绘制与面板共用 */
        public float lockProgress() {
            // 注意用 java.lang.Math.max：arc 的 Mathf.max 只有 int 重载
            return target == null ? 0f : Mathf.clamp(lockTimer / Math.max(lockTime(), 1f));
        }

        /**
         * 覆写索敌：目标来自绑定编码下的定位器情报（需与定位器绑定同一编码），再取射程内最近的一颗。
         * 换目标会清零锁定进度。
         */
        @Override
        protected void findTarget() {
            // 上行链路失效（含 18s 通信星应急维持期）→ 视为无情报（不清绑定，恢复后自动续接）
            if (selectedSignal != null && !selectedSignal.isEmpty()
                    && !SignalChannel.hasUplink(team, selectedSignal)) {
                inRange = 0;
                if (target != null) {
                    lockTimer = 0f;
                    target = null;
                }
                return;
            }
            Seq<Unit> intel = SatelliteIntel.get(team, selectedSignal, Time.time);
            Unit best = null;
            float range = range();
            int count = 0;
            for (Unit u : intel) {
                if (!u.isValid() || u.team == Team.derelict) continue;
                // 沙盒自测放宽：只放行靶标卫星（satellite-target），不放行本队真正的在轨卫星
                if (u.team == team && !SatelliteManager.isSandboxTarget(u)) continue;
                if (Mathf.dst(x, y, u.x, u.y) > range) continue;
                count++;
                if (best == null || compareTargets(u, best, x, y, targetPriority) < 0) {
                    best = u;
                }
            }
            inRange = count;
            if (best != target) {
                lockTimer = 0f; // 换目标：重新锁定
                chargeCuePlayed = false;
                if (best != null) acquireAt = Time.time; // 新取得目标：播一次锁定标记
            }
            target = best;
            if (best != null) targetPosition(best);
        }

        /**
         * 覆写目标合法性：基类默认走 {@code Units.invalidateTarget(target, ...)}，对
         * `targetable = false` 的卫星一律判"失效"——只覆写 findTarget 的话，刚拿到的目标会被立刻清掉。
         * <p>
         * 这里额外要求目标**仍在本队情报里**：引擎每 tick 调本方法、但 `findTarget()` 只在
         * `timer(timerTarget, …)` 到点时跑（无目标用 targetInterval、有目标用 newTargetInterval，最长 40 tick）。
         * 若不在这里查情报，定位器撤稿（断电/被拆/停止上报）之后的那段时间里，塔仍会对着一个已经
         * "看不见"的目标继续锁定、甚至开火——与"信息依赖"的语义不符。
         * `SatelliteIntel.get` 是按 (Team, 编码) 的 O(1) 查表，每 tick 调用的开销可忽略。
         */
        @Override
        protected boolean validateTarget() {
            Posc t = target;
            if (!(t instanceof Unit u) || !u.isValid()) return false;
            if (u.team == Team.derelict) return false;
            if (u.team == team && !SatelliteManager.isSandboxTarget(u)) return false;
            if (!u.within(x, y, range())) return false;
            if (selectedSignal == null || selectedSignal.isEmpty()
                    || !SignalChannel.hasUplink(team, selectedSignal)) return false;
            return SatelliteIntel.get(team, selectedSignal, Time.time).contains(u);
        }

        /** 是否已进入拆除流程（onRemoved 置位）：避免拆除瞬间触发缓存重建时回流 */
        public boolean removed = false;

        @Override
        public void placed() {
            super.placed();
            removed = false;
            markDirty();
        }

        @Override
        public void onProximityAdded() {
            super.onProximityAdded();
            removed = false;
            markDirty();
        }

        @Override
        public void onRemoved() {
            removed = true;
            for (Seq<AsatInterceptorBuild> list : interceptorCache.values()) {
                list.remove(this, true);
            }
            allInterceptorCache.remove(this, true);
            markDirty();
            super.onRemoved();
        }

        @Override
        public void changeTeam(Team next) {
            target = null;
            lockTimer = 0f;
            ecmBlindTimer = 0f;
            jammed = false;
            inRange = 0;
            selectedSignal = null;
            super.changeTeam(next);
            markDirty();
        }

        /**
         * 覆写装填推进：
         * - 被高价值卫星被动 ECM 致盲时锁定清零等待；
         * - 绑定信道被本地干扰压制至 0 时锁定倒退且无法发射；
         * - 锁定达 90% 时若目标高价值星（MEO/GEO/LOIC）被动 ECM 就绪，自动释放诱饵打断全部锁定塔并致盲 3.5 秒。
         */
        @Override
        protected void updateShooting() {
            if (target == null) {
                lockTimer = 0f;
                chargeCuePlayed = false;
                return;
            }
            if (ecmBlindTimer > 0f) {
                lockTimer = 0f;
                chargeCuePlayed = false;
                return;
            }
            if (jammed) {
                chargeCuePlayed = false;
                return;
            }
            lockTimer += delta();
            float needLock = lockTime();
            // 锁定即将完成且电量充足时，播放定制锁定确认提示音（缺失时回退原版蓄能音）
            if (!chargeCuePlayed && lockTimer >= needLock * 0.65f && canAffordShot()) {
                chargeCuePlayed = true;
                silicon.util.SiliconSounds.playOrFallback("asat-lock", Sounds.chargeLancer,
                        x, y, Mathf.random(0.97f, 1.04f), 0.55f);
            }
            // 高价值卫星自动被动 ECM 电子诱饵（锁定 >= 90% 且冷却就绪时触发）
            if (lockTimer >= needLock * 0.90f && target instanceof Unit u && u.isValid() && SatelliteManager.isAuthority()) {
                SatelliteManager.SatelliteRecord rec = SatelliteManager.recordOf(u.id);
                if (SatelliteManager.hasPassiveEcm(rec) && rec.ecmCooldown <= 0f) {
                    rec.ecmCooldown = SatelliteManager.ECM_COOLDOWN_TICKS;
                    // 打断所有正在锁定该颗卫星的拦截塔，并施加 3.5 秒诱饵失锁
                    Seq<AsatInterceptorBuild> allAsats = allInterceptors();
                    for (int i = 0; i < allAsats.size; i++) {
                        AsatInterceptorBuild ab = allAsats.get(i);
                        if (ab.target == u) {
                            ab.lockTimer = 0f;
                            ab.chargeCuePlayed = false;
                            ab.ecmBlindTimer = SatelliteManager.ECM_BLIND_TICKS;
                        }
                    }
                    silicon.util.SatelliteLaunchVfx.triggerEcmFx(u.x, u.y);
                    if (Vars.net != null && Vars.net.server() && Groups.player != null) {
                        String payload = Math.round(u.x) + "|" + Math.round(u.y) + "|" + u.id;
                        for (mindustry.gen.Player p : Groups.player) {
                            if (p != null && p.con != null && p != Vars.player
                                    && canPlayerSeeAsatEvent(p, this.team, u, this.x, this.y, u.x, u.y)) {
                                mindustry.gen.Call.clientPacketReliable(p.con, "sat-ecm-fx", payload);
                            }
                        }
                    }
                    SatelliteManager.broadcastState(u.team);
                    return;
                }
            }
            if (lockTimer < needLock) return;
            if (!canAffordShot()) return;
            super.updateShooting();
        }

        /**
         * 内部蓄能缓冲（0..powerPerShot）。**不参与存档**：读档后从 0 重新积累，
         * 代价只是纯发电网下多等一个充能周期（有电池的电网走电池，完全不受影响）。
         */
        public float charge = 0f;

        /**
         * 每帧充能与 ECM 致盲计时递减。
         */
        @Override
        public void updateTile() {
            if (ecmBlindTimer > 0f) {
                ecmBlindTimer = Math.max(0f, ecmBlindTimer - delta());
            }
            if (++qualityTimer >= 15) {
                quality = signalQuality();
            }
            if (jammed || target == null) {
                if (target == null) {
                    lockTimer = 0f;
                    chargeCuePlayed = false;
                } else {
                    lockTimer = Math.max(0f, lockTimer - 0.5f * delta());
                    chargeCuePlayed = false;
                }
            }
            if (enabled && efficiency > 0.001f && power != null && power.graph != null && charge < powerPerShot) {
                charge = Math.min(powerPerShot, charge + chargeRate / 60f * edelta());
            }
            super.updateTile();
        }

        /** 电网里可扣的电池存量（面板显示与判定共用） */
        public float storedPower() {
            float bat = power == null || power.graph == null ? 0f : power.graph.getBatteryStored();
            return bat + charge;
        }

        /**
         * 电量是否够打下一发。
         * <p>
         * 判据是「电池存量 + 内部蓄能 ≥ 每发需求」。
         * <b>不再有"纯发电网直接放行"的分支</b>——那正是白嫖口子：旧实现
         * {@code if (stored > 0f) return stored >= powerPerShot; return hasPower();}
         * 让无电池电网只要有一点点电就无限开火，而且 {@code shoot()} 里的扣电也被
         * {@code if (stored > 0f)} 一并跳过，等于每发的 10000 电力成本完全不存在。
         */
        public boolean canAffordShot() {
            if (power == null || power.graph == null) return false;
            return power.graph.getBatteryStored() + charge >= powerPerShot;
        }

        /** 当前旋转与后坐偏移下的精确炮口世界坐标 */
        private float muzzleX() {
            float recoilDist = Mathf.pow(curRecoil, recoilPow) * recoil;
            return x + Angles.trnsx(rotation, shootY - recoilDist);
        }

        private float muzzleY() {
            float recoilDist = Mathf.pow(curRecoil, recoilPow) * recoil;
            return y + Angles.trnsy(rotation, shootY - recoilDist);
        }

        /** 触发原版炮塔级后坐力、热辐射、音效、震动、炮口爆燃与超高速反卫星电磁弹特效 */
        public void triggerShotVisuals(float tx, float ty, boolean killed) {
            float mx = muzzleX();
            float my = muzzleY();
            float shotAng = Angles.angle(mx, my, tx, ty);

            // 原版炮塔后坐力与热辐射动画驱动（DrawTurret 的 barrel / wing / heat 自动联动）
            curRecoil = 1f;
            heat = 1f;
            chargeCuePlayed = false;

            if (!Vars.headless) {
                silicon.util.SiliconSounds.playOrFallback("asat-fire", shootSound,
                        mx, my, Mathf.random(0.94f, 1.06f), shootSoundVolume);
                Effect.shake(shake, shake * 3f, x, y);
            }

            // 炮口爆燃 + 制退泄压烟雾
            ASAT_MUZZLE_FX.at(mx, my, shotAng);
            Fx.sparkShoot.at(mx, my, shotAng);

            // 超高速穿甲拦截弹头 + Foreshadow 风格电离激波环弹道
            ASAT_SHOT_FX.at(mx, my, shotAng, new Vec2(tx, ty));

            // 命中破甲 / 击落解体爆裂特效：客户端在弹头抵靶瞬间（~9 tick）同步引爆，无头测试端立即触发
            Runnable impactBurst = () -> {
                if (killed) {
                    ASAT_KILL_FX.at(tx, ty, shotAng);
                    Fx.explosion.at(tx, ty);
                    Fx.sparkExplosion.at(tx, ty);
                } else {
                    ASAT_HIT_FX.at(tx, ty, shotAng);
                    Fx.hitBulletBig.at(tx, ty);
                }
            };
            if (!Vars.headless) {
                Time.run(9f, impactBurst);
            } else {
                impactBurst.run();
            }
        }

        /**
         * 覆写开火：卫星 `hittable = false`，常规子弹会直接穿透，因此由本方法同步驱动原版炮塔后坐、
         * 热辐射、炮口爆燃、超高速反卫星电磁弹特效，并在权威端扣电 + 结算伤害。
         */
        @Override
        protected void shoot(BulletType type) {
            Posc t = target;
            if (!(t instanceof Unit u) || !u.isValid()) return;
            float wx = u.x, wy = u.y;

            if (!SatelliteManager.isAuthority()) {
                // 客机本地同步扣除内部蓄能缓冲的镜像（不碰电网电池）；开火/击落视觉统一由权威端 sat-asat-shot 包驱动
                if (power != null && power.graph != null) {
                    float stored = power.graph.getBatteryStored();
                    float need = powerPerShot - Math.min(stored, powerPerShot);
                    if (need > 0f) charge = Math.max(0f, charge - need);
                }
                return;
            }
            if (power != null && power.graph != null) {
                // 扣电顺序：先扣电网电池存量，差额从内部蓄能补。
                float need = powerPerShot;
                float stored = power.graph.getBatteryStored();
                float useBat = Math.min(stored, need);
                if (useBat > 0f) power.graph.useBatteries(useBat);
                need -= useBat;
                if (need > 0f) charge = Math.max(0f, charge - need);
            }
            boolean wasAlive = u.isValid();
            u.damage(damagePerShot);
            boolean killed = wasAlive && !u.isValid();
            if (wasAlive && !killed && u.isValid()) {
                silicon.util.SatelliteAlerts.onSatelliteDamaged(u, damagePerShot, Time.time);
            }
            triggerShotVisuals(wx, wy, killed);
            if (Vars.net != null && Vars.net.server() && Groups.player != null) {
                String payload = tileX() + "," + tileY() + "|" + Math.round(wx) + "," + Math.round(wy) + "|" + (killed ? "1" : "0");
                for (mindustry.gen.Player p : Groups.player) {
                    if (p != null && p.con != null && p != Vars.player
                            && canPlayerSeeAsatEvent(p, this.team, u, this.x, this.y, wx, wy)) {
                        mindustry.gen.Call.clientPacketReliable(p.con, "sat-asat-shot", payload);
                    }
                }
            }
        }

        /** 按阵营/迷雾/定位器情报边界判定玩家是否应接收 ASAT 开火或 ECM 诱饵同步包，避免跨迷雾暴露未探测阵地或卫星位置 */
        private boolean canPlayerSeeAsatEvent(
                mindustry.gen.Player p, Team turretTeam, Unit targetSat,
                float tx, float ty, float ux, float uy) {
            Team viewer = p.team();
            if (viewer == null || viewer == turretTeam) return true;
            if (targetSat != null && targetSat.team == viewer) return true;
            if (Vars.state == null || !Vars.state.rules.fog) return true;
            if (targetSat != null && silicon.util.SatelliteIntel.isReported(viewer, targetSat, Time.time)) return true;
            if (Vars.fogControl == null) return false;
            return Vars.fogControl.isVisibleTile(viewer, mindustry.core.World.toTile(tx), mindustry.core.World.toTile(ty))
                    || Vars.fogControl.isVisibleTile(viewer, mindustry.core.World.toTile(ux), mindustry.core.World.toTile(uy));
        }

        /**
         * 原版风格瞄准与蓄能可视化：
         * - 从精确炮口出发的激光指示束（随锁定进度收束变亮）
         * - 双轨炮口电磁聚能核心与微弱电弧火花
         * - 目标卫星处的战术锁定框与进度弧
         */
        @Override
        public void draw() {
            super.draw();
            if (!enabled || !hasPower()) return;
            float prevZ = Draw.z();

            float prog = lockProgress();
            float mx = muzzleX();
            float my = muzzleY();
            boolean poweredReady = canAffordShot();

            // 1. 塔基轻量化锁定进度弧（紧贴底座外缘）
            if (prog > 0f) {
                Draw.z(Layer.blockOver);
                Draw.color(LOCK_COLOR, 0.78f);
                Lines.stroke(1.6f);
                Lines.arc(x, y, size * 4f + 2.5f, prog, -90f);
                Draw.color(LOCK_COLOR, 0.2f);
                Lines.stroke(0.9f);
                Lines.circle(x, y, size * 4f + 2.5f);
            }

            if (target instanceof Unit u && u.isValid()) {
                // 2. 精确炮口 → 目标卫星的激光瞄准指示束
                Draw.z(Layer.bullet - 0.5f);
                float laserAlpha = (0.16f + 0.34f * prog) * (poweredReady ? 1f : 0.45f);
                Draw.blend(Blending.additive);
                Draw.color(LOCK_COLOR, laserAlpha);
                Lines.stroke(0.8f + 0.9f * prog);
                Lines.line(mx, my, u.x, u.y);
                if (prog >= 0.7f && poweredReady) {
                    float hot = (prog - 0.7f) / 0.3f;
                    Draw.color(BOLT_CORE, 0.45f * hot);
                    Lines.stroke(0.55f);
                    Lines.line(mx, my, u.x, u.y);
                }
                Draw.blend(Blending.normal);

                // 3. 炮口双轨电磁蓄能核（随锁定进度膨胀发光，充满电时闪烁待发）
                if (prog > 0.04f) {
                    float chargeScale = prog * (poweredReady ? 1f : 0.45f);
                    float pulse = 1f + 0.18f * Mathf.absin(Time.time, 3.2f, 1f);
                    Draw.z(Layer.turret + 0.5f);
                    Draw.blend(Blending.additive);
                    Draw.color(LOCK_COLOR, 0.55f * chargeScale);
                    Fill.circle(mx, my, (1.2f + 2.3f * chargeScale) * pulse);
                    Draw.color(Pal.accent, 0.78f * chargeScale);
                    Fill.circle(mx, my, (0.7f + 1.4f * chargeScale) * pulse);
                    Draw.color(BOLT_CORE, 0.92f * chargeScale);
                    Fill.circle(mx, my, 0.55f + 0.75f * chargeScale);
                    // 锁定 > 65% 且满电时，双轨间跃动微弱电离蓄能弧
                    if (prog > 0.65f && poweredReady) {
                        float arcW = 2.6f * (1f - 0.35f * prog);
                        float perp = rotation + 90f;
                        float lx = mx + Angles.trnsx(perp, arcW);
                        float ly = my + Angles.trnsy(perp, arcW);
                        float rx = mx - Angles.trnsx(perp, arcW);
                        float ry = my - Angles.trnsy(perp, arcW);
                        Draw.color(Pal.accent, 0.65f * prog);
                        Lines.stroke(0.8f);
                        Lines.line(lx, ly, rx, ry);
                    }
                    Draw.blend(Blending.normal);
                    Drawf.light(mx, my, 18f * chargeScale, LOCK_COLOR, 0.55f * chargeScale);
                }

                // 4. 目标卫星处的原版战术锁定准星 + 进度环
                Draw.z(Layer.effect - 0.5f);
                float reticleRad = Mathf.lerp(15f, 9.5f, prog);
                Drawf.target(u.x, u.y, reticleRad, prog >= 1f ? 0.95f : (0.45f + 0.4f * prog),
                        prog >= 1f && poweredReady ? Pal.accent : LOCK_COLOR);
                Draw.color(LOCK_COLOR, prog >= 1f ? 0.95f : 0.72f);
                Lines.stroke(1.6f);
                Lines.arc(u.x, u.y, 10.5f, prog, -90f);
            }

            // 5. 取得新目标时的锁定捕获波纹
            float ea = Time.time - acquireAt;
            if (ea >= 0f && ea < acquireTicks && target instanceof Unit tu && tu.isValid()) {
                float fa = ea / acquireTicks;
                Draw.z(Layer.effect);
                Drawf.target(tu.x, tu.y, 22f - 10f * fa, 1f - fa, LOCK_COLOR);
                Draw.color(LOCK_COLOR, 0.5f * (1f - fa));
                Lines.stroke(1.8f * (1f - fa));
                Lines.circle(x, y, fa * size * 13f);
            }

            Lines.stroke(1f);
            Draw.reset();
            Draw.z(prevZ);
        }

        /** 选中/悬停时除了射程圈外，高亮绑定同一信号编码的己方卫星定位器连线（仅同队可见） */
        @Override
        public void drawSelect() {
            super.drawSelect();
            if ((Vars.player == null || Vars.player.team() == team)
                    && selectedSignal != null && !selectedSignal.isEmpty()) {
                Seq<silicon.world.blocks.signal.SatelliteLocator.SatelliteLocatorBuild> locators =
                        silicon.world.blocks.signal.SatelliteLocator.allLocators(team);
                for (int i = 0; i < locators.size; i++) {
                    silicon.world.blocks.signal.SatelliteLocator.SatelliteLocatorBuild lb = locators.get(i);
                    if (selectedSignal.equals(lb.selectedSignal)) {
                        Drawf.dashLine(silicon.world.blocks.signal.SatelliteLocator.PING_COLOR, x, y, lb.x, lb.y);
                        Drawf.select(lb.x, lb.y, lb.block.size * 4f + 2f,
                                silicon.world.blocks.signal.SatelliteLocator.PING_COLOR);
                    }
                }
                Draw.reset();
            }
        }

        /**
         * 配置面板：只给**状态数值**，不写解释（与官方面板风格一致）。
         * 这三行覆盖了塔唯二会卡住的地方：有没有目标、电量够不够一发。
         * 另外两处静默门控（缺电时引擎把 efficiency 置 0，连 shootWarmup 都不增长）从数值上也能看出来。
         */
        @Override
        public void buildConfiguration(Table table) {
            table.clearChildren();
            table.table(mindustry.ui.Styles.grayPanel, t -> {
                t.top();
                t.label(() -> {
                    int total = SatelliteIntel.get(team, selectedSignal, Time.time).size;
                    return Core.bundle.format("block.silicon-asat-interceptor.ui.intel", total, inRange);
                }).color(Color.lightGray).pad(3f).row();
                t.label(() -> Core.bundle.format("block.silicon-signal-bind.current",
                                selectedSignal == null || selectedSignal.isEmpty()
                                        ? Core.bundle.get("block.silicon-signal-bind.nobind")
                                        : selectedSignal))
                        .color(Color.lightGray).pad(3f).row();
                t.label(() -> {
                    int stored = (int) storedPower();
                    int need = (int) powerPerShot;
                    // 不再有「纯发电网直供」分支：蓄能（charge）已计入 storedPower()，纯发电网会看到
                    // 数字从 0 涨到 10000，是真实的充能进度而非「永远缺电」，无需特殊文案。
                    // 颜色写在 bundle 里（Label 没有 Prov<Color> 重载，不能在 .color() 里按状态切换）
                    return canAffordShot()
                            ? Core.bundle.format("block.silicon-asat-interceptor.ui.power", stored, need)
                            : Core.bundle.format("block.silicon-asat-interceptor.ui.powerLow", stored, need);
                }).color(Color.lightGray).pad(3f).row();
                t.label(() -> {
                    if (ecmBlindTimer > 0f) {
                        return "[#ffd37f]" + Core.bundle.format("block.silicon-asat-interceptor.ui.ecmBlind",
                                arc.util.Strings.fixed(ecmBlindTimer / 60f, 1)) + "[]";
                    }
                    if (jammed) {
                        return "[#ff5a4a]" + Core.bundle.get("block.silicon-asat-interceptor.ui.jammed") + "[]";
                    }
                    return target instanceof Unit u && u.isValid()
                            ? Core.bundle.format("block.silicon-asat-interceptor.ui.locking",
                                    (int) (lockProgress() * 100f))
                            : Core.bundle.get("block.silicon-asat-interceptor.ui.none");
                }).color(Color.lightGray).pad(3f).row();
                // 目标优先策略切换行（优先LOIC / 残血 / 最近 / 低轨）
                t.table(prioRow -> {
                    prioRow.add(Core.bundle.get("block.silicon-asat-interceptor.ui.priority"))
                            .color(Color.lightGray).padRight(4f);
                    for (int p = 0; p < PRIORITY_COUNT; p++) {
                        final int mode = p;
                        arc.scene.ui.TextButton pb = new arc.scene.ui.TextButton(
                                Core.bundle.get(priorityShortKey(mode)), mindustry.ui.Styles.flatTogglet);
                        pb.getLabel().setFontScale(0.84f);
                        pb.update(() -> pb.setChecked(targetPriority == mode));
                        pb.clicked(() -> configure(Integer.valueOf(mode)));
                        prioRow.add(pb).height(28f).pad(1.5f).minWidth(52f);
                    }
                }).padTop(3f).padBottom(3f).row();
                // 信号绑定：必须与定位器绑定同一编码才有情报
                SignalBindUI.build(t, team, () -> selectedSignal, code -> configure(code == null ? "" : code));
            });
        }

        /** 供蓝图/复制粘贴带走绑定的信号编码与目标优先策略（默认策略下保持纯编码格式以兼容旧代码） */
        @Override
        public Object config() {
            String sig = (selectedSignal == null || selectedSignal.isEmpty()) ? null : selectedSignal;
            if (targetPriority == PRIORITY_LOIC) return sig;
            return (sig == null ? "" : sig) + "|" + targetPriority;
        }

        @Override
        public void write(arc.util.io.Writes write) {
            super.write(write);
            write.str(selectedSignal == null ? "" : selectedSignal);
            write.b((byte) clampPriority(targetPriority));
        }

        /** 存档版本：1 = 绑定的信号编码；2 = 目标优先策略 */
        @Override
        public byte version() {
            return 2;
        }

        @Override
        public void read(arc.util.io.Reads read, byte revision) {
            super.read(read, revision);
            if (revision >= 1) {
                String s = read.str();
                selectedSignal = s.isEmpty() ? null : s;
            }
            if (revision >= 2) {
                targetPriority = clampPriority(read.b());
            } else {
                targetPriority = PRIORITY_LOIC;
            }
        }
    }
}
