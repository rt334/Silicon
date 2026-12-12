import java.awt.image.BufferedImage;
import java.io.File;
import java.util.HashSet;
import java.util.Set;
import javax.imageio.ImageIO;

/**
 * 卫星控制台 / 发射中枢贴图资产与五阶段发射特效运动学单元测试（独立可编译，不参与模组构建）。
 *
 * 用法：javac --release 17 -encoding UTF-8 tests/SatelliteLaunchVfxTest.java && java -cp tests SatelliteLaunchVfxTest
 */
public class SatelliteLaunchVfxTest {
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

    // 与 SatelliteLaunchVfx 严格对齐的纯数学曲线镜像
    static final float DURATION_TICKS = 210f;
    static final float MAX_ALTITUDE = 380f;
    static final float PHASE_LIFTOFF_START = 0.14f;
    static final float PHASE_BOOSTER_SEP_START = 0.44f;
    static final float PHASE_BOOSTER_SEP_END = 0.76f;
    static final float PHASE_STAGE2_START = 0.56f;
    static final float PHASE_WARP_PEAK = 0.80f;
    static final float PHASE_VEHICLE_END = 0.88f;
    static final float PHASE_CLAMP_RESET_START = 0.76f;

    static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    static float seg(float t, float start, float end) {
        if (end <= start) return t >= end ? 1f : 0f;
        return clamp01((t - start) / (end - start));
    }

    static float clampRetractAt(float t) {
        if (t <= 0f || t >= 1f) return 0f;
        if (t < 0.13f) {
            float p = t / 0.13f;
            return 1f - (1f - p) * (1f - p);
        }
        if (t < PHASE_CLAMP_RESET_START) return 1f;
        float r = seg(t, PHASE_CLAMP_RESET_START, 0.98f);
        return 1f - r * r * (3f - 2f * r);
    }

    static float vehicleAltitude(float t) {
        if (t <= 0f) return 0f;
        if (t < PHASE_LIFTOFF_START) {
            float p = t / PHASE_LIFTOFF_START;
            return 2.5f * p * p;
        }
        float p = seg(t, PHASE_LIFTOFF_START, PHASE_VEHICLE_END);
        float accel = 0.28f * p * p + 0.72f * p * p * p;
        return 2.5f + MAX_ALTITUDE * accel;
    }

    static float wingDeployAt(float t) {
        float p = seg(t, 0.54f, 0.75f);
        return p * p * (3f - 2f * p);
    }

    static float boosterSepAt(float t) {
        return seg(t, PHASE_BOOSTER_SEP_START, PHASE_BOOSTER_SEP_END);
    }

    static float stage2BlendAt(float t) {
        return seg(t, PHASE_STAGE2_START, 0.68f);
    }

    static float warpFlashAt(float t) {
        if (t < 0.72f || t > 0.96f) return 0f;
        if (t <= PHASE_WARP_PEAK) {
            float p = (t - 0.72f) / (PHASE_WARP_PEAK - 0.72f);
            return p * p;
        }
        float q = (t - PHASE_WARP_PEAK) / (0.96f - PHASE_WARP_PEAK);
        return (1f - q) * (1f - q);
    }

    static float padHeatAt(float t) {
        if (t <= 0f || t >= 1f) return 0f;
        if (t < 0.16f) return seg(t, 0f, 0.16f);
        if (t < 0.50f) return 1f;
        float cool = seg(t, 0.50f, 1f);
        return (1f - cool) * (1f - cool);
    }

