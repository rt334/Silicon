package silicon.util;

import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.math.Angles;
import arc.math.Interp;
import arc.math.Mathf;
import arc.util.Time;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.graphics.Pal;
import silicon.world.blocks.satellite.SatelliteConsole;
import silicon.world.blocks.satellite.SatelliteLauncher;

/**
 * 卫星发射中枢 & 卫星控制台的视觉渲染与多阶段发射特效引擎。
 * <p>
 * 纯时间轴运动学函数（{@link #clampRetractAt} / {@link #vehicleAltitude} 等）与 OpenGL 绘制解耦，
 * 既便于独立单元测试验证时序与边界，也保证所有粒子轨迹在帧率波动与联机两端保持确定性。
 * <p>
 * 发射特效总时长 {@value #DURATION_TICKS} tick（3.5 秒），分五阶段衔接：
 * <ol>
 *   <li><b>0.00 → 0.14（点火蓄能 & 机械爪退避）</b>：四角电容向发射井电弧汇聚、冷冻液白雾水平泄压、
 *       四臂发射架机械爪平滑外退、井心白光引燃。</li>
 *   <li><b>0.14 → 0.56（重型升空 & 马赫钻石尾焰）</b>：卫星运载器三次方加速爬升、多层次加色尾焰与
 *       周期性马赫环（Shock Diamonds）、四向导流槽喷焰、双层翻涌发射云与螺旋火星流。</li>
 *   <li><b>0.42 → 0.72（Max-Q 音爆云锥 & 助推器分离）</b>：音爆白青激波环炸开、左右两枚侧挂助推器
 *       对称剥离翻滚坠落并拖出残烟。</li>
 *   <li><b>0.60 → 0.90（二级轨道等离子点火 & 太阳翼展开 & 入轨星芒）</b>：尾焰色温切换为轨道高能等离子
 *       （信号星电光青 / LOIC 离子赤金）、双翼平滑展开、高空 4 角星芒跃迁闪光与轨道特征色锁轨波纹。</li>
 *   <li><b>0.72 → 1.00（发射井余热冷却 & 机械爪复位）</b>：发射井灼热余晖缓慢消退、导流槽飘起残余蒸汽、
 *       四臂机械爪平滑合拢待命。</li>
 * </ol>
 */
public final class SatelliteLaunchVfx {
    /** 完整发射动画总时长（tick；210 tick = 3.5 秒） */
    public static final float DURATION_TICKS = 210f;
    /** 控制台发射上行脉冲动画时长（tick；75 tick = 1.25 秒） */
    public static final float UPLINK_PULSE_TICKS = 75f;
    /** 发射载具在天际消失前的最大爬升高度（世界像素，对应 47.5 格高空） */
    public static final float MAX_ALTITUDE = 380f;

    // —— 阶段时间边界（归一化 t ∈ [0, 1]） ——
    public static final float PHASE_IGNITION_END = 0.14f;
    public static final float PHASE_LIFTOFF_START = 0.14f;
    public static final float PHASE_MAXQ_START = 0.42f;
    public static final float PHASE_BOOSTER_SEP_START = 0.44f;
    public static final float PHASE_BOOSTER_SEP_END = 0.76f;
    public static final float PHASE_STAGE2_START = 0.56f;
    public static final float PHASE_WARP_PEAK = 0.80f;
    public static final float PHASE_VEHICLE_END = 0.88f;
    public static final float PHASE_CLAMP_RESET_START = 0.76f;

    // —— 预分配调色板（杜绝 draw() 热路径每帧 new Color） ——
    private static final Color COL_CYAN = Color.valueOf("6fd8ff");
    private static final Color COL_CYAN_HOT = Color.valueOf("d8f8ff");
    private static final Color COL_MEO = Color.valueOf("5ca8ff");
    private static final Color COL_GEO = Color.valueOf("ffd37f");
    private static final Color COL_SSO = Color.valueOf("c08bff");
    private static final Color COL_ION = Color.valueOf("ff5a4a");
    private static final Color COL_ION_GOLD = Color.valueOf("ffb35c");
    private static final Color COL_PLUME_DEEP = Color.valueOf("ff6b2b");
    private static final Color COL_PLUME_CORE = Color.valueOf("fff4d4");
    private static final Color COL_CRYO_MIST = Color.valueOf("b5f0ff");
    private static final Color COL_SMOKE_WARM = Color.valueOf("d89d76");
    private static final Color COL_SMOKE_COOL = Color.valueOf("8d92a0");
    private static final Color COL_HULL_LIT = Color.valueOf("c9cfde");
    private static final Color COL_HULL_MID = Color.valueOf("8e94a6");
    private static final Color COL_HULL_DARK = Color.valueOf("4a4e5e");
    private static final Color COL_SOLAR = Color.valueOf("4b76c9");
    private static final Color COL_SOLAR_HI = Color.valueOf("8bb8ff");
    private static final Color COL_COPPER = Color.valueOf("d99a6c");
    private static final Color COL_OK = Color.valueOf("66e38f");
    private static final Color TMP = new Color();

    private SatelliteLaunchVfx() {
    }

    // =========================================================================
    // 1) 纯数学运动学曲线（确定性、无 OpenGL 依赖，供渲染与单元测试共用）
    // =========================================================================

    /** 归一化进度 clamp 到 [0, 1] */
    public static float norm(float animTicks) {
        if (animTicks <= 0f) return 0f;
        if (animTicks >= DURATION_TICKS) return 1f;
        return animTicks / DURATION_TICKS;
    }

    /** 辅助区间映射并 clamp 到 [0, 1] */
    public static float seg(float t, float start, float end) {
        if (end <= start) return t >= end ? 1f : 0f;
        return Mathf.clamp((t - start) / (end - start));
    }

    /**
     * 发射架四臂机械爪退避度（0 = 紧抱载荷，1 = 完全外退腾空发射井）。
     * 0.00→0.13 快速退避，0.13→0.76 保持打开，0.76→0.98 平滑复位。
     */
    public static float clampRetractAt(float t) {
        if (t <= 0f || t >= 1f) return 0f;
        if (t < 0.13f) {
            float p = t / 0.13f;
            return 1f - (1f - p) * (1f - p); // easeOutQuad
        }
        if (t < PHASE_CLAMP_RESET_START) return 1f;
        float r = seg(t, PHASE_CLAMP_RESET_START, 0.98f);
        return 1f - r * r * (3f - 2f * r); // smoothstep 回合
    }

    /**
     * 运载火箭/卫星当前爬升高度（世界像素，相对发射中枢中心 y）。
     * 点火阶段（t < 0.14）停留在井口微微抬升蓄力，之后按平滑超线性加速冲向天际。
     */
    public static float vehicleAltitude(float t) {
        if (t <= 0f) return 0f;
        if (t < PHASE_LIFTOFF_START) {
            float p = t / PHASE_LIFTOFF_START;
            return 2.5f * p * p; // 点火瞬间轻微抬升脱离锁销
        }
        float p = seg(t, PHASE_LIFTOFF_START, PHASE_VEHICLE_END);
        // 混合二次与三次加速：起步沉重有力、中后段极速冲刺入轨
        float accel = 0.28f * p * p + 0.72f * p * p * p;
        return 2.5f + MAX_ALTITUDE * accel;
    }

