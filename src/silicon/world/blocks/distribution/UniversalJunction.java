package silicon.world.blocks.distribution;

import arc.Core;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.math.geom.Geometry;
import arc.scene.ui.Button;
import arc.scene.ui.TextButton;
import arc.scene.ui.layout.Table;
import arc.scene.style.TextureRegionDrawable;
import arc.util.Time;
import arc.util.io.Reads;
import arc.util.io.Writes;
import mindustry.gen.BufferItem;
import mindustry.gen.Building;
import mindustry.gen.Icon;
import mindustry.gen.Teamc;
import mindustry.gen.Tex;
import mindustry.graphics.Pal;
import mindustry.type.Item;
import mindustry.ui.Styles;
import mindustry.world.Block;
import mindustry.world.DirectionalItemBuffer;
import mindustry.world.meta.BlockGroup;
import mindustry.world.meta.Stat;
import mindustry.world.meta.StatUnit;
import silicon.ui.UniversalJunctionDialog;

import static mindustry.Vars.content;
import static mindustry.Vars.tilesize;

/**
 * 万向交叉器 (Universal Junction) —— V5 内部传送带路由引擎。
 * <p>
 * 1×1 物品交叉器：打破旧版 4×4 数值权重与全局覆盖行，改用极简三态内部传送带模型：
 * <ul>
 *   <li><b>主送 (MAIN)</b>：优先送往该出口；同一来料方向有多条主送时自动按轮询均匀分流；</li>
 *   <li><b>溢流 (OVERFLOW)</b>：当所有主送出口均满载（防抖 6 tick）或无己方建筑时自动导流过去；主送一旦空出即刻回切；</li>
 *   <li><b>关闭 (OFF)</b>：不向该方向输出；若某来料方向所有出口均关闭，则直接拒收该方向物品。</li>
 * </ul>
 * 传输速率 50 物品/秒；内置零分配 16 槽实时流向环形缓存供微距透视工作台实时显示带面运输物资。
 * <p>
 * 方向约定：UI 与内部矩阵中 {@code 0=上(北), 1=右(东), 2=下(南), 3=左(西)}；
 * 游戏内 {@code relativeTo()}/{@code nearby()} 使用角度编码 {@code (0=东 1=北 2=西 3=南)}，
 * 通过 {@link #angleToSource(int)} 与 {@link #cardinalToAngle(int)} 严格转换。
 */
public class UniversalJunction extends Block {
    /** 移动一个物品所需的 tick 数：60 / 1.2 = 50 物品/秒 */
    public float moveTime = 1.2f;
    /** 每个方向的缓冲容量 */
    public int capacity = 16;

    /** 方向图标（标准方位：0=上 1=右 2=下 3=左） */
    public static final TextureRegionDrawable[] dirIcons = {Icon.up, Icon.right, Icon.down, Icon.left};

    /** 方向名称缓存（启动时从 bundle 预加载） */
    private static String[] dirNames;

    /** 预加载方向名称到缓存（ClientLoadEvent 后调用） */
    public static void initDirNames() {
        dirNames = new String[4];
        for (int i = 0; i < 4; i++) dirNames[i] = Core.bundle.get("universal-junction.dir" + i);
    }

    /** 方向名称（从缓存读取；缓存未初始化时回退到 bundle 直查） */
    public static String dirName(int dir) {
        if (dirNames == null) initDirNames();
        return dirNames[dir & 3];
    }

    /** 角度编码（0=东 1=北 2=西 3=南，relativeTo 返回值）→ 标准方位（物品来源方向） */
    public static int angleToSource(int angle) {
        return 3 - angle;
    }

    /** 标准方位 → 角度编码（Building.nearby 参数） */
    public static int cardinalToAngle(int dir) {
        return dir ^ 1;
    }

    public UniversalJunction(String name) {
        super(name);
        update = true;
        solid = false;
        underBullets = true;
        group = BlockGroup.transportation;
        unloadable = false;
        floating = true;
        noUpdateDisabled = true;
        hasItems = false;
        size = 1;
        timers = 1;
        configurable = true;
        saveConfig = true;
        copyConfig = true;
        drawArrow = false;

        // 支持 V5 紧凑串 "L:0111..." 与旧版 16/20 整数配置自动无损迁移
        config(String.class, (UniversalJunctionBuild b, String str) -> b.applyConfig(str));
    }

