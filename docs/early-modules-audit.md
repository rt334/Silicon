# 模组存量模块代码审计与优化建议

> 审计基准：`fork/main`（`a0.14.1.9p`）
> 说明：本文档仅整理非当前负责人维护的早期方块与基础/核心系统的现状问题与优化方向，供对应模块负责人排期评估，未对下述文件做代码改动。

## 优先级总览

| 优先级 | 模块 | 核心问题 |
|---|---|---|
| **P0** | 电力保护器 `PowerProtector` | 恢复期遇到 `BeamNode` 强转 `PowerNode` 存在 `ClassCastException` 风险；`items.length == 0` 导致空电网退出条件永不触发 |
| **P0** | 消息系统 `MessageSystem` / `MessageSync` | `Message` 字段初始化无条件解引用 `Tex.whiteui`，专用无头服必崩；客机可越权删除/篡改全局消息并将队伍消息提权为全局 |
| **P0** | 信号检测器 `SignalDetector` | 设了 `update = false` 导致不进 `Groups.build`，`allDetectors()` 恒空，H 键被动干扰测向扇区完全失效 |
| **P0** | 物品中转中枢 `ItemTransferHub` | `findNearestSupplier` 在判空 `b.items == null` 之前解引用 `b.items.length()`，存在直接 `NPE` 风险 |
| **P1** | 电力保护器 `PowerProtector` | 提前退出未归零 `tickPPower/tickRPower`；利息公式多除了一次 60；每帧 `contains` 嵌套扫网 |
| **P1** | 矿物转换器 `MineConverter` / `Blocks` | 客机成本请求挂在 `ClientLoadEvent` 而非 `WorldLoadEvent`；`TreeMap<Float, Item>` 吞同稀有度矿物；注册漏掉 `alwaysUnlocked = true` |
| **P1** | 发电泵 `GeneratorPump` | `onProximityUpdate` 缺少混合液体拦截，与放置预览口径不一致且会叠加异种液体倍率 |
| **P1** | 开关 `Switch` | `placeEnded` 无条件覆盖原理图预设状态；`updateTile` 未排除控制另一个开关；预览未校验 `plan.tile()` 与同队 |
| **P1** | 两用仓储 `DualPurposeStorager` | `setBars` 捕获首次悬停时的液体实例，空罐或换液时进度条不会实时出现/切换 |
| **P1** | 多人暂停 `Silicon` / `Vars` | 白名单与暂停模式未持久化；房主关闭暂停模式时客机每 60 秒无限重发 `pause` 请求 |
| **P1** | 消息面板/测试 `MessagePanel` / `MessageTest` | `readMessages` 只增不删内存泄漏；HEX 校验只查长度不查字符导致 `NumberFormatException`；持续消息占满上限会立即淘汰新瞬时消息 |
| **P1** | 信号覆盖/频谱 `SignalOverlay` / `SignalSpectrum` | H 键未检查输入框焦点导致打字误开关；断电/停用未触发热力图失效；频谱占用列泄漏全图敌方干扰器数量 |
| **P1** | 物品中转中枢 `ItemTransferHub` | `directTransfer` 越界检查顺序写反；放置预览将无上限的中枢间连接计入 `maxConnections` 导致与实际不符 |
| **P1** | 自动更新器 `UpdateChecker` | 自动重启线程 `sleep(2s)` 随即 `Core.app.exit()` 杀进程；`ZipInputStream` 单次 `read` 可能截断 `mod.hjson`；双浮窗每帧互抢 Z-Order |
| **P1** | 卫星通知 & 方块注册 `SatelliteLauncher` / `Blocks` | 产星完成提示未绑定 `.team(team)` 联机向敌队广播且专用服收不到；`rollGenerator` 注册倍率与文档差 10 倍 |
| **P2** | 杂项与性能 | 停机仍播帧动画、每帧临时对象/颜色分配、`MessagePanel` 硬编码中文未读标签、热路径重复扫源/BFS、`SatelliteLocator` 重复功耗条目、`SiliconSounds` 失败仍锁冷却 |

---

## 1. 电力保护器（`PowerProtector.java`）

**涉及文件**：`src/silicon/world/blocks/power/PowerProtector.java`

### 问题清单

