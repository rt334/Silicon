import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

/**
 * 卫星贴图与轨道/轨迹优化单元测试（独立可编译，不参与模组构建）。
 *
 * 用法：javac --release 17 -encoding UTF-8 tests/SatelliteOptimizationTest.java && java -cp tests SatelliteOptimizationTest
 */
public class SatelliteOptimizationTest {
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

    static final int ORBIT_LEO = 0, ORBIT_MEO = 1, ORBIT_GEO = 2, ORBIT_SSO = 3;
    static final float SCAN_DRIFT = 0.0618034f;
    static final float SCAN_MARGIN = 8f;
    static final float PI2 = (float) (Math.PI * 2.0);

    // 镜像 SatelliteManager.scanXAt / scanYAt
    static float scanXAt(int orbit, float u, float w, float inset) {
        if (orbit == ORBIT_SSO) {
            float amp = Math.max(w / 2f - inset, SCAN_MARGIN);
            return w / 2f + amp * (float) Math.sin((1f + SCAN_DRIFT) * u * PI2);
        }
        return (u - (float) Math.floor(u)) * w;
    }

    static float scanYAt(int orbit, float u, float h, float inset) {
        if (orbit == ORBIT_SSO) {
            return (u - (float) Math.floor(u)) * h;
        }
        float amp = Math.max(h / 2f - inset, SCAN_MARGIN);
        return h / 2f + amp * (float) Math.sin((1f + SCAN_DRIFT) * u * PI2);
    }

    // 镜像 OrbitSatelliteController.tangentAngle
    static float tangentAngle(int orbit, float u, float w, float h, float inset) {
        if (orbit == ORBIT_GEO) return 90f;
        float k = PI2 * (1f + SCAN_DRIFT);
        float wave = k * u;
        float dx, dy;
        if (orbit == ORBIT_SSO) {
            float amp = Math.max(w / 2f - inset, SCAN_MARGIN);
            dx = amp * k * (float) Math.cos(wave);
            dy = h;
        } else {
            float amp = Math.max(h / 2f - inset, SCAN_MARGIN);
            dx = w;
            dy = amp * k * (float) Math.cos(wave);
        }
        return (float) (Math.atan2(dy, dx) * 180.0 / Math.PI);
    }

    // 镜像 SatelliteTrajectory.isSegmentContiguous
    static boolean isSegmentContiguous(int orbit, float prevX, float prevY,
                                       float x, float y, float w, float h) {
        if (Float.isNaN(prevX) || Float.isNaN(prevY)) return false;
        boolean wrapX = orbit != ORBIT_SSO;
        float wrapLimit = (wrapX ? w : h) * 0.5f;
        return wrapX ? Math.abs(x - prevX) < wrapLimit : Math.abs(y - prevY) < wrapLimit;
    }

    static int diffPixels(BufferedImage a, BufferedImage b) {
        int diff = 0;
        for (int y = 0; y < a.getHeight(); y++) {
            for (int x = 0; x < a.getWidth(); x++) {
                if (a.getRGB(x, y) != b.getRGB(x, y)) diff++;
            }
        }
        return diff;
    }

    static void testSprites() throws Exception {
        System.out.println("-- 1. 6 款卫星贴图规格与差异校验 --");
        String[] names = {
            "satellite-leo", "satellite-meo", "satellite-geo",
            "satellite-sso", "satellite-loic", "satellite-target"
        };
        BufferedImage[] imgs = new BufferedImage[names.length];
        for (int i = 0; i < names.length; i++) {
            File f = new File("assets/sprites/units/" + names[i] + ".png");
            check(names[i] + ".png 文件存在", f.exists(), f.getPath());
            BufferedImage img = ImageIO.read(f);
            imgs[i] = img;
            boolean dimOk = img != null && img.getWidth() == 96 && img.getHeight() == 96;
            check(names[i] + " 尺寸为 96x96 RGBA", dimOk && img.getColorModel().hasAlpha(),
                    img == null ? "null" : img.getWidth() + "x" + img.getHeight());
            boolean cornersClear = ((img.getRGB(0, 0) >>> 24) == 0)
                    && ((img.getRGB(95, 0) >>> 24) == 0)
                    && ((img.getRGB(0, 95) >>> 24) == 0)
                    && ((img.getRGB(95, 95) >>> 24) == 0);
            check(names[i] + " 四角透明无底框", cornersClear, "corner alpha != 0");
            int opaque = 0;
            for (int y = 0; y < 96; y++)
                for (int x = 0; x < 96; x++)
                    if ((img.getRGB(x, y) >>> 24) > 128) opaque++;
            check(names[i] + " 非空像素充足 (>1200)", opaque > 1200, "opaque=" + opaque);
        }
        int loicVsLeo = diffPixels(imgs[0], imgs[4]);
        check("LOIC 与 LEO 贴图完全独立（不再是同图复用）", loicVsLeo > 2000, "diffPixels=" + loicVsLeo);
        boolean allPairsDistinct = true;
        for (int i = 0; i < imgs.length; i++) {
            for (int j = i + 1; j < imgs.length; j++) {
                if (diffPixels(imgs[i], imgs[j]) < 1200) allPairsDistinct = false;
            }
        }
        check("全部 6 款卫星两两视觉差异显著", allPairsDistinct, "found near-duplicate pair");
    }