    /** 运载器透视缩放系数：起飞初略微放大（升近镜头），高空渐远缩小至星点 */
    public static float vehicleScale(float t) {
        if (t < PHASE_LIFTOFF_START) return 1f;
        float p = seg(t, PHASE_LIFTOFF_START, PHASE_VEHICLE_END);
        if (p < 0.18f) {
            return 1f + 0.18f * (p / 0.18f);
        }
        float k = (p - 0.18f) / 0.82f;
        return 1.18f - 0.76f * k * k;
    }

    /** 双侧太阳能翼展开进度（0 = 折叠于整流罩内，1 = 完全展开），二级点火后平滑展开 */
    public static float wingDeployAt(float t) {
        float p = seg(t, 0.54f, 0.75f);
        return p * p * (3f - 2f * p);
    }

    /** 侧挂助推器分离进度（0 = 未分离，0..1 = 剥离翻滚下落，1 = 消散） */
    public static float boosterSepAt(float t) {
        return seg(t, PHASE_BOOSTER_SEP_START, PHASE_BOOSTER_SEP_END);
    }

    /** 二级轨道等离子切换权重（0 = 一级化学橙焰，1 = 二级高能轨道等离子） */
    public static float stage2BlendAt(float t) {
        return seg(t, PHASE_STAGE2_START, 0.68f);
    }

    /** 高空入轨星芒跃迁闪光强度（0..1，在 PHASE_WARP_PEAK 达峰） */
    public static float warpFlashAt(float t) {
        if (t < 0.72f || t > 0.96f) return 0f;
        if (t <= PHASE_WARP_PEAK) {
            float p = (t - 0.72f) / (PHASE_WARP_PEAK - 0.72f);
            return p * p;
        }
        float q = (t - PHASE_WARP_PEAK) / (0.96f - PHASE_WARP_PEAK);
        return (1f - q) * (1f - q);
    }

    /** 发射井余热辉光强度（点火骤升，升空期保持灼热，后段缓慢冷却） */
    public static float padHeatAt(float t) {
        if (t <= 0f || t >= 1f) return 0f;
        if (t < 0.16f) return seg(t, 0f, 0.16f);
        if (t < 0.50f) return 1f;
        float cool = seg(t, 0.50f, 1f);
        return (1f - cool) * (1f - cool);
    }

    /** 轨道特征配色（LEO 青 / MEO 蔚蓝 / GEO 曜金 / SSO 极光紫） */
    public static Color orbitColor(int orbit) {
        switch (orbit) {
            case SatelliteConsole.ORBIT_MEO: return COL_MEO;
            case SatelliteConsole.ORBIT_GEO: return COL_GEO;
            case SatelliteConsole.ORBIT_SSO: return COL_SSO;
            default: return COL_CYAN;
        }
    }

    /** 卫星种类特征配色（信号星电光青 / LOIC 离子炮赤橙） */
    public static Color payloadAccent(int satType) {
        return satType == SatelliteLauncher.TYPE_ION ? COL_ION : COL_CYAN;
    }

    // =========================================================================
    // 2) 发射中枢常态 / 生产 / 就绪 井内动态绘制
    // =========================================================================

    /**
     * 在 {@code baseRegion} 之上绘制发射中枢实时井内状态：
     * - 左右电容充能指示辉光
     * - 生产中：井内全息组装扫描光束 + 逐步成型的卫星轮廓 + 冷却白雾
     * - 已就绪：稳固锁在发射井中的成品卫星（信号星/离子炮各有辨识涂装）+ 脉冲就绪信标
     * - 四臂可动发射架机械爪（随发射动画外退/复位）
     */
    public static void drawSiloState(float x, float y,
                                     boolean powered, boolean enabled,
                                     boolean produced, float prodFrac,
                                     float batteryFrac, int shownType,
                                     float launchAnimTicks) {
        boolean launching = launchAnimTicks >= 0f;
        float t = launching ? norm(launchAnimTicks) : 0f;
        float retract = launching ? clampRetractAt(t) : 0f;
        Color accent = payloadAccent(shownType);

        // —— 1. 左右电容充能发光条（反映 10000 缓冲电量）——
        if (batteryFrac > 0.02f) {
            float pulse = batteryFrac >= 0.999f ? (0.72f + 0.28f * Mathf.absin(Time.time, 8f, 1f)) : 0.65f;
            Draw.blend(Blending.additive);
            for (int side = -1; side <= 1; side += 2) {
                float cx = x + side * 10.2f;
                for (int i = 0; i < 3; i++) {
                    float threshold = (i + 1) / 3f;
                    float lit = Mathf.clamp((batteryFrac - i / 3f) * 3f);
                    if (lit <= 0.01f) continue;
                    float cy = y + (i - 1) * 2.5f;
                    Draw.color(batteryFrac >= threshold ? Pal.accent : COL_COPPER, 0.38f * lit * pulse);
                    Fill.rect(cx, cy, 2.2f, 1.4f);
                }
            }
            Draw.blend(Blending.normal);
            Draw.color();
        }

        // —— 2. 井内载荷（非发射期）——
        if (!launching) {
            if (produced) {
                // 就绪成品卫星稳坐发射井中
                drawSeatedSatellite(x, y, shownType, 1f, 0f);
                // 就绪信标光环（温和脉冲，一目了然可发射）
                float bp = Mathf.absin(Time.time, 14f, 1f);
                Draw.blend(Blending.additive);
                Draw.color(accent, 0.22f + 0.25f * bp);
                Lines.stroke(0.8f);
                Lines.circle(x, y, 4.4f + bp * 0.6f);
                Draw.color(COL_OK, 0.45f + 0.45f * bp);
                for (int a = 0; a < 4; a++) {
                    float ang = 45f + a * 90f;
                    Fill.circle(x + Angles.trnsx(ang, 6.3f), y + Angles.trnsy(ang, 6.3f), 0.7f);
                }
                Draw.blend(Blending.normal);
                Draw.reset();
            } else if (prodFrac > 0.001f) {
                // 生产中：逐步浮现卫星实体 + 旋转全息组装激光 + 扫描光栅
                drawSeatedSatellite(x, y, shownType, 0.25f + 0.75f * prodFrac, 1f - prodFrac);
                if (powered && enabled) {
                    Draw.blend(Blending.additive);
                    // 井内旋转组装激光束（来自 4 处机械爪基座）
                    float scanAng = Time.time * 2.6f;
                    float tx = x + Angles.trnsx(scanAng, 2.6f * (1f - 0.4f * prodFrac));
                    float ty = y + Angles.trnsy(scanAng, 2.6f * (1f - 0.4f * prodFrac));
                    for (int a = 0; a < 4; a++) {
                        float ang = 45f + a * 90f;
                        float sx = x + Angles.trnsx(ang, 5.4f);
                        float sy = y + Angles.trnsy(ang, 5.4f);
                        Draw.color(accent, 0.35f);
                        Lines.stroke(0.9f);
                        Lines.line(sx, sy, tx, ty);
                    }
                    Draw.color(Color.white, 0.7f);
                    Fill.circle(tx, ty, 1.0f + Mathf.absin(Time.time, 3f, 0.45f));
                    // 圆形进度弧（贴合井沿）
                    Draw.color(accent, 0.55f);
                    Lines.stroke(0.9f);
                    drawArc(x, y, 5.2f, 90f, -360f * prodFrac, 28);
                    Draw.blend(Blending.normal);
                    Draw.reset();
                }
            } else if (powered && enabled) {
                // 待机微弱井心指示
                float idle = Mathf.absin(Time.time, 26f, 1f);
                Draw.blend(Blending.additive);
                Draw.color(COL_CYAN, 0.12f + 0.10f * idle);
                Lines.stroke(0.6f);
                Lines.circle(x, y, 1.3f + idle * 0.4f);
                Draw.blend(Blending.normal);
                Draw.reset();
            }
        }

        // —— 3. 四臂可动发射架机械爪（与 base 贴图上的四角基座精确对齐）——
        drawGantryClamps(x, y, retract, launching && t < 0.22f ? (1f - t / 0.22f) : 0f, accent);
    }

