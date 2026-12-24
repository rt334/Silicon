package silicon.world.blocks.distribution;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 万向交叉器 V5「内部传送带」纯逻辑、路由调度、历史迁移与曲线几何引擎。
 * <p>
 * 刻意不依赖 Arc 场景节点、纹理或世界实体，以便在无头环境与单元测试中 100% 独立验证：
 * <ul>
 *   <li>方向编码约定（标准方位）：{@code 0=上(北), 1=右(东), 2=下(南), 3=左(西)}；</li>
 *   <li>极简三态直连通道：{@link #LANE_OFF} (0=关闭)、{@link #LANE_MAIN} (1=主送，多条自动轮询均分)、
 *       {@link #LANE_OVERFLOW} (2=溢流，主送全满/不可用时自动导流，空出即刻回切)；</li>
 *   <li>4 套高频拓扑预设：直穿、四向均分（默认放置态，不原路回流）、90° 顺时针旋转、清空；</li>
 *   <li>旧版无损迁移：兼容 {@code v1/v2} 存档权重矩阵与 16/20 整数配置字符串自动转换；</li>
 *   <li>新旧配置编解码：紧凑格式 {@code "L:0111101111011110"}（18 字符）与旧格式互容；</li>
 *   <li>内部弯曲传送带二次贝塞尔曲线、人字纹切线方向、物资沿线槽位与 3×3 微距舞台命中测试。</li>
 * </ul>
 */
public final class UniversalJunctionLogic {
    public static final int DIR_UP = 0;
    public static final int DIR_RIGHT = 1;
    public static final int DIR_DOWN = 2;
    public static final int DIR_LEFT = 3;

    /** 内部传送带三态：关闭 / 主送 / 溢流 */
    public static final int LANE_OFF = 0;
    public static final int LANE_MAIN = 1;
    public static final int LANE_OVERFLOW = 2;

    /** 主送持续满载多少次尝试后触发溢流导流（15×1.2=18 tick ≈ 0.30 秒，高于铜传送带 14.3 tick 间隔以防误溢流） */
    public static final int BLOCK_THRESHOLD = 15;

    /** 实时来料视觉记忆时长（单位 tick，60 tick/s → 3.0 秒，用于来料卡标牌与打开预选） */
    public static final float LIVE_ITEM_MEMORY_TICKS = 180f;

    /** 传送带带面活跃流动窗口（单位 tick，0.75 秒内确实有物品经过才持续滚动带面物品） */
    public static final float LIVE_FLOW_ACTIVE_TICKS = 45f;

    /** 单出口实时拒收停滞判定时长（18 tick ≈ 0.30 秒，高于铜传送带 14.3 tick 正常间距以防闪烁） */
    public static final float EXIT_STALL_DETECT_TICKS = 18f;

    /** 四个标准方向的单位向量（画布 y 向上坐标系：上=(0,1), 右=(1,0), 下=(0,-1), 左=(-1,0)） */
    public static final float[] DIR_DX = {0f, 1f, 0f, -1f};
    public static final float[] DIR_DY = {1f, 0f, -1f, 0f};

    /** 预设下标：0=直穿, 1=四向均分(默认), 2=清空 */
    public static final int PRESET_STRAIGHT = 0;
    public static final int PRESET_EVEN = 1;
    public static final int PRESET_CLEAR = 2;

    /** 紧凑配置前缀 */
    public static final String COMPACT_PREFIX = "L:";

    /** 3×3 微距舞台命中结果常量 */
    public static final int HIT_NONE = -2;
    public static final int HIT_CENTER = -1;

    /** 自定义模板持久化限制 */
    public static final int MAX_CUSTOM_TEMPLATES = 12;
    public static final int MAX_TEMPLATE_NAME_LEN = 24;

    /** 持久化自定义模板条目（不可变值对象） */
    public static final class CustomTemplate {
        public final String name;
        public final String config;

        public CustomTemplate(String name, String config) {
            this.name = name;
            this.config = config;
        }
    }

    private UniversalJunctionLogic() {
    }

    public static int clampLane(int lane) {
        if (lane <= LANE_OFF) return LANE_OFF;
        if (lane >= LANE_OVERFLOW) return LANE_OVERFLOW;
        return LANE_MAIN;
    }

    /** 方向顺时针旋转 90°：上(0)→右(1)→下(2)→左(3)→上(0) */
    public static int rotateDirClockwise(int dir) {
        return (dir + 1) & 3;
    }

    /** 对向方向：上↔下、右↔左 */
    public static int oppositeDir(int dir) {
        return (dir + 2) & 3;
    }

    /** 轻点循环三态：关 → 主送 → 溢流 → 关 */
    public static int nextLaneCycle(int current) {
        switch (clampLane(current)) {
            case LANE_OFF: return LANE_MAIN;
            case LANE_MAIN: return LANE_OVERFLOW;
            default: return LANE_OFF;
        }
    }

    // ---------- 预设与矩阵变换 ----------

    /** 创建默认放置态：四向均分（每个方向向其余 3 个方向主送，不原路回流） */
    public static int[][] createDefaultLanes() {
        int[][] lanes = new int[4][4];
        applyPreset(lanes, PRESET_EVEN);
        return lanes;
    }

    /**
     * 套用内置拓扑预设到目标 4×4 通道矩阵：
     * <ul>
     *   <li>{@link #PRESET_STRAIGHT}：十字直穿（上→下、右→左、下→上、左→右 为主送）；</li>
     *   <li>{@link #PRESET_EVEN}：四向均分（每个方向向其余 3 个方向为主送，不原路回流）；</li>
     *   <li>{@link #PRESET_CLEAR}：全部关闭。</li>
     * </ul>
     */
    public static void applyPreset(int[][] lanes, int preset) {
        if (lanes == null || lanes.length < 4) return;
        for (int in = 0; in < 4; in++) {
            Arrays.fill(lanes[in], LANE_OFF);
        }
        if (preset == PRESET_STRAIGHT) {
            for (int in = 0; in < 4; in++) {
                lanes[in][oppositeDir(in)] = LANE_MAIN;
            }
        } else if (preset == PRESET_EVEN) {
            for (int in = 0; in < 4; in++) {
                for (int out = 0; out < 4; out++) {
                    if (out != in) lanes[in][out] = LANE_MAIN;
                }
            }
        }
    }

    /** 将 4×4 内部传送带矩阵就地顺时针旋转 90°（连续调用 4 次严格还原） */
    public static void rotateClockwise(int[][] lanes) {
        transformLanes(lanes, new int[]{DIR_RIGHT, DIR_DOWN, DIR_LEFT, DIR_UP});
    }

    /**
     * 按方向映射表 {@code dirMap[oldDir] = newDir} 就地变换 4×4 内部传送带矩阵
     * （同时支持蓝图任意旋转与水平/垂直镜像翻转）。
     */
    public static void transformLanes(int[][] lanes, int[] dirMap) {
        if (lanes == null || lanes.length < 4 || dirMap == null || dirMap.length < 4) return;
        int[][] next = new int[4][4];
        for (int in = 0; in < 4; in++) {
            int nin = dirMap[in] & 3;
            for (int out = 0; out < 4; out++) {
                next[nin][dirMap[out] & 3] = clampLane(lanes[in][out]);
            }
        }
        for (int in = 0; in < 4; in++) {
            System.arraycopy(next[in], 0, lanes[in], 0, 4);
        }
    }

    /** 将单位坐标偏移 (dx, dy) 还原为标准方位（0=上 1=右 2=下 3=左），无效时返回 -1 */
    public static int vectorToDir(int dx, int dy) {
        if (dx == 0 && dy > 0) return DIR_UP;
        if (dx > 0 && dy == 0) return DIR_RIGHT;
        if (dx == 0 && dy < 0) return DIR_DOWN;
        if (dx < 0 && dy == 0) return DIR_LEFT;
        return -1;
    }

    /** 深拷贝 4×4 通道矩阵 */
    public static int[][] copyLanes(int[][] lanes) {
        int[][] copy = new int[4][4];
        if (lanes == null) return copy;
        for (int in = 0; in < 4; in++) {
            for (int out = 0; out < 4; out++) {
                copy[in][out] = clampLane(lanes[in][out]);
            }
        }
        return copy;
    }

    /** 复制 16 格一维快照 */
    public static int[] snapshot(int[][] lanes) {
        int[] out = new int[16];
        for (int in = 0; in < 4; in++) {
            for (int o = 0; o < 4; o++) {
                out[in * 4 + o] = clampLane(lanes[in][o]);
            }
        }
        return out;
    }

    /** 恢复 16 格快照 */
    public static void restore(int[][] lanes, int[] snap) {
        if (lanes == null || snap == null || snap.length != 16) return;
        for (int in = 0; in < 4; in++) {
            for (int o = 0; o < 4; o++) {
                lanes[in][o] = clampLane(snap[in * 4 + o]);
            }
        }
    }

    // ---------- 状态查询与统计 ----------

    /** 某来料方向是否已启用至少一条输出通道（用于 acceptItem 入口快速过滤） */
    public static boolean hasAnyOutput(int[][] lanes, int in) {
        if (in < 0 || in >= 4) return false;
        for (int o = 0; o < 4; o++) {
            if (clampLane(lanes[in][o]) != LANE_OFF) return true;
        }
        return false;
    }

    /** 统计某来料方向指定类型的通道数量 */
    public static int countLanes(int[][] lanes, int in, int laneType) {
        if (in < 0 || in >= 4) return 0;
        int target = clampLane(laneType);
        int count = 0;
        for (int o = 0; o < 4; o++) {
            if (clampLane(lanes[in][o]) == target) count++;
        }
        return count;
    }

    /** 统计全矩阵已启用的内部传送带总数 */
    public static int countAllActiveLanes(int[][] lanes) {
        int count = 0;
        for (int in = 0; in < 4; in++) {
            for (int o = 0; o < 4; o++) {
                if (clampLane(lanes[in][o]) != LANE_OFF) count++;
            }
        }
        return count;
    }

    /** 统计全矩阵中指定通道类型的总数（用于自定义模板摘要展示） */
    public static int countAllLanesOfType(int[][] lanes, int laneType) {
        if (lanes == null || lanes.length < 4) return 0;
        int target = clampLane(laneType);
        int count = 0;
        for (int in = 0; in < 4; in++) {
            for (int o = 0; o < 4; o++) {
                if (clampLane(lanes[in][o]) == target) count++;
            }
        }
        return count;
    }

    /** 返回某输出边在所有 4 个输入中最强的输出角色：MAIN 优先于 OVERFLOW 优先于 OFF（供大地图微标使用） */
    public static int dominantOutgoingLane(int[][] lanes, int out) {
        if (out < 0 || out >= 4) return LANE_OFF;
        int best = LANE_OFF;
        for (int in = 0; in < 4; in++) {
            int l = clampLane(lanes[in][out]);
            if (l == LANE_MAIN) return LANE_MAIN;
            if (l == LANE_OVERFLOW) best = LANE_OVERFLOW;
        }
        return best;
    }

    // ---------- 核心三态路由调度器（纯函数，可直接单元测试） ----------

    /**
     * 三态路由调度决策状态与执行器：
     * <ol>
     *   <li>优先在当前来料方向的所有 {@link #LANE_MAIN} 出口中按 {@code rrMain} 轮询寻找可接收目标；
     *       找到后立即清零阻塞计数、解除堵塞标志、推进轮询指针并返回该出口；</li>
     *   <li>若所有 {@link #LANE_MAIN} 出口均不存在/为异队（无可用目标），且存在 {@link #LANE_OVERFLOW} 出口，
     *       立即转向溢流出口轮询；</li>
     *   <li>若 {@link #LANE_MAIN} 出口存在但全部暂时满载：等待 {@link #BLOCK_THRESHOLD} 次后（防单帧抖动），
     *       立刻标记 {@code mainBlocked[in] = true} 并经 {@link #LANE_OVERFLOW} 轮询输出；</li>
     *   <li>一旦任意 {@link #LANE_MAIN} 出口在后续 tick 恢复空闲，第 1 步会在下一刻立刻命中并瞬时切回主送。</li>
     * </ol>
     *
     * @param lanes        4×4 通道矩阵
     * @param input        来料方向 (0..3)
     * @param destExists   长度为 4 的数组：各出口是否存在己方有效建筑
     * @param destAccepts  长度为 4 的数组：各出口此刻是否能接收该物品
     * @param rrMain       长度为 4 的主送轮询指针（就地更新）
     * @param rrOverflow   长度为 4 的溢流轮询指针（就地更新）
     * @param blockCount   长度为 4 的主送连续满载计数（就地更新）
     * @param mainBlocked  长度为 4 的主送堵塞标记（就地更新，供 UI 堵塞动画读取）
     * @return 选中的输出方向 (0..3)，全部不可输出时返回 {@code -1}
     */
    public static int pickOutput(int[][] lanes, int input,
                                 boolean[] destExists, boolean[] destAccepts,
                                 int[] rrMain, int[] rrOverflow,
                                 int[] blockCount, boolean[] mainBlocked) {
        return pickOutput(lanes, input, destExists, destAccepts, rrMain, rrOverflow, blockCount, mainBlocked, null, null);
    }

    /**
     * 扩展版三态路由调度器：额外维护逐通道堵塞状态 {@code laneBlocked[input][out]}，
     * 即使存在多条主送（其中一条堵死、另一条畅通）或溢流出口本身满载，也能精确识别出具体哪条出口已堵塞。
     */
    public static int pickOutput(int[][] lanes, int input,
                                 boolean[] destExists, boolean[] destAccepts,
                                 int[] rrMain, int[] rrOverflow,
                                 int[] blockCount, boolean[] mainBlocked,
                                 int[][] laneBlockCount, boolean[][] laneBlocked) {
        if (input < 0 || input >= 4) return -1;
        int[] row = lanes[input];
        int[] lbc = laneBlockCount != null ? laneBlockCount[input] : null;
        boolean[] lb = laneBlocked != null ? laneBlocked[input] : null;

        boolean hasMainCfg = false;
        boolean anyMainDest = false;

        // 1. 优先尝试所有主送出口（轮询均分，且主送一恢复立刻切回）
        for (int n = 0; n < 4; n++) {
            int d = (rrMain[input] + n) & 3;
            if (clampLane(row[d]) != LANE_MAIN) continue;
            hasMainCfg = true;
            if (!destExists[d]) {
                if (lbc != null) lbc[d] = 0;
                if (lb != null) lb[d] = true;
                continue;
            }
            anyMainDest = true;
            if (destAccepts[d]) {
                blockCount[input] = 0;
                mainBlocked[input] = false;
                if (lbc != null) lbc[d] = 0;
                if (lb != null) lb[d] = false;
                rrMain[input] = (d + 1) & 3;
                return d;
            } else {
                if (lbc != null && lb != null) {
                    if (lbc[d] < BLOCK_THRESHOLD) lbc[d]++;
                    if (lbc[d] >= BLOCK_THRESHOLD) lb[d] = true;
                }
            }
        }

        // 检查是否配置了任何溢流出口
        boolean hasOverflowCfg = false;
        for (int d = 0; d < 4; d++) {
            if (clampLane(row[d]) == LANE_OVERFLOW) {
                hasOverflowCfg = true;
                break;
            }
        }

        // 2. 判定是否允许转入溢流
        boolean allowOverflow;
        if (!hasMainCfg) {
            // 未配主送，直接走溢流
            mainBlocked[input] = false;
            blockCount[input] = 0;
            allowOverflow = hasOverflowCfg;
        } else if (!anyMainDest) {
            // 主送方向没有己方目标方块：立即转溢流
            mainBlocked[input] = true;
            blockCount[input] = 0;
            allowOverflow = hasOverflowCfg;
        } else {
            // 主送目标存在但暂时全满：累积至防抖阈值后切溢流
            if (blockCount[input] < BLOCK_THRESHOLD) {
                blockCount[input]++;
            }
            boolean clogged = blockCount[input] >= BLOCK_THRESHOLD;
            mainBlocked[input] = clogged;
            allowOverflow = clogged && hasOverflowCfg;
        }

        if (!allowOverflow) return -1;

        // 3. 在溢流出口中按轮询寻址输出
        for (int n = 0; n < 4; n++) {
            int d = (rrOverflow[input] + n) & 3;
            if (clampLane(row[d]) != LANE_OVERFLOW) continue;
            if (!destExists[d]) {
                if (lbc != null) lbc[d] = 0;
                if (lb != null) lb[d] = true;
                continue;
            }
            if (!destAccepts[d]) {
                if (lbc != null && lb != null) {
                    if (lbc[d] < BLOCK_THRESHOLD) lbc[d]++;
                    if (lbc[d] >= BLOCK_THRESHOLD) lb[d] = true;
                }
                continue;
            }
            if (lbc != null) lbc[d] = 0;
            if (lb != null) lb[d] = false;
            rrOverflow[input] = (d + 1) & 3;
            return d;
        }

        return -1;
    }

    /** 公平轮询选择下一个待服务的有货输入方向 */
    public static int pickInput(int[] bufferCounts, int[] inputRobinHolder) {
        int start = inputRobinHolder[0] & 3;
        for (int n = 0; n < 4; n++) {
            int i = (start + n) & 3;
            if (bufferCounts[i] > 0) {
                inputRobinHolder[0] = (i + 1) & 3;
                return i;
            }
        }
        return -1;
    }

    // ---------- 旧版无损迁移与紧凑编解码 ----------

    /**
     * 将旧版 {@code v1/v2} 的 4×4 数值权重矩阵（0~4）无损转换为 V5 三态通道矩阵：
     * <ul>
     *   <li>每行中最大的非零权重档位 → {@link #LANE_MAIN}；</li>
     *   <li>每行中其余较低的非零权重档位 → {@link #LANE_OVERFLOW}；</li>
     *   <li>{@code 0} → {@link #LANE_OFF}。</li>
     * </ul>
     */
    public static void migrateWeightsToLanes(int[][] oldWeights, int[][] outLanes) {
        for (int in = 0; in < 4; in++) {
            int maxW = 0;
            for (int out = 0; out < 4; out++) {
                int w = Math.max(0, Math.min(4, oldWeights[in][out]));
                if (w > maxW) maxW = w;
            }
            for (int out = 0; out < 4; out++) {
                int w = Math.max(0, Math.min(4, oldWeights[in][out]));
                if (w <= 0) {
                    outLanes[in][out] = LANE_OFF;
                } else if (w == maxW) {
                    outLanes[in][out] = LANE_MAIN;
                } else {
                    outLanes[in][out] = LANE_OVERFLOW;
                }
            }
        }
    }

    /** 将三态矩阵映射回旧版 0~4 权重（仅供旧版滑块界面回退显示用：MAIN→4, OVERFLOW→2, OFF→0） */
    public static int laneToLegacyWeight(int lane) {
        switch (clampLane(lane)) {
            case LANE_MAIN: return 4;
            case LANE_OVERFLOW: return 2;
            default: return 0;
        }
    }

    /** 序列化为超紧凑配置字符串 {@code "L:0111101111011110"}（18 字符） */
    public static String encodeConfig(int[][] lanes) {
        StringBuilder sb = new StringBuilder(18);
        sb.append(COMPACT_PREFIX);
        for (int in = 0; in < 4; in++) {
            for (int out = 0; out < 4; out++) {
                sb.append(clampLane(lanes[in][out]));
            }
        }
        return sb.toString();
    }

    /**
     * 解析配置字符串到目标矩阵：
     * <ul>
     *   <li>新格式：{@code "L:"} + 16 位 {@code 0/1/2}；</li>
     *   <li>旧格式兼容：16 或 20 个逗号分隔整数（0~4），自动经 {@link #migrateWeightsToLanes} 无损转换；</li>
     *   <li>畸形输入安全忽略并返回 {@code false}。</li>
     * </ul>
     */
    public static boolean decodeConfig(String raw, int[][] outLanes) {
        if (raw == null || outLanes == null || outLanes.length < 4) return false;
        String s = raw.trim();
        if (s.startsWith(COMPACT_PREFIX)) {
            String body = s.substring(COMPACT_PREFIX.length());
            if (body.length() != 16) return false;
            int[][] parsed = new int[4][4];
            for (int idx = 0; idx < 16; idx++) {
                char c = body.charAt(idx);
                if (c < '0' || c > '2') return false;
                parsed[idx / 4][idx % 4] = c - '0';
            }
            for (int i = 0; i < 4; i++) {
                System.arraycopy(parsed[i], 0, outLanes[i], 0, 4);
            }
            return true;
        }

        // 兼容旧版 16 / 20 逗号分隔整数格式
        String[] parts = s.split(",");
        if (parts.length != 16 && parts.length != 20) return false;
        int[][] oldW = new int[4][4];
        try {
            for (int i = 0; i < 4; i++) {
                for (int j = 0; j < 4; j++) {
                    int v = Integer.parseInt(parts[i * 4 + j].trim());
                    oldW[i][j] = Math.max(0, Math.min(4, v));
                }
            }
        } catch (NumberFormatException e) {
            return false;
        }
        migrateWeightsToLanes(oldW, outLanes);
        return true;
    }

    // ---------- 自定义模板清洗与序列化（零外部依赖，跨存档持久保存） ----------

    /** 清洗模板名称：去除换行/制表符与首尾空白，并钳制长度上限 */
    public static String sanitizeTemplateName(String raw) {
        if (raw == null) return "";
        String cleaned = raw.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ').trim();
        if (cleaned.length() > MAX_TEMPLATE_NAME_LEN) {
            cleaned = cleaned.substring(0, MAX_TEMPLATE_NAME_LEN).trim();
        }
        return cleaned;
    }

    /** 校验并归一化配置字符串为标准紧凑格式 {@code "L:..."}；非法时返回 {@code null} */
    public static String normalizeConfig(String raw) {
        int[][] tmp = new int[4][4];
        if (!decodeConfig(raw, tmp)) return null;
        return encodeConfig(tmp);
    }

    /**
     * 解析持久化自定义模板字符串（每行 {@code name\tL:16位}）。
     * 自动过滤空行、损坏行、非法配置与重复名称（忽略大小写），上限 {@link #MAX_CUSTOM_TEMPLATES}。
     */
    public static List<CustomTemplate> parseTemplates(String serialized) {
        List<CustomTemplate> result = new ArrayList<>();
        if (serialized == null || serialized.isEmpty()) return result;
        String[] lines = serialized.split("\n");
        for (String line : lines) {
            if (result.size() >= MAX_CUSTOM_TEMPLATES) break;
            if (line == null || line.isEmpty()) continue;
            int tab = line.indexOf('\t');
            if (tab <= 0 || tab >= line.length() - 1) continue;
            String name = sanitizeTemplateName(line.substring(0, tab));
            String cfg = normalizeConfig(line.substring(tab + 1));
            if (name.isEmpty() || cfg == null) continue;
            boolean dup = false;
            String key = name.toLowerCase(Locale.ROOT);
            for (CustomTemplate existing : result) {
                if (existing.name.toLowerCase(Locale.ROOT).equals(key)) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                result.add(new CustomTemplate(name, cfg));
            }
        }
        return result;
    }

    /** 将自定义模板列表序列化为紧凑的多行存储串 */
    public static String serializeTemplates(List<CustomTemplate> templates) {
        if (templates == null || templates.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int written = 0;
        for (CustomTemplate tpl : templates) {
            if (written >= MAX_CUSTOM_TEMPLATES) break;
            if (tpl == null) continue;
            String name = sanitizeTemplateName(tpl.name);
            String cfg = normalizeConfig(tpl.config);
            if (name.isEmpty() || cfg == null) continue;
            if (written > 0) sb.append('\n');
            sb.append(name).append('\t').append(cfg);
            written++;
        }
        return sb.toString();
    }

    // ---------- 零分配 16 槽实时流向环形缓存（纯逻辑模型） ----------

    /**
     * 固定 16 槽实时物品流观测器：
     * 记录实际经手物品的进/出方向、通道类型与时间戳，零堆内存分配，供 UI 实时驱动带面物品滚动。
     */
    public static final class LiveFlowTracker<T> {
        public static final int RING_SIZE = 16;

        public final Object[] ringItem = new Object[RING_SIZE];
        public final byte[] ringIn = new byte[RING_SIZE];
        public final byte[] ringOut = new byte[RING_SIZE];
        public final byte[] ringLane = new byte[RING_SIZE];
        public final float[] ringTime = new float[RING_SIZE];
        public int ringHead = 0;

        /** 各来料方向最近经手的物品及时间 */
        public final Object[] lastInItem = new Object[4];
        public final float[] lastInTime = new float[4];

        /** 各出料方向最近真实送出物品的时间 */
        public final float[] lastOutTime = new float[4];

        /** 每条 (in, out) 传送带最近经手的物品及时间 */
        public final Object[][] lastLaneItem = new Object[4][4];
        public final float[][] lastLaneTime = new float[4][4];

        public LiveFlowTracker() {
            clear();
        }

        public void clear() {
            Arrays.fill(ringItem, null);
            Arrays.fill(ringTime, -9999f);
            Arrays.fill(lastInItem, null);
            Arrays.fill(lastInTime, -9999f);
            Arrays.fill(lastOutTime, -9999f);
            for (int i = 0; i < 4; i++) {
                Arrays.fill(lastLaneItem[i], null);
                Arrays.fill(lastLaneTime[i], -9999f);
            }
            ringHead = 0;
        }

        /** 记录一次真实入料（即使暂时排队未输出，也能立即在来料卡看到物品） */
        public void recordInbound(int inDir, T item, float now) {
            if (inDir < 0 || inDir >= 4 || item == null) return;
            lastInItem[inDir] = item;
            lastInTime[inDir] = now;
        }

        /** 记录一次真实输出搬运（零对象分配覆盖写入环形槽） */
        public void recordMove(int inDir, int outDir, int laneType, T item, float now) {
            if (inDir < 0 || inDir >= 4 || outDir < 0 || outDir >= 4 || item == null) return;
            int idx = ringHead;
            ringItem[idx] = item;
            ringIn[idx] = (byte) inDir;
            ringOut[idx] = (byte) outDir;
            ringLane[idx] = (byte) clampLane(laneType);
            ringTime[idx] = now;
            ringHead = (idx + 1) & (RING_SIZE - 1);

            lastInItem[inDir] = item;
            lastInTime[inDir] = now;
            lastOutTime[outDir] = now;
            lastLaneItem[inDir][outDir] = item;
            lastLaneTime[inDir][outDir] = now;
        }

        /** 查询某来料方向当前是否处于活跃入料窗口内（0.75 秒内有真实物品进入） */
        public boolean hasActiveInbound(int inDir, float now) {
            if (inDir < 0 || inDir >= 4) return false;
            if (lastInItem[inDir] == null) return false;
            float elapsed = now - lastInTime[inDir];
            return elapsed >= 0f && elapsed <= LIVE_FLOW_ACTIVE_TICKS;
        }

        /** 查询某出料方向当前是否处于活跃出料窗口内（0.75 秒内有真实物品送出） */
        public boolean hasActiveOutbound(int outDir, float now) {
            if (outDir < 0 || outDir >= 4) return false;
            float elapsed = now - lastOutTime[outDir];
            return elapsed >= 0f && elapsed <= LIVE_FLOW_ACTIVE_TICKS;
        }

        /** 查询某来料方向在记忆窗口内的最近真实物品（超时返回 null） */
        @SuppressWarnings("unchecked")
        public T recentInputItem(int inDir, float now) {
            if (inDir < 0 || inDir >= 4) return null;
            if (lastInItem[inDir] == null) return null;
            if (now - lastInTime[inDir] > LIVE_ITEM_MEMORY_TICKS) return null;
            return (T) lastInItem[inDir];
        }

        /** 查询某条内部传送带最近真实流过的物品；若该带暂未命中，则按需回落至该来料方向最近入料 */
        @SuppressWarnings("unchecked")
        public T recentLaneItem(int inDir, int outDir, float now, boolean fallbackToInput) {
            if (inDir < 0 || inDir >= 4 || outDir < 0 || outDir >= 4) return null;
            if (lastLaneItem[inDir][outDir] != null && now - lastLaneTime[inDir][outDir] <= LIVE_ITEM_MEMORY_TICKS) {
                return (T) lastLaneItem[inDir][outDir];
            }
            return fallbackToInput ? recentInputItem(inDir, now) : null;
        }

        /** 查询某条内部传送带当前是否正处于活跃运输窗口内（0.75 秒内有真实搬运），用于驱动带面物品流动 */
        @SuppressWarnings("unchecked")
        public T recentActiveLaneItem(int inDir, int outDir, float now) {
            if (inDir < 0 || inDir >= 4 || outDir < 0 || outDir >= 4) return null;
            if (lastLaneItem[inDir][outDir] == null) return null;
            float elapsed = now - lastLaneTime[inDir][outDir];
            if (elapsed < 0f || elapsed > LIVE_FLOW_ACTIVE_TICKS) return null;
            return (T) lastLaneItem[inDir][outDir];
        }

        /** 返回某条通道距离上次真实送出物品已过去多少 tick（从未送出则返回极大值） */
        public float laneIdleTicks(int inDir, int outDir, float now) {
            if (inDir < 0 || inDir >= 4 || outDir < 0 || outDir >= 4) return Float.MAX_VALUE;
            if (lastLaneItem[inDir][outDir] == null) return Float.MAX_VALUE;
            return Math.max(0f, now - lastLaneTime[inDir][outDir]);
        }

        /** 智能挑选最值得打开工作台时自动预选的来料方向：优先最近刚有货流过的方向，否则返回 -1 */
        public int mostRecentActiveInput(float now) {
            int best = -1;
            float bestTime = -9999f;
            for (int d = 0; d < 4; d++) {
                if (lastInItem[d] != null && now - lastInTime[d] <= LIVE_ITEM_MEMORY_TICKS && lastInTime[d] > bestTime) {
                    bestTime = lastInTime[d];
                    best = d;
                }
            }
            return best;
        }
    }

    // ---------- 内部弯曲传送带曲线与微距舞台几何 ----------

    /** 二次贝塞尔求值 */
    public static float quadBezier(float p0, float p1, float p2, float t) {
        float u = 1f - t;
        return u * u * p0 + 2f * u * t * p1 + t * t * p2;
    }

    /** 二次贝塞尔一阶导数（供履带人字纹朝向使用） */
    public static float quadBezierDeriv(float p0, float p1, float p2, float t) {
        return 2f * (1f - t) * (p1 - p0) + 2f * t * (p2 - p1);
    }

    /**
     * 计算某方向内部传送带端点的侧向微偏移：
     * - 当在全景模式同时绘制反向通道（如 上→下 与 下→上）时，采用轻微双轨错位，避免履带完全重合。
     */
    public static float laneLateralOffset(int inDir, int outDir, boolean panoramaMode, float halfTrack) {
        if (!panoramaMode || inDir == outDir) return 0f;
        // 对向直穿时按方向微移形成双车道
        if (oppositeDir(inDir) == outDir) {
            return (inDir == DIR_UP || inDir == DIR_RIGHT) ? halfTrack : -halfTrack;
        }
        return 0f;
    }

    /**
     * 3×3 微距舞台矩形命中测试：
     * 判定点 (lx, ly) 是否落在中心矩形或四周方向卡片矩形内。
     *
     * @param cx          舞台中心 X
     * @param cy          舞台中心 Y
     * @param centerHalf  中心交叉器半宽/半高
     * @param cardOffset  四周卡片中心距舞台中心的距离
     * @param cardHalfW   卡片半宽
     * @param cardHalfH   卡片半高
     * @return {@link #HIT_CENTER} (-1) 表示中央交叉器，{@code 0..3} 表示上/右/下/左卡片，{@link #HIT_NONE} (-2) 未命中
     */
    public static int hitTestMacroStage(float lx, float ly,
                                        float cx, float cy, float centerHalf,
                                        float cardOffset, float cardHalfW, float cardHalfH) {
        // 先判四周卡片（浮起时可能有轻微边缘靠近中心）
        for (int d = 0; d < 4; d++) {
            float sx = cx + DIR_DX[d] * cardOffset;
            float sy = cy + DIR_DY[d] * cardOffset;
            if (Math.abs(lx - sx) <= cardHalfW && Math.abs(ly - sy) <= cardHalfH) {
                return d;
            }
        }
        if (Math.abs(lx - cx) <= centerHalf && Math.abs(ly - cy) <= centerHalf) {
            return HIT_CENTER;
        }
        return HIT_NONE;
    }

    /**
     * 判定点击在非选中方向卡片的底部 `[主 | 溢 | 关]` 切换条中的哪一个按钮。
     *
     * @return {@link #LANE_MAIN} (1)、{@link #LANE_OVERFLOW} (2)、{@link #LANE_OFF} (0)，若不在底部条内返回 {@code -1}
     */
    public static int hitTestLaneStrip(float lx, float ly,
                                       float cardCx, float cardCy,
                                       float cardHalfW, float cardHalfH,
                                       float stripHeight) {
        float left = cardCx - cardHalfW;
        float right = cardCx + cardHalfW;
        float bottom = cardCy - cardHalfH;
        float stripTop = bottom + stripHeight;
        if (lx < left || lx > right || ly < bottom || ly > stripTop) {
            return -1;
        }
        float frac = (lx - left) / (right - left);
        if (frac < 1f / 3f) return LANE_MAIN;
        if (frac < 2f / 3f) return LANE_OVERFLOW;
        return LANE_OFF;
    }
}