1. **[P0] 恢复期连接 `BeamNode` 时存在强转崩溃风险**（423 行、437 行）
   - 现状：`getLink()` 在筛选 `BeamNode.BeamNodeBuild` 时写成 `((PowerNode) p.block).maxNodes`，但 `BeamNode` 继承自 `PowerBlock` 而非 `PowerNode`，在含光束节点的地图（如 Erekir）触发恢复重连时会直接抛出 `ClassCastException`。此外 437 行最终只放行 `PowerNodeBuild`，即便不崩也无法真正连上 `BeamNode`。
   - 建议：移除对 `BeamNode` 的错误强转（若仅支持 `PowerNode` 则删去 `BeamNode` 分支；若要支持 `BeamNode` 则按其自身连接语义单独处理）。

2. **[P0] 空电网退出条件恒为 `false`**（215 行、227 行）
   - 现状：进入/退出保护判断写成了 `power.graph.all.items.length > 0` 与 `power.graph.all.items.length == 0`。Arc `Seq.items` 是底层容量数组，长度恒大于 0 且不会缩为 0，应使用 `power.graph.all.size`。
   - 建议：统一改为 `power.graph.all.size`。

3. **[P1] 异常/PowerVoid 提前返回未归零动态功率缓存**（199~210 行）
   - 现状：检测到同图存在第二个 `PowerProtector`（`error = true`）或存在 `PowerVoid` 时直接 `return`，未将 `tickPPower` / `tickRPower` 归零；而 `getPowerProduction()` 与 `consumePowerDynamic` 直接读取这两个字段，可能持续向电网注入或抽取幽灵电力。
   - 建议：在所有提前 `return` 分支前显式清零 `tickPPower = 0f; tickRPower = 0f;`。

4. **[P1] `updateTile()` 每帧嵌套扫描电网**（201~210 行）
   - 现状：遍历 `team.data().buildingTypes` 后再逐个调 `power.graph.all.contains(b)`，时间复杂度为 $O((P + V) \cdot G)$。
   - 建议：参考 `RollGenerator` 的已优化写法，单遍遍历 `power.graph.all` 同时检测同队其他 `PowerProtector` 与 `PowerVoid`；`canPlaceOn()`（134/142/152 行）同理改用按 `size` 有界遍历并提前终止，避免扫描 `items` 尾部空槽。

5. **[P1] 恢复期利息计算被二次除以 60**（322~325 行）
   - 现状：`interestPerSecond = totalSpentPower * secondRecoveryRate / 60;` 紧接着又 `interestPerTick = interestPerSecond / 60;`，实际利率变成设计值（`0.1%/s`）的 1/60。
   - 建议：确认预期利率口径后去掉多余的一次 `/ 60`。

6. **[P2] 状态条可读性偏弱**（99~123 行）
   - 现状：保护期只显示“保护中”静态文字，恢复期只显示累计欠电总量，看不到剩余保护时间、30 秒增长退出倒计时以及偿还比例。
   - 建议：在保护/恢复状态条上显示剩余倒计时（如 `保护中 03:42`）或增长退出进度，以及已偿还/待偿还比例。

---

## 2. 矿物转换器与帧动画基类（`MineConverter.java` / `FrameBlock.java` / `StatValues.java`）

**涉及文件**：
- `src/silicon/world/blocks/production/MineConverter.java`
- `src/silicon/world/blocks/FrameBlock.java`
- `src/silicon/world/meta/StatValues.java`

### 问题清单

1. **[P1] 多人客机切图后不会主动请求服务端矿物成本**（`MineConverter.java` 104~108 行）
   - 现状：`costsRequestPacket` 挂在 `EventType.ClientLoadEvent`（游戏启动完毕触发一次，此时尚未联机，`net.client()` 为 `false`），实际进入服务器地图时触发的是 `WorldLoadEvent`，导致该请求逻辑基本不生效，完全依赖服务端 `PlayerJoin` 或本地回退。
   - 建议：将请求触发时机迁到 `onWorldLoad()`（当 `net.client()` 时发送请求，并保留 `PlayerJoin` 推送作为双保险）。

2. **[P1] 图鉴换算表会吞掉同稀有度矿物**（`MineConverter.java` 49~52、225~240 行；`StatValues.java` 19~31 行）
   - 现状：`scaled` 使用 `TreeMap<Float, Item>` 以相对倍率为键，并执行 `if (!scaled.containsKey(key)) scaled.put(key, i.key);`。若地图上两种矿物（如铜和铅）数量与钻头时间算出的成本恰好相等，第二种矿物会被直接丢弃，不会出现在图鉴中。
   - 建议：改用有序列表（如 `Seq<ScaledEntry>` 按倍率排序）替代以 `Float` 为唯一键的 `TreeMap`。

