# 模组存量模块代码审计与优化建议

> 审计基准：`fork/main`（`a0.14.1.9p`）
> 说明：本文档整理存量模块与基础/核心系统的审计问题与优化方向；已完成的修复已标注 `✅ 已修复`，其余少量设计/数值评估项供后续排期确认。

## 优先级总览

| 优先级 | 模块 | 核心问题 |
|---|---|---|
| **P0** | 电力保护器 `PowerProtector` | ~~恢复期遇到 `BeamNode` 强转 `PowerNode` 存在 `ClassCastException` 风险；`items.length == 0` 导致空电网退出条件永不触发~~（✅ 已修复） |
| **P0** | 消息系统 `MessageSystem` / `MessageSync` | ~~`Message` 字段初始化无条件解引用 `Tex.whiteui`，专用无头服必崩；客机可越权删除/篡改全局消息并将队伍消息提权为全局~~（✅ 已修复） |
| **P0** | 信号检测器 `SignalDetector` | ~~设了 `update = false` 导致不进 `Groups.build`，`allDetectors()` 恒空，H 键被动干扰测向扇区完全失效~~（✅ 已修复） |
| **P0** | 物品中转中枢 `ItemTransferHub` | ~~`findNearestSupplier` 在判空 `b.items == null` 之前解引用 `b.items.length()`，存在直接 `NPE` 风险~~（✅ 已修复） |
| **P1** | 电力保护器 `PowerProtector` | ~~提前退出未归零 `tickPPower/tickRPower`；利息公式多除了一次 60；每帧 `contains` 嵌套扫网~~（✅ 已修复） |
| **P1** | 矿物转换器 `MineConverter` / `Blocks` | ~~客机成本请求挂在 `ClientLoadEvent` 而非 `WorldLoadEvent`；`TreeMap<Float, Item>` 吞同稀有度矿物；注册漏掉 `alwaysUnlocked = true`~~（✅ 已修复，并同步修复中枢产物提取/空耗电/超冲/节流/读档校验） |
| **P1** | 发电泵 `GeneratorPump` | ~~`onProximityUpdate` 缺少混合液体拦截，与放置预览口径不一致且会叠加异种液体倍率~~（✅ 已修复） |
| **P1** | 开关 `Switch` | ~~`placeEnded` 无条件覆盖原理图预设状态；`updateTile` 未排除控制另一个开关；预览未校验 `plan.tile()` 与同队~~（✅ 已修复） |
| **P1** | 两用仓储 `DualPurposeStorager` | ~~`setBars` 捕获首次悬停时的液体实例，空罐或换液时进度条不会实时出现/切换~~（✅ 已修复） |
| **P1** | 多人暂停 `Silicon` / `Vars` | ~~白名单与暂停模式未持久化；房主关闭暂停模式时客机每 60 秒无限重发 `pause` 请求~~（✅ 已修复） |
| **P1** | 消息面板/测试 `MessagePanel` / `MessageTest` | ~~`readMessages` 只增不删内存泄漏；HEX 校验只查长度不查字符导致 `NumberFormatException`；持续消息占满上限会立即淘汰新瞬时消息~~（✅ 已修复） |
| **P1** | 信号覆盖/频谱 `SignalOverlay` / `SignalSpectrum` | ~~H 键未检查输入框焦点导致打字误开关；断电/停用未触发热力图失效；频谱占用列泄漏全图敌方干扰器数量~~（✅ 已修复） |
| **P1** | 物品中转中枢 `ItemTransferHub` | ~~`directTransfer` 越界检查顺序写反；放置预览将无上限的中枢间连接计入 `maxConnections` 导致与实际不符~~（✅ 已修复） |
| **P1** | 自动更新器 `UpdateChecker` | ~~自动重启线程 `sleep(2s)` 随即 `Core.app.exit()` 杀进程；`ZipInputStream` 单次 `read` 可能截断 `mod.hjson`；双浮窗每帧互抢 Z-Order~~（✅ 已修复） |
| **P1** | 卫星通知 & 方块注册 `SatelliteLauncher` / `Blocks` | ~~产星完成提示未绑定 `.team(team)` 联机向敌队广播且专用服收不到~~（✅ 已修复）；`rollGenerator` 注册倍率与文档差 10 倍（待数值确认） |
| **P2** | 杂项与性能 | ~~停机仍播帧动画、每帧临时对象/颜色分配、`MessagePanel` 硬编码中文未读标签、热路径重复扫源/BFS、`SatelliteLocator` 重复功耗条目、`SiliconSounds` 失败仍锁冷却~~（✅ 均已修复；其余图鉴补充项待评估） |

