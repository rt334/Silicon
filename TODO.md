# Silicon 下一阶段更新 TODO

> 基准状态（2026-12-30）：
> - `fork/main`：`8b5a1be`（`a0.14.1.9p`，含 PR #4 80 项代码审查修复、安全/权限加固、LOIC 6 类目标优先级、三种卫星精准选点、万向交叉器自定义模板、矿物转换器与利滚利性能优化）
> - `fix/music-player-audit`：`dc347bc`（对应 `Xiaobei09/Silicon#38`，尚未合入 `fork/main`）
> - `feat/satellite-console-ui`：`74db90f`（对应上游 `SiliconMod/Silicon#79`，落后 `fork/main` 近期加固与优化）
> - `origin/test`：`0bc9a51`（`a0.13.0.0`）
>
> 关联设计文档：`docs/blocks/SatelliteLaunchPlan.md` · `docs/blocks/SatellitePhase3Plan.md` · `docs/early-modules-audit.md` · `docs/WORKFLOW.md`

---

## 阶段 1：主仓开放 Issue、信号系统收口与存量机制修复（目标 `a0.14.2.0p`）

### 1.1 信号系统缺陷修复、交互与性能优化（独立主线）
- [ ] **[P0] 补齐 18 秒断链应急维持告警与 H 键图例可见性**
  - 文件：`src/silicon/world/blocks/signal/SignalChannel.java`、`src/silicon/util/SatelliteAlerts.java`、`src/silicon/ui/SignalOverlayHud.java`
  - 问题：`SignalChannel.onSourceLost()` 锁定 `uplinkGraceUntil` 后未向本队投递 `MessageSystem` 节流告警（与 `SatelliteLaunchPlan.md` §3.5 脱节）；且 `SignalOverlayHud.legendSignature()`/`rebuildLegend()` 仅扫描 `SignalSource.allSources()`，应急维持期间该编码会直接从底部图例消失。
  - 改动：在权威端进入应急维持瞬间向本队发一次节流告警（附失联源坐标跳转）；底部图例补充展示仍处于 `hasUplink` 应急期的卫星编码并标注剩余秒数；同步消除 `SignalOverlayHud.update()` 逐帧新建 `StringBuilder` 与 `legendSignature` 的 GC 开销。
- [ ] **[P1] 修复信号检测器被动测向（DF）射线过短无法三角交汇的问题**
  - 文件：`src/silicon/world/blocks/signal/SignalDetector.java`、`src/silicon/util/SignalOverlay.java`
  - 问题：`DF_SECTOR_RADIUS = 52f`（仅 6.5 格），而 `SignalJammer` 作用半径为 15 格（`120px`）；在隐蔽干扰源外围架设两座检测器时，两条 6.5 格短扇区在地图上根本无法相交。
  - 改动：保留 ±18° 绯红近场扇区，同时在 H 键覆盖层/选中态沿合成方位角延伸半透明虚线引导射线（最长约 18 格），并在多座检测器射线产生合法夹角交点时给出模糊交汇热区提示（仅纯几何交点，零迷雾泄露）。
- [ ] **[P1] 修复信号源自动跳频、同码多源分叉与蓝图丢失 `autoHop` 问题**
  - 文件：`src/silicon/world/blocks/signal/SignalSource.java`、`src/silicon/world/blocks/signal/SignalChannel.java`
  - 问题：① 同队若为防斩首部署多台同编码 `SignalSource`，单台触发 `autoHop` 切频并调用 `syncSatChannelForCode()` 后，其余同码地面源停留在旧信道导致同码频谱分裂；② `autoHop` 判定 `curJam - nextJam >= 5` 仅看 `jammerAt()`，未与 `cleanestChannel()` 的 CCI/ACI 综合噪底口径对齐；③ `SignalSource.config()` 仅返回 `channel`，蓝图/复制粘贴会丢失 `autoHop` 开关。
  - 改动：单台同码源自动跳频或手动切频时可选/自动联动同队同码源信道（或面板标黄提示同码信道不一致）；对齐 `autoHop` 与 `cleanestChannel` 判据；核查 `config()` 对 `autoHop` 的蓝图往返兼容。