3. **[P2] 停机/断电/卡满时动画依然全速旋转**（`FrameBlock.java` 31~36 行；`MineConverter.java` 317、432、449 行）
   - 现状：`FrameBuild.draw()` 直接按全局 `Time.time` 计算帧下标，不看运行状态；而 `MineConverterBuild` 定义并序列化了 `warmup` 字段却从未参与逻辑或绘制。
   - 建议：在 `MineConverterBuild` 中根据实际消耗/产出状态推进动画相位或 `warmup`，停机/空闲时暂停或减速。

4. **[P2] 配置面板缺少当前地图换算参考**（`MineConverter.java` 385~392 行）
   - 现状：点击方块只弹出原版 `ItemSelection` 图标网格，无法直观看到当前地图内正在消耗什么原料、各矿物相对价值比。
   - 建议：可在配置面板顶部或悬停条补充当前输入原料与目标产物的近似换算比。

---

## 3. 发电泵（`GeneratorPump.java`）

**涉及文件**：`src/silicon/world/blocks/power/GeneratorPump.java`

### 问题清单

1. **[P1] 混合液体地格判定与放置预览不一致**（180~189 行 vs 285~294 行）
   - 现状：`drawPlace()` 遇到多种可抽液体时会将 `liquidDrop` 置 `null` 拒绝预览；但建成后 `onProximityUpdate()` 未检测混合液体，直接把所有可抽地格的 `liquidMultiplier` 累加到最后遍历到的 `liquidDrop` 上，导致混踩油/水等地形时抽速异常虚高。
   - 建议：`onProximityUpdate()` 补齐与 `drawPlace()` 一致的混合液体检测（或仅累加主液体地格，明确设计口径）。

2. **[P2] 状态条冗余与历史命名残留**（104~126 行、212 行）
   - 现状：`setBars()` 在 `consPower.usage == 0` 时仍额外添加 `poweramount` 条，与下方 `bar.poweroutput` 重复显示两条电力条；内部类仍保留早期名称 `EasierMdyGeneratorPumpBuild`（改名需注意若有反射/外部引用则同步检查）。
   - 建议：仅在确实存在有效电力消耗/缓冲时再添加 `poweramount` 条。

---

## 4. 利滚利发电机（`RollGenerator.java`）

**涉及文件**：`src/silicon/world/blocks/power/RollGenerator.java`

### 问题清单

1. **[P2] `draw()` 每帧解析颜色字符串分配新对象**（222 行）
   - 现状：`Draw.color(Color.valueOf("f8c266"))` 在每台发电机每一帧都触发字符串解析和 `new Color()`。
   - 建议：提取为 `private static final Color EFFECT_COLOR = Color.valueOf("f8c266");`。

2. **[P2] 读档缺少非法浮点值清洗 & 图鉴信息偏少**（73~76、268~273 行）
   - 现状：`read()` 直接读入 `currentPowerProduction / maxPowerGeneration / lastCurrentPowerProduction`，未在读档处过滤 `NaN / Infinite`；`setStats()` 只展示了 `productionTime: 1s`，玩家难以从图鉴了解 1%/s 复利上限及遇 `PowerVoid` 停机机制。
   - 建议：读档对非有限浮点值归零，并在图鉴中补充基础产出比例与特性说明。

---

## 5. 开关（`Switch.java`）

**涉及文件**：`src/silicon/world/blocks/defense/Switch.java`

### 问题清单

1. **[P1] 蓝图/原理图放置后预设开关状态被覆盖**（68~73 行）
   - 现状：`placeEnded()` 无条件执行 `build.fE = build.front().enabled;`，忽略了传入参数 `config`（当玩家通过蓝图或复制放置并携带预设 `Boolean` 状态时，会被前方建筑当前状态覆盖）。
   - 建议：仅在 `config == null` 时才同步前方建筑的初始状态。

2. **[P1] `updateTile()` 未排除控制另一个 `SwitchBuild`**（94~98 行 vs 80、107 行）
   - 现状：`drawSelect()` 与 `configTapped()` 都排除了 `front() instanceof SwitchBuild`，但 `updateTile()` 漏了该判断，导致两个开关串联时仍会强行改写下一个开关的 `enabled`。
   - 建议：在 `updateTile()` 条件中补上 `!(front() instanceof SwitchBuild)`。

3. **[P2] 放置预览缺少边界与同队校验**（53~65 行）
   - 现状：`drawDefaultPlanRegion()` 直接调用 `plan.tile().x` 且未检查 `front.team == player.team()`，在 `plan.tile() == null` 或面对敌方建筑时可能空指针或误显开启贴图。
   - 建议：判空 `plan.tile()`，并校验 `player != null && front.team == player.team()`。

---

## 6. 两用仓储（`DualPurposeStorager.java`）与两用交叉器（`Junction.java`）

