package silicon.world.blocks.signal;

import arc.Core;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.math.Mathf;
import arc.math.geom.Vec2;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import mindustry.Vars;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Groups;
import mindustry.graphics.Pal;
import mindustry.ui.Styles;
import mindustry.world.Block;
import mindustry.world.Tile;
import mindustry.world.meta.BlockGroup;
import silicon.world.blocks.signal.SignalJammer.SignalJammerBuild;

/**
 * 信号检测器（1×1 纯测量设备）：配置界面内嵌 {@link silicon.ui.SignalSpectrum}——
 * 显示所在点位 5 条信道的占用计数、干扰功率 I 与可用有效强度条（SINR 比值制），
 * 用于在远离信号源/中继器的位置排查干扰、选择信道。不发射任何信号（对敌方零信息）。
 * <p>
 * 被动测向（DF）：当所在点位检测到外部干扰源（总强度 ≥ {@link #DF_TRIGGER_JAM}）时，
 * 自动绘制 ±{@link #DF_HALF_ANGLE_DEG}° 绯红方位扇区与合成方向箭头（仅指示大致来波方向，
 * 绝不暴露敌方干扰器坐标或距离，满足战争迷雾约束）。
 * <p>
 * sprite = assets/sprites/blocks/signal-detector.png（32×32，随 mod sprites 管线打包；
 * 方块的 region 必须是图集 AtlasRegion——程序化 TextureRegion 会在 createIcons 打包期
 * ClassCastException 崩溃，实测过的坑）。
 * <p>
 * 可配置但无 config 类（saveConfig=false）：点击仅打开频谱面板，无状态可存。
 * 注册在 Blocks.load() 末尾，不占旧存档方块 ID。
 */
public class SignalDetector extends Block {
    /** 被动测向触发阈值（点位干扰强度 ≥ 5） */
    public static final float DF_TRIGGER_JAM = 5f;
    /** 被动测向扇区半张角（度）：±18°（总宽 36°，只给方向不漏坐标） */
    public static final float DF_HALF_ANGLE_DEG = 18f;
    /** 被动测向扇区绘制半径（世界像素） */
    public static final float DF_SECTOR_RADIUS = 52f;

    private static final ObjectMap<Team, Seq<SignalDetectorBuild>> detectorCache = new ObjectMap<>();
    private static final Seq<SignalDetectorBuild> EMPTY = new Seq<>(0);
    private static boolean dirty = true;

    public static void markDirty() {
        dirty = true;
        detectorCache.clear();
    }

    private static void rebuildCache() {
        if (!dirty) return;
        dirty = false;
        detectorCache.clear();
        // SignalDetector has update=false, so instances are NOT added to Groups.build.
        // Scan world tiles once after load/dirty; subsequent adds/removes update the cache incrementally.
        if (Vars.world != null && Vars.world.tiles != null) {
            for (Tile t : Vars.world.tiles) {
                if (t.build instanceof SignalDetectorBuild db && !db.removed && db.tile == t) {
                    Seq<SignalDetectorBuild> list = detectorCache.get(db.team, Seq::new);
                    if (!list.contains(db, true)) list.add(db);
                }
            }
        }
        // Fallback for headless tests that register directly in Groups.build
        if (Groups.build != null) {
            for (Building b : Groups.build) {
                if (b instanceof SignalDetectorBuild db && !db.removed) {
                    Seq<SignalDetectorBuild> list = detectorCache.get(db.team, Seq::new);
                    if (!list.contains(db, true)) list.add(db);
                }
            }
        }
    }

    /** 某队全部信号检测器（供 H 键覆盖层绘制被动测向扇区） */
    public static Seq<SignalDetectorBuild> allDetectors(Team team) {
        if (team == null) return EMPTY;
        rebuildCache();
        Seq<SignalDetectorBuild> list = detectorCache.get(team);
        if (list == null) return EMPTY;
        for (int i = list.size - 1; i >= 0; i--) {
            SignalDetectorBuild db = list.get(i);
            if (db.removed || !db.isValid() || db.team != team) {
                list.remove(i);
            }
        }
        return list;
    }