- [ ] **[P1] 中继器放置实时可达预览与拓扑上游判定修正**
  - 文件：`src/silicon/world/blocks/signal/SignalRelay.java`、`src/silicon/world/blocks/signal/SignalSource.java`、`src/silicon/util/SignalOverlay.java`
  - 问题：① `drawPlace()` 仅画 15 格几何圆，而净空实际可转发半径为 `12.8` 格（`eff > 3.3`），玩家拉中继链贴边放置后才发现不激活；② `SignalOverlay.findUpstream()` 未过滤 `sb.emitting()`，源断电时仍把连线画到断电源而非真实供信的激活中继。
  - 改动：信号源与中继器 `drawPlace()` 叠加内圈 `12.8` 格虚线可转发提示环，放置 `SignalRelay` 时实时探测放点 `inboundCombinedAt` 并按可达/不足着色 + 预绘到上游源/中继的虚线；修正 `findUpstream()` 优先选择 `emitting()` 源。
- [ ] **[P1] 信号中继有根传播缓存与自动绑定优化**
  - 文件：`src/silicon/world/blocks/signal/SignalChannel.java`、`src/silicon/util/SignalAutoBind.java`
  - 问题：① `ensureRootedRelays()` 迭代松弛在大量级联中继下最坏复杂度达 O(R^3)/tick；② `SignalAutoBind` 检查 `hasLiveSource()` 而非 `hasUplink()`（18s 应急期内自动绑定失效），且 `pickForRelay()` 未对同码多源去重。
  - 改动：对 `ensureRootedRelays()` 引入 15 格空间邻接剪枝或按拓扑/卫星步进节流缓存；`SignalAutoBind` 统一改用 `hasUplink()` 并对同码源去重。
- [ ] **[P2] 同步 `docs/blocks/Signal.md` 口径并补齐纯信号系统无头测试**
  - 文件：`docs/blocks/Signal.md`、`tests/SignalSystemTest.java`
  - 改动：修正 `Signal.md` §5 中过时的「占用列含其他队伍干扰器」表述（代码已收敛为仅统计本队干扰器以防泄密）；补齐覆盖 `SignalSource` 自动跳频/同码同步、`SignalRelay` 互馈防环与 12.8 格阈值、`SignalJammer` 窄/宽带与 ACIR、`SignalDetector` 双站 DF 方位角、`SignalChannel` 18s 应急维持与告警的独立测试套件。

### 1.2 物品传输中枢连接过滤与跨模组兼容（`#75` / `#76` / `#78`）
- [ ] **[P0] 修复误连电制热机等无物品 `GenericCrafter`（`#75`）**
  - 文件：`src/silicon/world/blocks/distribution/HubRouting.java`
  - 改动：`shouldConnect()` 与 `shouldConnectBlock()` 中不再对 `b instanceof GenericCrafter` 无条件返回 `true`，改为校验存在物品产出或物品消耗（`b.outputItems != null || b.outputItem != null || consumesItems(b)`），排除电制热机（`HeatProducer`）及纯液/电设施占用 20 条连接上限。
  - 验证：新增无头测试断言纯热/液 `GenericCrafter` 返回 `false`，常规合成厂（有物品输入或输出）返回 `true`。
- [ ] **[P1] 优化多人客户端放置中枢连线延迟（`#76`）**
  - 文件：`src/silicon/world/blocks/distribution/ItemTransferHub.java`
  - 改动：排查客户端建完后的 `configure` 往返与 `topoRequestPacket` 延迟，补齐客户端放置首帧本地预测预览或缩短首次拓扑对账延迟（保持服务端权威最终收敛）。
  - 验证：本机 Host + Client 实测放置中枢与附近建筑，确认无明显空白连线等待期且与服务端拓扑一致。
