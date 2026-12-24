package silicon.world.blocks.signal;

import arc.Core;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Lines;
import arc.scene.ui.layout.Table;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Time;
import arc.util.io.Reads;
import arc.util.io.Writes;
import mindustry.Vars;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.world.Block;
import mindustry.world.meta.Stat;
import mindustry.world.meta.StatUnit;
import silicon.content.SatelliteUnits;
import silicon.util.SatelliteIntel;
import silicon.util.SignalBindUI;
import silicon.util.SatelliteManager;

/**
 * 卫星定位器（2×2）：探测半径 {@link #DETECT_RANGE_TILES} 格内的敌方在轨卫星，
 * 把结果发布到绑定的信号编码，供绑定同一编码的本队反卫星拦截塔消费（见 {@link SatelliteIntel}）。
 * <p>
 * <b>它不发射信号。</b>信号编码是信号源的东西——只有信号源能发射信号并参与信道/干扰/中继那一整套系统。
 * 定位器只是一台探测设备，借用本队信号编码做 N:N 逻辑配对：多个定位器可发布到同一编码（结果自动合并去重），
 * 同一编码也可被多座拦截塔同时读取。
 * <p>
 * 为什么需要它：拦截塔打得远（80 格），但"看不见"天上的东西——卫星 `targetable = false`，
 * 引擎索敌完全看不到它。塔的目标只能来自这份外部情报，所以"打不打得到"取决于"看不看得见"。
 */
public class SatelliteLocator extends Block {
    /** 情报刷新节流（tick）：卫星移动快，但不必每 tick 重扫整个单位表 */
    public int refreshInterval = 10;
    /** 发现新目标时扫描脉冲的持续时长（tick；60 tick = 1 秒） */
    public float pingTicks = 45f;
    /** 扫描脉冲与连线的配色（冷色，与拦截塔的暖橙锁定色区分开） */
    public static final Color PING_COLOR = Color.valueOf("6fd8ff");
    /**
     * 探测半径（格）：只上报**自己周围这个范围**内的在轨卫星。
     * <p>
     * 取 80 格与反卫星拦截塔的射程一致 —— 探测范围与打击范围对齐，
     * 「探得到就打得到」；原先是不限距离的全图探测，一座定位器即可覆盖整张图。
     */
    public static final float DETECT_RANGE_TILES = 80f;
    /** 强干扰但尚有微弱有效信号时的降距下限（格） */
    public static final float DEGRADED_RANGE_MIN_TILES = 40f;

    /**
     * 纯函数：按本地绑定信道有效强度与干扰强度计算定位器实际探测半径（格）。
     * 无本地干扰时维持满 80 格；受干扰且有效强度归零时致盲（0 格）；介于 (0, 3.3) 时线性降距至 40~80 格。
     */
    public static float computeEffectiveRangeTiles(float eff, float localJam) {
        if (localJam <= 0.01f) return DETECT_RANGE_TILES;
        if (eff <= 0f) return 0f;
        if (eff >= SignalChannel.NOISE_FLOOR) return DETECT_RANGE_TILES;
        float ratio = Math.max(0f, Math.min(1f, eff / SignalChannel.NOISE_FLOOR));
        return DEGRADED_RANGE_MIN_TILES + (DETECT_RANGE_TILES - DEGRADED_RANGE_MIN_TILES) * ratio;
    }

    /** 每队卫星定位器缓存（建筑增删/换队/世界加载时失效重建，避免悬停/UI/自动绑定扫全图 Groups.build） */
    private static final ObjectMap<Team, Seq<SatelliteLocatorBuild>> locatorCache = new ObjectMap<>();
    private static final Seq<SatelliteLocatorBuild> EMPTY_LOCATORS = new Seq<>(0);
    private static boolean cacheDirty = true;

    public static void markDirty() {
        cacheDirty = true;
    }

    private static void rebuildCache() {
        if (!cacheDirty) return;
        cacheDirty = false;
        locatorCache.clear();
        if (Groups.build == null) return;
        for (Building b : Groups.build) {
            if (b instanceof SatelliteLocatorBuild lb && !lb.removed) {
                locatorCache.get(lb.team, Seq::new).add(lb);
            }
        }
    }

    /** 某队全部存活卫星定位器（零分配只读视图；自愈剔除已移除/换队实例） */
    public static Seq<SatelliteLocatorBuild> allLocators(Team team) {
        if (team == null) return EMPTY_LOCATORS;
        rebuildCache();
        Seq<SatelliteLocatorBuild> list = locatorCache.get(team);
        if (list == null) return EMPTY_LOCATORS;
        for (int i = list.size - 1; i >= 0; i--) {
            SatelliteLocatorBuild lb = list.get(i);
            if (lb.removed || !lb.isValid() || lb.team != team) {
                list.remove(i);
            }
        }
        return list;
    }

