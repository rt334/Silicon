import silicon.world.blocks.distribution.UniversalJunctionLogic;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 万向交叉器 V5 纯逻辑与几何单元测试（无头独立可运行，零 Arc/Mindustry 运行时依赖）。
 *
 * 用法：
 *   javac --release 17 -d /tmp/uj_test src/silicon/world/blocks/distribution/UniversalJunctionLogic.java tests/UniversalJunctionUiLogicTest.java
 *   java -cp /tmp/uj_test UniversalJunctionUiLogicTest
 */
public class UniversalJunctionUiLogicTest {
    private static int pass = 0;
    private static int total = 0;

    private static void check(String name, boolean cond, String detail) {
        total++;
        if (cond) {
            pass++;
            System.out.println("  [PASS] " + name);
        } else {
            System.out.println("  [FAIL] " + name + (detail.isEmpty() ? "" : " :: " + detail));
        }
    }

    public static void main(String[] args) {
        // 1. 默认态与三态循环
        int[][] def = UniversalJunctionLogic.createDefaultLanes();
        boolean defOk = true;
        for (int in = 0; in < 4; in++) {
            for (int out = 0; out < 4; out++) {
                int expect = (in == out) ? UniversalJunctionLogic.LANE_OFF : UniversalJunctionLogic.LANE_MAIN;
                if (def[in][out] != expect) defOk = false;
            }
        }
        check("默认放置态为四向均分且不原路回流", defOk, "");
        check("三态循环 OFF -> MAIN -> OVERFLOW -> OFF",
                UniversalJunctionLogic.nextLaneCycle(UniversalJunctionLogic.LANE_OFF) == UniversalJunctionLogic.LANE_MAIN
                        && UniversalJunctionLogic.nextLaneCycle(UniversalJunctionLogic.LANE_MAIN) == UniversalJunctionLogic.LANE_OVERFLOW
                        && UniversalJunctionLogic.nextLaneCycle(UniversalJunctionLogic.LANE_OVERFLOW) == UniversalJunctionLogic.LANE_OFF,
                "");

        // 2. 预设与 90° 旋转拓扑正确性
        int[][] lanes = new int[4][4];
        UniversalJunctionLogic.applyPreset(lanes, UniversalJunctionLogic.PRESET_STRAIGHT);
        check("直穿预设：上->下, 右->左, 下->上, 左->右",
                lanes[0][2] == UniversalJunctionLogic.LANE_MAIN
                        && lanes[1][3] == UniversalJunctionLogic.LANE_MAIN
                        && lanes[2][0] == UniversalJunctionLogic.LANE_MAIN
                        && lanes[3][1] == UniversalJunctionLogic.LANE_MAIN
                        && UniversalJunctionLogic.countAllActiveLanes(lanes) == 4, "");

        // 自定义非对称拓扑：上->右(主送), 上->下(溢流), 左->上(主送)
        UniversalJunctionLogic.applyPreset(lanes, UniversalJunctionLogic.PRESET_CLEAR);
        lanes[0][1] = UniversalJunctionLogic.LANE_MAIN;
        lanes[0][2] = UniversalJunctionLogic.LANE_OVERFLOW;
        lanes[3][0] = UniversalJunctionLogic.LANE_MAIN;
        int[] snap0 = UniversalJunctionLogic.snapshot(lanes);

        UniversalJunctionLogic.rotateClockwise(lanes);
        check("顺时针旋转 90°：上->右 变为 右->下(主送)", lanes[1][2] == UniversalJunctionLogic.LANE_MAIN, "");
        check("顺时针旋转 90°：上->下 变为 右->左(溢流)", lanes[1][3] == UniversalJunctionLogic.LANE_OVERFLOW, "");
        check("顺时针旋转 90°：左->上 变为 上->右(主送)", lanes[0][1] == UniversalJunctionLogic.LANE_MAIN, "");

        UniversalJunctionLogic.rotateClockwise(lanes);
        UniversalJunctionLogic.rotateClockwise(lanes);
        UniversalJunctionLogic.rotateClockwise(lanes);
        check("连续旋转 4 次严格还原原始矩阵", Arrays.equals(snap0, UniversalJunctionLogic.snapshot(lanes)), "");

        // 3. 三态核心路由调度：多主送轮询均分
        int[][] rLanes = new int[4][4];
        rLanes[0][1] = UniversalJunctionLogic.LANE_MAIN;
        rLanes[0][3] = UniversalJunctionLogic.LANE_MAIN;
        rLanes[0][2] = UniversalJunctionLogic.LANE_OVERFLOW;
        int[] rrM = new int[4], rrO = new int[4], bc = new int[4];
        boolean[] blocked = new boolean[4];
        boolean[] existsAll = {true, true, true, true};
        boolean[] accAll = {true, true, true, true};

        int o1 = UniversalJunctionLogic.pickOutput(rLanes, 0, existsAll, accAll, rrM, rrO, bc, blocked);
        int o2 = UniversalJunctionLogic.pickOutput(rLanes, 0, existsAll, accAll, rrM, rrO, bc, blocked);
        int o3 = UniversalJunctionLogic.pickOutput(rLanes, 0, existsAll, accAll, rrM, rrO, bc, blocked);
        int o4 = UniversalJunctionLogic.pickOutput(rLanes, 0, existsAll, accAll, rrM, rrO, bc, blocked);
        check("多条主送严格轮询均分 (1,3,1,3)", o1 == 1 && o2 == 3 && o3 == 1 && o4 == 3 && !blocked[0],
                "got=" + o1 + "," + o2 + "," + o3 + "," + o4);

        // 4. 主送满载防抖阈值后切溢流 + 主送空出即刻回切
        boolean[] accMainFull = {true, false, true, false}; // 1 和 3 满载，2(溢流)可用
        int waitHits = 0;
        for (int t = 0; t < UniversalJunctionLogic.BLOCK_THRESHOLD - 1; t++) {
            int out = UniversalJunctionLogic.pickOutput(rLanes, 0, existsAll, accMainFull, rrM, rrO, bc, blocked);
            if (out == -1 && !blocked[0]) waitHits++;
        }
        check("主送暂时满载前 BLOCK_THRESHOLD-1 次防抖等待不误溢流",
                waitHits == UniversalJunctionLogic.BLOCK_THRESHOLD - 1, "waitHits=" + waitHits);

        int overflowHit = UniversalJunctionLogic.pickOutput(rLanes, 0, existsAll, accMainFull, rrM, rrO, bc, blocked);
        check("达到堵塞阈值立刻标记堵塞并切向溢流出口(2)",
                overflowHit == 2 && blocked[0], "out=" + overflowHit + " blocked=" + blocked[0]);

        // 下一刻主送 3 空出 -> 立刻瞬时回切主送 3 并解除堵塞标记
        boolean[] accMain3Open = {false, false, true, true};
        int recoverHit = UniversalJunctionLogic.pickOutput(rLanes, 0, existsAll, accMain3Open, rrM, rrO, bc, blocked);
        check("主送空出即刻无缝回切主送并清除堵塞标志",
                recoverHit == 3 && !blocked[0] && bc[0] == 0, "out=" + recoverHit + " blocked=" + blocked[0]);

        // 5. 主送方向无己方建筑时无需等待，立即切溢流
        boolean[] noMainDest = {true, false, true, false}; // 1 和 3 没放方块
        int[] rrM2 = new int[4], rrO2 = new int[4], bc2 = new int[4];
        boolean[] blk2 = new boolean[4];
        int immOut = UniversalJunctionLogic.pickOutput(rLanes, 0, noMainDest, accAll, rrM2, rrO2, bc2, blk2);
        check("主送无己方目标时立即导流溢流出口", immOut == 2 && blk2[0], "out=" + immOut);

        // 6. 输入方向公平轮询
        int[] counts = {5, 1, 0, 2};
        int[] inRobin = {0};
        int i1 = UniversalJunctionLogic.pickInput(counts, inRobin);
        counts[i1]--;
        int i2 = UniversalJunctionLogic.pickInput(counts, inRobin);
        counts[i2]--;
        int i3 = UniversalJunctionLogic.pickInput(counts, inRobin);
        check("输入轮询公平轮流服务(0,1,3)", i1 == 0 && i2 == 1 && i3 == 3, "got=" + i1 + "," + i2 + "," + i3);

        // 7. 旧版 v1/v2 权重无损迁移 & 新旧配置编解码
        int[][] oldW = {
                {0, 4, 2, 0}, // 最高4->MAIN, 次高2->OVERFLOW
                {3, 3, 1, 0}, // 并列3->MAIN, 1->OVERFLOW
                {2, 2, 2, 2}, // 全相等2->全MAIN
                {0, 0, 0, 0}  // 全0->全OFF
        };
        int[][] migrated = new int[4][4];
        UniversalJunctionLogic.migrateWeightsToLanes(oldW, migrated);
        check("旧权重无损迁移：行0(4主/2溢)",
                migrated[0][0] == 0 && migrated[0][1] == 1 && migrated[0][2] == 2 && migrated[0][3] == 0, "");
        check("旧权重无损迁移：行1(双3主/1溢)",
                migrated[1][0] == 1 && migrated[1][1] == 1 && migrated[1][2] == 2 && migrated[1][3] == 0, "");
        check("旧权重无损迁移：行2(全2均分->全主送)",
                migrated[2][0] == 1 && migrated[2][1] == 1 && migrated[2][2] == 1 && migrated[2][3] == 1, "");
        check("旧权重无损迁移：行3(全0->全关闭)",
                !UniversalJunctionLogic.hasAnyOutput(migrated, 3), "");

        String encoded = UniversalJunctionLogic.encodeConfig(migrated);
        check("紧凑编码长度 18 且以 L: 开头", encoded.length() == 18 && encoded.startsWith("L:"), encoded);

        int[][] decoded = new int[4][4];
        check("紧凑编码往返解码完全一致",
                UniversalJunctionLogic.decodeConfig(encoded, decoded)
                        && Arrays.equals(UniversalJunctionLogic.snapshot(migrated), UniversalJunctionLogic.snapshot(decoded)), "");

        // 旧版 20 整数字符串自动迁移
        String legacy20 = "0,4,2,0,3,3,1,0,2,2,2,2,0,0,0,0,2,2,2,2";
        int[][] decLegacy = new int[4][4];
        check("旧版 20 值配置串自动无损迁移",
                UniversalJunctionLogic.decodeConfig(legacy20, decLegacy)
                        && Arrays.equals(UniversalJunctionLogic.snapshot(migrated), UniversalJunctionLogic.snapshot(decLegacy)), "");

        // 畸形输入安全拦截
        check("畸形配置字符串安全返回 false",
                !UniversalJunctionLogic.decodeConfig("L:0123", decoded)
                        && !UniversalJunctionLogic.decodeConfig("bad,input", decoded)
                        && !UniversalJunctionLogic.decodeConfig(null, decoded), "");

        // 8. 零分配 16 槽实时流向环形缓存
        UniversalJunctionLogic.LiveFlowTracker<String> flow = new UniversalJunctionLogic.LiveFlowTracker<>();
        flow.recordInbound(0, "silicon", 100f);
        check("入料记录后立即查询到最近来料物品",
                "silicon".equals(flow.recentInputItem(0, 120f)), "");
        flow.recordMove(0, 1, UniversalJunctionLogic.LANE_MAIN, "silicon", 130f);
        flow.recordMove(3, 2, UniversalJunctionLogic.LANE_OVERFLOW, "copper", 150f);
        check("按内部传送带查询对应真实物资",
                "silicon".equals(flow.recentLaneItem(0, 1, 160f, false))
                        && "copper".equals(flow.recentLaneItem(3, 2, 160f, false)), "");
        check("自动预选最近活跃来料方向 (=3)",
                flow.mostRecentActiveInput(160f) == 3, "");
        check("超过 3 秒记忆窗口后回落空载 (null)",
                flow.recentInputItem(0, 130f + UniversalJunctionLogic.LIVE_ITEM_MEMORY_TICKS + 1f) == null
                        && flow.mostRecentActiveInput(150f + UniversalJunctionLogic.LIVE_ITEM_MEMORY_TICKS + 1f) == -1, "");

        // 9. 3×3 微距舞台命中测试与底部 [主|溢|关] 按钮条命中
        float cx = 250f, cy = 250f, cHalf = 105f, kOff = 175f, kHalf = 57.5f;
        check("命中中央交叉器 -> HIT_CENTER",
                UniversalJunctionLogic.hitTestMacroStage(250f, 250f, cx, cy, cHalf, kOff, kHalf, kHalf) == UniversalJunctionLogic.HIT_CENTER, "");
        check("命中四周卡片 -> 上/右/下/左",
                UniversalJunctionLogic.hitTestMacroStage(250f, 425f, cx, cy, cHalf, kOff, kHalf, kHalf) == 0
                        && UniversalJunctionLogic.hitTestMacroStage(425f, 250f, cx, cy, cHalf, kOff, kHalf, kHalf) == 1
                        && UniversalJunctionLogic.hitTestMacroStage(250f, 75f, cx, cy, cHalf, kOff, kHalf, kHalf) == 2
                        && UniversalJunctionLogic.hitTestMacroStage(75f, 250f, cx, cy, cHalf, kOff, kHalf, kHalf) == 3, "");
        check("角落空白 -> HIT_NONE",
                UniversalJunctionLogic.hitTestMacroStage(30f, 30f, cx, cy, cHalf, kOff, kHalf, kHalf) == UniversalJunctionLogic.HIT_NONE, "");

        // 卡片中心 (425, 250), 半宽 57.5 -> X 范围 [367.5, 482.5], 底部条 Y 范围 [192.5, 231.6]
        float stripH = kHalf * 2f * 0.34f;
        check("底部三段条精准命中 [主 | 溢 | 关]",
                UniversalJunctionLogic.hitTestLaneStrip(380f, 205f, 425f, 250f, kHalf, kHalf, stripH) == UniversalJunctionLogic.LANE_MAIN
                        && UniversalJunctionLogic.hitTestLaneStrip(425f, 205f, 425f, 250f, kHalf, kHalf, stripH) == UniversalJunctionLogic.LANE_OVERFLOW
                        && UniversalJunctionLogic.hitTestLaneStrip(470f, 205f, 425f, 250f, kHalf, kHalf, stripH) == UniversalJunctionLogic.LANE_OFF, "");
        check("卡片上半区不触发底部按钮条 (返回 -1 用于切换来料方向)",
                UniversalJunctionLogic.hitTestLaneStrip(425f, 270f, 425f, 250f, kHalf, kHalf, stripH) == -1, "");

        // 10. 贝塞尔与全景对向双轨错位
        check("对向直穿全景双轨对称错位",
                UniversalJunctionLogic.laneLateralOffset(0, 2, true, 8f) == 8f
                        && UniversalJunctionLogic.laneLateralOffset(2, 0, true, 8f) == -8f
                        && UniversalJunctionLogic.laneLateralOffset(0, 2, false, 8f) == 0f, "");
        check("二次贝塞尔端点与中点精确",
                Math.abs(UniversalJunctionLogic.quadBezier(0f, 50f, 100f, 0f) - 0f) < 1e-4f
                        && Math.abs(UniversalJunctionLogic.quadBezier(0f, 50f, 100f, 0.5f) - 50f) < 1e-4f
                        && Math.abs(UniversalJunctionLogic.quadBezier(0f, 50f, 100f, 1f) - 100f) < 1e-4f, "");

        // 11. 回归测试：铜传送带防误溢流阈值、蓝图镜像变换、深拷贝隔离、严格按通道追踪
        check("BLOCK_THRESHOLD 足以覆盖铜传送带 14.3 tick 间距 (>=15)",
                UniversalJunctionLogic.BLOCK_THRESHOLD >= 15, "val=" + UniversalJunctionLogic.BLOCK_THRESHOLD);

        // 蓝图水平镜像：左(3) <-> 右(1)，上(0)/下(2)不变
        int[][] flipTest = UniversalJunctionLogic.copyLanes(lanes);
        int[] flipSnap0 = UniversalJunctionLogic.snapshot(flipTest);
        int[] flipX = {0, 3, 2, 1};
        UniversalJunctionLogic.transformLanes(flipTest, flipX);
        check("蓝图水平镜像：上->右(主) 变为 上->左(主)，左->上(主) 变为 右->上(主)",
                flipTest[0][3] == UniversalJunctionLogic.LANE_MAIN
                        && flipTest[0][2] == UniversalJunctionLogic.LANE_OVERFLOW
                        && flipTest[1][0] == UniversalJunctionLogic.LANE_MAIN, "");
        UniversalJunctionLogic.transformLanes(flipTest, flipX);
        check("连续水平镜像 2 次严格还原原矩阵",
                Arrays.equals(flipSnap0, UniversalJunctionLogic.snapshot(flipTest)), "");
        check("copyLanes 深拷贝隔离：修改副本不影响原矩阵",
                lanes[0][1] == UniversalJunctionLogic.LANE_MAIN && flipTest != lanes, "");
        check("vectorToDir 四方位向量还原精确",
                UniversalJunctionLogic.vectorToDir(0, 1) == 0
                        && UniversalJunctionLogic.vectorToDir(1, 0) == 1
                        && UniversalJunctionLogic.vectorToDir(0, -1) == 2
                        && UniversalJunctionLogic.vectorToDir(-1, 0) == 3
                        && UniversalJunctionLogic.vectorToDir(1, 1) == -1, "");
        check("未流经物资的空通道严格返回 null（绝不向空位伪造假流量）",
                flow.recentLaneItem(0, 2, 160f, false) == null, "");

        // 12. 逐通道堵塞判定与活跃流动窗口测试（防止出口堵塞时仍误显物品流动）
        int[][] pLanes = new int[4][4];
        pLanes[0][1] = UniversalJunctionLogic.LANE_MAIN;
        pLanes[0][3] = UniversalJunctionLogic.LANE_MAIN;
        pLanes[0][2] = UniversalJunctionLogic.LANE_OVERFLOW;
        int[] pRrM = new int[4], pRrO = new int[4], pBc = new int[4];
        boolean[] pMainBlk = new boolean[4];
        int[][] pLaneBc = new int[4][4];
        boolean[][] pLaneBlk = new boolean[4][4];
        boolean[] accRightFullLeftOpen = {true, false, true, true}; // 出口1堵死，出口3畅通
        for (int t = 0; t < UniversalJunctionLogic.BLOCK_THRESHOLD + 2; t++) {
            int out = UniversalJunctionLogic.pickOutput(pLanes, 0, existsAll, accRightFullLeftOpen,
                    pRrM, pRrO, pBc, pMainBlk, pLaneBc, pLaneBlk);
            if (out != 3) {
                check("双主送单侧堵死时始终走畅通出口(3)", false, "unexpected out=" + out);
                break;
            }
        }
        check("双主送仅出口1堵死时：精确标记 laneBlocked[0][1]=true，且畅通出口3与总主送均不误报堵塞",
                pLaneBlk[0][1] && !pLaneBlk[0][3] && !pMainBlk[0],
                "lb1=" + pLaneBlk[0][1] + " lb3=" + pLaneBlk[0][3] + " mainBlk=" + pMainBlk[0]);

        // 当主送与溢流全部堵死时，溢流出口 2 最终也会标记堵塞
        boolean[] accNone = {false, false, false, false};
        for (int t = 0; t < UniversalJunctionLogic.BLOCK_THRESHOLD * 2 + 2; t++) {
            UniversalJunctionLogic.pickOutput(pLanes, 0, existsAll, accNone,
                    pRrM, pRrO, pBc, pMainBlk, pLaneBc, pLaneBlk);
        }
        check("全出口堵死时主送与溢流均精确标记堵塞",
                pMainBlk[0] && pLaneBlk[0][1] && pLaneBlk[0][3] && pLaneBlk[0][2],
                "main=" + pMainBlk[0] + " lb1=" + pLaneBlk[0][1] + " lb3=" + pLaneBlk[0][3] + " lb2=" + pLaneBlk[0][2]);

        // 出口 1 恢复畅通后，下一刻立即解除堵塞标记
        boolean[] acc1Open = {false, true, false, false};
        int unblockedOut = UniversalJunctionLogic.pickOutput(pLanes, 0, existsAll, acc1Open,
                pRrM, pRrO, pBc, pMainBlk, pLaneBc, pLaneBlk);
        check("堵塞出口恢复畅通后立即解除该通道堵塞标志",
                unblockedOut == 1 && !pLaneBlk[0][1] && !pMainBlk[0],
                "out=" + unblockedOut + " lb1=" + pLaneBlk[0][1]);

        // 活跃流动窗口：0.75s 内有效，超时后带面停止显示物品，但来料卡记忆窗口(3s)仍保留
        UniversalJunctionLogic.LiveFlowTracker<String> activeFlow = new UniversalJunctionLogic.LiveFlowTracker<>();
        activeFlow.recordMove(0, 1, UniversalJunctionLogic.LANE_MAIN, "silicon", 200f);
        check("活跃窗口内带面显示真实物品，超过 LIVE_FLOW_ACTIVE_TICKS 后停止流动",
                "silicon".equals(activeFlow.recentActiveLaneItem(0, 1, 200f + UniversalJunctionLogic.LIVE_FLOW_ACTIVE_TICKS - 1f))
                        && activeFlow.recentActiveLaneItem(0, 1, 200f + UniversalJunctionLogic.LIVE_FLOW_ACTIVE_TICKS + 1f) == null
                        && "silicon".equals(activeFlow.recentInputItem(0, 200f + UniversalJunctionLogic.LIVE_FLOW_ACTIVE_TICKS + 1f)), "");
        check("laneIdleTicks 精确计算距上次送出的停滞 tick 数",
                Math.abs(activeFlow.laneIdleTicks(0, 1, 225f) - 25f) < 1e-4f
                        && activeFlow.laneIdleTicks(0, 2, 225f) > 10000f, "");

        // 13. 悬停实时进出方向判定（hasActiveInbound / hasActiveOutbound）
        UniversalJunctionLogic.LiveFlowTracker<String> dirFlow = new UniversalJunctionLogic.LiveFlowTracker<>();
        check("初始空载时四向均无活跃进出",
                !dirFlow.hasActiveInbound(0, 100f) && !dirFlow.hasActiveOutbound(0, 100f)
                        && !dirFlow.hasActiveInbound(1, 100f) && !dirFlow.hasActiveOutbound(1, 100f), "");

        dirFlow.recordInbound(3, "copper", 100f);
        check("仅入料未出料时：左(3)活跃进料，四向均无活跃出料",
                dirFlow.hasActiveInbound(3, 120f)
                        && !dirFlow.hasActiveOutbound(3, 120f)
                        && !dirFlow.hasActiveOutbound(1, 120f), "");

        dirFlow.recordMove(3, 1, UniversalJunctionLogic.LANE_MAIN, "copper", 125f);
        check("真实搬运 3->1 后：左(3)进料活跃、右(1)出料活跃，其余方向不误亮",
                dirFlow.hasActiveInbound(3, 150f)
                        && dirFlow.hasActiveOutbound(1, 150f)
                        && !dirFlow.hasActiveOutbound(3, 150f)
                        && !dirFlow.hasActiveInbound(1, 150f)
                        && !dirFlow.hasActiveInbound(0, 150f)
                        && !dirFlow.hasActiveOutbound(2, 150f), "");

        // 同侧原路回流：方向 2 同时有进有出
        dirFlow.recordMove(2, 2, UniversalJunctionLogic.LANE_MAIN, "lead", 160f);
        check("同侧双向流动时：方向 2 同时标记进料与出料活跃",
                dirFlow.hasActiveInbound(2, 180f) && dirFlow.hasActiveOutbound(2, 180f), "");

        // 超出活跃窗口后自动熄灭
        float expiredNow = 160f + UniversalJunctionLogic.LIVE_FLOW_ACTIVE_TICKS + 1f;
        check("超过 LIVE_FLOW_ACTIVE_TICKS 后活跃进出标志自动熄灭",
                !dirFlow.hasActiveInbound(3, expiredNow)
                        && !dirFlow.hasActiveOutbound(1, expiredNow)
                        && !dirFlow.hasActiveInbound(2, expiredNow)
                        && !dirFlow.hasActiveOutbound(2, expiredNow), "");

        dirFlow.recordMove(0, 2, UniversalJunctionLogic.LANE_OVERFLOW, "silicon", 300f);
        dirFlow.clear();
        check("clear() 后立即清空全部活跃进出状态",
                !dirFlow.hasActiveInbound(0, 305f) && !dirFlow.hasActiveOutbound(2, 305f), "");

        // 14. 自定义模板清洗、归一化、序列化与上限防护
        check("模板名清洗去除制表符/换行并截断超长名称",
                "主线分流".equals(UniversalJunctionLogic.sanitizeTemplateName(" \t主线分流\r\n "))
                        && UniversalJunctionLogic.sanitizeTemplateName("123456789012345678901234567890").length() == UniversalJunctionLogic.MAX_TEMPLATE_NAME_LEN, "");

        String straightCfg = UniversalJunctionLogic.encodeConfig(lanes);
        List<UniversalJunctionLogic.CustomTemplate> tplList = new ArrayList<>();
        tplList.add(new UniversalJunctionLogic.CustomTemplate("侧向溢流", straightCfg));
        tplList.add(new UniversalJunctionLogic.CustomTemplate("旧版迁入", legacy20));
        tplList.add(new UniversalJunctionLogic.CustomTemplate("坏数据", "invalid-cfg"));
        String serialized = UniversalJunctionLogic.serializeTemplates(tplList);
        List<UniversalJunctionLogic.CustomTemplate> parsedTpls = UniversalJunctionLogic.parseTemplates(
                serialized + "\n侧向溢流\t" + encoded + "\n空行\n\t" + encoded
        );
        check("模板序列化往返解析：自动归一旧格式、丢弃损坏行并忽略重名",
                parsedTpls.size() == 2
                        && "侧向溢流".equals(parsedTpls.get(0).name)
                        && straightCfg.equals(parsedTpls.get(0).config)
                        && "旧版迁入".equals(parsedTpls.get(1).name)
                        && encoded.equals(parsedTpls.get(1).config),
                "size=" + parsedTpls.size());

        List<UniversalJunctionLogic.CustomTemplate> overflowList = new ArrayList<>();
        for (int i = 0; i < UniversalJunctionLogic.MAX_CUSTOM_TEMPLATES + 5; i++) {
            overflowList.add(new UniversalJunctionLogic.CustomTemplate("T" + i, straightCfg));
        }
        List<UniversalJunctionLogic.CustomTemplate> capped = UniversalJunctionLogic.parseTemplates(
                UniversalJunctionLogic.serializeTemplates(overflowList)
        );
        check("模板数量严格钳制在 MAX_CUSTOM_TEMPLATES 以内",
                capped.size() == UniversalJunctionLogic.MAX_CUSTOM_TEMPLATES, "size=" + capped.size());

        check("countAllLanesOfType 精确统计全矩阵主送/溢流条数",
                UniversalJunctionLogic.countAllLanesOfType(migrated, UniversalJunctionLogic.LANE_MAIN) == 7
                        && UniversalJunctionLogic.countAllLanesOfType(migrated, UniversalJunctionLogic.LANE_OVERFLOW) == 2, "");

        System.out.println("\n=== UniversalJunctionUiLogicTest (V5): " + pass + " / " + total + " passed ===");
        if (pass != total) {
            System.exit(1);
        }
    }
}