- [ ] **[P1] 排查并修复与 Extra Utilities 仓管核心（EU）的联动（`#78`）**
  - 文件：`src/silicon/world/blocks/distribution/HubRouting.java`、`ItemTransferHub.java`
  - 改动：排查 EU 仓管核心的继承结构（`CoreBlock` / `StorageBlock` / 自定义 `items` 模块与 `linkedCore` 行为），修正容量上限判定、核心溢出推送与邻接去重逻辑，避免中枢跳过或死循环推送。
  - 验证：加载 EU 模组实机测试推料入核、核心供料与满仓保护。

### 1.3 利滚利发电机发电模型修复与参数口径统一（`#77` / `#39`）
- [ ] **[P0] 修复电网正向盈余时 `maxPowerGeneration` 被压死为 `0` 的自锁缺陷（`#77`）**
  - 文件：`src/silicon/world/blocks/power/RollGenerator.java`
  - 根因：当前 `changed = getLastScaledPowerIn() - getLastScaledPowerOut()` 包含常规发电盈余与利滚利自身产出；只要 `changed > 0.02f * add` 即每帧扣减 `maxPowerGeneration` 至 `0f`，导致电网有正净功率时完全不发电或自激扼杀。
  - 改动：重设计净功率反馈控制（明确区分外部净盈余与利滚利自身产出，修正 `changed` 与 `add` 的 tick/秒量纲换算），确保在蓄电充足、电网平衡/盈余/轻度亏电三种工况下均按预期平滑增产与限幅。
- [ ] **[P1] 统一 `Blocks.java` 注册参数与文档/默认值 10 倍偏差**
  - 文件：`src/silicon/content/block/Blocks.java`、`src/silicon/world/blocks/power/RollGenerator.java`、`README.md`、`docs/blocks/RollGenerator.md`
  - 改动：确认最终数值策划（`size = 1` vs `3`，`0.001f` 0.1%/s vs `0.01f` 1%/s），统一构造默认值、注册覆写、图鉴 `setStats()` 与 README 描述。
- [ ] **[P1] 补齐利滚利无头单元测试**
  - 文件：`tests/RollGeneratorLogicTest.java`
  - 覆盖：盈余电网正常起产、多台同网平分、遇 `PowerVoid` 归零、亏电不倒抽、存档读写非法浮点清洗。

### 1.4 电力保护器与存量模块 UI/图鉴收尾（`#52` 及 `early-modules-audit.md` P2）
- [ ] **[P1] 电力保护器鼠标悬停直接查看具体数值（`#52`）**
  - 文件：`src/silicon/world/blocks/power/PowerProtector.java`、`assets/bundles/bundle*.properties`
  - 改动：在方块悬停信息区补充 `width(190f).wrap()` 实时数值行（当前状态、触发阈值/锁定电量、剩余保护时长、待偿还电量与恢复速率），无需点开配置弹窗即可读数。
- [ ] **[P2] 补齐两用交叉器图鉴与矿物转换器面板换算参考**
  - 文件：`src/silicon/world/blocks/distribution/Junction.java`、`src/silicon/world/blocks/production/MineConverter.java`
  - 改动：`Junction.setStats()` 补充物品缓冲容量与吞吐速度；`MineConverter` 配置面板顶部或悬停条补充当前输入/目标矿物的近似换算比。

---

## 阶段 2：卫星系统第三阶段——轨道干扰卫星 `TYPE_JAMMER`（目标 `a0.15.0.0p`）

> 详细数学模型、协议与防毒瘤规范以 `docs/blocks/SatellitePhase3Plan.md` 为准。

