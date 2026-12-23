# RollGenerator

## 基本信息

| 属性 | 值 |
|------|----|
| 类名 | `RollGenerator` |
| 父类 | `PowerGenerator` |
| 分类 | Category.power |
| 尺寸 | 1x1 |
| 血量 | 800 |

## 合成配方

| 材料 | 数量 |
|------|------|
| Copper | 40 |
| Lead | 24 |
| Graphite | 20 |
| Silicon | 16 |
| Thorium | 16 |
| Plastanium | 10 |

## Block 属性

- `hasItems`: false
- `hasPower`: true
- `consumesPower`: true
- `outputsPower`: true
- `conductivePower`: false
- `update`: true
- `solid`: true
- `configurable`: false
- `alwaysUnlocked`: true

## 机制说明

### 核心机制

复合利息发电机，根据电网现有存储电力的百分比动态产出电力。

### 特殊行为

1. **动态产出**: 每 tick 按 `stored * powerStoredProductionPercentage / 60 + changed * powerChangedProductionPercentage` 计算基准产出（`Blocks.java` 注册覆盖为 `0.001` / `0.005`，类构造默认 `0.01` / `0.05`）
2. **自适应上限**: `maxPowerGeneration` 根据电网状态自动调整
   - 产出不足时缓慢上升
   - 产出过剩时按同网本队利滚利数量均摊回落
3. **PowerVoid 检测**: 电网中存在同队 `PowerVoid` 时产出立即归零，并跳过蓄电量扫描
4. **负值处理**: 产出为负时转为消耗模式
5. **每帧电网快照缓存与零分配优化**:
   - 按 `(PowerGraph, Team)` 每帧共享一份带对象池与单槽热缓存的 `GraphSnapshot`（挂 `Trigger.update`、`ResetEvent`、`WorldLoadEvent` 自动回收），将同网大量利滚利时的扫描开销从 $O(R \cdot (G + B))$ 降至 $O(G + B + R)$
   - 绘制特效颜色提取为静态常量 `EFFECT_COLOR`，移除每实例 `Interval` 堆对象分配，热路径统一使用纯 `float` 运算

### 配置参数

| 参数 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `powerStoredProductionPercentage` | float | 0.001（注册）/ 0.01（类默认） | 存储电力产出比例 |
| `powerChangedProductionPercentage` | float | 0.005（注册）/ 0.05（类默认） | 变化率产出比例 |
| `warmupSpeed` | float | 0.1 | 预热速度 |

## 电力系统

- **消耗方式**: `consumePowerDynamic` 动态消耗（当产出为负时）
- **产出方式**: `getPowerProduction` 动态产出
- **公式**: `roll = stored * powerStoredProductionPercentage / 60 + changed * powerChangedProductionPercentage`
- **上限**: `min(roll, maxPowerGeneration)`

## 物品处理

- 无物品处理

## 状态栏 (Bars)

- `power`: 自定义电力状态条，显示 `currentPowerProduction * 60 * timeScale`（格式键 `bar.power1`），填充比例为 `currentPowerProduction / roll`

## 传感器访问

- `powerNetStored`: 电网存储量
- `powerNetCapacity`: 电网容量

## 序列化

- 版本: 7
- 保存字段: `currentPowerProduction`, `maxPowerGeneration`, `lastCurrentPowerProduction`（`read()` 与 `updateTile()` 均过滤 `NaN` / `±Infinity`）

## 版本历史

| 版本 | 变更 |
|------|------|
| a0.8.0 | 初始创建 |
| fork 滚动版 | 性能优化：新增按 `(PowerGraph, Team)` 每帧共享的对象池快照缓存（含单槽热缓存），同网复杂度由 $O(R \cdot (G + B))$ 降至 $O(G + B + R)$；静态化 `EFFECT_COLOR`、移除每实例 `Interval` 分配、精简热路径浮点运算并补齐读档/运行期非有限浮点与空电网防护 |