**涉及文件**：
- `src/silicon/world/blocks/container/DualPurposeStorager.java`
- `src/silicon/world/blocks/distribution/Junction.java`

### 问题清单

1. **[P1] 两用仓储液体状态条无法随注液/换液动态刷新**（`DualPurposeStorager.java` 75~86 行）
   - 现状：`addBar("liquid", ...)` 在构建 `Bar` 时就判断了空罐并直接 `return null`，非空时又将当时的 `Liquid liq` 捕获进 lambda。结果是：悬停空罐时看着导管注入液体，进度条不会出现；排空后换另一种液体，条名和颜色仍停留在旧液体。
   - 建议：始终返回一个动态读取 `b.liquids.current()` 的 `Bar`（空时显示空标签/灰条或 0 填充，非空时动态取当前 `localizedName` 与 `barColor()`）。

2. **[P2] 两用交叉器图鉴缺少物品传输速率与容量说明**（`Junction.java` 21~56 行）
   - 现状：继承 `LiquidJunction`，未在 `setStats()` 中补充物品通道速度与单向缓冲容量，玩家无法从图鉴判断它与原版交叉器的吞吐差异。
   - 建议：在 `setStats()` 中补充物品容量与通行速度（或每方向吞吐估算）。

---

## 7. 多人暂停系统（`Silicon.java` / `Vars.java`）

**涉及文件**：
- `src/silicon/Silicon.java`（551~596、820~833、853~942 行）
- `src/silicon/Vars.java`（16~33 行）

### 问题清单

1. **[P1] 白名单与暂停模式未持久化**
   - 现状：`Vars.pauseWhitelist` 与 `Vars.pauseMode` 仅存在内存字段中（设置页滑块虽会写 `Core.settings` 的 `"pauseMode"`，但 `init()` 启动时未读回 `Vars.pauseMode`），重启游戏后白名单全部丢失、服务端默认回到 `0`。
   - 建议：启动时从 `Core.settings` 恢复 `pauseMode` 与 `pauseWhitelist`，增删白名单时同步落盘。

2. **[P1] `pauseMode == 0` 时客机每 60 秒无限重发暂停请求**（`Silicon.java` 559、820~832 行）
   - 现状：客机按下暂停键后置 `Vars.pause.complete = false`；若服务端处于关闭模式（`pauseMode == 0`）或玩家不在白名单内，服务端直接 `return` 不回 `"paused"` 包，客机 `update` 循环就会每 60 秒重发一次 `"pause"`，直到断线或重开。
   - 建议：服务端拒绝暂停时回一个拒绝包（或仅在有限次数内重试/超时放弃），避免无意义定时发包。

---

## 8. 消息系统、多人同步与消息面板（`MessageSystem` / `MessageSync` / `MessagePanel` / `MessageTest`）

**涉及文件**：
- `src/silicon/util/MessageSystem.java`
- `src/silicon/util/MessageSync.java`
- `src/silicon/ui/MessagePanel.java`
- `src/silicon/world/blocks/sandbox/MessageTest.java`
- `src/silicon/util/SatelliteAlerts.java`

### 问题清单

1. **[P0] 专用无头服务器构造任意 `Message` 必抛 `NullPointerException`**（`MessageSystem.java` 517、691 行；`SatelliteAlerts.java` 150~156 行）
   - 现状：`Message` 字段初始化写成 `public Drawable background = tint(0.45f, 0.45f, 0.45f, 0.4f);`，而 `tint()` 直接调用 `((TextureRegionDrawable) Tex.whiteui).tint(...)`。专用无头服务器中 `Tex.whiteui == null`，因此任何 `new Message(...)` 都会立即崩溃——甚至连 `SatelliteAlerts.postAlert()` 特意绕开 `background(Color)` 改调 `MessageSystem.newMessage(...)` 的无头兜底分支也同样会崩。此外客户端链式调用 `.background(Color)` 时也会多分配一次无用的默认 `Drawable`。
   - 建议：`tint()` 在 `Tex.whiteui == null` 时返回 `null`（或将 `background` 改为懒初始化，仅在客户端渲染侧使用 `bubbleColor` 生成）。