### 2.1 单位资产与发射中枢配方
- [ ] 注册 3 种轨道干扰卫星单位：`jammerLeo`（`silicon-satellite-jammer-leo`）、`jammerMeo`（`silicon-satellite-jammer-meo`）、`jammerGeo`（`silicon-satellite-jammer-geo`）
  - 文件：`src/silicon/content/SatelliteUnits.java`、`assets/sprites/units/satellite-jammer-{leo,meo,geo}.png`
  - 契约：`targetable = false`、`hittable = false`、`useUnitCap = false`、`envEnabled = Env.any`、`health = 400`，附带暗绯红程序化兜底绘制。
- [ ] 发射中枢新增第 3 种载荷 `TYPE_JAMMER = 3`
  - 文件：`src/silicon/world/blocks/satellite/SatelliteLauncher.java`
  - 配方：硅 `6000` · 铜 `4000` · 钍 `1500` · 塑钢 `1500` · 巨浪 `1500`，冷冻液 `1500`，生产耗时 `90s`（`5400 tick`），允许轨道 `LEO / MEO / GEO`（拒绝 `SSO`）；放宽 `selectedType` / `lockedType` 读档上界至 `3`。

### 2.2 天基压制结算与攻防闭环
- [ ] 在轨干扰功率接入 `SignalChannel.jammerAt()` 与 `effectiveAll()` 统一干扰分母
  - 文件：`src/silicon/util/SatelliteManager.java`、`src/silicon/world/blocks/signal/SignalChannel.java`、`src/silicon/world/blocks/signal/SignalDetector.java`
  - 数值：窄带 `#1~#5` 功率 LEO `28.0` / MEO `18.0` / GEO `15.0`；宽带 `ALL` 功率 LEO `16.0` / MEO `10.5` / GEO `8.5`；内圈 70% 满额、外圈 30% 平滑衰减；窄带遵循地面一致 ACIR（±1=40%、±2=12%）。
  - 防毒瘤约束：
    1. GEO 干扰半径严格固定 `55` 格（`440 px`），绝不全图压制；
    2. 同频无差别自扰（涵盖己方同信道信号）；
    3. 严格受 `SignalChannel.hasUplink` 与 `18s` 应急维持窗口门控；
    4. 干扰星矢量汇入 `SignalDetector` ±18° 被动测向扇区（不暴露坐标）。
- [ ] 接入防空、被动 ECM 与反星优先级
  - 文件：`src/silicon/util/SatelliteManager.java`、`src/silicon/world/blocks/defense/AsatInterceptor.java`、`src/silicon/util/LoicWeapon.java`
  - 改动：全型号干扰星自带 `45s` 被动 ECM；ASAT 高危优先策略纳入敌方 `TYPE_JAMMER`；LOIC `PRIO_ANTI_SAT` 识别并猎杀敌方 LEO 干扰星（跳过 MEO/GEO）。
- [ ] **信号侧天基联动补齐**
  - 文件：`src/silicon/world/blocks/signal/SignalChannel.java`、`src/silicon/world/blocks/signal/SignalDetector.java`、`src/silicon/ui/SignalSpectrum.java`
  - 改动：`SignalChannel.cleanestChannel()` 与 `SignalSource` 自动跳频同步计入在轨干扰星功率；`SignalDetector.computeJammerBearing()` 接入敌方工作中的干扰星方位矢量；`SignalSpectrum` 占用列计入己方在轨干扰星数量（敌方仅体现在本点 `I` 列与受干扰致盲态，零迷雾泄露）。

### 2.3 联机同步与存档兼容（`v6 -> v7`）
- [ ] 联机协议扩展
  - 文件：`src/silicon/world/blocks/satellite/SatelliteConsole.java`、`src/silicon/util/SatelliteManager.java`
  - 改动：新增 `sat-jam-ch`（`cx,cy|unitId|jamChannel`，`unitId = -1` 为全队干扰星批量切频，校验同队/归属/`enabled`/限流）；扩展 `sat-launch`/`sat-schedule` 尾部可选 `initJamChannel`；扩展 `sat-state` 第 19 段 `jamChannel`（按段数兼容旧包）。