    /** 绘制稳坐于发射井内的折叠态卫星（信号星 / LOIC 离子炮视觉差异化） */
    private static void drawSeatedSatellite(float x, float y, int satType, float alpha, float holoMix) {
        boolean isIon = satType == SatelliteLauncher.TYPE_ION;
        // 折叠太阳翼舱
        Draw.color(isIon ? COL_HULL_DARK : COL_SOLAR, alpha);
        Fill.rect(x - 3.1f, y, 2.1f, 3.2f);
        Fill.rect(x + 3.1f, y, 2.1f, 3.2f);
        Draw.color(isIon ? COL_ION_GOLD : COL_SOLAR_HI, alpha * 0.85f);
        Fill.rect(x - 3.1f, y + 0.8f, 1.5f, 0.55f);
        Fill.rect(x - 3.1f, y - 0.8f, 1.5f, 0.55f);
        Fill.rect(x + 3.1f, y + 0.8f, 1.5f, 0.55f);
        Fill.rect(x + 3.1f, y - 0.8f, 1.5f, 0.55f);

        // 中央星体与整流罩
        Draw.color(COL_HULL_DARK, alpha);
        Fill.circle(x, y, 2.65f);
        Draw.color(isIon ? COL_HULL_MID : COL_HULL_LIT, alpha);
        Fill.circle(x, y, 2.2f);
        Draw.color(isIon ? COL_ION : COL_COPPER, alpha);
        Lines.stroke(0.55f);
        Lines.circle(x, y, 1.5f);

        // 顶部核心传感器 / 离子炮发射口
        Color core = isIon ? COL_ION : COL_CYAN;
        Draw.color(core, alpha);
        Fill.circle(x, y, 1.1f);
        Draw.color(isIon ? COL_ION_GOLD : COL_CYAN_HOT, alpha);
        Fill.circle(x - 0.2f, y + 0.2f, 0.5f);

        // 制造期叠加一层全息青框线
        if (holoMix > 0.05f) {
            Draw.blend(Blending.additive);
            Draw.color(core, holoMix * 0.45f);
            Lines.stroke(0.7f);
            Lines.circle(x, y, 2.9f);
            Draw.blend(Blending.normal);
        }
        Draw.reset();
    }

    /** 绘制发射井四臂机械锁紧爪（retract: 0=抱紧载荷, 1=完全退避到井沿） */
    private static void drawGantryClamps(float x, float y, float retract, float lockGlow, Color accent) {
        float outerR = 5.4f;
        float innerR = Mathf.lerp(2.45f, 4.95f, retract);
        for (int i = 0; i < 4; i++) {
            float ang = 45f + i * 90f;
            float ox = x + Angles.trnsx(ang, outerR);
            float oy = y + Angles.trnsy(ang, outerR);
            float ix = x + Angles.trnsx(ang, innerR);
            float iy = y + Angles.trnsy(ang, innerR);

            // 外层暗边
            Draw.color(COL_HULL_DARK);
            Lines.stroke(1.55f);
            Lines.line(ox, oy, ix, iy);
            // 亮面金属臂
            Draw.color(i == 1 ? COL_HULL_LIT : COL_HULL_MID);
            Lines.stroke(0.85f);
            Lines.line(ox, oy, ix, iy);
            // 金色锁销端头
            Draw.color(Pal.accent);
            Fill.circle(ix, iy, 0.55f);

            // 退避松锁瞬间的释放火花
            if (lockGlow > 0.05f) {
                Draw.blend(Blending.additive);
                Draw.color(accent, lockGlow * 0.75f);
                Fill.circle(ix, iy, 0.8f + lockGlow * 1.1f);
                Draw.blend(Blending.normal);
            }
        }
        Lines.stroke(1f);
        Draw.reset();
    }

    // =========================================================================
    // 3) 五阶段电影级卫星发射特效绘制
    // =========================================================================

