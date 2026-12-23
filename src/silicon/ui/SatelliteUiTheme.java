package silicon.ui;

import arc.Core;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Lines;
import arc.math.geom.Vec2;
import arc.scene.style.Drawable;
import arc.scene.style.TextureRegionDrawable;
import arc.scene.ui.layout.Scl;
import mindustry.Vars;

import java.util.Locale;

/**
 * 卫星任务控制系列界面共享配色、皮肤与微件工具。
 * <p>
 * 统一 {@link SatelliteConsoleDialog} 与 {@link SatelliteLauncherDialog} 的轨道作战终端视觉规范；
 * {@link Drawable} 在首次建窗时懒加载，避免无头探针/服务端在 {@code Tex.whiteui} 未初始化时崩溃。
 */
public final class SatelliteUiTheme {
    public static final Color BG_DECK = Color.valueOf("0c131c");
    public static final Color BG_CARD = Color.valueOf("131d29");
    public static final Color BG_CARD_ALT = Color.valueOf("182536");
    public static final Color BG_HEADER = Color.valueOf("101a26");
    public static final Color BG_RADAR = Color.valueOf("070d14");

    public static final Color COL_CYAN = Color.valueOf("6fd8ff");
    public static final Color COL_AMBER = Color.valueOf("ffb35c");
    public static final Color COL_CRIMSON = Color.valueOf("ff5a4a");
    public static final Color COL_OK = Color.valueOf("66e38f");
    public static final Color COL_DIM = Color.valueOf("7c8ea3");
    public static final Color COL_GRID = Color.valueOf("21384f");
    public static final Color COL_MAP_TINT = Color.valueOf("3f617c");

    private static Drawable bgDeck;
    private static Drawable bgCard;
    private static Drawable bgCardAlt;
    private static Drawable bgHeader;
    private static Drawable bgRadar;
    private static Drawable bgAccentCyan;
    private static Drawable bgAccentCrimson;

    private SatelliteUiTheme() {
    }

    public static void ensureSkins() {
        if (bgDeck != null || mindustry.gen.Tex.whiteui == null) return;
        TextureRegionDrawable white = (TextureRegionDrawable) mindustry.gen.Tex.whiteui;
        bgDeck = white.tint(BG_DECK);
        bgCard = white.tint(BG_CARD);
        bgCardAlt = white.tint(BG_CARD_ALT);
        bgHeader = white.tint(BG_HEADER);
        bgRadar = white.tint(BG_RADAR);
        bgAccentCyan = white.tint(COL_CYAN.cpy().a(0.18f));
        bgAccentCrimson = white.tint(COL_CRIMSON.cpy().a(0.18f));
    }

    public static Drawable bgDeck() {
        ensureSkins();
        return bgDeck;
    }

    public static Drawable bgCard() {
        ensureSkins();
        return bgCard;
    }

    public static Drawable bgCardAlt() {
        ensureSkins();
        return bgCardAlt;
    }

    public static Drawable bgHeader() {
        ensureSkins();
        return bgHeader;
    }

    public static Drawable bgRadar() {
        ensureSkins();
        return bgRadar;
    }

    public static Drawable bgAccentCyan() {
        ensureSkins();
        return bgAccentCyan;
    }

    public static Drawable bgAccentCrimson() {
        ensureSkins();
        return bgAccentCrimson;
    }

    public static String checkPill(boolean ok, String key) {
        return (ok ? "[#66e38f]✓ " : "[#ff5a4a]✗ ") + Core.bundle.get(key) + "[]";
    }

    public static void panToWorld(float wx, float wy) {
        if (!Float.isFinite(wx) || !Float.isFinite(wy)) return;
        if (Vars.control == null || Vars.control.input == null) return;
        Vars.control.input.panCamera(new Vec2(wx, wy));
    }

    /** 紧凑数字格式化：>=1000 显示为 x.xk（整千显示 xk），用于遥测与配方栏 */
    public static String formatCompact(int amount) {
        if (amount >= 1000) {
            if (amount % 1000 == 0) return (amount / 1000) + "k";
            return String.format(Locale.ROOT, "%.1fk", amount / 1000f);
        }
        return String.valueOf(amount);
    }

    /** 绘制视口四角战术标尺线 */
    public static void drawCornerTicks(float rx, float ry, float rw, float rh, float len, float parentAlpha) {
        Lines.stroke(2f);
        Draw.color(COL_CYAN, 0.9f * parentAlpha);
        Lines.line(rx, ry, rx + len, ry);
        Lines.line(rx, ry, rx, ry + len);
        Lines.line(rx + rw, ry, rx + rw - len, ry);
        Lines.line(rx + rw, ry, rx + rw, ry + len);
        Lines.line(rx, ry + rh, rx + len, ry + rh);
        Lines.line(rx, ry + rh, rx, ry + rh - len);
        Lines.line(rx + rw, ry + rh, rx + rw - len, ry + rh);
        Lines.line(rx + rw, ry + rh, rx + rw, ry + rh - len);
    }

    /** 在视口内绘制底图淡青网格 */
    public static void drawTacticalGrid(float rx, float ry, float rw, float rh, int divisions, float parentAlpha) {
        Lines.stroke(1f);
        Draw.color(COL_GRID, 0.45f * parentAlpha);
        for (int i = 1; i < divisions; i++) {
            float fx = rx + rw * i / divisions;
            float fy = ry + rh * i / divisions;
            Lines.line(fx, ry, fx, ry + rh);
            Lines.line(rx, fy, rx + rw, fy);
        }
        Draw.color(COL_CYAN, 0.55f * parentAlpha);
        Lines.rect(rx, ry, rw, rh);
        drawCornerTicks(rx, ry, rw, rh, Scl.scl(9f), parentAlpha);
    }
}
