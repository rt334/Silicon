# 卫星与信号系统 · 第三阶段设计文档（天基电子战与新内容扩展）

> **状态**：规划中（承接已落地的第二阶段存量优化）  
> **前置基线**：第二阶段（Phase 2A 自定义轨道/TOT 齐射 + Phase 2B 存量电子对抗闭环）已全部落地并通过 4 套无头测试（185/185）。  
> **关联文档**：总纲 [SatelliteLaunchPlan.md](SatelliteLaunchPlan.md) · 卫星模型 [Satellite.md](Satellite.md) · 信号模型 [Signal.md](Signal.md) · 离子炮 [LOIC.md](LOIC.md) · 定位器 [SatelliteLocator.md](SatelliteLocator.md) · 拦截塔 [AsatInterceptor.md](AsatInterceptor.md)

---

## 1. 阶段定位与设计边界

第二阶段严格遵守「**只优化存量系统，不新增方块、单位或配方**」的边界，已经把轨道自定义走廊、TOT 齐射、定位器受扰降级/致盲、ASAT 本信道绑定与失锁、高价值星被动 ECM、LOIC 失联停火/干扰穹顶/3 档教范、信号源自动跳频与检测器被动测向全部打通。

**第三阶段（Phase 3）**的目标是在上述稳固闭环之上，正式引入**全新载荷、单位与配方内容**，使电子战从“地面 15 格近程布站”升级为真正的**空天地一体化频谱对抗**：

- **RTS 低微操铁律不变**：发射前选好目标走廊与 TOT 窗口，入轨后（或在控制台卡片上）选好目标干扰信道即可全自动压制，**零临战技能微操**；
- **严格防毒瘤原则**：任何天基电子战资产都不能无脑覆盖全图锁死游戏，必须有明确的局部半径、同频自扰约束、上行链路软肋与防空反制窗口；
- **向后兼容与零存档破坏**：控制台存档升级至 `v7`，向下无损兼容 `v2 ~ v6`；严格遵守多队伍迷雾隔离与客机权威校验。

---

## 2. 核心内容（P3-Core）：轨道干扰卫星（EW Jammer Satellite）

### 2.1 战术定位与攻防闭环

```
[进攻方] 发射中枢造 TYPE_JAMMER + LOIC
   │  └─ 控制台「对齐齐射」：干扰星与 LOIC 同 TOT 窗口从不同走廊汇聚
   ▼
干扰星过顶压制敌方防空频段 (#1~#5 或 ALL)
   ├─ 敌方定位器探测半径缩水 (80→40 格) 或直接致盲撤稿
   ├─ 敌方 ASAT 绑定信道受扰 → 锁定倒退、无法开火
   └─ 掩护己方 LOIC 安全过顶执行 SEAD / 基地打击
   ▲
[防守方反制链路]
   ├─ 1. 信号源开启「自动跳频」躲避窄带干扰星（逼迫进攻方改用弱穿透的 ALL 宽带）
   ├─ 2. 强中继/自星覆盖抬高本地 SINR，顶住干扰星弱边区压制
   ├─ 3. 双 ASAT 交叉火力（首塔逼出 45s 被动 ECM，次塔击落 400 HP 干扰星）
   ├─ 4. 己方低轨 LOIC 开「优先反星 (ANTI_SAT)」直接猎杀敌方 LEO 干扰星
   └─ 5. 斩首敌方地面信号源（撑过 18s 应急窗口后干扰星整体失联静默）
```

### 2.2 载荷配方、造价与允许轨道

在 `SatelliteLauncher` 中新增第 3 种有效载荷类型：**`TYPE_JAMMER = 3`**（保留 `TYPE_SIGNAL = 0`、`TYPE_ION = 2`，历史占位 `1` 保持跳过以兼容旧档，`TYPE_COUNT = 4`，`TYPES = {TYPE_SIGNAL, TYPE_ION, TYPE_JAMMER}`）：