    /**
     * 在发射中枢上绘制完整五阶段发射特效。
     * @param x 发射中枢世界 X
     * @param y 发射中枢世界 Y
     * @param animTicks 已播时长（0..DURATION_TICKS）
     * @param satType 卫星种类（{@code TYPE_SIGNAL} / {@code TYPE_ION}）
     * @param orbit 目标轨道（{@code ORBIT_LEO..ORBIT_SSO}）
     */
    public static void drawLaunchSequence(float x, float y, float animTicks, int satType, int orbit) {
        float t = norm(animTicks);
        if (t >= 1f) return;

        float prevZ = Draw.z();
        Color satCol = payloadAccent(satType);
        Color orbCol = orbitColor(orbit);
        float alt = vehicleAltitude(t);
        float heat = padHeatAt(t);

        // ---------------------------------------------------------------------
        // A. 发射井底余热 & 电容蓄能电弧 & 地面导流槽喷焰（Layer.blockOver + 1）
        // ---------------------------------------------------------------------
        Draw.z(Layer.blockOver + 1f);

        // A1. 井口灼热熔岩/等离子余晖（全程随热曲线起伏）
        if (heat > 0.01f) {
            Draw.blend(Blending.additive);
            TMP.set(COL_PLUME_DEEP).lerp(Pal.lightOrange, Mathf.clamp(heat * 1.2f));
            Draw.color(TMP, 0.65f * heat);
            Fill.circle(x, y, 4.8f + 1.4f * heat);
            Draw.color(COL_PLUME_CORE, 0.8f * heat * heat);
            Fill.circle(x, y, 2.5f + 1.2f * heat);
            Draw.blend(Blending.normal);
            // 点火期地面动态照明（原版光照层）
            Drawf.light(x, y, 36f + 64f * heat, TMP, 0.75f * heat);
        }

        // A2. 阶段 1（0.00..0.16）：四角电容向发射井跃动高压电弧 + 冷冻液水平泄压白雾
        if (t < 0.22f) {
            float p1 = seg(t, 0f, 0.16f);
            float fade1 = 1f - seg(t, 0.13f, 0.22f);
            Draw.blend(Blending.additive);
            for (int c = 0; c < 4; c++) {
                float ang = 45f + c * 90f;
                float sx = x + Angles.trnsx(ang, 9.2f);
                float sy = y + Angles.trnsy(ang, 9.2f);
                drawArcLightning(sx, sy, x, y, satCol, 0.85f * fade1, c * 17 + (int) (animTicks * 0.7f));
            }
            // 蓄能收缩环（从井沿向中心聚能）
            if (p1 < 1f) {
                Draw.color(satCol, 0.75f * p1);
                Lines.stroke(0.7f + 1.4f * p1);
                Lines.circle(x, y, Mathf.lerp(15f, 3.5f, Interp.pow2Out.apply(p1)));
            }
            Draw.blend(Blending.normal);

            // 4 向冷冻液泄压冷雾（先于点火喷出，航天发射经典视觉！）
            float ventP = seg(t, 0.01f, 0.20f);
            float ventA = (ventP < 0.25f ? ventP / 0.25f : 1f - (ventP - 0.25f) / 0.75f);
            for (int d = 0; d < 4; d++) {
                float ang = d * 90f;
                for (int k = 0; k < 3; k++) {
                    float dist = 7.5f + ventP * (13f + k * 5f);
                    float sway = Mathf.sin(animTicks * 0.25f + d * 2f + k) * 1.6f;
                    float vx = x + Angles.trnsx(ang, dist) + Angles.trnsx(ang + 90f, sway);
                    float vy = y + Angles.trnsy(ang, dist) + Angles.trnsy(ang + 90f, sway);
                    Draw.color(COL_CRYO_MIST, 0.36f * ventA * (1f - k * 0.22f));
                    Fill.circle(vx, vy, 1.8f + ventP * (3.2f + k));
                }
            }
        }

        // A3. 阶段 2（0.12..0.54）：四向导流槽烈焰横喷（正北/正南/正东/正西）
        if (t > 0.12f && t < 0.56f) {
            float jIn = seg(t, 0.12f, 0.18f);
            float jOut = 1f - seg(t, 0.36f, 0.56f);
            float jet = jIn * jOut;
            Draw.blend(Blending.additive);
            for (int d = 0; d < 4; d++) {
                float ang = d * 90f;
                float flicker = 0.85f + 0.15f * Mathf.sin(animTicks * 0.9f + d * 1.7f);
                float len = (11f + 16f * jet) * flicker;
                float bx = x + Angles.trnsx(ang, 6.4f);
                float by = y + Angles.trnsy(ang, 6.4f);
                Draw.color(COL_PLUME_DEEP, 0.65f * jet);
                Drawf.tri(bx, by, 4.4f * jet, len, ang);
                Draw.color(COL_PLUME_CORE, 0.80f * jet);
                Drawf.tri(bx, by, 2.0f * jet, len * 0.62f, ang);
            }
            Draw.blend(Blending.normal);
        }

        // ---------------------------------------------------------------------
        // B. 地面翻涌发射云 & 点火冲击环 & 残余蒸汽（Layer.effect）
        // ---------------------------------------------------------------------
        Draw.z(Layer.effect);

        // B1. 点火瞬间白闪 + 双层高速地面冲击波（0.12..0.44）
        if (t > 0.12f && t < 0.44f) {
            float sp = seg(t, 0.12f, 0.44f);
            float spOut = 1f - sp;
            Draw.blend(Blending.additive);
            // 点火白炽闪光
            if (sp < 0.35f) {
                float fl = 1f - sp / 0.35f;
                Draw.color(Color.white, 0.90f * fl * fl);
                Fill.circle(x, y, 5f + (1f - fl) * 20f);
                // 水平 4 向星芒镜头耀斑
                Draw.color(COL_PLUME_CORE, 0.65f * fl);
                Drawf.tri(x, y, 3.2f * fl, 34f * fl, 0f);
                Drawf.tri(x, y, 3.2f * fl, 34f * fl, 180f);
                Drawf.tri(x, y, 2.4f * fl, 24f * fl, 90f);
                Drawf.tri(x, y, 2.4f * fl, 24f * fl, 270f);
            }
            // 主冲击波环（橙金）
            Draw.color(Pal.lightOrange, 0.85f * spOut);
            Lines.stroke(0.8f + 3.4f * spOut);
            Lines.circle(x, y, 7f + Interp.pow3Out.apply(sp) * 58f);
            // 次级轨道特征色电磁波纹（慢一拍、更宽）
            Draw.color(orbCol, 0.65f * spOut);
            Lines.stroke(0.6f + 1.8f * spOut);
            Lines.circle(x, y, 10f + Interp.pow2Out.apply(sp) * 76f);
            Draw.blend(Blending.normal);
        }

        // B2. 翻涌体积感发射烟云（18 团确定性种子烟球，底光暖橙→渐冷为灰白）
        if (t > 0.13f && t < 0.86f) {
            float sm = seg(t, 0.13f, 0.86f);
            for (int i = 0; i < 18; i++) {
                float ang = i * 20f + Mathf.sin(i * 3.1f) * 8f;
                float phase = (i % 3) * 0.06f;
                float lp = seg(sm, phase, 1f);
                if (lp <= 0f) continue;
                float dist = 5f + Interp.pow2Out.apply(lp) * (20f + (i % 4) * 8.5f);
                float sx = x + Angles.trnsx(ang, dist);
                float sy = y + Angles.trnsy(ang, dist) * 0.82f + lp * 6f;
                float rad = (2.4f + (i % 3) * 1.2f) + Interp.pow2Out.apply(lp) * 7.8f;
                float alpha = (lp < 0.15f ? lp / 0.15f : 1f - (lp - 0.15f) / 0.85f);
                // 近中心早期被尾焰照亮呈暖橙，外扩冷却成冷灰
                float warm = Mathf.clamp((1f - lp * 1.45f) * heat);
                TMP.set(COL_SMOKE_COOL).lerp(COL_SMOKE_WARM, warm);
                Draw.color(TMP, 0.42f * alpha);
                Fill.circle(sx, sy, rad);
            }
        }

        // B3. 阶段 5 冷却残余蒸汽（0.65..1.00，从 4 个导流槽缓缓飘起）
        if (t > 0.65f) {
            float cp = seg(t, 0.65f, 1f);
            float ca = (cp < 0.2f ? cp / 0.2f : 1f - (cp - 0.2f) / 0.8f);
            for (int d = 0; d < 8; d++) {
                float baseAng = d * 45f;
                float sx = x + Angles.trnsx(baseAng, 6.2f) + Mathf.sin(animTicks * 0.08f + d) * 2.4f;
                float sy = y + Angles.trnsy(baseAng, 6.2f) + cp * (12f + (d % 3) * 4f);
                Draw.color(Color.white, 0.22f * ca);
                Fill.circle(sx, sy, 1.5f + cp * 3.8f);
            }
        }

        // ---------------------------------------------------------------------
        // C. 高空发射尾焰、马赫钻石、Max-Q 音爆环、助推器分离、载具升空与跃迁星芒
        //    画在 flyingUnit 之上，保证俯视时火箭压过一切地面与空中单位！
        // ---------------------------------------------------------------------
        Draw.z(Layer.flyingUnit + 5f);

        float vy = y + alt;
        float scale = vehicleScale(t);
        // 起飞初段带轻微发动机制动微振，冲出大气层后变得如箭般笔直
        float jitterAmp = (t > 0.13f && t < 0.40f) ? (1f - seg(t, 0.13f, 0.40f)) * 0.75f : 0f;
        float vx = x + Mathf.sin(animTicks * 2.7f) * jitterAmp;

        // C1. 垂直主光柱 & 马赫钻石尾焰（0.13..0.88）
        if (t > 0.13f && t < PHASE_VEHICLE_END) {
            float pAsc = seg(t, 0.13f, PHASE_VEHICLE_END);
            float stage2 = stage2BlendAt(t);
            float fadeOut = 1f - seg(t, 0.74f, PHASE_VEHICLE_END);

            // 尾焰底端：前半段扎根发射井，后半段随箭体离开井口拉出一条炽烈流光尾迹
            float tailBaseY = y + Math.max(0f, alt - Mathf.lerp(120f, 195f, stage2));
            float nozzleY = vy - 4.2f * scale;
            float plumeLen = Math.max(4f, nozzleY - tailBaseY);
            float halfW = Mathf.lerp(5.8f, 2.4f, pAsc) * (1f + 0.08f * Mathf.sin(animTicks * 1.4f));

            // 配色从一级火箭烈焰平滑过渡到二级轨道等离子
            Color outerCol = TMP.set(COL_PLUME_DEEP).lerp(satCol, stage2);
            Draw.blend(Blending.additive);

            // 1) 宽外层热辉光锥
            Draw.color(outerCol, 0.26f * fadeOut);
            Fill.quad(vx - halfW * 1.45f, tailBaseY, vx + halfW * 1.45f, tailBaseY,
                    vx + halfW * 0.72f, nozzleY, vx - halfW * 0.72f, nozzleY);

            // 2) 中层高能主焰柱
            Draw.color(stage2 > 0.5f ? satCol : Pal.lightOrange, 0.70f * fadeOut);
            Fill.quad(vx - halfW * 0.55f, tailBaseY, vx + halfW * 0.55f, tailBaseY,
                    vx + halfW * 0.36f, nozzleY, vx - halfW * 0.36f, nozzleY);

            // 3) 炽白核心射流
            Draw.color(stage2 > 0.5f ? COL_CYAN_HOT : COL_PLUME_CORE, 0.85f * fadeOut);
            Fill.quad(vx - halfW * 0.18f, tailBaseY + plumeLen * 0.15f, vx + halfW * 0.18f, tailBaseY + plumeLen * 0.15f,
                    vx + halfW * 0.16f, nozzleY, vx - halfW * 0.16f, nozzleY);

            // 4) 马赫钻石（Shock Diamonds）——紧贴喷口下方的 5 颗脉动菱形激波节
            int diamonds = 5;
            for (int d = 0; d < diamonds; d++) {
                float frac = (d + 0.5f) / diamonds;
                float dy = nozzleY - frac * Math.min(plumeLen * 0.72f, 44f * scale);
                if (dy < y) continue;
                float pulse = 0.82f + 0.18f * Mathf.sin(animTicks * 1.8f - d * 1.1f);
                float dw = (2.3f - d * 0.32f) * scale * pulse;
                float dh = (4.2f - d * 0.45f) * scale * pulse;
                Draw.color(stage2 > 0.5f ? COL_CYAN_HOT : Color.white, (0.85f - d * 0.14f) * fadeOut);
                Drawf.tri(vx, dy, dw, dh, 90f);
                Drawf.tri(vx, dy, dw, dh, 270f);
            }

            // 5) 26 颗确定性螺旋上升炽热火星
            for (int i = 0; i < 26; i++) {
                float pt = (pAsc * 2.4f + i * 0.193f) % 1f;
                float py = Mathf.lerp(Math.max(y, tailBaseY), nozzleY, pt);
                float swirl = (1.6f + (1f - pt) * 6.5f) * (1f - 0.4f * stage2);
                float px = vx + Mathf.sin((pt * 8.5f + i * 1.73f) * Mathf.pi) * swirl;
                float pr = (0.55f + (1f - pt) * 1.8f) * fadeOut;
                float pa = (pt < 0.12f ? pt / 0.12f : 1f) * (1f - pt) * fadeOut;
                Color sparkCol = (i % 4 == 0) ? Color.white : (stage2 > 0.45f ? satCol : (i % 2 == 0 ? Pal.ammo : COL_PLUME_DEEP));
                Draw.color(sparkCol, pa * 0.88f);
                Fill.circle(px, py, pr);
            }

            // 尾焰喷口强照明
            Draw.blend(Blending.normal);
            Drawf.light(vx, nozzleY, 55f * scale * fadeOut, outerCol, 0.75f * fadeOut);
        }

        // C2. 阶段 3（0.42..0.60）：Max-Q 跨音速音爆云锥 & 椭圆透视激波环
        if (t > PHASE_MAXQ_START && t < 0.62f) {
            float mq = seg(t, PHASE_MAXQ_START, 0.62f);
            float mqOut = 1f - mq;
            float ringY = y + vehicleAltitude(PHASE_MAXQ_START) + mq * 22f;
            float rx = 7f + Interp.pow3Out.apply(mq) * 34f;
            float ry = rx * 0.34f; // 俯视透视压扁，呈现立体音爆激波盘！
            Draw.blend(Blending.additive);
            Draw.color(COL_CYAN_HOT, 0.85f * mqOut);
            Lines.stroke(0.7f + 2.2f * mqOut);
            drawEllipse(x, ringY, rx, ry, 28);
            Draw.color(satCol, 0.55f * mqOut);
            Lines.stroke(0.6f + 1.2f * mqOut);
            drawEllipse(x, ringY - 3f, rx * 1.28f, ry * 1.28f, 28);
            // 箭首白雾圆锥闪现
            if (mq < 0.45f) {
                float cf = 1f - mq / 0.45f;
                Draw.color(Color.white, 0.55f * cf);
                Drawf.tri(vx, vy + 3f * scale, 16f * scale * (1f - cf * 0.4f), 14f * scale, 270f);
            }
            Draw.blend(Blending.normal);
        }

        // C3. 阶段 3（0.44..0.76）：左右双侧挂助推器对称分离翻滚坠落
        float sep = boosterSepAt(t);
        if (sep > 0.001f && sep < 0.999f) {
            float sepY0 = y + vehicleAltitude(PHASE_BOOSTER_SEP_START);
            float fade = 1f - seg(sep, 0.60f, 1f);
            for (int side = -1; side <= 1; side += 2) {
                float bx = x + side * (4.2f + Interp.pow2Out.apply(sep) * 26f);
                // 惯性先小幅上冲，随后受重力下坠
                float by = sepY0 + sep * 34f - sep * sep * 52f;
                float rot = side * (-14f - sep * 135f);
                // 助推器熄火残烟轨迹
                for (int k = 1; k <= 4; k++) {
                    float kp = Math.max(0f, sep - k * 0.045f);
                    float tx = x + side * (4.2f + Interp.pow2Out.apply(kp) * 26f);
                    float ty = sepY0 + kp * 34f - kp * kp * 52f;
                    Draw.color(COL_SMOKE_COOL, 0.30f * fade * (1f - k * 0.18f));
                    Fill.circle(tx, ty, 1.2f + k * 0.65f);
                }
                // 助推器箭体
                Draw.color(COL_HULL_LIT, fade);
                Fill.rect(bx, by, 1.8f, 5.2f, rot);
                Draw.color(COL_COPPER, fade);
                Fill.rect(bx, by, 1.8f, 1.4f, rot);
                // 刚分离时的反推分离小火苗
                if (sep < 0.35f) {
                    float pf = 1f - sep / 0.35f;
                    Draw.blend(Blending.additive);
                    Draw.color(Pal.lightOrange, 0.85f * pf);
                    Fill.circle(bx - side * 1.0f, by + 1.4f, 1.5f * pf);
                    Draw.blend(Blending.normal);
                }
            }
        }

        // C4. 上升卫星运载器本体（0.02..0.88）
        if (t > 0.02f && t < PHASE_VEHICLE_END) {
            float alpha = (t < 0.06f ? seg(t, 0.02f, 0.06f) : 1f) * (1f - seg(t, 0.78f, PHASE_VEHICLE_END));
            boolean boostersAttached = t < PHASE_BOOSTER_SEP_START;
            float wingDeploy = wingDeployAt(t);
            drawLaunchVehicle(vx, vy, scale, alpha, satType, boostersAttached, wingDeploy);
        }

        // C5. 阶段 4（0.72..0.96）：高空入轨跃迁 4 角星芒 & 轨道特征锁轨环！
        float warp = warpFlashAt(t);
        if (warp > 0.005f) {
            float wy = y + vehicleAltitude(PHASE_WARP_PEAK);
            float wp = seg(t, 0.72f, 0.96f);
            Draw.blend(Blending.additive);
            // 核心过曝白光
            Draw.color(Color.white, 0.95f * warp);
            Fill.circle(x, wy, 3.2f + warp * 8.5f);
            // 4 向高空星芒尖峰（十字耀斑）
            Draw.color(orbCol, 0.90f * warp);
            Drawf.tri(x, wy, 4.2f * warp, 48f * warp, 0f);
            Drawf.tri(x, wy, 4.2f * warp, 48f * warp, 180f);
            Drawf.tri(x, wy, 3.4f * warp, 38f * warp, 90f);
            Drawf.tri(x, wy, 3.4f * warp, 38f * warp, 270f);
            // 45° 细星芒
            Draw.color(Color.white, 0.75f * warp);
            for (int a = 0; a < 4; a++) {
                Drawf.tri(x, wy, 1.8f * warp, 22f * warp, 45f + a * 90f);
            }
            // 双层入轨确认环（轨道特征色：LEO 青 / MEO 蓝 / GEO 金 / SSO 紫）
            float ringFade = 1f - wp;
            Draw.color(orbCol, 0.85f * ringFade);
            Lines.stroke(0.7f + 2.4f * ringFade);
            Lines.circle(x, wy, 5f + Interp.pow3Out.apply(wp) * 44f);
            Draw.color(satCol, 0.65f * ringFade);
            Lines.stroke(0.5f + 1.3f * ringFade);
            drawEllipse(x, wy, 9f + Interp.pow2Out.apply(wp) * 62f, (9f + Interp.pow2Out.apply(wp) * 62f) * 0.36f, 32);
            Draw.blend(Blending.normal);
        }

        Lines.stroke(1f);
        Draw.reset();
        Draw.z(prevZ);
    }