    /**
     * 计算 (x, y) 处的被动干扰来波方向（单位向量写入 {@code outDir}）。
     * <ul>
     *   <li>仅统计正在运行且覆盖到 (x, y) 的干扰器，按有效干扰强度加权合成单位方向向量；</li>
     *   <li>优先锁定敌方干扰源（{@code jb.team != viewerTeam}），仅在无达标敌方干扰时回退到全部干扰源；</li>
     *   <li>严格只返回总干扰强度与归一化方向角，绝不泄露干扰器位置、数量或距离。</li>
     * </ul>
     *
     * @return 合成干扰强度（< {@link #DF_TRIGGER_JAM} 时返回 0 并清零 {@code outDir}）
     */
    public static float computeJammerBearing(Team viewerTeam, float x, float y, Vec2 outDir) {
        if (outDir == null) return 0f;
        outDir.setZero();
        float eSumX = 0f, eSumY = 0f, eTotal = 0f;
        float aSumX = 0f, aSumY = 0f, aTotal = 0f;
        Seq<SignalJammerBuild> jammers = SignalJammer.allJammers();
        for (int i = 0; i < jammers.size; i++) {
            SignalJammerBuild jb = jammers.get(i);
            if (jb == null || !jb.jamming()) continue;
            float base = SignalSource.strengthAt(jb.x, jb.y, x, y);
            if (base <= 0f) continue;
            float w = base * SignalJammer.strengthMultiplier(jb.jamChannel);
            float dx = jb.x - x;
            float dy = jb.y - y;
            float dist = (float) Math.hypot(dx, dy);
            boolean enemy = viewerTeam != null && jb.team != viewerTeam;
            if (enemy) {
                eTotal += w;
                if (dist > 1e-3f) {
                    eSumX += (dx / dist) * w;
                    eSumY += (dy / dist) * w;
                }
            } else {
                aTotal += w;
                if (dist > 1e-3f) {
                    aSumX += (dx / dist) * w;
                    aSumY += (dy / dist) * w;
                }
            }
        }
        float useX, useY, total;
        if (eTotal >= DF_TRIGGER_JAM) {
            useX = eSumX;
            useY = eSumY;
            total = eTotal;
        } else if (eTotal + aTotal >= DF_TRIGGER_JAM) {
            useX = eSumX + aSumX;
            useY = eSumY + aSumY;
            total = eTotal + aTotal;
        } else {
            return 0f;
        }
        float len = (float) Math.hypot(useX, useY);
        if (len < 1e-4f) return 0f;
        outDir.set(useX / len, useY / len);
        return total;
    }

    /** 在世界坐标 (x, y) 沿单位方向 {@code dir} 绘制 ±18° 绯红被动测向扇区与中心箭头 */
    public static void drawDfCone(float x, float y, Vec2 dir, float alpha) {
        if (dir == null || dir.isZero() || alpha <= 0.01f) return;
        float angle = dir.angle();
        float startDeg = angle - DF_HALF_ANGLE_DEG;
        float sweepDeg = DF_HALF_ANGLE_DEG * 2f;
        int segs = 12;
        float r = DF_SECTOR_RADIUS;

        // 半透明绯红扇区（三角扇填充）
        Draw.color(SignalJammer.JAM_COLOR, 0.16f * alpha);
        for (int i = 0; i < segs; i++) {
            float a0 = startDeg + sweepDeg * (i / (float) segs);
            float a1 = startDeg + sweepDeg * ((i + 1) / (float) segs);
            Fill.tri(x, y,
                    x + Angles.trnsx(a0, r), y + Angles.trnsy(a0, r),
                    x + Angles.trnsx(a1, r), y + Angles.trnsy(a1, r));
        }

        // 扇区两条边界线与弧边
        Draw.color(SignalJammer.JAM_COLOR, 0.72f * alpha);
        Lines.stroke(1.2f);
        Lines.line(x, y, x + Angles.trnsx(startDeg, r), y + Angles.trnsy(startDeg, r));
        Lines.line(x, y, x + Angles.trnsx(startDeg + sweepDeg, r), y + Angles.trnsy(startDeg + sweepDeg, r));
        for (int i = 0; i < segs; i++) {
            float a0 = startDeg + sweepDeg * (i / (float) segs);
            float a1 = startDeg + sweepDeg * ((i + 1) / (float) segs);
            Lines.line(x + Angles.trnsx(a0, r), y + Angles.trnsy(a0, r),
                    x + Angles.trnsx(a1, r), y + Angles.trnsy(a1, r));
        }

        // 中心主箭头
        float tipX = x + dir.x * (r * 0.88f);
        float tipY = y + dir.y * (r * 0.88f);
        Lines.stroke(1.8f);
        Draw.color(SignalJammer.JAM_COLOR, 0.92f * alpha);
        Lines.line(x, y, tipX, tipY);
        Fill.poly(tipX, tipY, 3, 4.5f, angle);

        // 延伸半透明虚线方位引导线（总长约 22.5 格，便于双探测器在 15 格干扰半径外缘目视交叉定位，且不泄露距离）
        final float guideExt = 128f;
        final float dashLen = 8f;
        final float gapLen = 6f;
        Lines.stroke(1.1f);
        for (float d = r + 4f; d < r + guideExt; d += dashLen + gapLen) {
            float dEnd = Math.min(r + guideExt, d + dashLen);
            float fade = 1f - (d - r) / guideExt;
            Draw.color(SignalJammer.JAM_COLOR, 0.42f * fade * alpha);
            Lines.line(x + dir.x * d, y + dir.y * d, x + dir.x * dEnd, y + dir.y * dEnd);
        }
        Draw.reset();
    }

    private static final class Angles {
        static float trnsx(float deg, float len) {
            return Mathf.cosDeg(deg) * len;
        }

        static float trnsy(float deg, float len) {
            return Mathf.sinDeg(deg) * len;
        }
    }