| 属性 | 信号卫星 (`TYPE_SIGNAL`) | **电子战干扰卫星 (`TYPE_JAMMER`)** | 离子炮卫星 (`TYPE_ION`) |
|------|--------------------------|------------------------------------|-------------------------|
| 生产材料 | 硅 5000 · 铜 2000 · 钛 1500 · 塑钢 1000 · 巨浪 1000 | **硅 6000 · 铜 4000 · 钍 1500 · 塑钢 1500 · 巨浪 1500** | 硅 8000 · 钍 3000 · 塑钢 2000 · 巨浪 2000 |
| 冷冻液消耗 | 1000 | **1500** | 2000 |
| 生产耗时 | 60 秒（3600 tick） | **90 秒（5400 tick）** | 120 秒（7200 tick） |
| 发射缓冲电 | 10000 | **10000** | 10000 |
| 允许轨道 | LEO / MEO / GEO / SSO | **LEO / MEO / GEO**（不含 SSO） | LEO |
| 轨道燃油 | 1000 / 2500 / 5000 / 8000 | **1000 / 2500 / 5000** | 1000 |
| 单位血量 | 400 | **400**（ASAT 两发击落） | 400 |
| 被动 ECM 诱饵 | 仅 MEO / GEO（45s CD） | **全型号自带（LEO / MEO / GEO 均 45s CD）** | 自带（45s CD） |
| 可被 LOIC 反星击落 | LEO / SSO | **仅 LEO 型号**（MEO/GEO 免疫低轨反星） | 是（LEO） |

### 2.3 新增单位类型与视觉识别

在 `SatelliteUnits` 中新增 3 个不可被常规炮塔索敌/命中的轨道单位（沿用 `targetable = false`、`hittable = false`、`envEnabled = Env.any`、`useUnitCap = false` 契约）：

| 字段 | 内容名 | 贴图路径 | 轨道归属 | 程序化兜底识别特征 |
|------|--------|----------|----------|--------------------|
| `jammerLeo` | `silicon-satellite-jammer-leo` | `assets/sprites/units/satellite-jammer-leo.png` | `ORBIT_LEO` | 暗绯红本体 + 旋转三叶干扰天线 + 脉冲电磁环 |
| `jammerMeo` | `silicon-satellite-jammer-meo` | `assets/sprites/units/satellite-jammer-meo.png` | `ORBIT_MEO` | 双翼宽幅电子战阵列 + 绯红核心 |
| `jammerGeo` | `silicon-satellite-jammer-geo` | `assets/sprites/units/satellite-jammer-geo.png` | `ORBIT_GEO` | 碟形相控阵干扰台 + 脉动扇形波纹 |

> **多队伍视觉隔离**：敌方视角仅能看到卫星通用本体与队色外环（或经定位器发现后在控制台敌情层显示），**绝不直接暴露敌方干扰星当前压制的信道号或压制半径圈**。

### 2.4 天基电子压制数学模型与防毒瘤约束

#### A. 覆盖半径与压制强度

干扰星发射入轨后，在 `SatelliteRecord` 中新增字段 `jamChannel`（取值 `1..5` 窄带单信道、`SignalJammer.ALL = 0` 宽带全频、`-1` 待机静默；发射默认继承当前所绑信号源以外的最强敌情/或默认 `ALL`，可由玩家在发射前或控制台在轨卡片随时切换）：

| 轨道 | 有效压制半径 | 窄带（`#1~#5`）压制功率 | 宽带（`ALL`）单信道功率 | 战术角色 |
|------|--------------|------------------------|-------------------------|----------|
| **LEO** | 同 LEO 覆盖（250 图 = **40 格**） | **`28.0`** | **`16.0`** | **突防伴随星**：与 LOIC 同 TOT 窗口齐射，强力压瞎前线定位器与 ASAT，甚至可压穿非贴脸强中继 |
| **MEO** | 同 MEO 覆盖（250 图 = **60 格**） | **`18.0`** | **`10.5`** | **战区压制星**：长时间压低大范围防空锁速与边缘中继链 |
| **GEO** | **严格固定局部半径 `55 格`（440 px）** | **`15.0`** | **`8.5`** | **定点封锁星**：利用 Phase 2A 自定义 GEO 悬停点驻守敌方核心防空阵地上空持续施压 |

#### B. 与地面 SINR 模型的统一结算（`SignalChannel.jammerAt`）