    @Override
    public boolean outputsItems() {
        return true;
    }

    @Override
    public void load() {
        super.load();
        region = Core.atlas.find(name);
        generatedIcons = new TextureRegion[]{region};
    }

    @Override
    public void setStats() {
        super.setStats();
        stats.add(Stat.itemsMoved, 60f / moveTime, StatUnit.itemsSecond);
    }

    public class UniversalJunctionBuild extends Building {
        /**
         * 4×4 内部传送带状态矩阵 {@code lanes[inDir][outDir]}：
         * {@link UniversalJunctionLogic#LANE_OFF} (0) / {@link UniversalJunctionLogic#LANE_MAIN} (1) /
         * {@link UniversalJunctionLogic#LANE_OVERFLOW} (2)。
         * 默认放置态为四向均分（不原路回流）。
         */
        public final int[][] lanes = UniversalJunctionLogic.createDefaultLanes();

        /** 四方向物品缓冲（下标为标准方位：0=上 1=右 2=下 3=左） */
        public final DirectionalItemBuffer buffer = new DirectionalItemBuffer(capacity);

        /** 各输入方向的主送/溢流轮询指针与主送堵塞状态 */
        public final int[] rrMain = new int[4];
        public final int[] rrOverflow = new int[4];
        public final int[] blockCount = new int[4];
        public final boolean[] mainBlocked = new boolean[4];

        /** 零分配实时物品流观测缓存（纯本地视觉显示，不参与网络同步与存档） */
        public final UniversalJunctionLogic.LiveFlowTracker<Item> liveFlow = new UniversalJunctionLogic.LiveFlowTracker<>();

        /** 输入方向公平轮询游标 */
        private final int[] inputRobin = {0};

        /** 零分配调度临时数组 */
        private final boolean[] destExistsScratch = new boolean[4];
        private final boolean[] destAcceptsScratch = new boolean[4];

        private static final int timerMove = 0;

        @Override
        public boolean acceptItem(Building source, Item item) {
            if (source == null || item == null) return false;
            int rel = source.relativeTo(tile);
            if (rel < 0 || rel >= 4) return false;
            int srcDir = angleToSource(rel);
            if (!UniversalJunctionLogic.hasAnyOutput(lanes, srcDir)) return false;
            return buffer.accepts(srcDir);
        }

        @Override
        public int acceptStack(Item item, int amount, Teamc source) {
            return 0; // 与原版 Junction 一致，不接收整叠物品
        }

        @Override
        public void handleItem(Building source, Item item) {
            if (source == null || item == null) return;
            int rel = source.relativeTo(tile);
            if (rel >= 0 && rel < 4) {
                int srcDir = angleToSource(rel);
                buffer.accept(srcDir, item);
                liveFlow.recordInbound(srcDir, item, Time.time);
            }
        }

        @Override
        public void updateTile() {
            if (timer(timerMove, moveTime)) {
                moveItem();
            }
        }

        /** 每 moveTime 从输入方向公平轮询服务一个物品 */
        void moveItem() {
            int input = UniversalJunctionLogic.pickInput(buffer.indexes, inputRobin);
            if (input == -1) return;

            // 防御性截断，避免异常存档导致缓冲越界
            if (buffer.indexes[input] > capacity) {
                System.arraycopy(buffer.buffers[input], 0, buffer.buffers[input], 0, capacity);
                buffer.indexes[input] = capacity;
            }

            long raw = buffer.buffers[input][0];
            Item item = content.item(BufferItem.item(raw));
            if (item == null) {
                // 丢弃已失效物品 ID，避免永久卡死队列头
                System.arraycopy(buffer.buffers[input], 1, buffer.buffers[input], 0, buffer.indexes[input] - 1);
                buffer.indexes[input]--;
                return;
            }

            int out = pickOutput(input, item);
            if (out == -1) return;

            Building dest = nearby(cardinalToAngle(out));
            if (dest == null || dest.team != team) return;

            dest.handleItem(this, item);
            liveFlow.recordMove(input, out, lanes[input][out], item, Time.time);

            System.arraycopy(buffer.buffers[input], 1, buffer.buffers[input], 0, buffer.indexes[input] - 1);
            buffer.indexes[input]--;
        }