- [ ] 存档升级 `v6 -> v7`
  - 文件：`src/silicon/world/blocks/satellite/SatelliteConsole.java`
  - 改动：`version()` 由 `6` 升至 `7`，名册记录尾部追加 `byte jamChannel`（仅 `revision >= 7` 读写，旧档默认 `-1`）；严格保障超限条目（`> 64`）完整消费流字节不错位。

### 2.4 终端 UI、H 键覆层、本地化与测试
- [ ] 更新发射中枢与控制台终端 UI
  - 文件：`src/silicon/ui/SatelliteLauncherDialog.java`、`src/silicon/ui/SatelliteConsoleDialog.java`、`src/silicon/util/SignalOverlay.java`、`src/silicon/util/SatelliteTrajectory.java`
  - 改动：载荷选择扩为 3 项并联动禁用 `SSO`；发射页支持预设初始干扰模式；在轨页新增「干扰星」筛选、7 态快切条（`待机/#1~#5/ALL`）与编队电战批处理条；己方雷达与 H 键视图绘制绯红虚线压制圈与 `EW` 微标，敌方视角零位置/半径泄露。
- [ ] 中英 bundle 1:1 补齐与文档同步
  - 文件：`assets/bundles/bundle.properties`、`assets/bundles/bundle_zh_CN.properties`、`docs/blocks/Satellite.md`、`docs/blocks/Signal.md`、`README.md`
- [ ] 编写并跑通第三阶段无头测试套件
  - 文件：`tests/Phase3JammerSatelliteTest.java`
  - 验收：覆盖配方/轨道约束、LEO/MEO/GEO 压制数值与 55 格硬边界、同频自扰、18s 断链静默、TOT 齐射协同致盲定位器/ASAT、自动跳频躲避、45s ECM、LOIC 反星、`v7` 存档字节对称与跨队包拦截；既有卫星 4 套件同步全绿。

---

## 阶段 2.5：信号系统玩法扩展路线（地面到轨道的核心基础设施，目标 `a0.15.1.0p` ~ `a0.16.0.0p`）

> 核心痛点：目前信号系统已具备完整的 SINR 物理引擎（0~99 对数衰减、5 信道、CCI/ACIR、窄/宽带干扰、自动跳频、被动测向、18s 应急维持），但消费端仅绑定卫星体系；未造卫星前，地面建信号网缺少直接玩法收益。以下 4 条支柱按 **Batch A -> B -> C** 递进落地，全部遵循「建前配置一次、开战全自动、SINR 连续参与结算、严格迷雾隔离」的 RTS 低微操原则。

### S1. 无线工业与远程控制（Batch A · 优先落地，打通早中期地面玩法与既有系统）
- [ ] **无线信号接收门控（`SignalReceiver` 1×1）**
  - 文件：`src/silicon/world/blocks/signal/SignalReceiver.java`（新增）、`src/silicon/content/block/Blocks.java`、`src/silicon/util/SignalAutoBind.java`、`src/silicon/util/SignalOverlay.java`、`assets/bundles/bundle*.properties`
  - 机制与模式（4 方向指向或控制正前方 1 格邻接同队非开关建筑，遵循现有 `Switch` 排除规则）：
    1. `MODE_ONLINE = 0`（在线常开 / 断链急停）：绑定编码本点 `eff > 3.3` 时启用目标，断源或被干扰压盲时自动急停（钍堆防炸熔断、前线补给止损）；
    2. `MODE_FAILSAFE = 1`（受扰触发 / 反向应急）：绑定编码本点 `eff <= 3.3` 或受干扰致盲时反而启动目标（遇袭自动开启备用发电、备用炮台或警报）；
    3. 全图总闸联动：在主基地启停对应 `SignalSource`，跨全图同步启停分散矿区、防线群与备用反应堆。
  - 配置/存档/联机：支持 `SignalBindUI` 绑定编码 + `SignalAutoBind` 自动绑定；`config()` 打包编码与模式支持蓝图往返；存档记录 `selectedSignal` + `mode`，仅权威端写目标 `enabled` 并同步同队配置。
  - 验收：`tests/SignalGameplayTest.java` 覆盖在线/断链/受干扰/反向应急/切队失效与蓝图往返。
