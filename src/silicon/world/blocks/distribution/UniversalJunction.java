package silicon.world.blocks.distribution;

import arc.Core;
import arc.func.Cons;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.TextureRegion;
import arc.math.geom.Geometry;
import arc.math.geom.Point2;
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

    /** 懒加载方向图标（避免类初始化早于 Icon.load() 导致数组元素全为 null） */
    public static TextureRegionDrawable dirIcon(int dir) {
        switch (dir) {
            case 0: return Icon.up;
            case 1: return Icon.right;
            case 2: return Icon.down;
            default: return Icon.left;
        }
    }

    /** 鼠标悬停实时流向提示配色：进料（蓝）、出料（橙黄） */
    private static final Color COL_FLOW_IN = Color.valueOf("4aa8ff");
    private static final Color COL_FLOW_OUT = Color.valueOf("ffb443");

    /** 预加载方向名称（保留接口兼容） */
    public static void initDirNames() {
        // 直接按当前语言包读取，避免游戏内切换语言后出现陈旧缓存
    }

    /** 方向名称（实时读取当前激活的语言包） */
    public static String dirName(int dir) {
        return Core.bundle.get("universal-junction.dir" + (dir & 3));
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

    /** 支持蓝图旋转（R）与水平/垂直翻转（F/G）自动同步旋转或镜像全部 16 条内部传送带 */
    @Override
    public Object pointConfig(Object config, Cons<Point2> transformer) {
        if (!(config instanceof String)) return config;
        int[][] decoded = new int[4][4];
        if (!UniversalJunctionLogic.decodeConfig((String) config, decoded)) return config;

        int[] dirMap = new int[4];
        Point2 tmp = new Point2();
        for (int d = 0; d < 4; d++) {
            tmp.set((int) UniversalJunctionLogic.DIR_DX[d], (int) UniversalJunctionLogic.DIR_DY[d]);
            transformer.get(tmp);
            int nd = UniversalJunctionLogic.vectorToDir(tmp.x, tmp.y);
            if (nd < 0) return config;
            dirMap[d] = nd;
        }
        UniversalJunctionLogic.transformLanes(decoded, dirMap);
        return UniversalJunctionLogic.encodeConfig(decoded);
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

        /** 各输入方向的主送/溢流轮询指针与堵塞状态（含逐通道精准堵塞标记） */
        public final int[] rrMain = new int[4];
        public final int[] rrOverflow = new int[4];
        public final int[] blockCount = new int[4];
        public final boolean[] mainBlocked = new boolean[4];
        public final int[][] laneBlockCount = new int[4][4];
        public final boolean[][] laneBlocked = new boolean[4][4];

        /** 零分配实时物品流观测缓存（纯本地视觉显示，不参与网络同步与存档） */
        public final UniversalJunctionLogic.LiveFlowTracker<Item> liveFlow = new UniversalJunctionLogic.LiveFlowTracker<>();

        /** 输入方向公平轮询游标 */
        private final int[] inputRobin = {0};

        /** 零分配调度临时数组 */
        private final boolean[] destExistsScratch = new boolean[4];
        private final boolean[] destAcceptsScratch = new boolean[4];

        /** 基于 delta() 的小数移动进度（替代受帧率与无 timeScale 影响的 timer()） */
        private float moveProgress = 0f;

        /**
         * 解析来料建筑相对于本 1×1 交叉器的标准方位（0=上 1=右 2=下 3=左）。
         * 优先精确比对四边直接接触建筑，确保 2×2 / 3×3 / 5×5 等多格建筑偏心贴边时也能 100% 正常供料。
         */
        int resolveSourceDir(Building source) {
            if (source == null) return -1;
            for (int d = 0; d < 4; d++) {
                if (nearby(cardinalToAngle(d)) == source) {
                    return d;
                }
            }
            if (source.tile != null) {
                int relEdge = relativeToEdge(source.tile);
                if (relEdge >= 0 && relEdge < 4) {
                    return cardinalToAngle(relEdge);
                }
            }
            int rel = source.relativeTo(tile);
            return (rel >= 0 && rel < 4) ? angleToSource(rel) : -1;
        }

        private void popBufferHead(int input) {
            int count = buffer.indexes[input];
            if (count <= 0) return;
            if (count > 1) {
                System.arraycopy(buffer.buffers[input], 1, buffer.buffers[input], 0, count - 1);
            }
            buffer.indexes[input] = count - 1;
        }

        @Override
        public boolean acceptItem(Building source, Item item) {
            if (source == null || item == null) return false;
            int srcDir = resolveSourceDir(source);
            if (srcDir < 0 || srcDir >= 4) return false;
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
            int srcDir = resolveSourceDir(source);
            if (srcDir >= 0 && srcDir < 4) {
                buffer.accept(srcDir, item);
                liveFlow.recordInbound(srcDir, item, Time.time);
            }
        }

        @Override
        public void updateTile() {
            float step = Math.max(0.01f, moveTime);
            moveProgress += delta();
            int steps = 0;
            final int maxSteps = 8;
            while (moveProgress >= step && steps < maxSteps) {
                boolean anyBuffered = buffer.indexes[0] > 0 || buffer.indexes[1] > 0
                        || buffer.indexes[2] > 0 || buffer.indexes[3] > 0;
                if (moveItem()) {
                    moveProgress -= step;
                    steps++;
                } else if (anyBuffered) {
                    // 有货但出口受阻时同样消费一个步长，保证 blockCount 严格按 moveTime 推进，
                    // 杜绝高帧率（如 144 FPS）每帧重复触发误报堵塞/提前溢出降级
                    moveProgress -= step;
                    steps++;
                } else {
                    moveProgress = Math.min(moveProgress, step);
                    break;
                }
            }
            if (steps == maxSteps && moveProgress > step) {
                moveProgress = step;
            }
        }

        /**
         * 每 moveTime 从输入方向公平轮询服务一个物品：
         * 若某输入方向当前出口受阻，自动顺延尝试其他有货输入方向，避免单路堵车饿死其余畅通通道；
         * 并严格先出队再调用目标 handleItem，杜绝同步重入破坏队头。
         *
         * @return 本次是否成功推进（转移或丢弃失效物品）
         */
        boolean moveItem() {
            // 空缓冲方向清除陈旧堵塞标记，防止停料后 UI 永久残留红警报
            for (int d = 0; d < 4; d++) {
                if (buffer.indexes[d] <= 0) {
                    blockCount[d] = 0;
                    mainBlocked[d] = false;
                    for (int o = 0; o < 4; o++) {
                        laneBlockCount[d][o] = 0;
                        laneBlocked[d][o] = false;
                    }
                }
            }

            int start = inputRobin[0] & 3;
            for (int n = 0; n < 4; n++) {
                int input = (start + n) & 3;
                if (buffer.indexes[input] <= 0) continue;

                // 防御性截断，避免异常存档导致缓冲越界
                if (buffer.indexes[input] > capacity) {
                    buffer.indexes[input] = capacity;
                }

                long raw = buffer.buffers[input][0];
                Item item = content.item(BufferItem.item(raw));
                if (item == null) {
                    // 丢弃已失效物品 ID，避免永久卡死队列头
                    popBufferHead(input);
                    inputRobin[0] = (input + 1) & 3;
                    return true;
                }

                int out = pickOutput(input, item);
                if (out == -1) continue;

                Building dest = nearby(cardinalToAngle(out));
                if (dest == null || dest.team != team) continue;

                int laneType = lanes[input][out];
                popBufferHead(input);
                inputRobin[0] = (input + 1) & 3;
                dest.handleItem(this, item);
                liveFlow.recordMove(input, out, laneType, item, Time.time);
                return true;
            }
            return false;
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
                    rrMain, rrOverflow, blockCount, mainBlocked,
                    laneBlockCount, laneBlocked
            );
        }

        // ---------- 实时流向与视图查询辅助 ----------

        public int getLane(int inDir, int outDir) {
            if (inDir < 0 || inDir >= 4 || outDir < 0 || outDir >= 4) return UniversalJunctionLogic.LANE_OFF;
            return UniversalJunctionLogic.clampLane(lanes[inDir][outDir]);
        }

        /** 多人安全修改单条通道：在副本上编码并通过 configure() 走官方同步管线 */
        public void setLaneAndSync(int inDir, int outDir, int laneType) {
            if (inDir < 0 || inDir >= 4 || outDir < 0 || outDir >= 4) return;
            int[][] next = UniversalJunctionLogic.copyLanes(lanes);
            next[inDir][outDir] = UniversalJunctionLogic.clampLane(laneType);
            configure(UniversalJunctionLogic.encodeConfig(next));
        }

        /** 多人安全套用预设：经 configure() 校验后再写入本机矩阵 */
        public void configurePreset(int preset) {
            int[][] next = UniversalJunctionLogic.copyLanes(lanes);
            UniversalJunctionLogic.applyPreset(next, preset);
            configure(UniversalJunctionLogic.encodeConfig(next));
        }

        /** 多人安全顺时针旋转 90° */
        public void configureRotateClockwise() {
            int[][] next = UniversalJunctionLogic.copyLanes(lanes);
            UniversalJunctionLogic.rotateClockwise(next);
            configure(UniversalJunctionLogic.encodeConfig(next));
        }

        public boolean isDisabled(int inDir) {
            return !UniversalJunctionLogic.hasAnyOutput(lanes, inDir);
        }

        public boolean isMainBlocked(int inDir) {
            return inDir >= 0 && inDir < 4 && mainBlocked[inDir];
        }

        /**
         * 查询指定内部传送带 (inDir -> outDir) 当前是否已堵塞：
         * 既覆盖调度器记录的逐通道堵塞/主送全堵，也在缓冲已空但目标仍满载拒收时通过实时探针立即识别。
         */
        public boolean isLaneBlocked(int inDir, int outDir) {
            if (inDir < 0 || inDir >= 4 || outDir < 0 || outDir >= 4) return false;
            int lane = getLane(inDir, outDir);
            if (lane == UniversalJunctionLogic.LANE_OFF) return false;
            if (laneBlocked[inDir][outDir]) return true;
            if (lane == UniversalJunctionLogic.LANE_MAIN && mainBlocked[inDir]) return true;

            Building near = neighborAt(outDir);
            if (near == null) return false;
            if (near.team != team) return true;

            // 实时目标探针：若距离上次成功送出已超过铜传送带间距(0.30s)，且目标此刻仍拒收该物品，直接判堵
            if (liveFlow.laneIdleTicks(inDir, outDir, Time.time) >= UniversalJunctionLogic.EXIT_STALL_DETECT_TICKS) {
                Item probe = peekBufferHead(inDir);
                if (probe == null) {
                    probe = liveFlow.recentLaneItem(inDir, outDir, Time.time, true);
                }
                if (probe != null && !near.acceptItem(this, probe)) {
                    return true;
                }
            }
            return false;
        }

        private Item peekBufferHead(int inDir) {
            if (inDir < 0 || inDir >= 4 || buffer.indexes[inDir] <= 0) return null;
            return content.item(BufferItem.item(buffer.buffers[inDir][0]));
        }

        /** 指定方向是否紧邻己方有效建筑 */
        public boolean hasFriendlyNeighbor(int dir) {
            Building near = neighborAt(dir);
            return near != null && near.team == team;
        }

        public Item recentInputItem(int inDir) {
            Item head = peekBufferHead(inDir);
            return head != null ? head : liveFlow.recentInputItem(inDir, Time.time);
        }

        public Item recentLaneItem(int inDir, int outDir, boolean fallbackToInput) {
            return liveFlow.recentLaneItem(inDir, outDir, Time.time, fallbackToInput);
        }

        /** 查询该内部传送带当前活跃运输中的真实物品（超过 0.75 秒无搬运则返回 null，避免停运后继续伪造流动） */
        public Item recentActiveLaneItem(int inDir, int outDir) {
            return liveFlow.recentActiveLaneItem(inDir, outDir, Time.time);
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
                for (int o = 0; o < 4; o++) {
                    laneBlockCount[i][o] = 0;
                    laneBlocked[i][o] = false;
                }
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

        /** 默认弹出 V5 轻量预览入口卡（开启直达工作台设置时点击方块直接进微距工作台）；关闭新界面时回退经典文本表 */
        @Override
        public void buildConfiguration(Table table) {
            if (Core.settings.getBool("universal-junction.newUI", true)) {
                if (Core.settings.getBool("universal-junction.directWorkbench", false)) {
                    table.clearChildren();
                    table.top();
                    UniversalJunctionDialog.openWorkbench(this);
                } else {
                    UniversalJunctionDialog.buildMiniCard(this, table);
                }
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
                        row.add(dirName(o)).width(30f).left().color(Color.lightGray);
                        row.image(Icon.rightSmall).size(14f).color(Color.gray).padRight(6f);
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
                        b.image(dirIcon(dir)).padRight(4f);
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
                    configurePreset(UniversalJunctionLogic.PRESET_STRAIGHT);
                    rebuildRows[0].run();
                }).size(74f, 32f).pad(2f);
                quick.button(Core.bundle.get("universal-junction.v5.presetEven"), () -> {
                    configurePreset(UniversalJunctionLogic.PRESET_EVEN);
                    rebuildRows[0].run();
                }).size(74f, 32f).pad(2f);
                quick.button(b -> {
                    b.image(Icon.rotateSmall).size(14f).padRight(4f);
                    b.add("90°");
                }, () -> {
                    configureRotateClockwise();
                    selIn[0] = UniversalJunctionLogic.rotateDirClockwise(selIn[0]);
                    rebuildRows[0].run();
                }).size(68f, 32f).pad(2f);
                quick.button(Core.bundle.get("universal-junction.v5.presetClear"), () -> {
                    configurePreset(UniversalJunctionLogic.PRESET_CLEAR);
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

        // ---------- 大地图选中/悬停实时流向微标（蓝=当前进料，橙黄=当前出料） ----------

        @Override
        public void drawSelect() {
            super.drawSelect();
            float now = Time.time;
            for (int d = 0; d < 4; d++) {
                boolean hasIn = buffer.indexes[d] > 0 || liveFlow.hasActiveInbound(d, now);
                boolean hasOut = liveFlow.hasActiveOutbound(d, now);
                if (!hasIn && !hasOut) continue;

                int angle = cardinalToAngle(d);
                float nx = Geometry.d4x[angle];
                float ny = Geometry.d4y[angle];
                float ax = x + nx * tilesize * 0.64f;
                float ay = y + ny * tilesize * 0.64f;
                float outRot = angle * 90f;
                float inRot = outRot + 180f;

                if (hasIn && hasOut) {
                    // 同侧同时存在进出（例如原路回流或双向对流）时沿边轻微并排错开，互不遮挡
                    float tx = -ny * 2.1f;
                    float ty = nx * 2.1f;
                    drawFlowArrow(ax + tx, ay + ty, 2.15f, inRot, COL_FLOW_IN);
                    drawFlowArrow(ax - tx, ay - ty, 2.15f, outRot, COL_FLOW_OUT);
                } else if (hasIn) {
                    drawFlowArrow(ax, ay, 2.7f, inRot, COL_FLOW_IN);
                } else {
                    drawFlowArrow(ax, ay, 2.7f, outRot, COL_FLOW_OUT);
                }
            }
            Draw.color();
        }

        private void drawFlowArrow(float px, float py, float radius, float rotation, Color color) {
            Draw.color(Color.black, 0.45f);
            Fill.poly(px, py, 3, radius + 0.65f, rotation);
            Draw.color(color, 0.94f);
            Fill.poly(px, py, 3, radius, rotation);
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