轨道干扰星直接汇入 `SignalChannel.jammerAt(channel, wx, wy)` 与 `SignalChannel.effectiveAll(...)` 的**同一个干扰分母 `I`**，保证地面中继、信号源跳频、定位器致盲、ASAT 失锁、LOIC 干扰穹顶与 H 键信号视角 **100% 同口径**：

```java
// 伪代码：单颗在轨干扰星对点 (wx, wy) 在目标信道 queryCh 贡献的干扰功率
if (rec.type != TYPE_JAMMER || rec.jamChannel < 0) continue;
if (!SignalChannel.hasUplink(team, rec.code)) continue;   // 严格受上行门控 + 18s 应急维持约束
float pres = SatelliteManager.presence(rec.orbit, rec.phase);
if (pres <= 0.001f) continue;                              // 回绕边界平滑淡入淡出

float radius = SatelliteManager.jammerRadius(rec.orbit);   // LEO/MEO 同覆盖半径；GEO 恒为 55*8 = 440px
float dst = Mathf.dst(ux, uy, wx, wy);
if (dst > radius) continue;

// 边缘柔和衰减（内圈 70% 满额，外圈 30% 平滑过渡至 0，避免像素级闪烁）
float falloff = dst <= radius * 0.7f ? 1f : Mathf.clamp(1f - (dst - radius * 0.7f) / (radius * 0.3f));
float base = SatelliteManager.jammerPower(rec.orbit, rec.jamChannel);

// 同信道满额 + 窄带遵循与地面一致的邻道泄漏 (ACIR: ±1=40%, ±2=12%)
float coupling = (rec.jamChannel == SignalJammer.ALL)
        ? 1f
        : SignalChannel.adjacentLeakFactor(rec.jamChannel, queryCh);
jamSum += base * pres * falloff * coupling;
```

#### C. 四条防毒瘤硬约束

1. **GEO 绝不全图干扰**：GEO 通信星覆盖全图，但 GEO 干扰星严格锁死在自定义悬停点周围 **55 格**（`440 px`）内，避免一颗星瘫痪整张地图；
2. **同频无差别自扰（频谱规划博弈）**：干扰星对覆盖圈内**所有队伍的同信道**一视同仁产生噪声——进攻方若想让伴随 LEO 干扰星掩护己方 LOIC，必须将己方主网/LOIC 放在与干扰目标不同的信道（例如己方 `#1`，干扰星压敌方 `#3`），否则也会把自己压盲；
3. **上行链路软肋（遵守 18s 应急维持）**：地面信号源全灭且超过 18s 应急窗口后，干扰星立即停止发射干扰波进入静默；
4. **防空高优先级权重**：`AsatInterceptor` 的 `PRIORITY_LOIC`（高危优先）策略将敌方 `TYPE_JAMMER` 列为仅次于 LOIC（或与 LOIC 同级）的次高优拦截目标，防止干扰星长期白嫖。

---

## 3. UI、可视化与 H 键覆盖层集成

### 3.1 发射中枢与控制台 UI 改造

1. **`SatelliteLauncherDialog` / `SatelliteConsoleDialog` 发射页**：
   - 载荷选择栏由 2 项扩展为 3 项：`通信卫星` / `干扰卫星` / `离子炮 (LOIC)`；
   - 选择 `干扰卫星` 时，轨道选择器自动启用 `LEO / MEO / GEO` 并灰化 `SSO`，同时显示对应压制半径、窄/宽带强度与缺料遥测；
   - 发射页支持在发射前预设初始干扰模式（`#1~#5 / ALL / 待机`），默认不强迫操作，可直接复用 Phase 2A 的点选目标、4 走廊、TOT 与一键「对齐齐射」。
2. **`SatelliteConsoleDialog` 在轨管理页**：
   - 顶部筛选器新增 `干扰星` 分组（`全部 / 信号星 / 干扰星 / LOIC / 失联`）；
   - 干扰星遥测卡片展示：轨道/血量/绑定编码/在境率、`ECM 就绪/冷却` 徽章、当前压制状态（`窄带 #X` / `全频 ALL` / `待机` / `失联停机`）以及一行 7 态快速切频按钮（`待机 | #1 | #2 | #3 | #4 | #5 | ALL`），并支持与信号星相同的 `定位 / 追踪 / 接管 / 钉选 / 换绑 / 退役` 6 项操作；
   - 存在 ≥ 2 颗干扰星时显示精简「编队电战」批处理条（全员静默 / 全员全频 / 统一信道）。