- [ ] **信号赋能战术信标 / 火控协同塔（`SignalBooster` 2×2）**
  - 文件：`src/silicon/world/blocks/signal/SignalBooster.java`（新增）、`src/silicon/content/block/Blocks.java`、`src/silicon/util/SignalOverlay.java`、`assets/bundles/bundle*.properties`
  - 机制与数值：消耗电力，绑定本队编码，每 10 tick 采样本点 `SignalChannel.codeUsableAt()` 得到 `eff`；对半径 10 格内友方炮台/工厂按 `eff` 连续映射协同加速（`eff <= 3.3` 为 `1.0x`，`eff` 在 `20..90` 线性映射 `+10% ~ +35%`，同类型信标取最高不叠乘，与原版超速投影取最大值或设合理上限防数值膨胀）。
  - 对抗闭环：敌方用地面干扰器或阶段 2 轨道干扰星压低本点 `SINR`，前线炮台协同加成实时跌回白板；己方靠强中继、自动跳频或通信星过顶维持峰值输出。
  - 验收：无头测试验证 `eff` 线性映射、受干扰回落、同塔不叠乘、敌我隔离及 H 键范围预览。
- [ ] **信号无线中枢跳点（与 `ItemTransferHub` 跨系统联动）**
  - 文件：`src/silicon/world/blocks/distribution/ItemTransferHub.java`、`src/silicon/world/blocks/distribution/ItemTransferHubNetwork.java`、`src/silicon/world/blocks/signal/SignalChannel.java`
  - 机制与约束：为中枢新增可选「绑定无线信号编码」配置；同队两座绑定同一编码且各自本点 `eff >= 25` 的中枢自动构成逻辑无线跳（不占实体 20 连线槽，但设单网无线跳上限防爆网）；传输单件物品耗电高于实体跳（如 `3x` 耗电）且按 `SINR` 质量因子限流（受干扰降速、`eff < 25` 断流），专供孤岛炮台弹药与前线应急补给。
  - 验收：扩展 `tests/HubTransferStatsTest.java` 验证无线跳路由、高耗电记账、受干扰断流与多队伍隔离。

### S2. 地面电子战兵种深化（Batch B · 扩充频谱攻防维度）
- [ ] **定向相控阵中继塔（`DirectionalRelay` 2×2）**
  - 文件：`src/silicon/world/blocks/signal/DirectionalRelay.java`（新增）、`src/silicon/world/blocks/signal/SignalChannel.java`、`src/silicon/content/block/Blocks.java`、`src/silicon/util/SignalOverlay.java`
  - 机制与数值：4 向/8 向可旋转（`rotate = true`），耗电 `180/s`；主瓣半张角 `±25°`（总宽 `50°`）投射至 **36 格**（全向 15 格的 2.4 倍），主瓣外仅留极弱近场背瓣（3 格），大幅降低同频 CCI 污染与侧向泄波；接入 `SignalChannel.effectiveAll()` / `ensureRootedRelays()` 成为高抗扰骨干链路节点，放置/选中与 H 键绘制扇形波束轮廓。
  - 验收：无头测试验证波束夹角内外衰减、36 格有效转发、与普通中继混合级联无自激环路。
- [ ] **电子诱饵发射器（`SignalDecoy` 1×1）**
  - 文件：`src/silicon/world/blocks/signal/SignalDecoy.java`（新增）、`src/silicon/world/blocks/signal/SignalDetector.java`、`src/silicon/util/LoicWeapon.java`、`src/silicon/content/block/Blocks.java`
  - 机制与双模式（低造价、耗电 `60/s`）：
    1. **干扰伪装模式**：不产生实际压制功率，但向敌方 `SignalDetector.computeJammerBearing()` 注入虚假来波权重，拉偏敌方被动测向交点；
    2. **高危雷达伪装模式**：在敌方 `LoicWeapon` `PRIO_SEAD` 索敌中模拟高优先级电子战目标权重，诱骗敌方 LOIC 将 5 发昂贵弹夹优先倾泻在廉价假阵地上。
  - 验收：测试验证诱饵对真实 `SINR` 零压制、对敌方 DF 方位角偏置及对 `PRIO_SEAD` 吸火生效且不误导友军。