2. **[P0] `MessageSync` 存在联机越权删改、提权为全局消息及无限制刷屏风险**（`MessageSync.java` 113~134、143~159、163~182 行）
   - 现状：
     - `removeRequested` 与 `updateRequested` 用 `m.visibleTo(player.team())` 做权限校验，而非校验 `ownsSourceBlock(player, m.senderKey)`。若某队伍发布了全局持续消息（`global == true`），敌方玩家满足 `visibleTo`，可直接发送 `REQ_REMOVE` / `REQ_UPDATE` 删除或篡改对方消息；
     - `copyRequestedFields`（166~167 行）直接复制 `target.global = src.global; target.type = src.type;`，与 152 行自身注释（“防止把队伍消息提升为全局泄给敌方”）完全相反，任意客户端可将同队消息提权成全服全局消息；
     - `applyServerRequest` 对客机 `REQ_ADD` 没有任何频率限制、单玩家数量上限与标题/正文长度限制，且允许客机直接发送 `global = true` 或大量 `PERSISTENT` 消息（绕过 `trimOverflow`）撑爆服务端内存与带宽。
   - 建议：`REQ_REMOVE`/`REQ_UPDATE` 强制校验来源归属（`m.team == player.team()` 且 `ownsSourceBlock`）；`copyRequestedFields` 禁止修改 `global`/`type`；对客机请求增加限流、文本长度截断及单队伍持续消息数上限。

3. **[P1] `MessagePanel.readMessages` 集合只增不删，长局持续泄漏内存**（`MessagePanel.java` 89、275、577~608、626 行）
   - 现状：`readMessages` 强引用所有曾被标记已读的 `Message` 对象（含其字符串与闭包引用），但 `messageRemoved()`、`messageTrimmed()`、`messagesCleared()` 及切图重置时从未从中移除旧元素。
   - 建议：在 `messageRemoved` / `messageTrimmed` 中同步 `readMessages.remove(msg)`，在 `messagesCleared` 与 `WorldLoadEvent` 中调用 `readMessages.clear()`。

4. **[P1] `MessageTest` HEX 颜色校验只查长度不查字符，输入非法字符直接崩溃**（`MessageTest.java` 112~117、215 行）
   - 现状：`isValidHex(String s)` 仅判断去掉 `#` 后的长度是否为 6 或 8，未校验 `[0-9a-fA-F]`。玩家在输入框键入任意 6 位非十六进制字符（如 `"zzzzzz"`）即触发 `Color.valueOf(text)` 抛出 `NumberFormatException`。
   - 建议：校验每个字符均为合法十六进制字符，或对 `Color.valueOf` 加 `try/catch` 兜底。

5. **[P1] 持续消息挤占上限且部分实时更新未同步到面板**（`MessageSystem.java` 297~306、370~392 行；`MessagePanel.java` 1063~1088、1205、1224 行）
   - 现状：
     - `trimOverflow()` 用总长度 `data.size > maxMessagesSetting()` 触发淘汰，若持续型消息已占满上限，新到达的瞬时消息会被立刻淘汰；
     - `MessageRow.refreshLive()` 仅刷新已存在的 `titleLabel`/`contentLabel` 和展开态背景：若消息创建时正文为空（`contentLabel == null`），后续修改正文永远不显示；修改图标、`priority` 排序或收起态气泡颜色也不会即时反映；
     - 收起态 `squareBtn`（1205 行）消费了点击事件且只调用 `markRead`，导致带点击跳转的告警（如 `SatelliteAlerts` 的 `onClick`）在收起态无法触发跳转。
   - 建议：上限裁剪仅统计瞬时消息数；持续消息属性变更时补齐图标/收起态底色/优先级重排与空正文动态挂载；收起态点击按钮同步转发 `msg.onClick`。

6. **[P2] 硬编码中文、逐帧临时对象分配与联机客机点击跳转缺失**（`MessagePanel.java` 190、268~269、517~519、695、702、816、1114 行；`MessageTest.java` 210 行；`SatelliteAlerts.java` 162~164 行）
   - 现状：`MessagePanel` 190 行写死 `"【未读消息：" + unread + "】"` 未走 `Core.bundle`；`markVisibleRead` 每帧每条未读行分配两个 `new Vec2`，`MessageList.act/reflow`、`titleBarColor`、`bubbleFillColor` 每帧分配 `ArrayList`/`Seq`/`Color`；`MessageTest` 210 行 `imageDraw(() -> swatch(color))` 每帧新建染色 `Drawable`；`SatelliteAlerts` 仅在本地 `onClick` 绑定镜头跳转，联机客机收到的镜像不含坐标无法点击跳转。
   - 建议：补全未读文案国际化键；复用 `Tmp.v1/v2` 与预分配容器/颜色字段；`Message` 可增加可选世界坐标字段供跨端点击定位。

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