    /**
     * 图鉴条目：探测半径与运行功耗。
     * <p>
     * 探测半径从"全图"改成 80 格之后，玩家在建造前必须能判断"这座定位器管多大一片"——
     * 只写在描述文字里不够，图鉴要给数值。
     */
    @Override
    public void setStats() {
        super.setStats();
        stats.add(Stat.range, DETECT_RANGE_TILES, StatUnit.blocks);
    }

    /**
     * 放置预览：画出实际探测半径。
     * <p>
     * 与信号源 / 中继器 / 反卫星拦截塔同一做法（`x * 8f + offset`，引擎里地格坐标就是「索引 × 8」，
     * 不加 4）。80 格是个很大的圆，不画出来玩家摆完才发现覆盖不到目标点。
     */
    @Override
    public void drawPlace(int x, int y, int rotation, boolean valid) {
        super.drawPlace(x, y, rotation, valid);
        Drawf.dashCircle(x * 8f + offset, y * 8f + offset, DETECT_RANGE_TILES * 8f, PING_COLOR);
        Draw.reset();
    }

    public SatelliteLocator(String name) {
        super(name);
        buildType = SatelliteLocatorBuild::new;
        size = 2;
        clipSize = DETECT_RANGE_TILES * 16f + 64f;
        solid = true;
        destructible = true;
        update = true;
        configurable = true;
        // 上报开关：关掉后本座定位器立即撤稿
        config(Boolean.class, (SatelliteLocatorBuild b, Boolean v) -> {
            b.reporting = v;
            if (!v && b.selectedSignal != null && !b.selectedSignal.isEmpty()) {
                SatelliteIntel.clearPublisher(b.team, b.selectedSignal, b.id);
            }
        });
        // 信号绑定：探测结果发布到该编码，只有绑定了同一编码的拦截塔能读到（与卫星控制台同一套校验）
        config(String.class, (SatelliteLocatorBuild b, String value) -> {
            String prev = b.selectedSignal;
            String next = (value == null || value.isEmpty())
                    ? null
                    : (silicon.world.meta.Signal.isValidCode(value) ? value : prev);
            if (prev != null && !prev.equals(next)) {
                SatelliteIntel.clearPublisher(b.team, prev, b.id);
            }
            b.selectedSignal = next;
        });
        // 统一清空回调（Block.configClear 只保留最后一次注册，不能拆成两次写）
        configClear((SatelliteLocatorBuild b) -> {
            if (b.selectedSignal != null && !b.selectedSignal.isEmpty()) {
                SatelliteIntel.clearPublisher(b.team, b.selectedSignal, b.id);
            }
            b.reporting = true;
            b.selectedSignal = null;
        });
        // 80 格轨道探测不便宜：待机耗电很高，养一座是一笔持续开销
        consumePower(2000f / 60f);
    }

    @Override
    public void placeEnded(mindustry.world.Tile tile, Unit builder, int rotation, Object config) {
        super.placeEnded(tile, builder, rotation, config);
        silicon.util.SignalAutoBind.autoBindOnPlace(tile.build, config);
    }

    public class SatelliteLocatorBuild extends Building {
        /** 是否向外发布情报（面板里可关；关掉后本队拦截塔在 3 秒内失去目标） */
        public boolean reporting = true;
        /** 绑定的信号编码（null = 未绑定，此时不发布任何情报） */
        public String selectedSignal = null;
        private int refreshTimer = 0;
        /** 本端上次探测到的敌星（绘制与面板用） */
        public final Seq<Unit> detected = new Seq<>();
        /** 上次探测到的目标数（检测"新发现"用） */
        private int lastCount = 0;
        /** 最近一次发现新目标的时间（Time.time，单位 tick；绘制扫描脉冲用） */
        public float pingAt = Float.NEGATIVE_INFINITY;
        /** 当前实际探测半径（格；受本地绑定信道干扰影响，正常 80 / 降距 40~80 / 致盲 0） */
        public float effectiveRangeTiles = DETECT_RANGE_TILES;
        /** 是否因本地干扰压制至有效信号为 0 而致盲 */
        public boolean jammedBlind = false;
        private final float[] jamProbe = new float[1];