---

## 1. 电力保护器（`PowerProtector.java`）

**涉及文件**：`src/silicon/world/blocks/power/PowerProtector.java`

### 问题清单

1. **[P0] ✅ 已修复：恢复期连接 `BeamNode` 时存在强转崩溃风险**
   - 处理：移除 `getLink()` 中对 `BeamNode` 的错误强转，仅筛选 `PowerNode.PowerNodeBuild` 并增加 `power != null` 校验，断开连接时同步校验 `node.isValid()`。

2. **[P0] ✅ 已修复：空电网退出条件恒为 `false`**
   - 处理：将进入与退出保护模式中的 `power.graph.all.items.length` 统一改为 `power.graph.all.size`。

3. **[P1] ✅ 已修复：异常/PowerVoid 提前返回未归零动态功率缓存**
   - 处理：在禁用空闲、同网重复保护器（`error = true`）及检测到 `PowerVoid` 提前返回前显式清零 `tickPPower/lastTickPPower/tickRPower/lastTickRPower`。

4. **[P1] ✅ 已修复：`updateTile()` 每帧嵌套扫描电网**
   - 处理：改为单遍按 `size` 遍历 `power.graph.all` 同时检测重复保护器与 `PowerVoid`；`canPlaceOn()` 同步改为按 `consumers.size` 有界遍历并提前返回。

5. **[P1] ✅ 已修复：恢复期利息计算被二次除以 60**
   - 处理：修正为 `(totalSpentPower * secondRecoveryRate) / 60.0`（对应 `0.1%/s`），并对非正余额做下界防护。

6. **[P2] ✅ 已修复：状态条可读性偏弱**
   - 处理：保护状态条追加剩余保护倒计时与递减进度，欠电与恢复进度条按 `recoveryInitialDebt` 实时反映偿还进度，电力条按保护/恢复交付率准确填充。

---

## 2. 矿物转换器与帧动画基类（`MineConverter.java` / `FrameBlock.java` / `StatValues.java`）

**涉及文件**：
- `src/silicon/world/blocks/production/MineConverter.java`
- `src/silicon/world/blocks/FrameBlock.java`
- `src/silicon/world/meta/StatValues.java`

### 问题清单

1. **[P1] ✅ 已修复：多人客机切图后不会主动请求服务端矿物成本**（`MineConverter.java`）
   - 处理：已将客机 `costsRequestPacket` 请求迁至 `onWorldLoad()`，同时补齐单人模式进图立即重算与 `ResetEvent` 清理，并保留 `PlayerJoin` 推送作为双保险。

2. **[P1] ✅ 已修复：图鉴换算表会吞掉同稀有度矿物**（`MineConverter.java`、`StatValues.java`）
   - 处理：已将 `scaled` 由 `TreeMap<Float, Item>` 改为按倍率与物品 ID 排序的 `Seq<StatValues.ScaledItem>`，并补齐 `StatValues.stack()` 在 `amount >= 1000` 时遗漏的 `spacing` 拼接。

3. **[P2] ✅ 已修复：停机/断电/卡满时动画依然全速旋转**（`FrameBlock.java`、`MineConverter.java`）
   - 处理：已由 `MineConverterBuild.warmup` 驱动 `animProgress` 与 `FrameBlock.frameIndex()`，并覆写 `warmup()` 同步环境音量；停机/空闲/满仓时平滑减速停转。

