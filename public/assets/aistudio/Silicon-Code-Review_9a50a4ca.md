# Silicon 模组代码审查报告

| 项目 | 内容 |
| :--- | :--- |
| 仓库 | [rt334/Silicon](https://github.com/rt334/Silicon)（Fork 自 `Xiaobei09/Silicon`，上游 `SiliconMod/Silicon`） |
| 审查分支 / 提交 | `fork/main` @ `c8fac7e`（2026-12-23） |
| 模组版本 | `a0.14.1.9p` |
| 目标环境 | Mindustry `v160.5+`，JDK 17 |
| 审查范围 | 59 个 Java 源文件（约 2.9 万行）、5 个 GitHub Actions 工作流、`build.gradle`、`mod.hjson` |
| 审查日期 | 2026-12-24 |
| 审查方式 | 静态审查：按功能域拆为 6 组并行通读，再对高危项回读源码交叉核实 |

> [!IMPORTANT]
> 本报告为**静态代码审查**结果，未在游戏内动态复现。多数条目已对照源码逐行核实；少数涉及 Mindustry 引擎内部行为的推断（如 `PowerGraph` 的电量分配、`Weapon.shoot` 参数语义、`Building.configure` 的校验路径）依据的是对引擎源码的理解，建议修复前在实机或测试服中验证。源码链接指向 `fork/main`，行号以 `c8fac7e` 为准。

---

## 执行摘要

### 问题统计

| 功能域 | 高危 | 中危 | 低危 |
| :--- | :---: | :---: | :---: |
| 联机安全 / 战争迷雾 / 权限 | 8 | 1 | 0 |
| 崩溃 / 死锁 / 联机失步 | 7 | 3 | 1 |
| 卫星系统（核心 / 作战 / UI） | 7 | 10 | 8 |
| 信号系统 | 2 | 6 | 2 |
| 物流（传输中枢等） | 6 | 4 | 2 |
| 电力 / 方块搜索 / 其他 | 4 | 4 | 2 |
| CI / 构建发布 | 2 | 1 | 0 |
| **合计** | **36** | **29** | **15** |

（同一问题只计入一个功能域，表内按主要归属统计，各列合计与总数一致仅作粗略参考。）

### 修复优先级路线图

| 优先级 | 目标 | 涉及编号 |
| :--- | :--- | :--- |
| **P0** | 修复死锁、崩溃，封堵联机泄密与越权 | H-01 ~ H-15 |
| **P1** | 修复破坏玩法平衡与经济的机制漏洞 | H-16 ~ H-34 |
| **P2** | 加固 CI 与自动更新供应链 | H-35, H-36, M 中 CI 项 |
| **P3** | 中低危逻辑、性能与体验问题 | M-01 ~ M-29, L-01 ~ L-15 |

---

## 一、高危问题

### A. 联机安全、防泄密与权限绕过

#### H-01 `sat-launch`：跨队发射 DoS + 战争迷雾控制台坐标探测
- **位置**：[Silicon.java:234-246](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/Silicon.java#L234-L246)（`init()` 内 `sat-launch` 处理器）
- **证据**：
  ```java
  if (Time.time >= cb.lastLaunchRequest && Time.time - cb.lastLaunchRequest < LAUNCH_REQUEST_COOLDOWN_TICKS) {
      Call.clientPacketReliable(p.con, "sat-result", "busy");
      return;
  }
  cb.lastLaunchRequest = Time.time;
  if (cb.team != p.team()) { ... "fail" ... }
  ```
- **问题**：冷却时间戳在**队伍校验之前**写入，且没有按玩家限流。
  1. 敌方每 30 tick 向我方控制台发包，即可持续刷新冷却，使我方远程发射一直返回 `"busy"`。
  2. 连发两包到任意坐标：返回 `fail`+`busy` 表示该处是控制台，`fail`+`fail` 表示不是，可借此扫描迷雾中的敌方控制台。
- **修复**：先按玩家 `allowServerPacket` 限流，再校验 `cb.team == p.team()`；越权请求直接回 `fail`，不读写 `cb.lastLaunchRequest`。

#### H-02 卫星发射特效包向敌队泄漏发射井坐标、卫星类型与轨道
- **位置**：[SatelliteManager.java:1459-1467](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/SatelliteManager.java#L1459-L1467)、[1506-1509](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/SatelliteManager.java#L1506-L1509)（`launch`）
- **证据**：
  ```java
  String fxPublic = launcher.tileX() + "," + launcher.tileY() + "|" + type + "|" + orbit;
  ...
  Call.clientPacketReliable(p.con, "sat-launch-fx", p.team() == team ? fxTeam : fxPublic);
  ...
  Call.effect(Fx.launchAccelerator, launcher.x, launcher.y, 0f, null);
  ```
- **问题**：同一方法下方的聊天与 `SatelliteAlerts` 已刻意对敌方隐去类型、轨道和坐标，但特效包仍向所有敌方客户端发送精确发射井坐标、卫星类型与目标轨道；`Call.effect` 也向全员广播发射井位置。
- **修复**：仅向同队（或迷雾可见区域内的观察者）发送 `sat-launch-fx` 和逐连接的 `Call.effect(p.con, ...)`；敌方包省略 `type`/`orbit`。

#### H-03 H 键信号覆盖与探针 HUD 可透视战争迷雾，暴露敌方干扰器
- **位置**：[SignalOverlay.java:483-522](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/SignalOverlay.java#L483-L522)（`probeTile`）、[600-638](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/SignalOverlay.java#L600-L638)（`drawNumbersOverlay`）、[709-747](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/SignalOverlay.java#L709-L747)（`rebuildRangeHeatmap`）
- **问题**：覆盖层绘制在 `Layer.overlayUI + 1f`（迷雾之上），三处计算均未检查 `fogControl.isVisibleTile`。有卫星覆盖时，按 `H` 会在黑色迷雾中画出所有敌方干扰器的 15 格范围；光标探针还能读出逐格干扰强度和信道。代码注释声明过"零迷雾泄露"，但实际未满足。
- **修复**：`Vars.state.rules.fog` 开启时，上述三处跳过不可见格，`probeTile` 对不可见格返回空结果。

#### H-04 `SignalAutoBind.applyConfig` 用全局 `Call.tileConfig(null, ...)` 向敌方广播信号编码
- **位置**：[SignalAutoBind.java:48-55](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/SignalAutoBind.java#L48-L55)
- **证据**：
  ```java
  if (Vars.net != null && Vars.net.server()) {
      Call.tileConfig(null, b, value);
  }
  ```
- **问题**：自动绑定及防空批量绑定把建筑坐标、4 位信号码、拦截优先级广播给所有客户端（含敌队），绕过了 `NetSync` 的按队单播。
- **修复**：权威端本地 `b.configured(null, value)`，再 `NetSync.sendTeamConfig(b, value)` 仅发同队。

#### H-05 `MessageSync` 可被普通玩家伪造全队告警并钉死无法清除的 HUD 消息
- **位置**：[MessageSync.java:145-153](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/MessageSync.java#L145-L153)、[267-273](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/MessageSync.java#L267-L273)（`applyServerRequest`、`ownsSourceBlock`）
- **证据**：
  ```java
  Building b = Vars.world.build(x, y);
  return b != null && b.team == player.team();
  ```
- **问题**：`ownsSourceBlock` 只验证"同队建筑"，不验证是 `MessageTestBuild`。该方块仅沙盒可建，但任何玩家在生存/PvP 中都可传己方核心坐标作 `senderKey`，向全队钉住最多 8 条 1024 字的 `HIGH` 级 `PERSISTENT` 消息（不受清空、上限淘汰和 TTL 影响）；`senderKey = -1` 的 `TRANSIENT` 消息还可伪造紧急告警与音效。
- **修复**：`ownsSourceBlock` 与 `sweepClientMessages` 强制 `instanceof MessageTestBuild`；所有 `REQ_ADD` 要求有效来源方块（或管理员 / 沙盒规则）。

#### H-06 消息系统全局共用淘汰上限，可跨队挤掉消息、致盲房主面板
- **位置**：[MessageSystem.java:171-176](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/MessageSystem.java#L171-L176)、[304-318](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/MessageSystem.java#L304-L318)；[MessageSync.java:214-215](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/MessageSync.java#L214-L215)
- **问题**：所有队伍的瞬时消息共用一个 `data` 列表和单一上限（默认 40）。听服房主 `isLifecycleAuthority()` 为 `false`，不会清理敌队消息；`sanitizeClientMessage` 只夹紧 `ttl > 300`，不处理 `ttl < 0`（常驻）。敌方塞满 40 条 `HIGH` 瞬时消息后，房主之后收到的 `LOW/MEDIUM` 消息在 `add()` 当帧就被裁掉；专用服的补发缓冲也会被挤占。
- **修复**：`trimOverflow` 按队分桶；客户端瞬时消息 TTL 夹紧到 `[1, 300]`。

#### H-07 多人暂停白名单按可伪造的玩家名鉴权，且缺 `state.isGame()` 检查
- **位置**：[Silicon.java:628-633](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/Silicon.java#L628-L633)
- **证据**：
  ```java
  if (Vars.pauseMode == 1 || (Vars.pauseMode == 2 && p.name != null && Vars.pauseWhitelist.contains(p.name))) {
      state.set(state.isPaused() ? GameState.State.playing : GameState.State.paused);
  ```
- **问题**：同文件第 90 行注释明确禁止"凭可伪造的玩家名"鉴权，但白名单仍比对 `p.name`；玩家改名为白名单中的名字即可控制全服暂停。处理器也未判断 `state.isGame()`，菜单状态下收到包会被切入 `paused`。
- **修复**：白名单存取 `p.uuid()`；处理器入口加 `if (!state.isGame()) return;`。

#### H-08 `UpdateChecker` 供应链风险：第三方反代优先、URL 未校验、完整性校验 Fail-Open
- **位置**：[UpdateChecker.java:371-383](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/UpdateChecker.java#L371-L383)（`findJarUrlInObject`）、[441-445](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/UpdateChecker.java#L441-L445)（`CDN_PREFIXES`）、[547-552](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/UpdateChecker.java#L547-L552)（`jarMatchesTarget`）
- **证据**：
  ```java
  public static final String[] CDN_PREFIXES = {
      "https://gh-proxy.com/", "https://gh-proxy.org/", "https://hk.gh-proxy.com/" };
  ...
  String got = versionInJar(data);
  return got == null || got.equals(want);
  ```
- **问题**：
  1. 元数据与 jar 都优先经三个第三方代理下载，且无 SHA-256/签名校验；任一代理被劫持即可下发恶意 jar 并在重启后执行。
  2. `findJarUrlInObject` 对整段 JSON 做裸 `indexOf`，只要求以 `.jar` 结尾，不校验域名前缀，也可能误命中 `body` 中的文本。
  3. `jarMatchesTarget` 在读不到版本（如响应被截断、ZIP 读取异常）时返回 `true`，会删掉可用模组并装入损坏文件。
- **修复**：校验 `url.startsWith(DOWNLOAD_PREFIX)` 并结构化解析 `assets`；`jarMatchesTarget` 改为 Fail-Closed（完整读完 ZIP，要求 `mod.hjson` 含 `name: "silicon"` 且版本一致）；优先直连或发布并校验 SHA-256。

### B. 确定崩溃、永久死锁与严重联机失步

#### H-09 限流使用暂停时冻结的 `Time.time`，暂停后无法解除
- **位置**：[Silicon.java:97-109](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/Silicon.java#L97-L109)（`allowServerPacket`）、[619-636](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/Silicon.java#L619-L636)；同类：[MessageSync.java:230-248](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/MessageSync.java#L230-L248)（`allowClientRate`）
- **问题**：暂停时 `Time.time` 不前进。管理员发 `pause` 后记录 `last = T`；再次发包解除暂停时 `now - last == 0 < 15f`，被静默丢弃。只有一名管理员的专用服会永久停在暂停状态。其他按 `Time.time` 限流的处理器同理会在暂停期间把玩家锁死。
- **修复**：网络限流统一改用 `Time.millis()`（挂钟时间）。

#### H-10 听服房主输入任意 `!pause` 命令触发 `NullPointerException`
- **位置**：[Silicon.java:926-930](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/Silicon.java#L926-L930)、[1020-1071](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/Silicon.java#L1020-L1071)（`handlePauseCommand`）
- **问题**：听服房主的 `Player.con` 为 `null`，`Call.infoMessage(p.con, ...)` 直接崩溃；`msg.split(" ")` 还会截断含空格的玩家名。
- **修复**：封装 `sendPauseInfo(p, text)`（`p.con != null` 走 `Call.infoMessage`，否则走本地 `ui.showInfo`）；`grant`/`revoke` 使用 `split(" ", 3)`。

#### H-11 在 `updateTile()` 内调用 `configure("")`：听服异常、敌队泄漏、污染 `lastConfig`
- **位置**：[SignalRelay.java:179-184](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/signal/SignalRelay.java#L179-L184)；同类：[SatelliteLocator.java:198](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/signal/SatelliteLocator.java#L198)、[SatelliteConsole.java:433](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/satellite/SatelliteConsole.java#L433)
- **证据**：
  ```java
  && !SignalChannel.hasUplink(team, selectedSource)) {
      selectedSource = null;
      configure("");
  }
  ```
- **问题**：`configure` 面向本地玩家操作，会设置 `block.lastConfig` 并以 `Vars.player` 为发起者发 `Call.tileConfig`。在权威端对所有队伍（含敌队）的建筑调用：听服上以房主身份配置敌方建筑会被引擎权限校验拒绝，专用服上则向全员广播；`lastConfig` 被污染成 `""` 后，后续手动放置会携带非空 `placementConfig`，`SignalAutoBind.autoBindOnPlace` 因此提前返回。
- **修复**：直接更新本地字段（`selectedSource = null; SignalChannel.bumpRevision();`），服务端再 `NetSync.sendTeamConfig(this, "")`；三处统一处理。

#### H-12 联机进房地图快照把敌队卫星名册写入客机，泄密且令敌星永久隐身
- **位置**：[SatelliteConsole.java:1335-1337](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/satellite/SatelliteConsole.java#L1335-L1337)（`read`）、[SatelliteManager.java:638-641](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/SatelliteManager.java#L638-L641)（`presenceOf`）、[SatelliteUnits.java:475-478](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/content/SatelliteUnits.java#L475-L478)（`draw`）
- **问题**：`SatelliteConsoleBuild.read()` 对所有队伍的控制台执行 `restoreRecord`，客机进房时得到敌队名册（编码、信道、LOIC 弹药、手动打击坐标），之后只收到本队的 `sat-state`，敌星相位永远停在进房瞬间。若进房时恰好处于回绕淡入淡出区，`presenceOf` 很小，`draw()` 因 `p <= 0.004f` 直接返回，该敌星会一直不可见。
- **修复**：客机侧 `read()` 照常消费字节但跳过 `restoreRecord` 与排程恢复；`applyState` 清理非本队记录；`presenceOf` 在客机对敌星返回 `1f`。

#### H-13 联机客机接管卫星后原地冻结并与服务端互相拉扯
- **位置**：[SatelliteUnits.java:436-447](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/content/SatelliteUnits.java#L436-L447)
- **证据**：
  ```java
  if(!Vars.net.client() && unit.getPlayer() != null){
      OrbitSatelliteController.applyMotion(unit, orbit);
  }
  ```
- **问题**：被本地玩家控制的单位，其 `x/y` 以客户端为准并回传服务端；但此处客机不推进轨道，卫星在客机上静止，客机又把静止坐标回传，与服务端每 tick 的轨道位置互相覆盖。
- **修复**：`Vars.net.client() && unit.isLocal()` 时按 `SatelliteRecord` 本地预测轨道位置与朝向，由每 30 tick 的 `sat-state` 校正。

#### H-14 `LoicWeapon` 在客机独立执行自主索敌：敌方 LOIC 出现"幻影轰炸"
- **位置**：[LoicWeapon.java:415-496](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/LoicWeapon.java#L415-L496)（`update`）、[822-852](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/LoicWeapon.java#L822-L852)（`shoot`）
- **问题**：敌方客机没有敌星的 `SatelliteRecord`，本地按默认状态（自动开火、上行正常、弹药 5）运行 `update()`，于是停火或失联的敌方 LOIC 在客机上仍会持续播放光束、爆炸与音效；反星光束特效用本地 `.at()`，目标被服务端击毁后可能完全丢失。
- **修复**：非玩家接管的自主索敌只在 `SatelliteManager.isAuthority()` 执行；反星光束由权威端下发轻量特效包。

#### H-15 `UpdateChecker` 在 Windows 上因文件锁产生新旧双份 jar
- **位置**：[UpdateChecker.java:495-525](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/UpdateChecker.java#L495-L525)
- **证据**：
  ```java
  if (f.extEquals("jar") && (n.equals("silicon.jar") || n.startsWith("silicon-"))) {
      f.delete();
  }
  ```
- **问题**：`./gradlew deploy` 产物名为 `Silicon-<版本>-v160.5.jar`。运行中的 jar 在 Windows 上被占用，`delete()` 返回 `false` 但未检查，随后写入新的 `Silicon.jar` 并报告成功，重启后 `mods/` 中同时存在两份。
- **修复**：检查 `delete()` 返回值；无法替换时写入 `Silicon.jar.new`，由重启辅助进程在 JVM 退出后完成删除与改名。

### C. 核心玩法机制与数值 / 逻辑漏洞

#### H-16 信号中继器自激锁死与互馈
- **位置**：[SignalRelay.java:254-273](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/signal/SignalRelay.java#L254-L273)（`updateActive`）、[SignalChannel.java:111-140](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/signal/SignalChannel.java#L111-L140)（`groundEffAt`）、[679-687](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/signal/SignalChannel.java#L679-L687)（`effectiveAll`）
- **证据**：`groundEffAt` 的前置检查与 `effectiveAll` 都会遍历 `rb.active` 的中继器，包括正在查询的中继器自身：
  ```java
  if (rb.active && code.equals(rb.selectedSource) && rb.strengthAt(wx, wy) > 0f) { inRange = true; ... }
  ```
- **问题**：已激活的中继器在自身坐标上距离为 0，测得满强度 `99`，因此永远满足转发阈值。拆掉上游、信号源断电或卫星飞走后仍保持激活；宽带干扰器（最大约 74）无法压断；两台相邻同码中继可互相维持。同时面板入站读数恒为约 99。
- **修复**：改为有根传播——仅以供电信号源和在轨卫星为根，逐层判定中继器是否可达；并给 `groundEffAt` / `effectiveAll` / `inboundCombinedAt` 增加排除自身的参数。

#### H-17 `addSource()` 在全局视图下产生虚假同信道干扰
- **位置**：[SignalChannel.java:503-538](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/signal/SignalChannel.java#L503-L538)
- **问题**：单趟"最强 + 其余"累加在同一身份出现多个发射机（信号源 + 同码中继）且被另一身份隔开时出错：`S_A=30`、`S_B=40`、`R_A=50` 的顺序会把 `S_A` 的 30 记入 `otherA` 且不再扣回，自动视角下 `SINR = 50/(3.3+70) <= 1`，结果为 0；而按编码视角同一点为 3.1。H 覆盖、检测器、频谱与拦截塔自动模式会得到互相矛盾的结果。
- **修复**：`viewId == null` 时按身份记录（最大值、总和），遍历结束后用"总功率 − 最强身份总和"得到真实 CCI。

#### H-18 `LoicWeapon.shoot` 参数 `shootY` 遮蔽字段：手动反星射程随地图高度膨胀
- **位置**：[LoicWeapon.java:802](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/LoicWeapon.java#L802)（`shoot`）
- **证据**：
  ```java
  protected void shoot(Unit unit, WeaponMount mount, float shootX, float shootY, float rotation) {
      ...
      target = findAimedSatellite(unit, shootX, shootY, mount.aimX, mount.aimY, bullet.range + Math.abs(shootY));
  ```
- **问题**：此处 `shootY` 是方法形参（枪口的**世界 Y 坐标**），遮蔽了 `Weapon` 的枪口偏移字段 `shootY`。`findTarget`/`checkTargetRaw` 中的 `limit = range + Math.abs(shootY)` 使用的是字段（小偏移），而这里变成了"射程 + 世界 Y 坐标"。在地图上半部分，玩家接管 LOIC 手动瞄准时可以锁定远超 80 格的低轨卫星。
- **修复**：改为 `bullet.range + Math.abs(this.shootY)`。

#### H-19 手动瞄准超射程可绕过地面干扰穹顶
- **位置**：[LoicWeapon.java:807-816](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/LoicWeapon.java#L807-L816)
- **证据**：
  ```java
  float checkX = mount.target instanceof Building b ? b.x : mount.aimX;
  float checkY = mount.target instanceof Building b ? b.y : mount.aimY;
  if (isGroundJammedFor(rec, checkX, checkY)) { ... return; }
  ```
- **问题**：玩家接管时 `mount.target` 为空，干扰检查用的是未截断的光标位置；子弹因 `scaleLife` 实际落在 80 格内。把光标拉到干扰穹顶外侧同一射线的远处，检查通过，而弹着点正好落在穹顶内。
- **修复**：检查前用已有的 `clampAimPoint(shootX, shootY, checkX, checkY, bullet.range, Tmp.v1)` 截断。

#### H-20 对 LOIC 执行"重绑 → 解绑"可永久免疫上行失联
- **位置**：[SatelliteManager.java:1284-1301](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/SatelliteManager.java#L1284-L1301)（`rebindSignal`）、[LoicWeapon.java:302-307](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/LoicWeapon.java#L302-L307)（`hasLoicUplink`）、[SatelliteConsoleDialog.java:1966-1969](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/SatelliteConsoleDialog.java#L1966-L1969)
- **证据**：
  ```java
  if (rec == null || rec.code == null || rec.code.isEmpty()) return true;   // hasLoicUplink
  ```
- **问题**：摧毁地面信号源本应使 LOIC 失联停火，但解绑会把 `code` 置空，`hasLoicUplink` 把无编码视为永远畅通；LOIC 本身不发射信号，解绑没有任何代价。服务端 `sat-rebind` 也明确允许空编码。
- **修复**：`rebindSignal` 对 `TYPE_ION` 拒绝空编码并在界面隐藏解绑；`hasLoicUplink` 仅在沙盒中放行无编码状态。

#### H-21 被禁用的反卫星拦截塔仍可零耗电充满 10000 电力缓冲
- **位置**：[AsatInterceptor.java:845-852](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/defense/AsatInterceptor.java#L845-L852)
- **证据**：
  ```java
  if (power != null && power.graph != null && charge < powerPerShot) {
      charge = Math.min(powerPerShot, charge + power.status * chargeRate / 60f * delta());
  }
  ```
- **问题**：蓄能不检查 `enabled` 和 `efficiency`，也不用 `edelta()`。禁用后 `shouldConsume()` 为假，电网不扣电，但在无其他负载的电网上 `power.status` 仍为 1，缓冲照样按 600/s 充满，绕过每发 10000 电力的成本。
- **修复**：`if (enabled && efficiency > 0.001f && ...)` 并使用 `edelta()`。

#### H-22 经 UI 重绑或清除 `SatelliteLocator` 信号时，旧编码情报不会撤稿
- **位置**：[SatelliteLocator.java:146-155](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/signal/SatelliteLocator.java#L146-L155)、[366-370](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/signal/SatelliteLocator.java#L366-L370)
- **证据**：
  ```java
  SignalBindUI.build(t, team, () -> selectedSignal, code -> {
      selectedSignal = code;                       // 先改本地字段
      configure(code == null ? "" : code);
  });
  ```
- **问题**：回调先写 `selectedSignal`，之后 `config(String.class)` 里的 `prev` 已等于 `next`，`SatelliteIntel.clearPublisher` 不会执行，旧编码的情报要等 3 秒过期；绑定该编码的拦截塔仍可据此开火。`AsatInterceptor`、`SatelliteLauncherDialog`、`SatelliteConsoleDialog` 中有相同的"先改字段再 `configure`"写法（另见 M-18）。
- **修复**：删除前置赋值，让 `config` 回调看到真实的旧值。

#### H-23 `WorldLaunchPicker` 吸附到可配置建筑时左键被 `DesktopInput` 抢先处理
- **位置**：[WorldLaunchPicker.java:170-248](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/WorldLaunchPicker.java#L170-L248)
- **问题**：`update()` 在 `Trigger.drawOver` 里执行，晚于 `Trigger.update` 中的 `DesktopInput`。点击己方发射井、控制台等可配置建筑时，输入层先弹出配置对话框，随后此处 `hasDialog()` 为真而跳过 `setTargetPoint`，选点没有生效且仍处于激活状态，关闭弹窗后回到异常的选点界面。
- **修复**：激活期间在 HUD 下方放置全屏透明输入拦截层（保留平移与缩放），或在 `buildConfiguration` / 点击配置路径上检查 `WorldLaunchPicker` 是否激活。

#### H-24 传输中枢向炮台批量塞弹，弹药可远超上限；满弹炮台每 10 tick 空跑全网 BFS
- **位置**：[ItemTransferHub.java:1781-1812](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L1781-L1812)（`directTransfer`）、[1372-1431](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L1372-L1431)（`pullOnDemand`）
- **证据**：
  ```java
  int consumerSpace = consumer.getMaximumAccepted(item) - consumer.items.get(item);
  ...
  for (int i = 0; i < moved; i++) {
      consumer.handleItem(supplier, item);
  }
  ```
- **问题**：`ItemTurret` 的 `handleItem` 把物品转成弹药，不进入 `items`，所以 `items.get(item)` 恒为 0、`consumerSpace` 恒为 `itemCapacity`（默认 10）。`acceptItem` 只在循环前检查一次，随后连塞最多 10 件，弹药可超过 `maxAmmo`；同时满弹炮台始终被当作"缺料"消费者，每个弹种都做 `findNearestSupplier`（内部最多 3 趟全网 BFS）。
- **修复**：循环内逐件复检 `acceptItem` 并按实际数量扣料与计费；`pullOnDemand` 对 `ItemTurret` 先判断 `totalAmmo < maxAmmo`。

#### H-25 传输中枢缺少 `changeTeam` 清理与全链路队伍校验，被夺取后可跨队抽取物品
- **位置**：[ItemTransferHub.java:632-649](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L632-L649)（`rebuildData`）、[1532-1551](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L1532-L1551)（`forceTransferToStorage`）、[1864-1866](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L1864-L1866)（`relayable`）
- **问题**：未覆写 `changeTeam`，`relayable`、`rebuildData`、`directTransfer`、`forceTransferToStorage`、`findNearest*` 都不检查 `team`；拓扑每 120 tick 才刷新。换队后的窗口期内，旧链接仍可在两队之间搬运物品，包括核心与仓库的库存。
- **修复**：覆写 `changeTeam` 立即清空链接及对端反向引用；在上述所有路径强制队伍一致。

#### H-26 核心满载或缺失时，仓库之间无限来回倒货，耗电并虚增吞吐
- **位置**：[ItemTransferHub.java:1497-1521](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L1497-L1521)（`pushSurplusToCore`）、[1656-1657](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L1656-L1657)（`findNearestStorage`）
- **问题**：仓库库存 ≥ 90% 视为"盈余"，核心不可用时回退到 `findNearestStorage`（只要目标 < 100% 即可）。两座库存都在 90% 以上的仓库会互相把物品推来推去，净搬运为 0，但每次计费 `10 * moved` 电力并增加 `transferCount`，6Hz 下持续耗电并抬高显示的吞吐。
- **修复**：仓库来源的盈余不再回退到仓库，或加入滞回条件（目标库存需低于约 80%）。

#### H-27 `PROBE_DRAW` 单位错误导致低功率电网中枢永久饥饿；欠压清空 `smoothBuf` 免除未付电费
- **位置**：[ItemTransferHub.java:59-62](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L59-L62)、[1259-1292](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L1259-L1292)（`updateTile`）
- **证据**：
  ```java
  static final float PROBE_DRAW = 10f;
  ...
  powerConsumed = Math.max(smoothSum() / SMOOTH_TICKS, PROBE_DRAW);
  ```
- **问题**：`powerConsumed` 是每 tick 值（正常请求为 `10f / 30` 量级），`PROBE_DRAW` 却没有除以 `SMOOTH_TICKS`，探测帧请求 `10f`/tick（600 电/秒），是预期的 30 倍。发电低于此值且无电池的电网上，一旦欠压，探测永远得不到满额供电，中枢无法恢复。另外，欠压时 `Arrays.fill(smoothBuf, 0f)` 会清除已记账但尚未摊付完的电费。
- **修复**：`PROBE_DRAW = 10f / SMOOTH_TICKS`；欠压不清空未付账单，或限制批量大小与可用供电匹配。

#### H-28 被拆除或装入载荷的中枢仍可被邻枢当作可中转节点；放下后永久脱离 `allHubs`
- **位置**：[ItemTransferHub.java:900-910](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L900-L910)、[1864-1866](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L1864-L1866)
- **证据**：
  ```java
  public ItemTransferHubBuild() { super(); data = ...; allHubs.add(this); }
  @Override public void remove() { super.remove(); allHubs.remove(this); }
  boolean relayable(ItemTransferHubBuild h) { return h.enabled && h.power != null && h.power.status >= POWER_OK && !h.powerStarved; }
  ```
- **问题**：`relayable` 不检查 `h.isValid()`，`remove()` 也不清理邻枢的 `hubLinks` / `data.hubs`；120 tick 内邻枢仍经已销毁的中枢路由并记账。另外 `allHubs` 在构造函数添加、在 `remove()` 移除，载荷拾起再放下的是同一个 `Building` 实例（不再调用构造函数），之后不再出现在 `allHubs`，导致连线不绘制、抢占去重失效；`ResetEvent` 也未清空 `allHubs`。
- **修复**：改在 `add()` 注册，`ResetEvent` 清空，`pickedUp()` 清连接；`relayable` 加 `isValid()`，`remove()` 同步清理邻枢引用。

#### H-29 联机拓扑自愈计时器同步，第 2 个及之后的中枢长期得不到修复
- **位置**：[ItemTransferHub.java:198-221](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L198-L221)、[943](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L943)、[1166-1174](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L1166-L1174)
- **问题**：客机上所有中枢在同一帧设置相同的 `topoCheckIn`（40）与 `topoRepairPeriod`，并在同一 tick 按相同顺序请求拓扑修复；服务端按玩家限流（30 tick），第一座中枢占用名额，其余请求被丢弃，之后每 900 tick 重复同样的情形。
- **修复**：按 `pos()` 错开计时器；或按 `(uuid, hubPos)` 限流；或合并为单个批量请求。

#### H-30 `PowerProtector` 恢复期 `tickRPower` 不按剩余债务封顶
- **位置**：[PowerProtector.java:354-373](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/power/PowerProtector.java#L354-L373)（`updateTick`），消费者见 [第 74 行](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/power/PowerProtector.java#L74)
- **证据**：
  ```java
  tickRPower = (float) Mathf.clamp(powerStored.get(self()) / 2 + powerChanged.get(self()) + lastTickRPower,
          Math.max(Mathf.FLOAT_ROUNDING_ERROR, dP), Float.MAX_VALUE);
  ```
- **问题**：请求量上限是"电池存量的一半"而不是剩余债务。债务只剩几百时，电池若已充到很高，下一 tick 会一次性抽走存量的一半去偿还，多出的电力凭空消失，并使全网当帧欠压。
- **修复**：用 `min(请求量, 剩余债务 / delta())` 封顶，同时配合 H-32 的 `delta()` 修正。

#### H-31 `PowerProtector` 恢复期自动连线可能并入含另一保护器的电网，并断开玩家自己的节点
- **位置**：[PowerProtector.java:294-333](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/power/PowerProtector.java#L294-L333)（`handleRecoveryMode`）、[467-499](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/power/PowerProtector.java#L467-L499)（`getLink`）
- **问题**：
  1. `getLink` 在全队范围内选取节点，不排除已含其他保护器 / `PowerVoid` 的电网，也不排除已经与自己相连的玩家节点。合并含另一保护器的电网后，双方因 `hasOtherProtector` 进入 `error`，保护与恢复都停止。
  2. 恢复结束时调用 `node.configureAny(pos())`；若该节点本来就是玩家手动连接的，这一步（`PowerNode` 的整型配置是开关式）会把玩家的连接断开。
  3. 该调用在 `updateTile()` 里由服务端和每个客机同时执行，联机时可能互相翻转连接状态。
- **修复**：仅在当前电网无余电时才临时连线并记录 `tempLinked`；`getLink` 排除同网、已连及含保护器/虚空的电网；断开只在 `!Vars.net.client()` 且 `tempLinked` 时执行。

#### H-32 `PowerProtector` 的债务、偿还与利息未乘 `delta()`，且未处理超速
- **位置**：[PowerProtector.java:263-274](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/power/PowerProtector.java#L263-L274)、[354-373](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/power/PowerProtector.java#L354-L373)
- **问题**：`PowerGraph` 的实际收发按 `delta() = Time.delta * timeScale()` 缩放，但 `totalSpentPower` 每帧按 1 倍累加或扣减，利息为 `totalSpentPower * rate / 60`。帧率越高，债务与利息累积越快（144 FPS 约为 2.4 倍），帧率低则相反。方块仍允许超速（`canOverdrive` 默认 `true`），超速穹顶下注入量放大而记账不变，会出现周期性掉压。
- **修复**：`canOverdrive = false`，或在记账里统一乘 `delta()`（利息乘 `Time.delta`）。

#### H-33 `GeneratorPump` 连接已充电电池、无其他负载时永久停机
- **位置**：[GeneratorPump.java:79](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/power/GeneratorPump.java#L79)、[290-303](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/power/GeneratorPump.java#L290-L303)
- **证据**：
  ```java
  consPower = new ConsumePower(0, 0, false);
  ...
  && power != null && (power.status != 0 || graphCold);
  ```
- **问题**：`graphCold` 要求电网既无产出也无存量。电网上已有充电电池但没有其他消耗/发电时，`graphCold` 为 `false`；而零用量的 `ConsumePower` 使电网需求为 0，电池不放电，`power.status` 为 0，于是 `shouldConsume()` 一直为 `false`，抽水泵不会重新启动。
- **修复**：去掉哑元 `consPower` 与 `status != 0` 门控，或把"电网需求为 0"也视为允许启动。

#### H-34 `BlockSearch.select()` 修改分类但不同步 `lastCategory`，关闭"选择后清空"时搜索态被破坏
- **位置**：[BlockSearch.java:161-166](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/BlockSearch.java#L161-L166)、[464-482](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/BlockSearch.java#L464-L482)
- **问题**：`select()` 设置 `frag.currentCategory = block.category`，但 `lastCategory` 仍是搜索开始时的分类；关闭 `blocksearch.clearOnSelect` 后跨分类选方块，下一帧 `update()` 判定为"外部切换分类"，调用 `exitSearchKeepCurrentGrid()` 清空输入框并结束搜索态，却不重建方块栏，方块栏仍停在旧的搜索结果上。
- **修复**：`select()` 里同步 `lastCategory = block.category;`。

### D. CI / GitHub Actions 安全隐患

#### H-35 `robin.yml`：去重失效，外部 Fork PR 可反复触发付费 LLM 审查
- **位置**：[robin.yml:4-46](https://github.com/rt334/Silicon/blob/fork/main/.github/workflows/robin.yml#L4-L46)
- **证据**：
  ```yaml
  existing=$(gh api "repos/$REPO/issues/$NUMBER/comments" \
    --jq '[.[]|select(.user.login=="github-actions[bot]" and (.body|startswith("/review")))]|length')
  ```
- **问题**：`/review` 评论由 `secrets.GH_PAT` 发出，作者是 PAT 所属账号而非 `github-actions[bot]`，`existing` 恒为 0；`bootstrap` 作业对 `pull_request_target` 不做作者身份过滤，任何外部用户开 PR 并推送提交，都会让 PAT 账号发出 `/review`，进而经 `issue_comment` 触发使用 `LLM_API_KEY` 的审查。`antongulin/robin@v2.7.2` 也未固定到 commit SHA。
- **修复**：`bootstrap` 限定 `author_association` 为 `OWNER/MEMBER/COLLABORATOR`；去重按 PAT 账号或隐藏标记匹配，并加 `--paginate`；固定 action 到完整 SHA；PAT 改用最小权限的细粒度令牌。

#### H-36 `voting.yml`：在高权限触发器上引用可变的 `@main` 分支
- **位置**：[voting.yml:1-23](https://github.com/rt334/Silicon/blob/fork/main/.github/workflows/voting.yml#L1-L23)
- **证据**：
  ```yaml
  on: { pull_request_target: ..., pull_request_review: ..., issue_comment: ... }
  permissions: { pull-requests: write, issues: write, contents: read }
  ...
  uses: Xiaobei09/git-democracy@main
  with:
    configPath: .
  ```
- **问题**：外部账号仓库的 `main` 分支一旦被改动，会在持有 PR/Issue 写权限的上下文里立即执行；`issue_comment` 未限定为 PR 评论。`configPath: .` 也与 README（a0.12.4.3）中"配置迁至 `.github/workflows` 以防 PR 篡改"的描述不一致，请确认实际生效的路径。
- **修复**：固定到经审计的完整 commit SHA；给 `issue_comment` 加 `github.event.issue.pull_request` 条件；核对 `configPath`。

---

## 二、中危问题

### 卫星核心

| 编号 | 位置 | 问题 | 修复 |
| :--- | :--- | :--- | :--- |
| M-01 | [SatelliteLauncher.java:691-706](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/satellite/SatelliteLauncher.java#L691-L706) `findBoundConsole` | 要求 `consolesInSignal(...) == 1`，而 `consolesInSignal` 只统计地面覆盖内的控制台，经卫星覆盖的远程控制台计数为 0，被判为未绑定；发射井界面的联动、连线、油量显示与预热特效都失效。`launch()` 与 `bindingKey()` 接受 0 或 1 | 改为 `<= 1` |
| M-02 | [SatelliteManager.java:1269-1275](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/SatelliteManager.java#L1269-L1275) `resolveChannel` | 只扫描 `SignalSource`；地面源刚被毁、处于 18 秒通信星应急窗口时发射，返回 `-1`。该卫星不受任何干扰影响，且 `usableAll` 因 `rc < 1` 跳过，覆盖在 H 层与频谱中不可见 | 复用 `SignalChannel.channelForCode(team, code)` |
| M-03 | [SatelliteConsole.java:1282-1363](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/satellite/SatelliteConsole.java#L1282-L1363) `read` | v6 的排程与目标浮点值未做 `Float.isFinite` 校验（`Math.max(0f, NaN)` 仍为 `NaN`），`scheduleRemainingTicks` 为 `NaN`/无穷时 `<= 0` 永不成立，排程卡死；`selectedSignal` 未校验 `Signal.isValidCode` | 读档校验有限值并夹紧范围；校验信号码 |
| M-04 | [SatelliteConsole.java:735-1044](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/satellite/SatelliteConsole.java#L735-L1044) | 控制台 `consumePower(100/s)`，排程发射在断电时会中止，但立即发射、LOIC/防空控制、重绑与退役只检查 `enabled`，不检查是否有电 | 增加 `isPowered()`，在操作入口与 `sat-*` 处理器中校验 |
| M-05 | [Silicon.java:374-388](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/Silicon.java#L374-L388) `sat-loic-target`、[SatelliteConsole.java:880-916](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/satellite/SatelliteConsole.java#L880-L916) `setLoicManualUnit` | `MANUAL_UNIT` 未检查 `SatelliteIntel.isReported`；改造客户端可对未被探测到的敌方低轨卫星点名，并用服务端回包枚举其 `unitId` | 两处增加敌星已被情报上报的校验 |
| M-06 | [SatelliteManager.java:1050-1058](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/SatelliteManager.java#L1050-L1058) `producingType` | 每 30 tick 的状态广播遍历整个 `Groups.build`，而 `SatelliteLauncher.allLaunchers(team)` 已有按队缓存 | 改为遍历 `allLaunchers(team)` |

### 卫星作战与终端 UI

| 编号 | 位置 | 问题 | 修复 |
| :--- | :--- | :--- | :--- |
| M-07 | [LoicWeapon.java:549-552](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/LoicWeapon.java#L549-L552)、[625-627](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/LoicWeapon.java#L625-L627)、[740-749](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/LoicWeapon.java#L740-L749) | 自行遍历 `Groups.build` 且只排除 `derelict` 和己方，未判断 `block.targetable`；地图脚本类方块（如 `WorldProcessor`）不可被摧毁，却可能被选为目标，消耗弹药 | 两处循环及 `checkTargetRaw` 补 `isValid()` 与 `block.targetable` |
| M-08 | [AsatInterceptor.java:780-801](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/defense/AsatInterceptor.java#L780-L801) | `quality`/`jammed` 只在 `updateShooting()` 中刷新，而它仅在有目标且炮口转到位时才执行：目标消失后"被干扰"状态长期停留；新建炮塔前 14 tick `quality = 0`，锁定时间按 4 倍计算 | 把节流刷新移到 `updateTile()`，`qualityTimer` 初值设为 15 |
| M-09 | [AsatInterceptor.java:932-958](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/defense/AsatInterceptor.java#L932-L958) `shoot` | 开火与击杀特效都在本地 `shoot()` 里触发，没有网络同步；敌方客机看不到炮塔开火，同队非房主客机因硬编码 `killed = false` 看不到击杀特效，且 `charge` 未同步，可能因服务端先击毁目标而完全跳过 `shoot()` | 权威端发送轻量开火/击杀特效包 |
| M-10 | [SatelliteConsoleDialog.java:588-595](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/SatelliteConsoleDialog.java#L588-L595)、[2201-2204](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/SatelliteConsoleDialog.java#L2201-L2204)、[2314-2321](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/SatelliteConsoleDialog.java#L2314-L2321) | "追踪"按钮对敌方卫星同样调用 `control.input.spectate(u)`，镜头会持续跟随，卫星离开定位器范围后仍不中断，超出控制台"仅限定位器情报"的设计边界 | 仅允许追踪友军卫星，或敌星不再被上报时自动停止 |
| M-11 | [SatelliteConsoleDialog.java:1893-1921](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/SatelliteConsoleDialog.java#L1893-L1921)、[1982](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/SatelliteConsoleDialog.java#L1982) | 编队页的行刷新与优先目标弹窗调用 `LoicWeapon.state(unitId)`（不存在则创建），LOIC 被击毁后到 15 tick 刷新前的窗口内会重建状态并永久留在静态表中；`peekState` 才是只读接口 | 改用 `peekState`，为空时禁用该行 |
| M-12 | [SatelliteConsoleDialog.java:1933-2016](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/SatelliteConsoleDialog.java#L1933-L2016) | 重绑与优先目标子弹窗没有生命周期守卫；控制台被毁、换队或回到菜单后弹窗仍留在屏幕上，单机下仍可通过 `rebindSatellite` 等操作已失效的控制台（这些方法只检查 `enabled`） | 给子弹窗加 `update()` 关闭守卫，并在控制台操作方法中检查 `isValid()` 与 `dead()` |
| M-13 | [SatelliteConsoleDialog.java:1414](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/SatelliteConsoleDialog.java#L1414)、[3025-3029](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/SatelliteConsoleDialog.java#L3025-L3029)、[3113-3117](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/SatelliteConsoleDialog.java#L3113-L3117)；[WorldLaunchPicker.java:306-310](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/WorldLaunchPicker.java#L306-L310) | 立即发射模式下预览与 ETA 使用 `standardLeadSec`，而实际发射使用 `immediateLeadSec`（约为前者的 0.6 倍），入轨点与时间偏差约 40% | 抽出统一的 `plannedLeadSec(...)`，按 Immediate / Delay / TOT 区分，四处共用 |

### 信号系统

| 编号 | 位置 | 问题 | 修复 |
| :--- | :--- | :--- | :--- |
| M-14 | [SignalChannel.java:582-616](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/signal/SignalChannel.java#L582-L616) `usableAll`、[715](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/signal/SignalChannel.java#L715) | 自动模式下，只要该信道有任意地面发射机在 15 格内（哪怕有效强度为 0），`codeOut[ch]` 就非空，导致跳过 `bestSatelliteAt`，同信道的其他有效卫星在 H 层、检测器、频谱与未绑定拦截塔中被隐藏 | `!byCode && effOut[ch] <= 0f` 时清空 `codeOut` / `srcOut` |
| M-15 | [SignalChannel.java:367-407](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/signal/SignalChannel.java#L367-L407) `codeUsableAt`；[SignalRelay.java:214-249](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/signal/SignalRelay.java#L214-L249) `findSource` | 只取第一个发射中的地面源信道，忽略卫星固化信道和同名多源；改过地面信道后，覆盖区被卫星服务的定位器/拦截塔可能被另一信道的干扰误盲，或因另一信道无干扰而不受实际干扰影响。`findSource` 也不检查 `emitting()` | 在 `usableAll(..., code)` 结果上跨 1~5 信道取最优信道及其干扰；`findSource` 优先选择发射中的源 |
| M-16 | [SignalSource.java:302-309](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/signal/SignalSource.java#L302-L309) `changeTeam` | 联机时 `signal`/`channel` 只发给原队伍；被夺取后新队客机上的 `signal` 为 `null`，显示 `----` 且不参与计算 | `changeTeam` 后服务端向新队补发 `signal`、`channel`、`autoHop` |
| M-17 | [SignalChannel.java:284-349](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/signal/SignalChannel.java#L284-L349) | 18 秒应急窗口依赖 `hadSourceSeen`（读档时被清空，只在查询 `hasLiveSource` 时才记录）且截止时间在"失去最后一个源之后的首次查询"才起算：读档后在无人查询时拆源会得到 0 秒；长时间无人查询后再查询则从那时才开始 18 秒 | 在源 `placed`/`read`/改码时记录 seen；在最后一个源被移除、改码或换队的瞬间起算截止时间 |
| M-18 | [SignalBindUI.java:107-120](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/SignalBindUI.java#L107-L120)、[SatelliteConsoleDialog.java:1515-1531](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/SatelliteConsoleDialog.java#L1515-L1531)、[AsatInterceptor.java:1138-1145](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/defense/AsatInterceptor.java#L1138-L1145)、[SatelliteLauncherDialog.java:292](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/SatelliteLauncherDialog.java#L292) | 对 `signal == null` 的源渲染可点击的 `----` 按钮，并在 `configure` 之前先改本地字段；`config` 因 `isValidCode("----")` 为假拒绝，但客户端字段已被污染（后续发射请求会被服务端拒绝）。`openRebindDialog` 已正确跳过此类源 | 跳过 `signal == null` 的源；去掉前置本地赋值 |
| M-19 | [SignalChannel.java:483-493](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/signal/SignalChannel.java#L483-L493) `jammerAt`、[SignalOverlay.java:650-747](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/SignalOverlay.java#L650-L747) | `usableAll` 内对每个像素、每颗卫星调用 `jammerAt`，它扫描全图所有干扰器且不使用视口裁剪后的列表；热力图缓存要求视口坐标完全一致，镜头平移 1 格即每帧重建并上传纹理 | 卫星 SINR 直接复用已算出的 `jamA[rc]`；热力图加视口外边距或平移节流 |

### 物流与分发

| 编号 | 位置 | 问题 | 修复 |
| :--- | :--- | :--- | :--- |
| M-20 | [ItemTransferHub.java:152-185](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L152-L185)、[776-806](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L776-L806) | 地图上没有任何中枢时，`postDraw` 监听器因 `allHubs.isEmpty()` 提前返回，`pendingCopyLinks` 不会被绘制或清空；此时悬停/排队含链接的中枢蓝图，每帧都会往列表追加 `float[5]`，内存持续增长，之后建出第一座中枢时一次性绘制累积的全部连线 | 总是绘制并清空 `pendingCopyLinks`；`ResetEvent` 中清空 |
| M-21 | [HubRouting.java:48-59](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/HubRouting.java#L48-L59) `shouldConnect` | 以 `other.tile.x/y` 为左下角扫描，但多格方块的 `tile` 是中心格。3×3 仓库向东/北多扫了 1 格（与核心相隔 1 格空隙的独立仓库被误拒），对角相接也被误判，而西/南边缘反而漏扫 | 改用 `other.proximity` 判断是否与 `CoreBlock` 相邻 |
| M-22 | [ItemTransferHub.java:515-547](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L515-L547)、[596-605](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L596-L605) | `config(Point2[])` 在检查 `maxConnections` 之前就对每个目标调用 `stealFromOtherHubs`，一个含大量目标的蓝图/包会让最多约 236 个建筑脱离原中枢并进入 `pendingLinks` 后过期；`config(Integer)` 用原始 `pos` 而非 `other.pos()` 存取，多格建筑的非中心格会产生重复/不对称连接 | 先检查容量再抢占；统一使用 `other.pos()` |
| M-23 | [UniversalJunction.java:48](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/UniversalJunction.java#L48)、[227-232](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/UniversalJunction.java#L227-L232) | `timer(timerMove, 1.2f)` 按帧采样且不计 `timeScale`：约 60 FPS 下实际约 30 件/秒（面板标 50），120/144 FPS 约 40/48，客户端与服务端模拟速率不同，超速投影也不生效 | 用 `delta()` 累加的小数进度 |

### 电力、方块搜索、更新器与消息系统

| 编号 | 位置 | 问题 | 修复 |
| :--- | :--- | :--- | :--- |
| M-24 | [PowerProtector.java:515](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/power/PowerProtector.java#L515)、[545](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/power/PowerProtector.java#L545) | `read()` 用 `TypeIO.readBuilding` 读取 `node`；地图按格序逐个读取建筑，`node` 若序号在后则读不到，临时连线在读档后遗失 | 序列化 `nodePos` 并在 `updateTile()` 里延迟解析 |
| M-25 | [GeneratorPump.java:79](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/power/GeneratorPump.java#L79)、[117-122](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/power/GeneratorPump.java#L117-L122)、[259-265](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/power/GeneratorPump.java#L259-L265) | 标称的 43/s 耗电实际只在 `getPowerProduction()` 里抵扣，净产出为负时被截为 0，并不会从电网扣电，仍以 100% 抽水；发电条以 `productionEfficiency` 为填充比例，净产出为 0 时仍显示满格 | 缺口部分注册动态耗电；状态条按 `getPowerProduction()` 占比计算 |
| M-26 | [BlockSearch.java:141-159](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/BlockSearch.java#L141-L159) | `/` 快捷键只检查 `searchRow.visible`（该标志始终为 `true`）；隐藏 HUD（F5）或 RTS 指挥模式下仍会聚焦不可见输入框，吞掉移动与热键 | 检查祖先节点可见性、`ui.hudfrag.shown` 与 `!control.input.commandMode` |
| M-27 | [UpdateChecker.java:70](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/UpdateChecker.java#L70)、[96-156](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/UpdateChecker.java#L96-L156) | 下载进行时点击"检查更新"会清空 `latestVersion` / `downloadUrl`，破坏 CDN 回退链和版本校验；`lastCheckTime` 缺 `volatile`，`checking = false` 早于结果字段发布 | 下载中拒绝重新检查或把 URL/版本作为参数传入；`volatile`；最后清除 `checking` |
| M-28 | [Silicon.java:900-922](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/Silicon.java#L900-L922)、[MessageSync.java:560-574](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/MessageSync.java#L560-L574)、[MessagePanel.java:597-598](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/MessagePanel.java#L597-L598) | ① `Vars.pause` 不会在 `ResetEvent`/`WorldLoadEvent` 重置，换服后可能向新服误发暂停包，重试时间也用冻结的 `Time.time`；② 无头专用服的 `Icon.icons` 为空，`iconName` 一律输出 `info`，服务端生成的告警图标丢失；③ `MessagePanel` 先从 `getChildren()` 手动移除再调 `row.remove()`，跳过 Scene2D 的取消焦点与父节点清理 | ① 重置 `Vars.pause` 并改用毫秒计时；② `Message` 保存 `iconName`；③ 直接调用 `row.remove()` |

### CI 与发布

| 编号 | 位置 | 问题 | 修复 |
| :--- | :--- | :--- | :--- |
| M-29 | [fork-publish.yml:41-64](https://github.com/rt334/Silicon/blob/fork/main/.github/workflows/fork-publish.yml#L41-L64)、[commitTest.yml:3-56](https://github.com/rt334/Silicon/blob/fork/main/.github/workflows/commitTest.yml#L3-L56) | ① `fork-publish.yml` 把 `${{ inputs.source_branch }}` 直接插入 shell 命令（命令/参数注入，作业持有 `contents: write`）；② 它用 `./gradlew jar` 构建 `SiliconDesktop.jar`（无 Android `classes.dex`）并作为 `Silicon.jar` 发布到 `fork-latest`，而 `UpdateChecker` 会让所有用户（含 Android）从这里更新；③ 作业摘要里的提交号是合并前的 `GITHUB_SHA`；④ `commitTest.yml` 全局 `contents: write`（含 `pull_request` 运行的不可信构建）；⑤ `tr -d ' '` 不去 `\r`（对比 `publish-branch-release.yml` 的 `tr -d ' \r\n'`）；⑥ 产物名写死 `v159.7`，与 `build.gradle` 的 `v160.5` 不符；⑦ 推送 `test` 时会删除仓库里**所有**预发布及其标签，包括 `publish-branch-release.yml` 发布的分支预发布 | 用 `env:` 传参并校验分支名；`fork-publish` 改为 `./gradlew deploy`（需 Android 构建工具）；`commitTest` 只给发布作业写权限并限定清理范围，去除 `\r`，产物名取自 `build.gradle` |

---

## 三、低危问题

| 编号 | 位置 | 问题 | 修复 |
| :--- | :--- | :--- | :--- |
| L-01 | [Silicon.java:130-137](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/Silicon.java#L130-L137) `ResetEvent`；各信号方块的 `markDirty` | `ResetEvent` 未使 `SignalSource` / `SignalRelay` / `SignalJammer` / `SignalDetector` 的缓存失效，也未调用 `SignalOverlay.reset()`；回到主菜单后旧世界建筑引用与热力图纹理继续占用内存，直到下次载入世界 | 在 `ResetEvent` 中统一失效并清空；`markDirty` 同时清空集合 |
| L-02 | [SignalOverlay.java:208-233](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/SignalOverlay.java#L208-L233) `relayColor` | 以 `"S" + code` 作为颜色缓存键，而 `sourceColor` / `satelliteColor` 用裸 `code`；地面源被毁、中继靠通信星维持时，中继颜色与同码卫星分裂 | 绑定了编码时用 `selectedSource` 作键 |
| L-03 | [SatelliteLauncher.java:585-639](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/satellite/SatelliteLauncher.java#L585-L639) `display` | 缺少其他卫星/信号方块都有的 `Vars.player.team() != team` 守卫，悬停敌方发射井会显示其载荷类型、油量、生产进度 | 在 `super.display(table)` 后加队伍判断 |
| L-04 | [SatelliteLauncher.java:44](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/satellite/SatelliteLauncher.java#L44)、[222](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/satellite/SatelliteLauncher.java#L222) | 文档说明"生产阶段耗电、完成后停止"，但固定 `consumePower` 且未覆写 `shouldConsume()`，启用状态下空闲与完成后仍持续耗电 5000/s | 覆写 `shouldConsume()` 或改用动态耗电，仅在生产/充电时请求 |
| L-05 | [SatelliteLauncher.java:538-545](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/satellite/SatelliteLauncher.java#L538-L545)、[SatelliteConsole.java:479-484](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/satellite/SatelliteConsole.java#L479-L484) | `launchAnim` / `uplinkPulse` 只在 `draw()` 中推进；屏幕外触发的发射在镜头回来时才从头播放 | 在 `updateTile()` 推进，或记录开始时刻后在 `draw()` 中计算 |
| L-06 | [SatelliteManager.java:1445-1448](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/SatelliteManager.java#L1445-L1448) `launch` | 先检查 `orbitAllowed(launcher.lockedType, orbit)` 再检查 `produced`；`lockedType` 在发射后不重置，空闲发射井切换载荷后点发射会误报"轨道不允许" | 先判断 `produced` |
| L-07 | [SatelliteManager.java:377-402](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/SatelliteManager.java#L377-L402) `onWorldLoaded` | 控制台全毁后读档，重建 GEO 记录时 `geoX/geoY` 仍为 `NaN`，自定义定点的 GEO 卫星会回到图心环 | `ORBIT_GEO` 分支设置 `r.geoX = u.x; r.geoY = u.y;` |
| L-08 | [SatelliteConsoleDialog.java:2300-2306](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/SatelliteConsoleDialog.java#L2300-L2306) `threatSignature` | 只计入敌星 id 与定位器/拦截塔的**数量**；同数量替换后威胁页不刷新 | 签名中加入各建筑 id |
| L-09 | [UniversalJunction.java:53](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/UniversalJunction.java#L53)、[522](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/UniversalJunction.java#L522) | `dirIcons` 在类初始化时取 `Icon.up` 等，而此时 `Icon.load()` 尚未执行，数组为 4 个 `null`；关闭新 UI 后旧配置面板没有方向图标 | 用方法在构建 UI 时再取图标 |
| L-10 | [ItemTransferHub.java:1091-1096](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/distribution/ItemTransferHub.java#L1091-L1096) `autoConnectNearby` | 达到 `maxConnections` 后仍对剩余候选逐个 `configure`，在密集区域会发出大量无效配置包 | 达到上限后 `break` |
| L-11 | [PowerProtector.java:148-156](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/power/PowerProtector.java#L148-L156) `canPlaceOn` | 相邻格检查未判断 `team` 与 `graph != null`；邻接的敌方电网含保护器也会拒绝放置，`graph` 为 `null` 时可能 NPE | 增加队伍与空值判断 |
| L-12 | [BlockSearch.java:263-284](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/BlockSearch.java#L263-L284) | 点击外部关闭历史列表的监听挂在 `toggler` 上，点击地图或 `PlacementFragment` 之外的 HUD 不会触发，历史列表保持展开 | 在 `update()` 中检测全局点击并判断命中元素 |
| L-13 | [MessageSystem.java:671-693](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/MessageSystem.java#L671-L693) `format` | 占位符序号逐位累乘无上限，超大数字会溢出为负数，通过 `index < vars.size` 后 `vars.get(index)` 抛越界异常 | 序号超过 `vars.size` 即停止，并要求 `index >= 0` |
| L-14 | [MessageSystem.java:649](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/util/MessageSystem.java#L649)、[MessagePanel.java:912](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/MessagePanel.java#L912)、[1048-1054](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/ui/MessagePanel.java#L1048-L1054) | `life(seconds)` 文档称"小于 0 或 0 视为常驻"，但各处按 `ttl >= 0` 处理，`ttl == 0` 被当作立即过期，`age / ttl` 还会得到 `NaN`/无穷 | `life` 中将 `<= 0` 归一为 `-1`，各处判断 `ttl > 0` |
| L-15 | [MessageTest.java:495-547](https://github.com/rt334/Silicon/blob/fork/main/src/silicon/world/blocks/sandbox/MessageTest.java#L495-L547) | ① 耗时显示用 `Time.time - sentAt`（tick），未除以 60，显示值放大 60 倍；② 客户端在服务器回显 `OP_ADD` 前点取消，回显到达后被忽略，遗留孤儿消息；③ 握手只检查 `isAdded()`，方块换队后旧队消息仍在 | 除以 60；记录 `pendingCancel` 并在回显时发 `REQ_REMOVE`；握手加队伍判断 |

---

## 四、审查中确认实现稳健的部分

| 模块 | 观察 |
| :--- | :--- |
| `NetSync.java` | 仅向同队单播，不回环房主，载荷长度与点数有上限校验；最新提交的安全加固在此处有效 |
| `Junction.java`、`DualPurposeStorager.java` | 对 `timeScale`、空物品、非有限液量等边界有防护；`DualPurposeStorager` 连不上核心附近的现象来自 `HubRouting`（见 M-21） |
| `RollGenerator.java`、`PowerSource.java` | 每帧快照缓存按帧、`ResetEvent`、`WorldLoadEvent` 正确失效，`PowerVoid` 与非有限值有保护 |
| `MineConverter.java` | 成本由服务端统一计算并同步，客户端请求按玩家限流，切换目标时守恒，读档校验完整 |
| `Switch.java`、`FrameBlock.java` | 队伍检查和链式开关防护一致 |
| `BlockSearchLogic.java`、`UniversalJunctionLogic.java` | 拼音解析、查询归一化、评分、路由与迁移逻辑未发现缺陷 |
| `SatelliteIntel.java`、`SatelliteAlerts.java`、`SatelliteLaunchVfx.java`、`SatelliteTrajectory.java` | 多发布者合并与过期、无头服务端保护、绘制状态还原、轨迹回绕裁剪均正确 |
| `SiliconSounds.java`、`SiliconLog.java`、`SiliconTmp.java` | 未发现问题 |
| `build.gradle` | R8 8.3.37 脱糖并带 `ExternalSyntheticThrowRTE` 产物自检，下载 R8 时有 zip 魔数与体积校验 |
| `publish-branch-release.yml` | 使用 `env:` 传参、`set -euo pipefail`、去除 `\r\n`，并构建包含 Android 的完整 jar |

---

## 五、修复检查清单

### P0 — 死锁、崩溃与联机泄密 / 越权
- [ ] H-09 网络限流改用 `Time.millis()`（`allowServerPacket`、`allowClientRate`、`lastLaunchRequest`、`lastRetireRequest`）
- [ ] H-10 `!pause` 命令对 `p.con == null` 的房主做兼容，并用 `split(" ", 3)`
- [ ] H-11 去掉 `updateTile()` 中的 `configure("")`（`SignalRelay`、`SatelliteLocator`、`SatelliteConsole`）
- [ ] H-01 `sat-launch`：先限流、先判队伍，越权不碰 `lastLaunchRequest`
- [ ] H-02 `sat-launch-fx` 与 `Call.effect` 仅同队 / 迷雾可见方可收到
- [ ] H-03 `SignalOverlay` 三处加迷雾可见性判断
- [ ] H-04 `SignalAutoBind.applyConfig` 改走 `NetSync.sendTeamConfig`
- [ ] H-05 `MessageSync.ownsSourceBlock` 校验 `MessageTestBuild`；`REQ_ADD` 需要来源或权限
- [ ] H-06 消息淘汰按队分桶；客户端 TTL 夹紧
- [ ] H-07 暂停白名单改 UUID；处理器加 `state.isGame()`
- [ ] H-12 客机 `read()` 不恢复卫星名册；`presenceOf` 对敌星返回 `1f`
- [ ] H-13 客机接管卫星时本地预测轨道
- [ ] H-14 `LoicWeapon` 自主索敌仅权威端；反星光束走同步特效
- [ ] H-08 / H-15 `UpdateChecker`：校验下载域名、Fail-Closed 校验、Windows 延后替换

### P1 — 玩法机制与经济漏洞
- [ ] H-16 / H-17 信号中继有根传播与同码聚合 CCI
- [ ] H-18 `LoicWeapon.shoot` 使用 `this.shootY`
- [ ] H-19 手动瞄准的干扰检查使用截断后的落点
- [ ] H-20 禁止 LOIC 解绑编码
- [ ] H-21 拦截塔蓄能受 `enabled` / `efficiency` 约束
- [ ] H-22 删除先改本地字段再 `configure` 的前置赋值（同步处理 M-18）
- [ ] H-23 `WorldLaunchPicker` 输入拦截
- [ ] H-24 ~ H-29 传输中枢：炮台超充、`changeTeam`、仓库乒乓、`PROBE_DRAW`、`allHubs`/幽灵路由、拓扑计时器错峰
- [ ] H-30 ~ H-32 `PowerProtector`：封顶 `tickRPower`、连线逻辑、`delta()` 缩放与 `canOverdrive`
- [ ] H-33 `GeneratorPump` 启动条件
- [ ] H-34 `BlockSearch.select` 同步 `lastCategory`

### P2 — CI 与发布
- [ ] H-35 `robin.yml`：作者过滤、去重、固定 SHA、最小权限令牌
- [ ] H-36 `voting.yml`：固定 SHA，核对 `configPath`
- [ ] M-29 `fork-publish.yml` / `commitTest.yml`：注入、Android 产物、权限、预发布清理范围

### P3 — 中低危
- [ ] M-01 ~ M-28（卫星核心 / 作战 / UI、信号、物流、电力、搜索、更新器、消息）
- [ ] L-01 ~ L-15

---

## 附：建议的验证方式

1. **联机相关（H-01 ~ H-07、H-09 ~ H-14）**：用本机专用服 + 两个客户端（不同队伍）复测，尤其是暂停/解除暂停、敌方发 `sat-launch`、进房快照后敌星可见性。
2. **信号与卫星（H-16 ~ H-22）**：沙盒中搭建 `信号源 → 中继 → 中继`，拆除上游后观察激活状态；对 LOIC 点"解绑"并拆除所有信号源，观察是否继续开火。
3. **传输中枢（H-24 ~ H-29）**：连接 Duo 与仓库观察 `totalAmmo`；两个接近满载的仓库加一座中枢，观察耗电读数与"推:仓库"计数。
4. **电力（H-30 ~ H-33）**：在固定 30/60/144 FPS 下对比保护器债务曲线；用单电池 + 抽水泵复现启动失败。
5. **项目自带测试**：`tests/` 下的无头测试已覆盖部分卫星与中枢逻辑，修复上述条目时建议同步补充回归用例（例如 `PROBE_DRAW` 单位、`resolveChannel` 的应急窗口场景）。