        @Override
        public void updateTile() {
            boolean bound = selectedSignal != null && !selectedSignal.isEmpty();
            // 上行门控（含 18s 通信星应急维持期）：地面源全灭且无应急维持时撤稿并解绑
            if (bound && !SignalChannel.hasUplink(team, selectedSignal)) {
                SatelliteIntel.clearPublisher(team, selectedSignal, id);
                if (!Vars.net.active() || SatelliteManager.isAuthority()) {
                    selectedSignal = null;
                    if (Vars.net.server()) silicon.util.NetSync.sendTeamConfig(this, "");
                }
                bound = false;
            }
            boolean on = enabled && hasPower() && reporting && bound;
            if (!on) {
                if (detected.size > 0) detected.clear();
                lastCount = 0;
                effectiveRangeTiles = DETECT_RANGE_TILES;
                jammedBlind = false;
                // 断电/被关闭/停止上报/未绑定信号 → 撤稿（只撤自己那份，同编码的其它定位器不受影响）
                if (bound) SatelliteIntel.clearPublisher(team, selectedSignal, id);
                return;
            }
            if (++refreshTimer < refreshInterval) return;
            refreshTimer = 0;

            // 本地电子干扰判定：查绑定编码所属信道在定位器坐标的可用强度与干扰强度
            float eff = SignalChannel.codeUsableAt(team, selectedSignal, x, y, jamProbe);
            effectiveRangeTiles = computeEffectiveRangeTiles(eff, jamProbe[0]);
            jammedBlind = jamProbe[0] > 0.01f && effectiveRangeTiles <= 0f;
            if (jammedBlind) {
                if (detected.size > 0) detected.clear();
                lastCount = 0;
                SatelliteIntel.clearPublisher(team, selectedSignal, id);
                return;
            }

            // 范围探测：只上报 effectiveRangeTiles 内的在轨卫星
            detected.clear();
            float range = effectiveRangeTiles * 8f;
            for (Unit u : Groups.unit) {
                if (!SatelliteUnits.isSatellite(u)) continue;
                if (u.team == Team.derelict) continue;
                if (u.team == team && !SatelliteManager.isSandboxTarget(u)) continue;
                if (!u.within(x, y, range)) continue;
                detected.add(u);
            }
            SatelliteIntel.publish(team, selectedSignal, id, detected, Time.time);
            // 敌方 LOIC 入侵节流告警（仅权威端触发，同队/单星 30 秒冷却）
            if (detected.size > 0) {
                silicon.util.SatelliteAlerts.onLocatorDetected(team, detected, Time.time);
            }
            // 新目标出现时打一发扫描脉冲（数量增加即视为"发现"；持续不变不再重放，避免刷屏）
            if (detected.size > lastCount) pingAt = Time.time;
            lastCount = detected.size;
        }

        /** 供电是否充足（power.status：0=无电，1=满电）——与信号源/中继器同一判据 */
        private boolean hasPower() {
            return power != null && power.status > 0.001f;
        }

        /** 供蓝图/复制粘贴带走绑定信号（只读主配置；上报开关不参与复制，避免误关） */
        @Override
        public Object config() {
            return selectedSignal == null || selectedSignal.isEmpty() ? null : selectedSignal;
        }

        /** 选中时画出探测半径，并高亮绑定同一信号编码的己方反卫星拦截塔连线 */
        @Override
        public void drawSelect() {
            super.drawSelect();
            boolean degraded = jammedBlind || effectiveRangeTiles < DETECT_RANGE_TILES - 0.5f;
            Color ringCol = jammedBlind ? SignalJammer.JAM_COLOR : (degraded ? mindustry.graphics.Pal.accent : PING_COLOR);
            float r = jammedBlind ? 20f : effectiveRangeTiles * 8f;
            Drawf.dashCircle(x, y, r, ringCol);
            if ((Vars.player == null || Vars.player.team() == team)
                    && selectedSignal != null && !selectedSignal.isEmpty()) {
                Seq<silicon.world.blocks.defense.AsatInterceptor.AsatInterceptorBuild> asats =
                        silicon.world.blocks.defense.AsatInterceptor.allInterceptors(team);
                for (int i = 0; i < asats.size; i++) {
                    silicon.world.blocks.defense.AsatInterceptor.AsatInterceptorBuild ab = asats.get(i);
                    if (selectedSignal.equals(ab.selectedSignal)) {
                        Drawf.dashLine(ringCol, x, y, ab.x, ab.y);
                        Drawf.select(ab.x, ab.y, ab.block.size * 4f + 2f, ringCol);
                    }
                }
            }
            Draw.reset();
        }