1. **[P0] `SignalDetector` 设 `update = false` 导致被动干扰测向扇区完全失效**（`SignalDetector.java` 53~62、189 行；`SignalOverlay.java` 767~775 行）
   - 现状：`SignalDetector` 构造器将 `update = false`，此类建筑不会加入 `Groups.build`（`SignalSource.java` 67 行已有明确注释指出这一点）。但 `SignalDetector.rebuildCache()` 仍遍历 `Groups.build` 收集实例，导致 `allDetectors(team)` 永远返回空列表，H 键信号覆盖层中的被动干扰测向扇区（`drawDfCone`）永远不会绘制。
   - 建议：在 `SignalDetectorBuild` 的 `onProximityAdded`/`onRemoved`/`changeTeam` 中直接维护按队静态表（或改为 `update = true` 并配合世界加载遍历 `Vars.world.tiles` 重建）。

2. **[P1] H 键信号覆盖层未判断输入框焦点，打字含 `H` 时会反复误开关**（`SignalOverlay.java` 344~352 行）
   - 现状：`SignalOverlay.update()` 直接检测 `Core.input.keyDown(Silicon.keySignalView)`，未检查 `Core.scene.hasKeyboard()`、`Vars.ui.chatfrag.shown()` 或 `Vars.state.isMenu()`。玩家在聊天框、方块搜索框或配置文本框中输入字母 `h` 时，信号覆盖层与底部 HUD 会随之反复切换开关。
   - 建议：增加 `if (Vars.state.isMenu() || Core.scene.hasKeyboard())` 保护，聚焦文本输入时屏蔽热键触发。

3. **[P1] 范围热力图缓存未感知断电/停用，无在轨卫星时画面永久陈旧**（`SignalOverlay.java` 642~655 行；`SignalSource.java` / `SignalJammer.java`）
   - 现状：`drawRangeComposite()` 仅在存在在轨卫星时按 5 tick 节流重绘，否则完全依赖 `SignalChannel.topologyRevision()`。但信号源或干扰器断电、来电或被逻辑/开关切换 `enabled` 时，并不会递增 `topologyRev`，导致范围模式热力图在视角不动时长期显示已断电的信号/干扰状态。
   - 建议：在 `SignalSourceBuild`/`SignalJammerBuild` 的运行状态（`emitting()` / `jamming()`）翻转时调用 `SignalChannel.bumpRevision()`，或为地面静态网设置较低频率（如 30 tick）的兜底刷新。

4. **[P1] 频谱面板“占用”列泄漏全图敌方干扰器数量，且推荐信道噪底口径不一致**（`SignalSpectrum.java` 195~223 行）
   - 现状：
     - `jamCnt` 遍历全局 `SignalJammer.allJammers()` 且不做距离与阵营过滤，战争迷雾中远在地图另一端的敌方干扰器数量会直接暴露在面板“占用”列中；同时地面 `srcCnt` 为全图统计而卫星 `satCnt` 为本点可达统计，两类口径混在同一个数字里；
     - `bestCleanNoise`（223 行）直接读取 `intBuf[bestCleanCh]`，但当宿主是 `SignalSource` 时，其他信道的 `intBuf` 包含了本源当前信道泄露过去的邻信道干扰（ACI），切换后该部分本会消失，导致推荐行显示的噪底虚高。
   - 建议：占用列仅统计覆盖到本点 `(at.x, at.y)` 的发射机，且对敌方干扰器不暴露精确台数（仅靠干扰功率 `I` 体现或只计本队干扰器）；推荐信道噪底直接由 `cleanestChannel` 返回对应外部干扰值。

5. **[P2] 热路径重复扫描与杂项瑕疵**
   - `SignalRelay.java` 113 行 `relayCache.get(team, new Seq<>())` 每次调用都会先分配一个空 `Seq`（`SignalSource.allSources` 已改为 `Seq::new` 延迟分配，中继器未同步）；
   - `SignalChannel.java` 688 行在逐格覆盖热路径中反复调用 `rb.signalChannel()`（`SignalRelay.java` 230~238 行），每格都会线性扫描全队信号源/卫星，建议在 `SignalRelayBuild` 中缓存解析后的有效信道号；
   - `SignalRelay.java` 461 行 `drawSelect()` 每帧 `Color.valueOf("4de0ff")`；
   - `SatelliteLocator.java` 77 行重复调用 `stats.add(Stat.powerUse, 2000f, ...)`（构造器 129 行 `consumePower` 已自动添加，导致图鉴显示两条耗电）；
   - `SignalBindUI.java` 63~71 行每帧无节流拼接签名字符串，104~119 行未对同编码多信号源去重（`SignalRelay` 已去重）。

---

## 10. 物品中转中枢（`ItemTransferHub.java`）