3. **左侧战术雷达与 H 键信号覆盖（`SignalOverlay`）**：
   - **己方视角**：战术雷达「覆盖圈」图层与世界 H 键视图中，己方工作中的干扰星绘制**绯红虚线压制圈**与 `EW #X` / `EW ALL` 微标；
   - **敌方视角（零迷雾泄露）**：绝不直接绘制敌方干扰星的位置或绯红压制圈；敌方玩家仅能通过：
     - H 键视图下己方原本有信号的区域出现**自然绯红干扰盲区**；
     - `SignalDetector` 检测到外源干扰 ≥ 5 时自动指向干扰星/地面干扰器合成方向的 **±18° 被动测向扇区**；
     - `SatelliteLocator` 实测捕获后在控制台敌情页显形。

---

## 4. 联机协议与存档升级（v6 → v7）

### 4.1 联机同步协议

| 包名 | 方向 | 格式与语义 | 安全校验 |
|------|------|------------|----------|
| `sat-jam-ch`（新增） | 客 → 主 | `cx,cy\|unitId\|jamChannel`（`unitId = -1` 表示全队干扰星批量切频，`jamChannel ∈ [-1, 5]`） | 校验控制台坐标、同队归属、`enabled`、目标确为本队 `TYPE_JAMMER`；权威端落盘后广播 `sat-state` |
| `sat-launch` / `sat-schedule`（扩展） | 客 → 主 | 尾部可选附加 `initJamChannel`（省略时默认 `ALL`），向下兼容旧客机 | 同现有发射/排程校验 |
| `sat-state`（向后兼容扩展） | 主 → 客 | 在 v6 的 18 段记录尾部追加第 19 段 `jamChannel`（整数 `-1..5`） | `applyState` 按段数兼容解析，旧段数默认 `-1` |

### 4.2 存档兼容设计

1. **`SatelliteConsole`：`version() = 6 → 7`**：
   - 名册每条记录尾部新增 `byte jamChannel`（仅 `revision >= 7` 读写，旧档 `revision <= 6` 默认 `-1`）；
   - 遵循 `ROSTER_MAX = 64` 严格消费流字节原则，超限条目亦完整读完所有字段，防止 chunk 字节错位。
2. **`SatelliteLauncher`**：
   - 无需升级存档版本号（`selectedType` / `lockedType` 已存为 `int`，仅需将读档夹取上界从 `TYPE_COUNT - 1` 同步放宽至 `3` 并在 `isValidType` 中放行 `TYPE_JAMMER`）。

---

## 5. 代码改动清单（预计涉及文件）

| 层级 | 文件 | 核心改动 |
|------|------|----------|
| 单位与资产 | `src/silicon/content/SatelliteUnits.java`、`assets/sprites/units/satellite-jammer-{leo,meo,geo}.png` | 注册 3 种干扰星单位类型、贴图加载与暗绯红程序化兜底绘制 |
| 生产与发射 | `src/silicon/world/blocks/satellite/SatelliteLauncher.java`、`SatelliteConsole.java` | 新增 `TYPE_JAMMER = 3` 配方/耗时/轨道校验、`sat-jam-ch` 处理、v7 存档读写 |
| 轨道与信号 | `src/silicon/util/SatelliteManager.java`、`SignalChannel.java`、`SignalDetector.java` | `jamChannel` 字段、半径与功率表、`hasPassiveEcm` 放行干扰星、`jammerAt` 叠加与 DF 矢量汇入 |
| 防空与武器 | `src/silicon/world/blocks/defense/AsatInterceptor.java`、`src/silicon/util/LoicWeapon.java` | ASAT 高危优先级纳入干扰星、LOIC `PRIO_ANTI_SAT` 识别 LEO 干扰星 |
| 界面与视觉 | `src/silicon/ui/SatelliteConsoleDialog.java`、`SatelliteLauncherDialog.java`、`SignalOverlay.java`、`SatelliteTrajectory.java` | 载荷切换、在轨干扰星卡片与快速切频、绯红压制圈绘制（严格队伍隔离） |
| 本地化与测试 | `assets/bundles/bundle*.properties`、`tests/Phase3JammerSatelliteTest.java`、`docs/blocks/*.md` | 中英键位 100% 对齐、全链路无头自动化测试、文档同步 |