    static void testKinematics() {
        System.out.println("-- 1. 五阶段发射特效运动学与边界 --");
        check("机械爪起止归零，发射窗口内全开 (1.0)",
                clampRetractAt(0f) == 0f
                        && clampRetractAt(0.50f) == 1f
                        && clampRetractAt(1f) == 0f
                        && clampRetractAt(0.065f) > 0.5f,
                "mid=" + clampRetractAt(0.50f));

        boolean monoAlt = true;
        float prev = -1f;
        for (int i = 0; i <= 210; i++) {
            float alt = vehicleAltitude(i / DURATION_TICKS);
            if (!Float.isFinite(alt) || alt < prev) {
                monoAlt = false;
                break;
            }
            prev = alt;
        }
        check("运载器爬升高度全程单调递增且有限", monoAlt, "");
        check("运载器到达高空上限 (382.5px)",
                Math.abs(vehicleAltitude(PHASE_VEHICLE_END) - (2.5f + MAX_ALTITUDE)) < 1e-3f,
                "alt=" + vehicleAltitude(PHASE_VEHICLE_END));

        check("助推器分离发生在升空后、二级点火前后平滑展开",
                boosterSepAt(0.40f) == 0f
                        && boosterSepAt(0.60f) > 0.4f
                        && boosterSepAt(0.80f) == 1f,
                "sep0.6=" + boosterSepAt(0.60f));

        check("太阳翼在二级点火窗口内从 0 平滑展开至 1",
                wingDeployAt(0.50f) == 0f
                        && wingDeployAt(0.645f) > 0.4f && wingDeployAt(0.645f) < 0.6f
                        && wingDeployAt(0.80f) == 1f,
                "wing=" + wingDeployAt(0.645f));

        check("二级轨道等离子切换区间 [0.56, 0.68]",
                stage2BlendAt(0.55f) == 0f && stage2BlendAt(0.62f) > 0.45f && stage2BlendAt(0.70f) == 1f,
                "");

        check("高空跃迁星芒在 PHASE_WARP_PEAK 处达峰 1.0 且两端归零",
                warpFlashAt(0.50f) == 0f && Math.abs(warpFlashAt(PHASE_WARP_PEAK) - 1f) < 1e-4f && warpFlashAt(0.99f) == 0f,
                "peak=" + warpFlashAt(PHASE_WARP_PEAK));

        check("发射井余热在点火期达峰并在结束时完全冷却",
                padHeatAt(0f) == 0f && padHeatAt(0.30f) == 1f && padHeatAt(0.75f) > 0.1f && padHeatAt(1f) == 0f,
                "cool=" + padHeatAt(0.75f));
    }

    static void testSprites() throws Exception {
        System.out.println("-- 2. 卫星控制台 / 发射中枢 96×96 贴图资产完整性 --");
        String[] paths = {
                "assets/sprites/blocks/satellite-console.png",
                "assets/sprites/blocks/satellite-launcher.png",
                "assets/sprites/blocks/satellite-launcher-base.png"
        };
        for (String p : paths) {
            File f = new File(p);
            check(p + " 存在", f.exists(), "missing file");
            if (!f.exists()) continue;
            BufferedImage img = ImageIO.read(f);
            check(p + " 尺寸为 96×96 (3×3 方块标准)",
                    img != null && img.getWidth() == 96 && img.getHeight() == 96,
                    img == null ? "null" : (img.getWidth() + "x" + img.getHeight()));
            if (img == null) continue;
            boolean chamferTransparent = ((img.getRGB(0, 0) >>> 24) == 0)
                    && ((img.getRGB(95, 0) >>> 24) == 0)
                    && ((img.getRGB(0, 95) >>> 24) == 0)
                    && ((img.getRGB(95, 95) >>> 24) == 0);
            check(p + " 四角 45° 倒角透明（符合原版像素工厂轮廓）", chamferTransparent, "opaque corner");
            Set<Integer> colors = new HashSet<>();
            for (int y = 0; y < 96; y++) {
                for (int x = 0; x < 96; x++) {
                    int px = img.getRGB(x, y);
                    if ((px >>> 24) > 0) colors.add(px);
                }
            }
            check(p + " 具备丰富的像素层次与配色（>= 15 色）", colors.size() >= 15, "colors=" + colors.size());
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== Silicon 卫星贴图与发射特效单元测试 ===");
        testKinematics();
        testSprites();

        System.out.println();
        System.out.println("== 结果: " + pass + "/" + total + " 通过 ==");
        if (pass != total) {
            System.exit(1);
        }
    }
}