4. **[P2] 配置面板缺少当前地图换算参考**（`MineConverter.java`）
   - 现状：点击方块弹出原版 `ItemSelection` 图标网格（已改为仅展示当前地图有效矿种并按 ID 排序），但尚未在面板内直接展示近似换算比。
   - 建议：后续可视需要在配置面板顶部或悬停条补充当前输入原料与目标产物的近似换算比。

> 注：本轮同步一并修复了审计深化发现的 `MineConverter` 与 `ItemTransferHub` 产物无法外运（新增 `HubRouting.isProducerOutput`）、未配置/满仓仍无限吞矿与空耗 200/s 电力、单颗矿消耗超冲白嫖价值、切目标蒸发炉内半颗矿、运行期 `tileChanges` 频繁全图重扫（5 秒节流 + 兼容墙矿）及 `read()` 物品 ID 越界/`NaN` 校验等问题。

---

## 3. 发电泵（`GeneratorPump.java`）

**涉及文件**：`src/silicon/world/blocks/power/GeneratorPump.java`

### 问题清单

1. **[P1] ✅ 已修复：混合液体地格判定与放置预览不一致**
   - 处理：`onProximityUpdate()` 已补齐与 `drawPlace()` 一致的混合液体检测，遇异种可抽液体时清空 `liquidDrop` 与 `amount` 并中止累加。

2. **[P2] ✅ 已修复：状态条冗余（保留历史类名以兼容存档/反射）**
   - 处理：仅在 `consPower.buffered || consPower.usage > 0f` 时添加 `poweramount` 条，`powerConsumption > 0f` 时才展示 `Stat.powerUse`。

---

## 4. 利滚利发电机（`RollGenerator.java`）

**涉及文件**：`src/silicon/world/blocks/power/RollGenerator.java`

### 问题清单

1. **[P2] ✅ 已修复：`draw()` 每帧解析颜色字符串分配新对象 + 高密度同网扫描开销**（`RollGenerator.java`）
   - 处理：已将特效色提取为静态常量 `EFFECT_COLOR`，移除每实例 `Interval` 堆分配，并引入按 `(PowerGraph, Team)` 每帧共享的对象池快照缓存（含单槽热缓存），将同网多台利滚利时的遍历开销从 $O(R \cdot (G + B))$ 降至 $O(G + B + R)$。

2. **[P2] 部分已修复：读档缺少非法浮点值清洗（✅ 已修复） & 图鉴信息偏少（待评估）**（`RollGenerator.java`）
   - 处理：`read()` 与 `updateTile()` 已统一使用 `Float.isFinite` 过滤 `NaN / Infinite` 并补齐 `power/graph` 判空；图鉴仍只展示 `productionTime: 1s`，后续可按需补充基础产出比例与特性说明。

---

## 5. 开关（`Switch.java`）

**涉及文件**：`src/silicon/world/blocks/defense/Switch.java`

### 问题清单

1. **[P1] ✅ 已修复：蓝图/原理图放置后预设开关状态被覆盖**
   - 处理：`placeEnded()` 改为仅在 `config == null` 且前方非 `SwitchBuild` 时继承前方建筑状态。

2. **[P1] ✅ 已修复：`updateTile()` 未排除控制另一个 `SwitchBuild`**
   - 处理：`updateTile()` 与 `placeEnded()` 均补充 `!(front() instanceof SwitchBuild)`。

3. **[P2] ✅ 已修复：放置预览缺少边界与同队校验**
   - 处理：`drawDefaultPlanRegion()` 优先展示 `plan.config` 预设布尔值，判空 `plan.tile()` 与 `Vars.world`，并限制同队且非 `SwitchBuild`；`drawSelect()` 同步补齐同队过滤。

---

## 6. 两用仓储（`DualPurposeStorager.java`）与两用交叉器（`Junction.java`）

**涉及文件**：
- `src/silicon/world/blocks/container/DualPurposeStorager.java`
- `src/silicon/world/blocks/distribution/Junction.java`