        /** 采集四周目标可用性并委托纯逻辑三态调度器决策 */
        int pickOutput(int input, Item item) {
            for (int d = 0; d < 4; d++) {
                if (lanes[input][d] == UniversalJunctionLogic.LANE_OFF) {
                    destExistsScratch[d] = false;
                    destAcceptsScratch[d] = false;
                    continue;
                }
                Building dest = nearby(cardinalToAngle(d));
                if (dest != null && dest.team == team) {
                    destExistsScratch[d] = true;
                    destAcceptsScratch[d] = dest.acceptItem(this, item);
                } else {
                    destExistsScratch[d] = false;
                    destAcceptsScratch[d] = false;
                }
            }
            return UniversalJunctionLogic.pickOutput(
                    lanes, input,
                    destExistsScratch, destAcceptsScratch,
                    rrMain, rrOverflow, blockCount, mainBlocked
            );
        }

        // ---------- 实时流向与视图查询辅助 ----------

        public int getLane(int inDir, int outDir) {
            if (inDir < 0 || inDir >= 4 || outDir < 0 || outDir >= 4) return UniversalJunctionLogic.LANE_OFF;
            return UniversalJunctionLogic.clampLane(lanes[inDir][outDir]);
        }

        public void setLaneAndSync(int inDir, int outDir, int laneType) {
            if (inDir < 0 || inDir >= 4 || outDir < 0 || outDir >= 4) return;
            lanes[inDir][outDir] = UniversalJunctionLogic.clampLane(laneType);
            resetRuntimeRoutingState();
            flushConfig();
        }

        public boolean isDisabled(int inDir) {
            return !UniversalJunctionLogic.hasAnyOutput(lanes, inDir);
        }

        public boolean isMainBlocked(int inDir) {
            return inDir >= 0 && inDir < 4 && mainBlocked[inDir];
        }

        public Item recentInputItem(int inDir) {
            return liveFlow.recentInputItem(inDir, Time.time);
        }

        public Item recentLaneItem(int inDir, int outDir, boolean fallbackToInput) {
            return liveFlow.recentLaneItem(inDir, outDir, Time.time, fallbackToInput);
        }

        public int mostRecentActiveInput() {
            return liveFlow.mostRecentActiveInput(Time.time);
        }

        public int bufferCount(int dir) {
            if (dir < 0 || dir >= 4) return 0;
            return buffer.indexes[dir];
        }

        public int bufferCapacity() {
            return capacity;
        }

        public TextureRegion blockIcon() {
            return region != null && region.found() ? region : uiIcon;
        }

        /** 返回指定标准方位（0=上 1=右 2=下 3=左）紧邻的真实建筑（可能为 null 或敌方） */
        public Building neighborAt(int dir) {
            if (dir < 0 || dir >= 4) return null;
            return nearby(cardinalToAngle(dir));
        }

        // ---------- 配置同步 ----------

        public void resetRuntimeRoutingState() {
            for (int i = 0; i < 4; i++) {
                rrMain[i] = 0;
                rrOverflow[i] = 0;
                blockCount[i] = 0;
                mainBlocked[i] = false;
            }
        }

        public String configString() {
            return UniversalJunctionLogic.encodeConfig(lanes);
        }

        public void flushConfig() {
            configure(configString());
        }

        public void applyConfig(String str) {
            if (UniversalJunctionLogic.decodeConfig(str, lanes)) {
                resetRuntimeRoutingState();
            }
        }

        @Override
        public String config() {
            return configString();
        }

        // ---------- 配置界面 ----------

        /** 默认弹出 V5 轻量预览入口卡（可一键进入微距透视工作台）；关闭设置时回退经典文本表 */
        @Override
        public void buildConfiguration(Table table) {
            if (Core.settings.getBool("universal-junction.newUI", true)) {
                UniversalJunctionDialog.buildMiniCard(this, table);
            } else {
                buildConfigurationLegacy(table);
            }
        }