    public SignalDetector(String name) {
        super(name);
        buildType = SignalDetectorBuild::new;
        update = false;
        solid = true;
        // 关键：Block.hasBuilding() = destructible || update——两者皆 false 时 Tile 不创建
        // Building 实体，方块变成"雕像"：悬停无信息面板、点击无反应（实测踩坑）。
        // configTapped() 默认 true，纯面板方块不需要占位配置类。
        destructible = true;
        configurable = true;
        saveConfig = false;
        group = BlockGroup.none;
        enableDrawStatus = false;
    }

    public class SignalDetectorBuild extends Building {
        public boolean removed;
        private final float[] hoverEff = new float[SignalJammer.CHANNEL_MAX + 1];
        private final float[] hoverInt = new float[SignalJammer.CHANNEL_MAX + 1];
        private final Building[] hoverSrc = new Building[SignalJammer.CHANNEL_MAX + 1];
        private final String[] hoverCode = new String[SignalJammer.CHANNEL_MAX + 1];
        private final Vec2 dfDir = new Vec2();
        private String cachedHover = "";
        private float lastHoverTime = -999f;

        @Override
        public void onProximityAdded() {
            super.onProximityAdded();
            removed = false;
            if (!dirty && team != null) {
                Seq<SignalDetectorBuild> list = detectorCache.get(team, Seq::new);
                if (!list.contains(this, true)) list.add(this);
            }
        }

        @Override
        public void onRemoved() {
            super.onRemoved();
            removed = true;
            for (Seq<SignalDetectorBuild> list : detectorCache.values()) {
                list.remove(this, true);
            }
        }

        @Override
        public void changeTeam(Team next) {
            Team prev = this.team;
            if (prev != null) {
                Seq<SignalDetectorBuild> prevList = detectorCache.get(prev);
                if (prevList != null) prevList.remove(this, true);
            }
            super.changeTeam(next);
            if (!dirty && !removed && this.team != null) {
                Seq<SignalDetectorBuild> nextList = detectorCache.get(this.team, Seq::new);
                if (!nextList.contains(this, true)) nextList.add(this);
            }
        }

        /** 配置面板：标题 + 本点信号频谱（传 0 = 无当前信道高亮） */
        @Override
        public void buildConfiguration(arc.scene.ui.layout.Table table) {
            table.clearChildren();
            table.top();
            table.table(Styles.grayPanel, t -> {
                t.top();
                t.add(Core.bundle.get("block.silicon-signal-detector.title"))
                        .colspan(4).center().color(Pal.accent).pad(2f);
                t.row();
                silicon.ui.SignalSpectrum.buildSection(t, this, () -> 0);
            }).pad(4f);
        }

        /** 悬停快览（仅本队可见，5 tick 节流）：一行显示最强可用信道、最干净推荐信道与被动测向方位角 */
        @Override
        public void display(arc.scene.ui.layout.Table table) {
            super.display(table);
            if (Vars.player != null && Vars.player.team() != team) return;
            table.row();
            table.label(() -> {
                float now = arc.util.Time.time;
                if (now - lastHoverTime >= 5f || now < lastHoverTime || cachedHover.isEmpty()) {
                    lastHoverTime = now;
                    SignalChannel.usableAll(team, x, y, hoverEff, hoverSrc, hoverInt, hoverCode, null);
                    int bestCh = 0;
                    float bestEff = 0f;
                    for (int ch = 1; ch <= SignalJammer.CHANNEL_MAX; ch++) {
                        if (hoverEff[ch] > bestEff) {
                            bestEff = hoverEff[ch];
                            bestCh = ch;
                        }
                    }
                    int cleanCh = SignalChannel.cleanestChannel(team, x, y, null);
                    float cleanNoise = Math.max(0f, SignalChannel.lastCleanNoise(cleanCh));
                    String noiseStr = cleanNoise <= 0.01f ? "0" : arc.util.Strings.fixed(cleanNoise, 1);
                    String base;
                    if (bestCh > 0) {
                        base = Core.bundle.format("block.silicon-signal-detector.hover",
                                bestCh, arc.util.Strings.fixed(bestEff, 1), cleanCh, noiseStr);
                    } else {
                        base = Core.bundle.format("block.silicon-signal-detector.hover.none",
                                cleanCh, noiseStr);
                    }
                    float dfJam = computeJammerBearing(team, x, y, dfDir);
                    if (dfJam > 0f) {
                        int deg = Math.round(dfDir.angle()) % 360;
                        if (deg < 0) deg += 360;
                        cachedHover = base + " · " + Core.bundle.format("block.silicon-signal-detector.df", deg);
                    } else {
                        cachedHover = base;
                    }
                }
                return cachedHover;
            }).color(Color.lightGray).pad(2f).width(190f).wrap().left();
        }

        /** 选中显示：弱提示圈；本队查看且存在干扰源时自动绘制 ±18° 绯红被动测向扇区 */
        @Override
        public void drawSelect() {
            super.drawSelect();
            Draw.color(Team.derelict.color, 0.25f);
            Lines.stroke(1.5f);
            Lines.circle(x, y, 10f);
            if (Vars.player == null || Vars.player.team() == team) {
                if (computeJammerBearing(team, x, y, dfDir) > 0f) {
                    drawDfCone(x, y, dfDir, 1f);
                }
            }
            Draw.reset();
        }
    }
}