### 问题清单

1. **[P1] ✅ 已修复：两用仓储液体状态条无法随注液/换液动态刷新**
   - 处理：`setBars()` 改为始终返回动态读取 `b.liquids.current()` 名称、颜色与填充率的 `Bar`，空仓不再返回 `null`，注液与换液即时刷新。

2. **[P2] 两用交叉器图鉴缺少物品传输速率与容量说明**（`Junction.java` 21~56 行）
   - 现状：继承 `LiquidJunction`，未在 `setStats()` 中补充物品通道速度与单向缓冲容量，玩家无法从图鉴判断它与原版交叉器的吞吐差异。
   - 建议：在 `setStats()` 中补充物品容量与通行速度（或每方向吞吐估算）。

---

## 7. 多人暂停系统（`Silicon.java` / `Vars.java`）

**涉及文件**：
- `src/silicon/Silicon.java`
- `src/silicon/Vars.java`

### 问题清单

1. **[P1] ✅ 已修复：白名单与暂停模式未持久化**
   - 处理：新增 `loadPauseSettings()` / `savePauseSettings()`，启动时恢复 `pauseMode` 与 `pauseWhitelist`，通过设置、聊天命令或联机包变更时同步落盘，并修正 `!pause on/off` 反馈文案。

2. **[P1] ✅ 已修复：`pauseMode == 0` 时客机每 60 秒无限重发暂停请求**
   - 处理：服务端拒绝时回包 `pause-denied` 终止客机重试并弹提示，同时客机重试上限封顶为 2 次并增加聊天/输入框焦点防误触（同步覆盖 I 键消息面板热键）。

---

## 8. 消息系统、多人同步与消息面板（`MessageSystem` / `MessageSync` / `MessagePanel` / `MessageTest`）

**涉及文件**：
- `src/silicon/util/MessageSystem.java`
- `src/silicon/util/MessageSync.java`
- `src/silicon/ui/MessagePanel.java`
- `src/silicon/world/blocks/sandbox/MessageTest.java`
- `src/silicon/util/SatelliteAlerts.java`

### 问题清单

1. **[P0] ✅ 已修复：专用无头服务器构造任意 `Message` 必抛 `NullPointerException`**
   - 处理：`MessageSystem.tint()` 在 `Tex.whiteui == null` 时安全返回 `null`，`Message.background(Color)` 补空判。

2. **[P0] ✅ 已修复：`MessageSync` 存在联机越权删改、提权为全局消息及无限制刷屏风险**
   - 处理：`removeRequested`/`updateRequested` 改为强制校验 `m.team == player.team() && ownsSourceBlock(player, m.senderKey)`；`copyRequestedFields` 移除对 `type` 与 `global` 的覆写；`applyServerRequest` 新增单包操作数上限（16）、按玩家滑动窗口限流、文本/缩放/TTL 清洗、禁止非管理员客机设 `global=true`、强制校验持续消息来源块及单队持续消息上限（8）。

3. **[P1] ✅ 已修复：`MessagePanel.readMessages` 集合只增不删，长局持续泄漏内存**
   - 处理：在 `messageRemoved`/`messageTrimmed` 中移除对应 `msg`，在 `messagesCleared` 中清空 `readMessages`。

4. **[P1] ✅ 已修复：`MessageTest` HEX 颜色校验只查长度不查字符，输入非法字符直接崩溃**
   - 处理：`isValidHex()` 逐字符校验 `[0-9a-fA-F]` 并对 `Color.valueOf` 增加异常捕获；`swatch()` 增加 `Tex.whiteui == null` 防护并按 `rgba8888` 缓存。

5. **[P1] ✅ 已修复：持续消息挤占上限且部分实时更新未同步到面板**
   - 处理：`trimOverflow()` 仅统计瞬时消息条数；`MessageRow.refreshLive()` 补齐空正文动态挂载、实时图标与收起态气泡底色同步；收起态 `squareBtn` 点击时同步触发 `msg.onClick`。