    /** 绘制多段式卫星运载器（带可分离侧挂助推器 + 渐展双太阳翼 + LOIC/信号星差异化整流罩） */
    private static void drawLaunchVehicle(float x, float y, float s, float alpha,
                                          int satType, boolean boostersAttached, float wingDeploy) {
        boolean isIon = satType == SatelliteLauncher.TYPE_ION;
        Color accent = payloadAccent(satType);

        // 1. 两侧太阳翼（随二级点火从机身内平滑展开）
        if (wingDeploy > 0.02f) {
            float span = (2.6f + 6.8f * wingDeploy) * s;
            float wingW = (1.6f + 4.8f * wingDeploy) * s;
            float wingH = 2.6f * s;
            Draw.color(COL_HULL_DARK, alpha);
            Fill.rect(x, y + 0.4f * s, span * 2f + 1.2f * s, 0.7f * s);
            for (int side = -1; side <= 1; side += 2) {
                float wx = x + side * (2.6f * s + wingW * 0.5f);
                Draw.color(isIon ? COL_HULL_DARK : COL_SOLAR, alpha);
                Fill.rect(wx, y + 0.4f * s, wingW, wingH);
                Draw.color(isIon ? COL_ION_GOLD : COL_SOLAR_HI, alpha * 0.9f);
                Fill.rect(wx, y + 0.4f * s, wingW * 0.78f, wingH * 0.32f);
            }
        }

        // 2. 侧挂助推器（分离前紧贴主箭体左右）
        if (boostersAttached) {
            for (int side = -1; side <= 1; side += 2) {
                float bx = x + side * 3.1f * s;
                Draw.color(COL_HULL_MID, alpha);
                Fill.rect(bx, y - 1.2f * s, 1.7f * s, 5.4f * s);
                Draw.color(COL_COPPER, alpha);
                Drawf.tri(bx, y + 1.5f * s, 1.7f * s, 2.2f * s, 90f);
                Draw.color(COL_HULL_DARK, alpha);
                Fill.rect(bx, y - 3.9f * s, 1.9f * s, 0.8f * s);
            }
        }

        // 3. 主运载箭体
        Draw.color(COL_HULL_DARK, alpha);
        Fill.rect(x, y - 0.4f * s, 4.4f * s, 7.6f * s);
        Draw.color(COL_HULL_LIT, alpha);
        Fill.rect(x, y - 0.2f * s, 3.4f * s, 7.0f * s);
        // 铜色级间分离环
        Draw.color(isIon ? COL_ION : COL_COPPER, alpha);
        Fill.rect(x, y - 1.5f * s, 3.8f * s, 1.1f * s);
        // 整流罩尖锥
        Draw.color(COL_HULL_LIT, alpha);
        Drawf.tri(x, y + 3.3f * s, 3.6f * s, 4.6f * s, 90f);
        // 顶部遥测信标 / 离子炮核心光条
        Draw.blend(Blending.additive);
        Draw.color(accent, alpha * 0.9f);
        Fill.rect(x, y + 1.2f * s, 1.6f * s, 2.4f * s);
        Draw.color(Color.white, alpha * 0.8f);
        Fill.circle(x, y + 2.0f * s, 0.75f * s);
        Draw.blend(Blending.normal);
        Draw.reset();
    }