**涉及文件**：`src/silicon/world/blocks/distribution/ItemTransferHub.java`

### 问题清单

1. **[P0] `findNearestSupplier` 在空判前解引用 `b.items.length()`**（1558、1583 行）
   - 现状：直连与 BFS 两层循环均先执行 `if (item.id >= b.items.length()) continue;`，直到两行之后（1560、1586 行）才检查 `b.items == null`。一旦直连列表里出现无物品模块的建筑或拆除中间态建筑，会直接抛出 `NullPointerException`。
   - 建议：将 `b == consumer || !b.isValid() || b.items == null` 提到循环首行，再做 `item.id >= b.items.length()` 判断。

2. **[P1] `directTransfer` 数组越界检查顺序写反**（1746 行）
   - 现状：`if (supplier.items == null || supplier.isValid() == false || supplier.items.get(item) <= 0 || item.id >= supplier.items.length())` 先调用了 `supplier.items.get(item)` 再判断 `item.id >= supplier.items.length()`，越界保护完全失效。
   - 建议：将 `item.id >= supplier.items.length()` 移到 `supplier.items.get(item) <= 0` 之前。

3. **[P1] 放置预览 `drawPlace` 将中枢间连接计入 `maxConnections`，与实际自动连接不符**（684~691 行 vs 967~971 行）
   - 现状：实际建成后的 `autoConnectNearby()` 中，中枢间连接存入无上限的 `hubLinks`，不消耗 `maxConnections` 配额；但 `drawPlace()` 的模拟循环在选中中枢时执行了 `simulated++` 且受 `simulated >= maxConnections` 限制，导致范围内存在多个中枢时，预览会漏画实际会自动接入的普通建筑（或多余中枢）。
   - 建议：`drawPlace()` 第一阶段选中中枢时不递增 `simulated` 且不受 `maxConnections` 截断，与 `autoConnectNearby()` 保持严格一致。

4. **[P2] 配置绘制每帧重复 BFS、仓库双倍 BFS 与调试流量重复统计**（1442/1452、1455/1464/1493/1496、2028~2048 行）
   - 现状：
     - `drawConfigure()` 每帧在 45×45 格网内枚举全部格子，多格建筑会被命中 `size²` 次，每次都重跑 `inSameNetwork(link)` 全网 BFS 并重复叠加绘制方框；
     - `pushSurplusToCore()` 对未满 90% 的仓库先在 1442 行 `findNearestCore` 探测一次，紧接着 1452 行又查一次；
     - 调试日志 `addFlow` 在 `pushSurplusToCore` 中按硬编码 `10` 累加（即使传输失败或搬运不足 10 件），且 `forceTransferToStorage` 内外各记一次 `"推:仓库"` 导致数据翻倍。
   - 建议：`drawConfigure` 用 `IntSet`/`ObjectSet` 按建筑去重并先跑一次 BFS 收集整网集合；复用 1442 行查到的 `probe` 核心引用；`addFlow` 仅在传输成功时按实际 `moved` 计数一次。

---

## 11. 自动更新器（`UpdateChecker.java`）

**涉及文件**：`src/silicon/util/UpdateChecker.java`

### 问题清单

1. **[P1] 自动重启线程存在退出竞态，且启动命令不兼容部分平台**（712~726 行）
   - 现状：`restartGame()` 启动新线程先 `Thread.sleep(2000L)` 再 `ProcessBuilder.start()`，但调用线程紧接着执行 `Core.app.exit()` 直接终止 JVM，导致后台线程大概率在 2 秒睡眠结束前随进程被杀，重启失败。同时硬编码命令 `"java"` 未区分 Windows `java.exe`、jpackage/Steam 打包启动器及 Android 环境。
   - 建议：在调用 `Core.app.exit()` 之前先拉起带独立延迟的子进程（或由外部脚本/子进程等待父 PID 退出后再启动），并在非桌面 JVM 环境降级为提示用户手动重启。

2. **[P1] `versionInJar()` 单次 `zin.read(buf)` 未循环读满，可能截断 `mod.hjson`**（549~552 行）
   - 现状：`ZipInputStream.read(byte[])` 不保证一次调用就读完整个条目（尤其分块压缩流），截断后可能漏掉 `version:` 字段导致返回 `null`，进而在 `jarMatchesTarget()` 中被当作“无法判定”而静默跳过版本校验。
   - 建议：改用循环读至 EOF（`ByteArrayOutputStream` 累加直到 `read` 返回 `-1`）。