- [ ] **频谱侦听 / 破译站（`SignalInterceptor` 2×2）**
  - 文件：`src/silicon/world/blocks/signal/SignalInterceptor.java`（新增）、`src/silicon/world/blocks/signal/SignalChannel.java`、`src/silicon/util/SatelliteManager.java`、`src/silicon/util/SatelliteAlerts.java`
  - 机制与防毒瘤约束：架设在敌方工作信号覆盖区内并持续耗电（如 `300/s`）累积破译进度（速率随本点敌方信号强度缩放，如 30~45 秒完成）；破译成功后在有效期内向本队解锁限时战术情报（提前 5 秒预警该编码的卫星发射/TOT 窗口、在迷雾中以模糊大圆热区提示该编码活跃区，不泄露精确建筑坐标）；敌方对应 `SignalSource` 开启「自动跳频」每跳频一次直接回退/重置 50% 破译进度，赋予跳频「抗干扰 + 防破译」双重战略意义。
  - 验收：无头测试验证破译累积、跳频回退、发射预警仅发给破译完成方队伍、拆站或断电进度衰减。

### S3. 轨道与地面信号双向节奏（Batch C · 盘活冷门轨道）
- [ ] **SSO 极轨侦察卫星（`TYPE_RECON = 4`）**
  - 文件：`src/silicon/content/SatelliteUnits.java`、`src/silicon/world/blocks/satellite/SatelliteLauncher.java`、`src/silicon/util/SatelliteManager.java`、`src/silicon/util/SignalOverlay.java`、`src/silicon/ui/SatelliteConsoleDialog.java`
  - 机制：专属 `ORBIT_SSO`（70s 极轨周期、25 格覆盖，造价低于干扰星）；过顶临时驱散覆盖圈内战争迷雾，并将覆盖圈内侦测到的敌方高功率信号源/干扰器聚合为定时过期的「模糊信号热斑」（带位置抖动偏移，不标死精确格），同步显示在 H 键覆盖层与控制台左侧雷达；依赖上行门控，无被动 ECM，可被 ASAT 与低轨 LOIC 反星击落。
  - 验收：新增无头测试验证 SSO 专属轨道校验、迷雾揭示半径、热斑过期清理与跨队隔离。
- [ ] **卫星过顶波峰协同联动**
  - 文件：`src/silicon/world/blocks/signal/SatelliteLocator.java`、`src/silicon/world/blocks/signal/SignalBooster.java`、`src/silicon/world/blocks/distribution/ItemTransferHub.java`
  - 机制：己方通信星过顶与地面网 RSS 合成抬高 `eff`，自然推动 `SignalBooster` 进入波峰加成并提升无线中枢吞吐；同编码中/高轨通信星过顶时为地面 `SatelliteLocator` 提供小幅抗干扰裕度（如等效底噪/压制阈值缓冲 +20%），形成「卡卫星过顶窗口发动地面总攻」的 RTS 节奏。