    /**
     * 定时发射前 5 秒井口暖红预热与泄压蒸汽特效（progress ∈ [0, 1]，0=T-5s，1=T-0s）。
     */
    public static void drawSiloPreheat(float x, float y, float progress) {
        if (progress <= 0.001f) return;
        float p = Mathf.clamp(progress);
        float prevZ = Draw.z();
        Draw.z(Layer.blockOver + 0.5f);
        float pulse = 0.65f + 0.35f * Mathf.absin(Time.time, Mathf.lerp(12f, 4f, p), 1f);
        Draw.blend(Blending.additive);
        TMP.set(COL_ION_GOLD).lerp(COL_ION, p * 0.65f);
        Draw.color(TMP, (0.25f + 0.45f * p) * pulse);
        Lines.stroke(0.8f + 0.9f * p);
        Lines.circle(x, y, 5.4f + 1.2f * p);
        Draw.color(COL_PLUME_DEEP, (0.20f + 0.35f * p) * pulse);
        Fill.circle(x, y, 2.2f + 1.4f * p);
        Draw.blend(Blending.normal);

        // 四向导流槽微弱泄压蒸汽
        for (int d = 0; d < 4; d++) {
            float ang = d * 90f;
            float phase = (Time.time * 0.025f + d * 0.25f) % 1f;
            float dist = 6.2f + phase * (5f + 4f * p);
            float vx = x + Angles.trnsx(ang, dist);
            float vy = y + Angles.trnsy(ang, dist) + phase * 3.5f;
            float a = (phase < 0.25f ? phase / 0.25f : 1f - (phase - 0.25f) / 0.75f) * (0.22f + 0.20f * p);
            Draw.color(COL_CRYO_MIST, a);
            Fill.circle(vx, vy, 1.1f + phase * 2.0f);
        }
        Drawf.light(x, y, 24f + 18f * p, TMP, 0.35f + 0.30f * p);
        Lines.stroke(1f);
        Draw.reset();
        Draw.z(prevZ);
    }

