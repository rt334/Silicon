# MineConverter

## 基本信息

| 属性 | 值 |
|------|----|
| 类名 | `MineConverter` |
| 父类 | `FrameBlock` |
| 分类 | Category.crafting |
| 尺寸 | 3x3 |
| 血量 | 默认 |

## 合成配方

| 材料 | 数量 |
|------|------|
| Graphite | 200 |
| Silicon | 250 |
| Thorium | 250 |
| Plastanium | 100 |

## Block 属性

- `hasItems`: true
- `hasPower`: true
- `consumesPower`: true（200/60）
- `outputsPower`: false
- `conductivePower`: false
- `update`: true
- `solid`: true
- `configurable`: true
- `sync`: true
- `drawArrow`: false
- `saveConfig`: true
- `alwaysUnlocked`: true

## 机制说明

### 核心机制

矿物转换器，将世界矿物稀有度转化为生产价值。通过消耗矿物来生产选定的输出物品。

### 特殊行为

1. **世界成本计算（服务端权威 + 多人同步）**: `countWorldCosts()` 扫描整个世界地图（含地面矿与墙矿），计算每种矿物的稀有度成本，并对运行期 `tileChanges` 触发的重扫做 5 秒节流避免大图建/拆方块掉帧。成本表（`silicon.Vars.costs`）**只由服务端（房主/专用服务器）统一计算**，并通过自定义网络包 `silicon-mine-converter-costs` 广播给所有客户端；客户端在 `WorldLoadEvent` 加载新图后主动请求当前成本，覆盖广播竞态；单人模式在 `WorldLoadEvent` 时立即重算。
2. **新地图清理**: 进入新地图（`WorldLoadEvent`）或重置（`ResetEvent`）时清除上一地图残留的矿物成本、选择列表、`scaled` 显示映射，并重置 `Block.lastConfig`，避免新放置的转换器继承上一地图选中的矿物。服务端随后按新地图重算并广播（即使地图无矿也会广播空结果，让客户端停止本地兜底）。
3. **消耗阶段**: 仅在已选有效目标产物、产物仓未满且当前 `mineValue` 低于单份产物成本时，选择库存中最丰富且**本图存在矿点**的矿物，每周期精确消耗 1 单位转换为 `mineValue`（按剩余进度截断避免超速/低帧超冲；未选目标、满仓或空闲时停止耗电与吞矿，动画随 `warmup` 平滑启停）。
4. **制作阶段**: 将 `mineValue` 转换为 `craftValue`，达到目标成本后产出 1 个输出物品；**若目标矿物在本图已无矿点（成本为 0），机器停止产出**，避免凭空生成物品。
5. **稀有度缩放**: 稀有矿物（矿点少或钻探耗时长）成本更高，图鉴换算表按相对最稀有矿物的数量比例升序展示，保留同稀有度矿物。

### 配置参数

| 参数 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `craftTime` | float | 60 | 制作一个输出物品的时间 |
| `consumeTime` | float | 60 | 消耗一个输入物品的时间 |
| `consumptionMultiples` | float | 0.1 | 制作成本附加百分比 |
| `scaled` | `Seq<StatValues.ScaledItem>` | - | 稀有度换算展示列表 |

## 电力系统

- **消耗方式**: `consumePower(200/60)`，受 `shouldConsume()` 门控：仅在已选有效目标产物、产物仓未满，且存在正在消耗的原料 / 剩余 `mineValue` / 待产出 `craftValue` / 可用输入原料时耗电，空闲、未配置或满仓时停机不耗电

## 物品处理

- **输入**: 本图存在矿点（地面矿或墙矿）且非当前 `craft` 的矿物（`acceptItem` 校验 `costs.get(item, 0f) > 0f`）
- **输出**: 玩家配置的目标物品 `craft`；与 `ItemTransferHub` 联动通过 `HubRouting.isProducerOutput` 精确放行 `craft` 外运，同时保护其余输入矿种不被抽走
- **拒绝**: 当前选中的制作物品、本图无矿点物品以及其他 MineConverter 的物品

## 状态栏 (Bars)

1. **Health**: 生命值（super.setBars）
2. **Power**: 电力状态（super.setBars）
3. **Mining**: 消耗进度，显示当前矿物消耗进度
4. **Craft Progress**: 制作进度，格式 `已完成/需要`；未选择产物或**目标矿物成本无效（本图无矿点）时显示等待提示**（除零保护）

## 配置

- `ItemSelection.buildTable()`: 选择输出物品（6x6 网格）

## 序列化

- 版本: 2
- 保存字段: `mineValue`, `craftValue`, `consumeProgress`, `warmup`, `craft`(物品ID), `consume`(物品ID)
- 注意: `read()` 对 `craftId` / `consumeId` 执行 `0 <= id < content.items().size` 越界保护并对浮点字段做 `Float.isFinite` 清洗；`warmup` 驱动 `FrameBlock` 帧动画启停与机器环境音量；世界成本在加载时由服务端重算并同步（客机在 `WorldLoadEvent` 主动请求，单机直接重算）

## 版本历史

| 版本 | 变更 |
|------|------|
| a0.8.0 | 初始创建 |
| a0.8.5.0 | 修复 super.updateTile() 缺失、添加 super.setBars() 恢复生命值/电力条、改进条格式为带标签的中文显示、修复 lastChange 类型(float→int)、修复 world cost 除零保护 |
| a0.8.6.0 | 修复多人游戏房主与其他玩家显示/行为不一致：世界成本改为服务端统一计算并广播同步，客户端不再各自本地计算；修复进入新地图残留上一地图选择（WorldLoadEvent 清除成本/选择列表/`lastConfig`，服务端重算并广播）；客户端加入时主动请求成本、服务端补发；进度条除零保护；目标矿物无矿点时停止产出；不再消耗本图无矿点的矿物 |
| fork 滚动版 | 综合 Bug 修复：①客机成本请求迁至 `WorldLoadEvent`、单机进图立即重算、接入 `ResetEvent` 清理；②通过 `HubRouting.isProducerOutput` 修复与 `ItemTransferHub` 联动无法抽走产物 `craft`；③未配置/满仓/空闲时停电停吞矿，`mineValue` 达单份成本时停止继续吸料，消耗步进截断消除超冲白嫖价值，切目标不再蒸发炉内半颗矿；④运行期 `tileChanges` 重扫 5 秒节流并兼容墙矿 `wallDrop()`；⑤图鉴换算表改 `Seq<ScaledItem>` 保留同稀有度矿物并补齐 ≥1000 冒号；⑥`warmup` 驱动 `FrameBlock` 帧动画启停；⑦`read()` 补全物品 ID 上界与非有限浮点校验；⑧`Blocks.java` 补齐 `alwaysUnlocked = true` |