3. **[P1] 双浮窗每帧互抢 Z-Order，且手动重检未重置 `dialogDismissed`**（106~115、582、640~644、700~704 行）
   - 现状：`popupTable` 与 `infoPopup` 的 `update()` 都写了 `if (Core.scene.root.getChildren().peek() != popup) Core.scene.root.addChild(popup);`，两者同时显示时会每帧互相置顶、持续触发场景层级抖动。另外手动 `check(true)` 仅重置 `dialogShown = false` 而未重置 `dialogDismissed = false`，关闭过一次后 `refreshBanner()` 无法按预期恢复展示。
   - 建议：仅在挂载时调用一次 `toFront()` 或让两个提示互斥展示；手动触发 `check(true)` 时一并重置 `dialogDismissed = false`。

4. **[P2] Windows 运行期覆盖已加载 JAR 易删除失败并残留 `.part` 文件**（497~506 行）
   - 现状：JVM 已通过类加载器打开当前 `Silicon.jar` 时，Windows 上 `f.delete()` 会静默返回 `false`，随后 `part.renameTo(target)` 失败，未显式清理 `.part` 文件或给出“需手动替换”的准确提示。
   - 建议：失败时检查返回状态、尝试延迟替换策略或在报错文案中明确提示关闭游戏后手动替换，并妥善清理无效 `.part` 临时文件。

---

## 12. 方块注册、卫星通知与音效系统（`Blocks` / `SatelliteLauncher` / `SatelliteManager` / `SiliconSounds`）

**涉及文件**：
- `src/silicon/content/block/Blocks.java`
- `src/silicon/world/blocks/satellite/SatelliteLauncher.java`
- `src/silicon/util/SatelliteManager.java`
- `src/silicon/util/SiliconSounds.java`

### 问题清单

1. **[P1] `mineConverter` 遗漏 `alwaysUnlocked = true`，战役模式永久锁死**（`Blocks.java` 95~102 行）
   - 现状：全部 19 个注册方块中，仅有 `mineConverter` 漏写了 `alwaysUnlocked = true;` 且未挂载科技树节点，导致玩家在战役模式中无法解锁建造。
   - 建议：补上 `alwaysUnlocked = true;`（或为其配置明确的科技树前置节点）。

2. **[P1] 卫星产星完成提示未绑定 `.team(team)`，联机向敌队泄露情报且专用服/非房主队伍收不到**（`SatelliteLauncher.java` 351~356 行；`SatelliteManager.java` 434~438 行）
   - 现状：`SatelliteLauncher` 生产完成时调用 `MessageSystem.info(...)` 未设置 `.team(team)`（`team == null` 等价所有队伍可见），当房主在联机服产星时经 `MessageSync` 广播会直接推送给敌队玩家（与 350 行“避免泄露敌方产星时机”注释相悖）；而外层 `if (!Vars.headless && (Vars.player == null || Vars.player.team() == team))` 又使得非房主队伍和专用服玩家完全收不到面板通知。`SatelliteManager` 434 行击落提示在专用服上同样被 `!Vars.headless` 跳过。
   - 建议：待 `MessageSystem` 修复无头 `Tex.whiteui` 空指针后，去掉外层 `!Vars.headless` 和 `Vars.player.team() == team` 过滤，统一在权威端投递并显式绑定 `.team(team)`（由 `MessageSync` 按队定向分发）。

3. **[P1] `rollGenerator` 注册配置与默认实现及文档描述差 10 倍**（`Blocks.java` 68~77 行）
   - 现状：`Blocks.java` 覆写了 `size = 1`、`powerStoredProductionPercentage = 0.001f`（0.1%/s）、`powerChangedProductionPercentage = 0.005f`，与 `RollGenerator` 构造默认值（`size = 3`、`0.01f`、`0.05f`）及 README / 代码注释中描述的 `1%/s` 明显不符。
   - 建议：核对数值策划预期，统一代码数值、图鉴与文档说明。

4. **[P2] `SiliconSounds` 播放失败仍锁定独占冷却 & 首次播放同步读盘**（`SiliconSounds.java` 40、88~90、169~177 行）
   - 现状：`playOrFallback()` 中即便 `s.at(...)` 返回 `-1`（如超距/静音未播放），仍将音效名加入 `playing` 独占集合锁定 3 秒；`ensureLoaded()` 在首次播放时于 UI 线程同步全量 `file.readBytes()` 加载全部 `.ogg` 音频可能造成瞬时卡顿；此外 `powerProtector()` 已定义但全仓无调用点（可确认是否遗漏接入或可清理）。
   - 建议：仅在播放返回值 `>= 0` 时加入独占集合；在 `ClientLoadEvent` 阶段预加载音效，避免战斗中首次触发卡顿。