    /** 高价值卫星（MEO / GEO / LOIC）被动 ECM 电子诱饵爆闪特效 */
    public static final mindustry.entities.Effect ecmBurstEffect = new mindustry.entities.Effect(42f, 160f, e -> {
        float fin = e.fin();
        float fout = e.fout();
        Draw.z(Layer.flyingUnit + 6f);
        Draw.blend(Blending.additive);
        Draw.color(Color.white, 0.90f * fout * fout);
        Fill.circle(e.x, e.y, 4f + fin * 14f);
        Draw.color(COL_GEO, 0.85f * fout);
        Lines.stroke(0.8f + 2.4f * fout);
        Lines.circle(e.x, e.y, 6f + Interp.pow3Out.apply(fin) * 54f);
        Draw.color(COL_CYAN_HOT, 0.70f * fout);
        Lines.stroke(0.6f + 1.4f * fout);
        Lines.circle(e.x, e.y, 10f + Interp.pow2Out.apply(fin) * 76f);
        // 8 枚放射状诱饵箔条光点
        for (int i = 0; i < 8; i++) {
            float ang = i * 45f + 18f * fin;
            float dist = 8f + Interp.pow2Out.apply(fin) * 44f;
            float dx = e.x + Angles.trnsx(ang, dist);
            float dy = e.y + Angles.trnsy(ang, dist);
            Draw.color(i % 2 == 0 ? Color.white : COL_GEO, 0.88f * fout);
            Fill.circle(dx, dy, 1.2f + 1.4f * fout);
        }
        Draw.blend(Blending.normal);
        Draw.reset();
    });

    /** 在客户端播放高价值卫星 ECM 诱饵爆闪特效与提示音 */
    public static void triggerEcmFx(float x, float y) {
        if (mindustry.Vars.headless) return;
        ecmBurstEffect.at(x, y);
        silicon.util.SiliconSounds.playOrFallback("ecm-decoy", mindustry.gen.Sounds.chargeLancer, x, y, 0.7f, 1.45f);
    }

    // =========================================================================
    // 4) 卫星控制台实时屏幕雷达 & 发射上行脉冲叠加
    // =========================================================================

    /**
     * 在卫星控制台方块贴图上方叠加实时微动画（兼容旧 7 参调用）。
     */
    public static void drawConsoleOverlay(float x, float y,
                                          boolean powered, boolean enabled,
                                          boolean boundReady, boolean boundProducing,
                                          float uplinkPulseTicks) {
        drawConsoleOverlay(x, y, powered, enabled, boundReady, boundProducing, uplinkPulseTicks, false, false);
    }