        /** 悬停信息面板：同队显示绑定信号编码、已定位数量、上报开关与受干扰状态 */
        @Override
        public void display(Table table) {
            super.display(table);
            if (Vars.player != null && Vars.player.team() != team) return;
            table.row();
            table.label(() -> {
                String sig = selectedSignal == null || selectedSignal.isEmpty()
                        ? Core.bundle.get("block.silicon-signal-bind.nobind")
                        : selectedSignal;
                String base = Core.bundle.format("block.silicon-satellite-locator.hover",
                        sig, detected.size,
                        Core.bundle.get(reporting
                                ? "block.silicon-satellite-locator.on"
                                : "block.silicon-satellite-locator.off"));
                if (jammedBlind) {
                    return base + " · [#ff5a4a]" + Core.bundle.get("block.silicon-satellite-locator.jammed") + "[]";
                }
                if (effectiveRangeTiles < DETECT_RANGE_TILES - 0.5f) {
                    return base + " · [#ffb35c]" + Core.bundle.format(
                            "block.silicon-satellite-locator.degraded", (int) effectiveRangeTiles) + "[]";
                }
                return base;
            }).color(Color.lightGray).pad(2f).width(190f).wrap().left();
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
        public void changeTeam(Team next) {
            // 必须在 super.changeTeam 之前撤掉旧队下本座定位器的贡献：
            // super 会把 this.team 改成 next，之后再清会误伤新队的情报。
            SatelliteIntel.clearPublisher(team, selectedSignal, id);
            selectedSignal = null;
            detected.clear();
            lastCount = 0;
            super.changeTeam(next);
            markDirty();
        }

        @Override
        public void onRemoved() {
            removed = true;
            for (Seq<SatelliteLocatorBuild> list : locatorCache.values()) {
                list.remove(this, true);
            }
            markDirty();
            SatelliteIntel.clearPublisher(team, selectedSignal, id);
            super.onRemoved();
        }

        /** 配置面板：状态数值 + 上报开关 + 信号绑定。面板底色与其它信号类方块一致（Styles.grayPanel） */
        @Override
        public void buildConfiguration(Table table) {
            table.clearChildren();
            table.table(mindustry.ui.Styles.grayPanel, t -> {
                t.top();
                t.label(() -> Core.bundle.format("block.silicon-satellite-locator.ui.status",
                                detected.size, Core.bundle.get(reporting
                                        ? "block.silicon-satellite-locator.on"
                                        : "block.silicon-satellite-locator.off")))
                        .color(Color.lightGray).pad(4f).row();
                t.label(() -> Core.bundle.format("block.silicon-signal-bind.current",
                                selectedSignal == null || selectedSignal.isEmpty()
                                        ? Core.bundle.get("block.silicon-signal-bind.nobind")
                                        : selectedSignal))
                        .color(Color.lightGray).pad(3f).row();
                arc.scene.ui.TextButton reportBtn = t.button("",
                        mindustry.ui.Styles.defaultt, () -> configure(!reporting)).size(220f, 40f).pad(4f).get();
                reportBtn.update(() -> reportBtn.setText(Core.bundle.get(reporting
                        ? "block.silicon-satellite-locator.report.off"
                        : "block.silicon-satellite-locator.report.on")));
                t.row();
                // 信号绑定：发布到该编码，只有绑定同一编码的拦截塔能读到
                SignalBindUI.build(t, team, () -> selectedSignal, code -> {
                    selectedSignal = code;
                    configure(code == null ? "" : code);
                });
            });
        }

        @Override
        public void draw() {
            super.draw();
            if (!enabled || !hasPower() || !reporting || jammedBlind) return;
            float prevZ = Draw.z();
            Draw.z(Layer.block + 1f);

            // 发现新目标时的扫描脉冲：从方块扩散到**实际探测半径**后淡出
            // （脉冲范围 = 受干扰降级后的实际探测范围，玩家据此判断这座定位器当前管多大一片）。
            float el = Time.time - pingAt;
            if (el >= 0f && el < pingTicks) {
                float f = el / pingTicks;               // 0 → 1
                float pingR = effectiveRangeTiles * 8f;
                Draw.color(PING_COLOR, 0.85f * (1f - f));
                Lines.stroke(2.4f * (1f - f));
                Lines.circle(x, y, f * pingR);
            }

            if (detected.size > 0) {
                // 指向已定位目标的连线（细、常驻，表示"情报在持续刷新"）
                Draw.color(PING_COLOR, 0.6f);
                Lines.stroke(1.2f);
                for (Unit u : detected) {
                    if (u == null || !u.isValid()) continue;
                    Lines.line(x, y, u.x, u.y);
                }
            }

            Lines.stroke(1f);
            Draw.reset();
            Draw.z(prevZ);
        }

        @Override
        public void write(Writes write) {
            super.write(write);
            write.bool(reporting);
            write.str(selectedSignal == null ? "" : selectedSignal); // v2
        }

        /** 存档版本：1 = bool(reporting)；2 = + 绑定的信号编码 */
        @Override
        public byte version() {
            return 2;
        }

        @Override
        public void read(Reads read, byte revision) {
            super.read(read, revision);
            reporting = read.bool();
            if (revision >= 2) {
                String s = read.str();
                selectedSignal = s.isEmpty() ? null : s;
            }
        }
    }
}