        /** 经典兜底文本面板（直接操作 V5 三态 lanes，零状态分裂） */
        void buildConfigurationLegacy(Table table) {
            table.clearChildren();
            Table bg = new Table();
            bg.background(Tex.pane2);
            bg.margin(10f);
            table.add(bg);

            final int[] selIn = {0};
            Table rowsTable = new Table();
            Runnable[] rebuildRows = new Runnable[1];
            rebuildRows[0] = () -> {
                rowsTable.clearChildren();
                int in = selIn[0];
                rowsTable.add(Core.bundle.format("universal-junction.v5.fromDir", dirName(in)))
                        .color(Pal.accent).padBottom(6f).row();
                for (int out = 0; out < 4; out++) {
                    final int o = out;
                    rowsTable.table(row -> {
                        row.add(dirName(o) + " →").width(52f).left().color(Color.lightGray);
                        addLegacyLaneBtn(row, in, o, UniversalJunctionLogic.LANE_MAIN, "universal-junction.v5.main", UniversalJunctionDialog.COL_MAIN, rebuildRows[0]);
                        addLegacyLaneBtn(row, in, o, UniversalJunctionLogic.LANE_OVERFLOW, "universal-junction.v5.overflow", UniversalJunctionDialog.COL_OVERFLOW, rebuildRows[0]);
                        addLegacyLaneBtn(row, in, o, UniversalJunctionLogic.LANE_OFF, "universal-junction.v5.off", Color.lightGray, rebuildRows[0]);
                    }).padBottom(3f).row();
                }
                rowsTable.invalidateHierarchy();
            };

            bg.table(inputs -> {
                for (int d = 0; d < 4; d++) {
                    final int dir = d;
                    Button btn = inputs.button(b -> {
                        b.image(dirIcons[dir]).padRight(4f);
                        b.add(dirName(dir));
                    }, () -> {
                        selIn[0] = dir;
                        rebuildRows[0].run();
                    }).size(68f, 36f).pad(2f).get();
                    btn.update(() -> btn.setChecked(selIn[0] == dir));
                }
            }).padBottom(6f).row();

            bg.add(rowsTable).padBottom(8f).row();

            bg.table(quick -> {
                quick.button(Core.bundle.get("universal-junction.v5.presetStraight"), () -> {
                    UniversalJunctionLogic.applyPreset(lanes, UniversalJunctionLogic.PRESET_STRAIGHT);
                    resetRuntimeRoutingState();
                    flushConfig();
                    rebuildRows[0].run();
                }).size(74f, 32f).pad(2f);
                quick.button(Core.bundle.get("universal-junction.v5.presetEven"), () -> {
                    UniversalJunctionLogic.applyPreset(lanes, UniversalJunctionLogic.PRESET_EVEN);
                    resetRuntimeRoutingState();
                    flushConfig();
                    rebuildRows[0].run();
                }).size(74f, 32f).pad(2f);
                quick.button("↻ 90°", () -> {
                    UniversalJunctionLogic.rotateClockwise(lanes);
                    selIn[0] = UniversalJunctionLogic.rotateDirClockwise(selIn[0]);
                    resetRuntimeRoutingState();
                    flushConfig();
                    rebuildRows[0].run();
                }).size(68f, 32f).pad(2f);
                quick.button(Core.bundle.get("universal-junction.v5.presetClear"), () -> {
                    UniversalJunctionLogic.applyPreset(lanes, UniversalJunctionLogic.PRESET_CLEAR);
                    resetRuntimeRoutingState();
                    flushConfig();
                    rebuildRows[0].run();
                }).size(68f, 32f).pad(2f);
            });

            rebuildRows[0].run();
        }