    /**
     * 在卫星控制台方块贴图上方叠加实时微动画（不影响无供电时的静态像素美感）：
     * - 屏幕中央实时旋转青色雷达扫描扇面与闪烁星标
     * - 绑定中枢就绪时右下发射键泛起柔和金色呼吸光；定时待发/最后 5 秒预热时切换琥珀/赤红脉冲
     * - 发射瞬间从顶部发射天线向外扩散青色轨道上行波纹
     */
    public static void drawConsoleOverlay(float x, float y,
                                          boolean powered, boolean enabled,
                                          boolean boundReady, boolean boundProducing,
                                          float uplinkPulseTicks,
                                          boolean scheduled, boolean preheating) {
        float prevZ = Draw.z();
        // 屏幕中心与发射键中心（与 96×96 贴图像素严格对齐：1 tile = 8 world px = 32 sprite px → 1 sprite px = 0.25 world px）
        // 贴图中心 (48,48) → 世界 (x, y)；注意贴图 Y 向下、世界 Y 向上！
        // 屏幕中心在贴图 (48, 35) → 世界 (x, y + (48 - 35) * 0.25 = y + 3.25)
        float scrX = x;
        float scrY = y + 3.25f;
        // 顶部上行发射口在贴图 (48, 7) → 世界 (x, y + 10.25)
        float antX = x;
        float antY = y + 10.25f;
        // 发射键中心在贴图 (66, 69) → 世界 (x + 4.5, y - 5.25)
        float btnX = x + 4.5f;
        float btnY = y - 5.25f;

        if (powered && enabled) {
            Draw.z(Layer.blockOver);
            Draw.blend(Blending.additive);

            // 1. 旋转雷达扫描线（限制在屏幕小雷达半径 3.3px 内）
            float sweepAng = -(Time.time * 2.1f) % 360f;
            float rx = scrX + Angles.trnsx(sweepAng, 3.3f);
            float ry = scrY + Angles.trnsy(sweepAng, 3.3f);
            Draw.color(scheduled ? (preheating ? COL_ION : COL_GEO) : COL_CYAN, 0.52f);
            Lines.stroke(0.65f);
            Lines.line(scrX, scrY, rx, ry);
            // 轻微扫描余晖线
            for (int k = 1; k <= 3; k++) {
                float tailAng = sweepAng + k * 9f;
                Draw.color(scheduled ? (preheating ? COL_ION : COL_GEO) : COL_CYAN, 0.28f - k * 0.07f);
                Lines.line(scrX, scrY, scrX + Angles.trnsx(tailAng, 3.1f), scrY + Angles.trnsy(tailAng, 3.1f));
            }

            // 2. 中心核心 & 顶部发射口呼吸微光
            float pulse = Mathf.absin(Time.time, preheating ? 5f : 16f, 1f);
            Draw.color(preheating ? COL_ION_GOLD : COL_CYAN_HOT, 0.35f + 0.35f * pulse);
            Fill.circle(scrX, scrY, 0.9f + 0.25f * pulse);
            Draw.color(scheduled ? (preheating ? COL_ION : COL_GEO) : COL_CYAN, 0.32f + 0.30f * pulse);
            Fill.rect(antX, antY, 2.8f, 0.9f);

            // 3. 绑定发射中枢已就绪 / 定时排程中 / 生产中 → 发射键状态光
            if (scheduled) {
                float sp = Mathf.absin(Time.time, preheating ? 4.5f : 10f, 1f);
                Draw.color(preheating ? COL_ION : COL_GEO, 0.35f + 0.45f * sp);
                Fill.rect(btnX, btnY, 5.4f, 2.2f);
                Draw.color(preheating ? COL_ION : COL_GEO, 0.70f + 0.30f * sp);
                Fill.circle(x - 0.1f, y - 6.1f, 0.75f);
            } else if (boundReady) {
                float rp = Mathf.absin(Time.time, 10f, 1f);
                Draw.color(COL_GEO, 0.26f + 0.34f * rp);
                Fill.rect(btnX, btnY, 5.4f, 2.2f);
                Draw.color(COL_OK, 0.65f + 0.35f * rp);
                Fill.circle(x - 0.1f, y - 6.1f, 0.65f);
            } else if (boundProducing) {
                float pp = Mathf.absin(Time.time, 14f, 1f);
                Draw.color(COL_CYAN, 0.22f + 0.28f * pp);
                Fill.rect(btnX, btnY, 5.4f, 2.2f);
            }

            Draw.blend(Blending.normal);
            // 温和的控制台屏幕环境照亮
            Drawf.light(scrX, scrY, 22f, scheduled ? (preheating ? COL_ION : COL_GEO) : COL_CYAN, 0.38f);
        }

        // 4. 发射瞬间：顶部发射口向外辐射三道青色轨道指令上行波纹
        if (uplinkPulseTicks >= 0f && uplinkPulseTicks < UPLINK_PULSE_TICKS) {
            float p = uplinkPulseTicks / UPLINK_PULSE_TICKS;
            Draw.z(Layer.effect);
            Draw.blend(Blending.additive);
            for (int w = 0; w < 3; w++) {
                float wp = seg(p, w * 0.14f, 1f - (2 - w) * 0.10f);
                if (wp <= 0f || wp >= 1f) continue;
                float fade = 1f - wp;
                Draw.color(w == 0 ? COL_CYAN_HOT : COL_CYAN, 0.85f * fade);
                Lines.stroke(0.6f + 1.5f * fade);
                Lines.circle(antX, antY, 2f + Interp.pow2Out.apply(wp) * 34f);
            }
            // 上行发射光束冲向天际（短暂青色细激光）
            if (p < 0.45f) {
                float bf = 1f - p / 0.45f;
                Draw.color(COL_CYAN, 0.70f * bf);
                Fill.quad(antX - 1.2f * bf, antY, antX + 1.2f * bf, antY,
                        antX + 0.3f * bf, antY + 95f, antX - 0.3f * bf, antY + 95f);
            }
            Draw.blend(Blending.normal);
        }

        Lines.stroke(1f);
        Draw.reset();
        Draw.z(prevZ);
    }

    // =========================================================================
    // 5) 轻量几何工具（零分配）
    // =========================================================================

    /** 绘制确定性折线电弧（seed 驱动折点偏移，避免全局随机数污染） */
    private static void drawArcLightning(float x1, float y1, float x2, float y2, Color color, float alpha, int seed) {
        final int segs = 4;
        float dx = x2 - x1, dy = y2 - y1;
        float len = Mathf.len(dx, dy);
        if (len < 0.01f) return;
        float nx = -dy / len, ny = dx / len;

        float px = x1, py = y1;
        Draw.color(color, alpha * 0.55f);
        Lines.stroke(1.4f);
        for (int i = 1; i <= segs; i++) {
            float f = i / (float) segs;
            float off = (i == segs) ? 0f : Mathf.sin(seed * 2.17f + i * 3.91f) * 2.1f;
            float qx = x1 + dx * f + nx * off;
            float qy = y1 + dy * f + ny * off;
            Lines.line(px, py, qx, qy);
            px = qx;
            py = qy;
        }
        px = x1;
        py = y1;
        Draw.color(Color.white, alpha * 0.85f);
        Lines.stroke(0.6f);
        for (int i = 1; i <= segs; i++) {
            float f = i / (float) segs;
            float off = (i == segs) ? 0f : Mathf.sin(seed * 2.17f + i * 3.91f) * 2.1f;
            float qx = x1 + dx * f + nx * off;
            float qy = y1 + dy * f + ny * off;
            Lines.line(px, py, qx, qy);
            px = qx;
            py = qy;
        }
    }

    /** 绘制圆弧（度制，startDeg 起沿 sweepDeg 绘制） */
    private static void drawArc(float cx, float cy, float radius, float startDeg, float sweepDeg, int steps) {
        if (steps <= 0 || Math.abs(sweepDeg) < 0.1f) return;
        float px = cx + Angles.trnsx(startDeg, radius);
        float py = cy + Angles.trnsy(startDeg, radius);
        for (int i = 1; i <= steps; i++) {
            float ang = startDeg + sweepDeg * (i / (float) steps);
            float qx = cx + Angles.trnsx(ang, radius);
            float qy = cy + Angles.trnsy(ang, radius);
            Lines.line(px, py, qx, qy);
            px = qx;
            py = qy;
        }
    }

    /** 绘制俯视透视椭圆环 */
    private static void drawEllipse(float cx, float cy, float rx, float ry, int steps) {
        float px = cx + rx;
        float py = cy;
        for (int i = 1; i <= steps; i++) {
            float rad = Mathf.PI2 * i / steps;
            float qx = cx + Mathf.cos(rad) * rx;
            float qy = cy + Mathf.sin(rad) * ry;
            Lines.line(px, py, qx, qy);
            px = qx;
            py = qy;
        }
    }
}