6. **[P2] ✅ 已修复：硬编码中文与逐帧临时对象分配**
   - 处理：补齐 `message-panel.unread` 双语键；复用 `Vec2`/`Color`/`Seq` 缓冲消除 `MessagePanel` 逐帧 GC 与 `MessageTest` 逐帧 `Drawable` 分配（联机客机坐标跳转后续可按需扩展协议字段）。

---

## 9. 信号系统与覆盖层（`SignalDetector` / `SignalOverlay` / `SignalSpectrum` / `SignalRelay` / `SignalBindUI` / `SatelliteLocator`）

**涉及文件**：
- `src/silicon/world/blocks/signal/SignalDetector.java`
- `src/silicon/util/SignalOverlay.java`
- `src/silicon/ui/SignalSpectrum.java`
- `src/silicon/world/blocks/signal/SignalRelay.java`
- `src/silicon/world/blocks/signal/SignalChannel.java`
- `src/silicon/util/SignalBindUI.java`
- `src/silicon/world/blocks/signal/SatelliteLocator.java`

### 问题清单

1. **[P0] ✅ 已修复：`SignalDetector` 设 `update = false` 导致被动干扰测向扇区完全失效**
   - 处理：`rebuildCache()` 改为首次脏重建扫描 `Vars.world.tiles`（保留 `Groups.build` 兼容无头单测），`onProximityAdded`/`onRemoved`/`changeTeam` 增量维护 `detectorCache`，无命中返回静态 `EMPTY`。

2. **[P1] ✅ 已修复：H 键信号覆盖层未判断输入框焦点，打字含 `H` 时会反复误开关**
   - 处理：`SignalOverlay.update()` 屏蔽菜单、键盘聚焦（`Core.scene.hasKeyboard()`）及聊天框展开态下的热键响应。

3. **[P1] ✅ 已修复：范围热力图缓存未感知断电/停用，无在轨卫星时画面永久陈旧**
   - 处理：`SignalSourceBuild`/`SignalJammerBuild` 在 `emitting()`/`jamming()` 状态翻转时立即调用 `SignalChannel.bumpRevision()`，并在 `SignalOverlay` 增加 30 tick 静态兜底刷新。

4. **[P1] ✅ 已修复：频谱面板“占用”列泄漏全图敌方干扰器数量，且推荐信道噪底口径不一致**
   - 处理：`SignalSpectrum` 的 `jamCnt` 改为仅统计本队干扰器（敌方干扰仍体现在本点干扰功率 `I` 与被动测向）；`SignalChannel` 新增 `lastCleanNoise(ch)` 供频谱与检测器准确展示不含本源 ACI 的外部噪底。

5. **[P2] ✅ 已修复：热路径重复扫描与杂项瑕疵**
   - 处理：`SignalRelay.allRelays` 改用静态 `EMPTY` 零分配、`signalChannel()` 按 `topologyRevision()` 缓存、`drawSelect()` 静态化 `SAT_DIAMOND_COLOR`；移除 `SatelliteLocator` 重复的 `Stat.powerUse`；`SignalBindUI` 补齐同编码去重与 5 tick 节流。

---

## 10. 物品中转中枢（`ItemTransferHub.java`）

**涉及文件**：`src/silicon/world/blocks/distribution/ItemTransferHub.java`

### 问题清单

1. **[P0] ✅ 已修复：`findNearestSupplier` 在空判前解引用 `b.items.length()`**
   - 处理：直连与 BFS 两层循环均将 `b == consumer || !b.isValid() || b.items == null` 提前到 `item.id >= b.items.length()` 之前。

2. **[P1] ✅ 已修复：`directTransfer` 数组越界检查顺序写反**
   - 处理：先校验 `item.id >= supplier.items.length()` 再调用 `supplier.items.get(item)`，并同步校验 `consumer.items`。

3. **[P1] ✅ 已修复：放置预览 `drawPlace` 将中枢间连接计入 `maxConnections`，与实际自动连接不符**
   - 处理：第一阶段匹配中枢时不再受 `maxConnections` 截断也不递增 `simulated`，与 `autoConnectNearby()` 严格一致。