        private void addLegacyLaneBtn(Table row, int in, int out, int laneType, String key, Color activeCol, Runnable onUpdated) {
            TextButton btn = new TextButton(Core.bundle.get(key), Styles.togglet);
            btn.update(() -> {
                boolean active = getLane(in, out) == laneType;
                btn.setChecked(active);
                btn.getLabel().setColor(active ? activeCol : Color.gray);
            });
            btn.clicked(() -> {
                setLaneAndSync(in, out, laneType);
                onUpdated.run();
            });
            row.add(btn).size(58f, 32f).pad(2f);
        }

        // ---------- 大地图选中流向微标 ----------

        @Override
        public void drawSelect() {
            super.drawSelect();
            for (int d = 0; d < 4; d++) {
                int angle = cardinalToAngle(d);
                int dom = UniversalJunctionLogic.dominantOutgoingLane(lanes, d);
                if (dom == UniversalJunctionLogic.LANE_MAIN) {
                    float ax = x + Geometry.d4x[angle] * tilesize * 0.64f;
                    float ay = y + Geometry.d4y[angle] * tilesize * 0.64f;
                    Draw.color(UniversalJunctionDialog.COL_MAIN, 0.92f);
                    Fill.poly(ax, ay, 3, 2.8f, angle * 90f);
                } else if (dom == UniversalJunctionLogic.LANE_OVERFLOW) {
                    float ax = x + Geometry.d4x[angle] * tilesize * 0.62f;
                    float ay = y + Geometry.d4y[angle] * tilesize * 0.62f;
                    Draw.color(UniversalJunctionDialog.COL_OVERFLOW, 0.86f);
                    Fill.poly(ax, ay, 3, 2.2f, angle * 90f);
                }

                // 该来料方向完全关闭且紧邻己方建筑时，在连接边标红线提示拒收
                if (!isDisabled(d)) continue;
                Building near = nearby(angle);
                if (near == null || near.team != team) continue;
                float cx = x + Geometry.d4x[angle] * tilesize * 0.5f;
                float cy = y + Geometry.d4y[angle] * tilesize * 0.5f;
                float hw = 5f;
                float hh = 1.5f;
                float cos = Geometry.d4y[angle];
                float sin = Geometry.d4x[angle];
                Draw.color(UniversalJunctionDialog.COL_WARN, 0.85f);
                Draw.rect(Core.atlas.white(), cx + cos * hw * 0.5f, cy + sin * hw * 0.5f, hw, hh, (float) Math.atan2(sin, cos) * Mathf.radDeg);
                Draw.rect(Core.atlas.white(), cx - cos * hw * 0.5f, cy - sin * hw * 0.5f, hw, hh, (float) Math.atan2(sin, cos) * Mathf.radDeg);
            }
            Draw.color();
        }

        // ---------- 存档（v3：16 字节紧凑存储 + 无损自动迁移 v1/v2） ----------

        @Override
        public void write(Writes write) {
            super.write(write);
            for (int i = 0; i < 4; i++) {
                for (int j = 0; j < 4; j++) {
                    write.b((byte) UniversalJunctionLogic.clampLane(lanes[i][j]));
                }
            }
            buffer.write(write);
        }

        @Override
        public void read(Reads read, byte revision) {
            super.read(read, revision);
            if (revision >= 3) {
                for (int i = 0; i < 4; i++) {
                    for (int j = 0; j < 4; j++) {
                        lanes[i][j] = UniversalJunctionLogic.clampLane(read.b());
                    }
                }
                buffer.read(read, false);
            } else {
                // 兼容 v1/v2 旧存档：读出旧 0~4 权重并无损迁移到 V5 三态通道
                int[][] oldW = new int[4][4];
                for (int i = 0; i < 4; i++) {
                    for (int j = 0; j < 4; j++) {
                        oldW[i][j] = read.s();
                    }
                }
                if (revision >= 2) {
                    for (int j = 0; j < 4; j++) {
                        read.s(); // 消耗旧版 defaultRow 4 个 short
                    }
                }
                UniversalJunctionLogic.migrateWeightsToLanes(oldW, lanes);
                buffer.read(read, revision == 0);
            }
            resetRuntimeRoutingState();
            liveFlow.clear();
        }

        @Override
        public byte version() {
            return 3;
        }

        @Override
        public void draw() {
            Draw.rect(region, x, y);
        }
    }
}