### S4. Mindustry 逻辑处理器深度接入（Batch C · 开放自动化生态）
- [ ] **信号方块支持逻辑 `sense(LAccess)` / `control(LAccess, ...)`**
  - 文件：`src/silicon/world/blocks/signal/SignalSource.java`、`SignalRelay.java`、`SignalDetector.java`、`SignalJammer.java`、`SignalReceiver.java`、`DirectionalRelay.java`
  - 只读 `sense` 映射：暴露激活态（`enabled`/`controlled`）、当前信道（`config`）、本点有效强度 `eff` 与外部干扰强度 `I`、`SignalDetector` 主导测向方位角（0~360°，无干扰返回 -1）；严格限定同队读取，防止跨队逻辑窥探。
  - 可写 `control` 映射：允许同队逻辑处理器启停 `SignalSource` / `SignalJammer` 与安全切换信道（走既有范围校验与 `SignalChannel.bumpRevision()`）。
  - 验收：在 `tests/SignalSystemTest.java` 中覆盖全量 `sense`/`control` 边界值与非法参数防护。

---

## 阶段 3：分支治理、音乐播放器合流评估与上游 PR 同步

- [ ] **清理仓库中的 AI Studio 临时产物**
  - 检查 `fork/main` 上的 `metadata.json`、`public/assets/aistudio/*` 以及 `fix/music-player-audit` 上的 `public/assets/aistudio/*.mp4`（约 3.7 MB），决定保留策略；确保面向任何上游 PR 的分支均不包含这些非模组资源。
- [ ] **音乐播放器分支收口（`fix/music-player-audit` / `Xiaobei09/Silicon#38`）**
  - 核查近期 6 个提交（`aeea7cf..dc347bc`，新增 `MusicAlbumShare`、`MusicLibraryUtils`、`MusicLyrics`、`WavReverser`、`LocalAudioFiles` 与 6 套测试）的编译、单测与 Android D8 脱糖兼容性。
  - 确认是否将音乐播放器模块合入 `fork/main` 发布，或继续维持独立分支与独立 tag 发布。
- [ ] **同步上游 `SiliconMod/Silicon#79`（`feat/satellite-console-ui`）**
  - 严格按 `docs/WORKFLOW.md` 剥离 fork 专属基础设施（`.github/workflows/fork-publish.yml`、`scripts/*`、`docs/WORKFLOW.md`、`README.md` 自动构建区块、`metadata.json`、`public/`），并将行尾归一化为 **LF**。
  - 将 `fork/main` 自 `74db90f` 后的安全修复、性能优化、LOIC 优先级、精准选点与阶段 1 修复同步至 `feat/satellite-console-ui` 并更新 PR #79（阶段 2 的 `TYPE_JAMMER` 建议在 PR #79 合入或单独评估后再决定是否拆独立 PR）。
- [ ] **同步跟进协作者上游 PR 潜在冲突点**
  - 关注 `by514`（`#72` 万向交叉器 / `Switch` / `RollGenerator`）与 `ARCloud217`（`#74` 润滑油与建筑强化）后续合入情况，提前避免 `Blocks.java`、`Silicon.java`、`bundle*.properties` 与 `UniversalJunction` 合并冲突。

---

## 阶段 4：美术资产与长线打磨

- [ ] **剩余官方贴图补齐（`#69`）**：补绘被回退为旧版的 `SignalSource`（信号源）贴图，以及两用存储仓库等尚缺正式贴图的存量方块，统一原版画风。
- [ ] **阶段 2.5 新方块贴图与图鉴/音效配套**：为最终拍板立项的信号扩展方块（如无线接收门控、战术信标、定向相控阵塔、电子诱饵、侦听站、SSO 侦察星）补齐原版画风贴图、中英双语 bundle 与无头测试套件。

---

## 每次提交前的固化验收清单

- [ ] 跑通 `tests/` 下全部关联无头单元测试（含本次新增测试套件）
- [ ] 运行 `powershell -ExecutionPolicy Bypass -File scripts/hub-deep-check.ps1` 或 `./gradlew.bat jar --no-daemon` 确认零编译错误
- [ ] 校验 `assets/bundles/bundle.properties` 与 `assets/bundles/bundle_zh_CN.properties` 键位 1:1 对齐且无无效 `[/]` 标记
- [ ] 面向 PR 分支推送前确认行尾统一为 LF、未混入 fork 专属脚本或临时构建产物
