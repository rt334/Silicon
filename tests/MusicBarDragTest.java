/**
 * 悬浮音乐条（MusicBar）拖动绝对锚点与边界夹取测试（独立可编译，不参与模组构建）
 *
 * 用法：javac --release 17 -encoding UTF-8 MusicBarDragTest.java && java MusicBarDragTest
 *
 * 镜像 MusicBar.clampBarX / clampBarY 与 grabOffset 拖动数学：
 * 1. 正常拖动 1:1 跟随，指针相对条体抓取点零漂移
 * 2. 拖到右/左/上/下屏幕边界被夹住后指针继续滑出，再回拉到边界内时：
 *    - 指针未回到抓取点前条体保持贴边不动
 *    - 指针回到抓取点后严格 1:1 跟随，指针始终压在原抓取点上（彻底消除旧版增量拖动脱手偏位）
 * 3. 超窄/超矮屏幕（barW > screenW）下夹取不出现 NaN / 反向越界
 */
public class MusicBarDragTest {
    static int total = 0, pass = 0;

    static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    static float clampBarX(float targetX, float barW, float screenW, float margin) {
        float maxX = Math.max(margin, screenW - barW - margin);
        return clamp(targetX, margin, maxX);
    }

    static float clampBarY(float targetY, float barH, float screenH, float margin) {
        float minTop = margin + barH;
        float maxTop = Math.max(minTop, screenH - margin);
        float top = clamp(targetY + barH, minTop, maxTop);
        return top - barH;
    }

    static boolean near(float a, float b) {
        return Math.abs(a - b) < 0.001f;
    }

    static void check(boolean cond, String msg) {
        total++;
        if (cond) {
            pass++;
            System.out.println("PASS " + msg);
        } else {
            System.out.println("FAIL " + msg);
        }
    }

    public static void main(String[] args) {
        float screenW = 1920f, screenH = 1080f, barW = 600f, barH = 118f, margin = 2f;
        float barX = 400f, barY = 500f;

        // 在 grip 上按下（距 bar 左缘 18px、底缘 96px）
        float grabOffsetX = 18f;
        float grabOffsetY = 96f;

        // 1. 常规拖动：1:1 跟随
        barX = clampBarX(650f - grabOffsetX, barW, screenW, margin);
        barY = clampBarY(620f - grabOffsetY, barH, screenH, margin);
        check(near(barX, 632f) && near(barY, 524f), "常规拖动 1:1 跟随");

        // 2. 猛拖撞右边界（maxX = 1920 - 600 - 2 = 1318），指针继续滑到 1700（越界 364px）
        float maxX = 1318f;
        barX = clampBarX(1700f - grabOffsetX, barW, screenW, margin);
        check(near(barX, maxX), "撞右边界被夹取到 maxX=1318");

        // 回拉到 1500（指针仍在原抓取点 1336 右侧）：条体保持贴边不动，不提前滑走
        barX = clampBarX(1500f - grabOffsetX, barW, screenW, margin);
        check(near(barX, maxX), "撞边回拉未回到抓取点前保持贴边不动");

        // 回拉到 1200（回到有效区）：指针精确落在 barX + grabOffsetX = 1200，零漂移！
        barX = clampBarX(1200f - grabOffsetX, barW, screenW, margin);
        check(near(barX + grabOffsetX, 1200f), "撞右边回拉后指针零漂移（barX+grabOffset == stageX）");

        // 3. 猛拖撞左边界（margin = 2），指针滑到 -120，再回拉到 300
        barX = clampBarX(-120f - grabOffsetX, barW, screenW, margin);
        check(near(barX, margin), "撞左边界被夹取到 margin=2");
        barX = clampBarX(10f - grabOffsetX, barW, screenW, margin);
        check(near(barX, margin), "撞左边界回拉未到抓取点(20)前保持贴边");
        barX = clampBarX(300f - grabOffsetX, barW, screenW, margin);
        check(near(barX + grabOffsetX, 300f), "撞左边回拉后指针零漂移");

        // 4. 撞上边界与下边界后回拉零漂移
        float maxY = screenH - margin - barH; // 960
        barY = clampBarY(1400f - grabOffsetY, barH, screenH, margin);
        check(near(barY, maxY), "撞上边界被夹取到 maxY=960");
        barY = clampBarY(500f - grabOffsetY, barH, screenH, margin);
        check(near(barY + grabOffsetY, 500f), "撞上边回拉后指针零漂移");

        barY = clampBarY(-200f - grabOffsetY, barH, screenH, margin);
        check(near(barY, margin), "撞下边界被夹取到 margin=2");
        barY = clampBarY(420f - grabOffsetY, barH, screenH, margin);
        check(near(barY + grabOffsetY, 420f), "撞下边回拉后指针零漂移");

        // 5. 窄屏兜底（barW > screenW）：安全退化为 margin，不抛异常/不 NaN
        float narrowX = clampBarX(200f, 600f, 400f, 2f);
        float shortY = clampBarY(200f, 200f, 150f, 2f);
        check(near(narrowX, 2f) && near(shortY, 2f), "超窄/超矮屏幕兜底贴边距");

        System.out.println("== 结果: " + pass + "/" + total + " 通过 ==");
        if (pass != total) System.exit(1);
    }
}