    static void testOrbitTangent() {
        System.out.println("-- 2. 轨迹解析切线角与数值导数一致（含 scanInset 内缩） --");
        float w = 2000f, h = 2000f;
        int[] orbits = {ORBIT_LEO, ORBIT_MEO, ORBIT_SSO};
        float[] insets = {320f, 480f, 200f};
        float eps = 1e-4f;
        for (int i = 0; i < orbits.length; i++) {
            int orb = orbits[i];
            float inset = insets[i];
            float maxErr = 0f;
            for (float u = 0.1f; u <= 0.85f; u += 0.15f) {
                float x1 = scanXAt(orb, u - eps, w, inset), y1 = scanYAt(orb, u - eps, h, inset);
                float x2 = scanXAt(orb, u + eps, w, inset), y2 = scanYAt(orb, u + eps, h, inset);
                float numDeg = (float) (Math.atan2(y2 - y1, x2 - x1) * 180.0 / Math.PI);
                float anaDeg = tangentAngle(orb, u, w, h, inset);
                float err = Math.abs(numDeg - anaDeg);
                if (err > maxErr) maxErr = err;
            }
            check("orbit=" + orb + " 切线角与真实轨迹数值导数误差 < 0.05°", maxErr < 0.05f, "maxErr=" + maxErr);
        }
        check("GEO 定点切线角返回 90°", Math.abs(tangentAngle(ORBIT_GEO, 0.3f, w, h, 0f) - 90f) < 1e-3f, "");
    }

    static void testTrajectoryWrap() {
        System.out.println("-- 3. 轨迹回绕断线判定（EW 查 X 轴，SSO 查 Y 轴） --");
        float w = 2000f, h = 2000f;
        check("LEO 正常相邻点连续", isSegmentContiguous(ORBIT_LEO, 400f, 900f, 430f, 920f, w, h), "");
        check("LEO 跨越 X 回绕边界自动断线", !isSegmentContiguous(ORBIT_LEO, 1980f, 900f, 20f, 910f, w, h), "");
        check("SSO 正常相邻点连续", isSegmentContiguous(ORBIT_SSO, 900f, 400f, 920f, 430f, w, h), "");
        check("SSO 跨越 Y 回绕边界自动断线（修复跨图长竖线）",
                !isSegmentContiguous(ORBIT_SSO, 900f, 1980f, 910f, 20f, w, h), "");
        check("NaN 链头不连线", !isSegmentContiguous(ORBIT_LEO, Float.NaN, 500f, 100f, 500f, w, h), "");
    }

    static float horizonAlpha(float tSec, float maxSec) {
        if (maxSec <= 0f) return 1f;
        float ratio = Math.max(0f, Math.min(1f, Math.abs(tSec) / maxSec));
        return 1f - 0.76f * (float) Math.pow(ratio, 1.35);
    }

    static float initialLaunchPhase(int orbit, float refX, float refY, float w, float h, float inset) {
        if (orbit == ORBIT_GEO) {
            return (float) (Math.atan2(refY - h * 0.5f, refX - w * 0.5f) / PI2);
        }
        float best = 0f, bestD = Float.MAX_VALUE;
        for (int i = 0; i < 96; i++) {
            float u = i / 96f;
            float dx = scanXAt(orbit, u, w, inset) - refX;
            float dy = scanYAt(orbit, u, h, inset) - refY;
            float d = (float) Math.hypot(dx, dy);
            if (d < bestD) {
                bestD = d;
                best = u;
            }
        }
        return best;
    }