4. **[P2] ✅ 已修复：配置绘制每帧重复 BFS、仓库双倍 BFS 与调试流量重复统计**
   - 处理：`drawConfigure()` 改用复用缓冲单次 BFS 收集整网成员并用 `IntSet` 去重多格建筑；`pushSurplusToCore()` 复用已探测的 `probedCore`；消除 `"推:仓库"` 重复累加与失败误记。

---

## 11. 自动更新器（`UpdateChecker.java`）

**涉及文件**：`src/silicon/util/UpdateChecker.java`

### 问题清单

1. **[P1] ✅ 已修复：自动重启线程存在退出竞态，且启动命令不兼容部分平台**
   - 处理：在 `Core.app.exit()` 前拉起独立 OS 延迟子进程（Windows 使用 `cmd` + 环境变量传参防注入，Unix 使用 `sh -c` 位置参数），并在移动端/非 JAR 环境或拉起失败时降级提示手动重启。

2. **[P1] ✅ 已修复：`versionInJar()` 单次 `zin.read(buf)` 未循环读满，可能截断 `mod.hjson`**
   - 处理：改用 `ByteArrayOutputStream` 循环读至 `-1`（上限 64 KB）。

3. **[P1] ✅ 已修复：双浮窗每帧互抢 Z-Order，且手动重检未重置 `dialogDismissed`**
   - 处理：`check(true)` 与 `showUpdateDialog()` 重置 `dialogDismissed = false`；改为 `toFront()` 并让 `popupTable` 在 `infoPopup` 显示时让位，消除双浮窗每帧互抢。

4. **[P2] ✅ 已修复：Windows 运行期覆盖已加载 JAR 易删除失败并残留 `.part` 文件**
   - 处理：`moveTo` 失败时回退直写并校验字节数，`finally` 统一清理残留 `Silicon.jar.part`。

---

## 12. 方块注册、卫星通知与音效系统（`Blocks` / `SatelliteLauncher` / `SatelliteManager` / `SiliconSounds`）

**涉及文件**：
- `src/silicon/content/block/Blocks.java`
- `src/silicon/world/blocks/satellite/SatelliteLauncher.java`
- `src/silicon/util/SatelliteManager.java`
- `src/silicon/util/SiliconSounds.java`

### 问题清单

1. **[P1] ✅ 已修复：`mineConverter` 遗漏 `alwaysUnlocked = true`，战役模式永久锁死**（`Blocks.java` 95~103 行）
   - 处理：已在 `Blocks.java` 中为 `mineConverter` 补齐 `alwaysUnlocked = true;`。

2. **[P1] ✅ 已修复：卫星产星完成提示未绑定 `.team(team)`，联机向敌队泄露情报且专用服/非房主队伍收不到**
   - 处理：结合 `MessageSystem` 无头安全修复，`SatelliteLauncher` 改为仅权威端投递并显式绑定 `.team(team)`，`SatelliteManager` 击落提示移除 `!Vars.headless` 限制并标记 `.global(true)`。

3. **[P1] `rollGenerator` 注册配置与默认实现及文档描述差 10 倍**（`Blocks.java` 68~77 行）
   - 现状：`Blocks.java` 覆写了 `size = 1`、`powerStoredProductionPercentage = 0.001f`（0.1%/s）、`powerChangedProductionPercentage = 0.005f`，与 `RollGenerator` 构造默认值（`size = 3`、`0.01f`、`0.05f`）及 README / 代码注释中描述的 `1%/s` 明显不符。
   - 建议：核对数值策划预期，统一代码数值、图鉴与文档说明。

4. **[P2] ✅ 已修复：`SiliconSounds` 播放失败仍锁定独占冷却**（`SiliconSounds.java` 169~177 行）
   - 处理：`playOrFallback()` 改为仅当 `s.at(...) >= 0` 时才加入 `playing` 独占冷却集合。