---

## 6. 第三阶段验收标准（自动化测试矩阵）

新建无头测试套件 `tests/Phase3JammerSatelliteTest.java`，并与既有 4 套测试（`SatelliteOptimizationTest`、`SatellitePhase2Test`、`MultiTeamSatelliteTest`、`Phase2CounterplayAndOrbitTest`）一同全部通过：

1. **生产与轨道约束**：
   - `TYPE_JAMMER` 配方、90s 生产时间、1500 冷冻液校验正确；
   - `orbitAllowed(TYPE_JAMMER, orbit)` 仅允许 `LEO / MEO / GEO`，严格拒绝 `SSO`。
2. **天基压制与防毒瘤约束**：
   - LEO（40 格 / 28.0）、MEO（60 格 / 18.0）、GEO（严格 55 格 / 15.0）在 `SignalChannel.jammerAt()` 中数值与边缘平滑衰减精确匹配；
   - GEO 干扰星距离悬停点 > 55 格处干扰精确归 `0`（验证绝不全图压制）；
   - 同频自扰生效：干扰星与己方信号同信道时同样压低己方 SINR，错开信道后己方零衰减；
   - 待机模式（`jamChannel == -1`）与上行断链超过 18s 后干扰立即归 `0`。
3. **协同战术闭环**：
   - 干扰星 + LOIC 同 TOT 窗口齐射：干扰星过顶瞬间压瞎敌方 `SatelliteLocator`（半径降级/归零撤稿）并使 `AsatInterceptor` 绑定信道失锁；
   - 敌方信号源开启「自动跳频」后，被窄带干扰星压制满 12s 自动跳离干净信道；
   - 高价值 ECM 生效：干扰星被敌方 ASAT 锁定至 90% 自动触发 3.5s 致盲并进入 45s 冷却；
   - 敌方低轨 LOIC（`PRIO_ANTI_SAT`）可击落 LEO 干扰星、正确跳过 MEO/GEO 干扰星。
4. **联机、存档与多队伍隔离**：
   - `SatelliteConsole` v7 存档字节级对称（`available() == 0`），且向下无损读入 v5/v6 旧档；
   - `sat-state` 19 段编码/解码无损保留 `jamChannel`；
   - 跨队发送 `sat-jam-ch` 被权威端拒绝；敌方视角无压制圈泄露。

---

## 7. 后续可选扩展池（P3-Ext · 按需迭代，不与 P3-Core 耦合）

以下构想在 P3-Core（轨道干扰卫星）实机平衡验证后再决定是否立项，避免一次性过度膨胀：

| 候选项 | 拟定定位 | 解决的痛点 | 决策前提 |
|--------|----------|------------|----------|
| **SSO 光学/信号侦察卫星 (`TYPE_RECON`)** | 极轨专用低成本侦察星，过顶临时驱散战争迷雾并高亮敌方信号源/干扰器热区 | 目前 SSO 极轨仅有通信星，差异化定位略薄弱 | 需先评估开启战争迷雾地图的玩法需求与性能开销 |
| **轨道相控阵定位强化（卫星协同定位）** | 己方中/高轨通信星过顶时小幅提升同编码地面定位器抗干扰裕度 | 为高轨通信星增加除信号覆盖外的防空协同价值 | 需确认不破坏 Phase 2B 干扰器反防空的平衡 |
| **反电子战高功率定向中继** | 新建 2×2 高功率抗干扰主站（高耗电换高底噪抗性） | 为后期大基地提供不依赖跳频的硬抗电子战选项 | 若当前「自动跳频 + 强中继 + 测向清剿」已足够流畅则无需新增方块 |