    static void testTrajectorySamplingAndScrub() {
        System.out.println("-- 4. 精确回绕贴边裁剪 / 时间衰减 / 入轨相位 / 轨道最近点投影 --");
        float w = 2000f, h = 2000f;

        // 4a) 时间衰减曲线：t=0 为 1.0，对称且单调递减，远端平滑降至 0.24
        float a0 = horizonAlpha(0f, 50f);
        float a25 = horizonAlpha(25f, 50f);
        float a50 = horizonAlpha(50f, 50f);
        check("horizonAlpha t=0 为 1.0 且向 ±50s 单调平滑衰减",
                Math.abs(a0 - 1f) < 1e-4f
                        && a25 < a0 && a25 > a50
                        && Math.abs(a50 - 0.24f) < 1e-3f
                        && Math.abs(horizonAlpha(-25f, 50f) - a25) < 1e-4f,
                "a0=" + a0 + " a25=" + a25 + " a50=" + a50);

        // 4b) 精确回绕跨界计算：LEO 周期 90s，u0=0.95 时应在 tCross = 0.05*90 = 4.5s 跨过 X=w -> X=0
        float duLeo = 1f / 90f;
        float u0Leo = 0.95f;
        float prevU = u0Leo + 4.4f * duLeo;
        float nextU = u0Leo + 4.8f * duLeo;
        float kLeo = (float) Math.floor(nextU);
        float fracLeo = (kLeo - prevU) / (nextU - prevU);
        float tCrossLeo = 4.4f + 0.4f * fracLeo;
        float crossYLeo = scanYAt(ORBIT_LEO, kLeo, h, 320f);
        check("LEO 精确回绕时刻与跨界 Y 坐标无断口 (tCross=4.5s)",
                Math.abs(tCrossLeo - 4.5f) < 1e-3f && crossYLeo >= 0f && crossYLeo <= h,
                "tCross=" + tCrossLeo + " crossY=" + crossYLeo);

        // 4c) SSO 周期 70s，u0=0.90 时应在 tCross = 0.10*70 = 7.0s 跨过 Y=h -> Y=0
        float duSso = 1f / 70f;
        float u0Sso = 0.90f;
        float prevUs = u0Sso + 6.8f * duSso;
        float nextUs = u0Sso + 7.2f * duSso;
        float kSso = (float) Math.floor(nextUs);
        float tCrossSso = 6.8f + 0.4f * ((kSso - prevUs) / (nextUs - prevUs));
        float crossXSso = scanXAt(ORBIT_SSO, kSso, w, 200f);
        check("SSO 精确回绕时刻与跨界 X 坐标无断口 (tCross=7.0s)",
                Math.abs(tCrossSso - 7.0f) < 1e-3f && crossXSso >= 0f && crossXSso <= w,
                "tCross=" + tCrossSso + " crossX=" + crossXSso);

        // 4d) initialLaunchPhase：发射预览与实际入轨点完全一致
        float geoPhase = initialLaunchPhase(ORBIT_GEO, 1500f, 1000f, w, h, 0f);
        check("GEO 初始入轨方位角对齐正东 (phase≈0)", Math.abs(geoPhase) < 1e-4f, "phase=" + geoPhase);
        float targetX = scanXAt(ORBIT_LEO, 0.375f, w, 320f);
        float targetY = scanYAt(ORBIT_LEO, 0.375f, h, 320f);
        float leoPhase = initialLaunchPhase(ORBIT_LEO, targetX, targetY, w, h, 320f);
        check("LEO 入轨相位精确命中最近轨迹点 (0.375)", Math.abs(leoPhase - 0.375f) < 1e-3f, "phase=" + leoPhase);

        // 4e) 轨道最近点投影（模拟雷达鼠标悬停在 T+23.4s 处）
        float trueT = 23.4f;
        float qx = scanXAt(ORBIT_LEO, 0.2f + trueT * duLeo, w, 320f) + 3f;
        float qy = scanYAt(ORBIT_LEO, 0.2f + trueT * duLeo, h, 320f) - 2f;
        float bestD2 = 80f * 80f, bestT = Float.NaN;
        for (float t = -50f; t <= 50.0001f; t += 0.5f) {
            float sx = scanXAt(ORBIT_LEO, 0.2f + t * duLeo, w, 320f);
            float sy = scanYAt(ORBIT_LEO, 0.2f + t * duLeo, h, 320f);
            float d2 = (sx - qx) * (sx - qx) + (sy - qy) * (sy - qy);
            if (d2 < bestD2) { bestD2 = d2; bestT = t; }
        }
        float lo = Math.max(-50f, bestT - 0.5f), hi = Math.min(50f, bestT + 0.5f);
        for (float t = lo; t <= hi + 0.0001f; t += 0.08f) {
            float sx = scanXAt(ORBIT_LEO, 0.2f + t * duLeo, w, 320f);
            float sy = scanYAt(ORBIT_LEO, 0.2f + t * duLeo, h, 320f);
            float d2 = (sx - qx) * (sx - qx) + (sy - qy) * (sy - qy);
            if (d2 < bestD2) { bestD2 = d2; bestT = t; }
        }
        check("雷达轨迹最近点投影精度 < 0.25s",
                !Float.isNaN(bestT) && Math.abs(bestT - trueT) < 0.25f,
                "bestT=" + bestT + " trueT=" + trueT);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== Silicon 卫星优化单元测试 ===");
        testSprites();
        testOrbitTangent();
        testTrajectoryWrap();
        testTrajectorySamplingAndScrub();
        System.out.println();
        System.out.println("== 结果: " + pass + "/" + total + " 通过 ==");
        if (pass != total) System.exit(1);
    }
}
