# 近地轨道离子炮（LOIC · Low Orbit Ion Cannon）

> 第三种卫星类型（`SatelliteLauncher.TYPE_ION`）。发射链路见 [Satellite.md](Satellite.md) §4，
> 反制它的手段见 [AsatInterceptor.md](AsatInterceptor.md)。

## 1. 一句话

卫星单位自带的一门**对地/对星武器**：1 秒连射、**5 发弹夹**（每 30 秒回 1 发）、
单发 **2000 伤害 / 10 格溅射**；可打地面建筑，也可打**低轨卫星**（LEO/SSO）。
默认自动索敌，同时支持在卫星控制台战术雷达上**手动点名优先打击坐标/敌星**，并支持 **Ctrl 接管卫星后像原版单位一样手动瞄准开火**；
**自动发射**、**对星**开关与批处理火控可在卫星控制台的在轨列表里按颗或一键切换。

## 2. 为什么直接用单位武器

卫星就是 `Unit`，而 Mindustry 的单位武器（`Weapon`）已经有我们需要的大部分能力：

| 需要的能力 | 引擎已提供 |
|---|---|
| 开火节奏 | `Weapon.reload`（本例 60 tick = 1 秒） |
| 索敌 | `Weapon.findTarget` → `Units.closestTarget(team, …)`，**第二个谓词就是建筑**（`Weapon.java:447`） |
| 瞄准与开火 | `Weapon.update()` 每 tick 自跑，配合 `UnitComp.canShoot()` |
| 伤害与溅射 | `BulletType.damage` / `splashDamage` / `splashDamageRadius` |
| **联机同步** | 单位与武器状态由引擎同步，两端表现天然一致 |

**过程记录**：这个功能最初被实现成一套自维护方案——`IonStrike` 全局冷却表 + 控制台「打击」按钮 +
自定义 `sat-ion` 网络包 + 自己写的溅射衰减。那是在重复造轮子，而且多出两个附带问题
（客机上拿不到冷却进度、多一份需要维护与测试的协议）。改成单位武器后那一整套全部删除。

**但引擎没有的东西要自己补**：`Weapon` 没有"弹夹"概念（`reload` 只是开火间隔），也没有
"每颗卫星两个开关"的状态位。这两样由 `silicon.util.LoicWeapon`（`Weapon` 的子类）补上：

| 自己补的 | 怎么补 |
|---|---|
| 弹夹（5 发）与恢复（30 秒/发） | 按 unitId 的状态表；在 `update()` 里连续累积（`Time.delta / rechargeTicks`） |
| 两个开关 | 同一张状态表；无人接管时在 `shoot()` 里检查 `autoFire` 与弹夹余量 |
| 手动点名优先打击 | 控制台战术雷达为单颗 LOIC 标定优先打击坐标（14 格区域）或敌方低轨卫星；目标不在射程内时保留弹药待机 |
| Ctrl 接管手操开火 | 玩家接管 LOIC 后由玩家光标控制落点、按住左键直接开火（`scaleLife = true`、`collides = false` 轨道天降，不受 `autoFire` 停火约束，仅受弹药约束） |
| 「对星」开关的索敌 | **重写 `findTarget`**（而不是在 `super` 之后过滤）——后者只返回最近的一个目标，若最近的恰是卫星而开关关着，会连更远的建筑一起漏掉 |

状态（弹药、开关、3 档打击教范与手动优先打击标定）运行期按 unitId 缓存在内存里，并在存档与网络广播前通过 `SatelliteManager.syncLoicIntoRecords()` 同步回名册：
由 `SatelliteConsole` v6 存档块持久化（向下兼容 v3~v5；读档保留真实弹药、开关、教范与未完成的手动标定，杜绝存读档刷满弹夹），并经 `sat-state` / `sat-loic-target` / `sat-loic-prio` 广播到各客机保持 UI 一致。

## 3. 武器参数

| 项 | 值 | 说明 |
|---|---|---|
| 开火间隔 | **60 tick = 1 秒** | `Weapon.reload` |
| 弹夹容量 | **5 发** | `LoicWeapon.maxAmmo` |
| 弹药恢复 | **1800 tick = 30 秒 / 发** | `LoicWeapon.rechargeTicks`，连续累积 |
| 中心伤害 | **2000** | `BulletType.damage` |
| 溅射伤害 / 半径 | 2000 / **10 格**（80 px） | `splashDamage` / `splashDamageRadius`，边缘由引擎按距离衰减 |
| 碰撞与落点 | `collides = false`、`scaleLife = true`、`collidesGround = true`、`collidesAir = true` | 轨道天降弹道沿途不撞墙/不截击，抵达准星/目标坐标时引爆 10 格溅射；对低轨卫星走独立轨道离子束结算 |
| 索敌射程 | **80 格** | 必须显式设置——`BulletType.range` 未设时由 `speed × lifetime` 推算（会变成 135 格） |
| 子弹 | `speed = 12`、`lifetime = 53.33` | 精确匹配 80 格（640 px）最大射程；从轨道砸下保留可见的坠落过程 |
| 命中/出膛特效 | 定制离子束 + `Fx.massiveExplosion` | 配有定制 `loic-beam` 离子束音效（缺失时回退原版 `shootForeshadow`） |
| 射界 | `shootCone = 360°`、`rotate = false` | 不转向表现，目标可能在任意方向 |

**"低轨卫星"的范围**：`LEO` 与 `SSO`——两者同属低轨，只是倾角不同（见 [Satellite.md](Satellite.md) §2.1）。
MEO/GEO 不在内：对着中高轨开炮不符合"近地"的设定。

**"对星"开关打开 ≠ 兼职防空**：索敌分三类判——低轨卫星受开关控制，**其他空中单位一律不打**，
地面目标（建筑与地面单位）照常。这三条写在 `LoicWeapon.findTarget` 的谓词里（而不是在
`super.findTarget` 之后过滤，理由见上一节）。

**弹药恢复依赖引擎的武器更新**（改代码前必须知道的一条链路）：

```
WeaponsComp.update()（每单位每帧）        → mount.weapon.update(self(), mount)
Weapon.update() 第二行                   → boolean can = unit.canShoot();
UnitComp.canShoot()                      → !disarmed && !(type.canBoost && isFlying())
```

`can == false` 时 `Weapon.update()` 是**整体返回**的——不只是不开火，连 `mount.reload` 的推进
和我们覆写的弹药恢复都被跳过。卫星是 `flying = true` 的单位，`orbitSatellite` 没设 `canBoost`
（默认 false），所以 `can` 恒为真、一切正常。**因此：不要让卫星类型变成 `canBoost`，也不要用
"施加状态效果"的方式给卫星停火**——两者都会让 `can=false`，表现为"弹药永不恢复、也不再开火"。
要停火请用控制台的「自动」开关（它只影响 `LoicWeapon.shoot`，不碰引擎这一层）。

## 4. 开关、打击教范与电子战反制（Phase 2B）

在轨列表的 LOIC 行显示：**弹药**（`弹 3/5`）、**自动**与**对星**开关、**3 档打击教范**以及当前状态徽章（`应急维持` / `失联停火` / `ECM 冷却`）。

| 开关 / 教范 | 行为 |
|---|---|
| 自动 | 无人接管时完全停火（弹药照常恢复）；玩家亲自 Ctrl 接管手操开火时不受此开关限制 |
| 对星 | 自动索敌时把低轨卫星从候选集里排除——普通建筑照打 |
| **常规（NORMAL）** | 默认优先最近敌方建筑与低轨敌星（受「对星」开关控制） |
| **反防空（SEAD）** | 自动优先打击敌方反星/电战节点：**定位器（0）> 工作中干扰器（1）> 反卫星拦截塔（2）> 信号源（3）> 普通建筑（4）**；0 微操撕开敌方防空网 |
| **优先反星（ANTI_SAT）** | 优先锁定射程内的敌方低轨卫星（LEO/SSO），无敌星时回退常规建筑打击 |

此外，在轨管理页顶部提供**全域一键火控栏**（全停火 / 全开火 / 全开对星 / 全关对星 / 清除全部标定 + 编队教范一键切换），单机与多人（`sat-loic-all` / `sat-loic-clear` / `sat-loic-prio`）均由主机权威同步。

### 4.1 电子战反制与自保闭环

1. **上行失联停火（遵守 18s 应急维持）**：若 LOIC 绑定编码的地面信号源全毁且超出 18 秒通信星应急维持期（`SignalChannel.hasUplink == false`），LOIC 立即**停火并暂停回弹**，直至重放同编码信号源或在控制台重绑至存活编码；斩首敌方信号源可瞬间沉默其轨道炮编队。
2. **敌方地面干扰穹顶屏蔽**：若敌方地面坐标所在点对该 LOIC 信道的干扰强度 `jammerAt >= 22`（`LOIC_JAM_THRESHOLD`），该区域形成**干扰保护穹顶**——LOIC 的自动索敌、手动雷达标定与 Ctrl 手操瞄准均无法锁定穹顶内的地面建筑（但反制方法也清晰：用 **SEAD 教范**从穹顶边缘打掉外围或用窄带干扰器外的地面部队破盾）。
3. **高价值星被动 ECM 电子诱饵**：LOIC 属于高价值资产，当敌方反卫星拦截塔对其锁定达 90% 且冷却就绪时，自动触发被动诱饵清空锁定并致盲所有锁定塔 **3.5 秒**（自身冷却 **45 秒**），提升单星过顶生存率。

权威语义在**主机**：纯客机点击时通过 `sat-loic` 把**期望的新状态**发给主机，本地先乐观更新，
再被 `sat-loic-result` 回执覆盖（因此两台客机同时操作时以主机为准）。服务端校验与 `sat-launch` 同级
（坐标→控制台→队伍→enabled），并额外要求"该 unitId 确实是本队的离子炮卫星"，避免任意客户端
改别人卫星的武器状态。按钮状态每帧回读，所以主机上的改动也会反映到客机界面上。

## 5. 自动索敌、手动点名与接管手操

LOIC 保留了轨道资产的核心约束——**飞行轨迹始终由 LEO 轨道控制器锁定，玩家不能手改航线**，但在打击控制上提供三层手段：

1. **默认自动索敌**：飞到哪里打到哪里，结合「自动」「对星」开关决定是否开火与是否兼打低轨敌星；
2. **控制台雷达手动点名优先打击**：在卫星控制台里为某颗 LOIC 点击「标定」，再在左侧战术雷达上点击目标地面位置（14 格优先打击区）或低轨敌星。卫星飞抵射程前会保留弹药不乱打，飞抵后优先轰击该目标；目标摧毁或区域清空后自动恢复自由索敌，未完成的标定随 v5 存档持久化；
3. **Ctrl 接管手动瞄准开火**：按 Ctrl 接管 LOIC（或在控制台点「接管」）后，像原版单位一样用鼠标指向射程（80 格）内任意坐标并按住左键开火；光标靠近敌方低轨卫星时自动吸附并触发对星轨道离子束；超出 80 格的瞄准点会被自动截断到射程圈边缘，世界画面同步绘制射程圈、10 格落点溅射预览圈与剩余弹药指示。

**用悬停/钉选预览判断时机**：把鼠标放到离子炮卫星上（或按 `G` / 右键钉选）会显示它 **±50 秒**的轨迹以及 **80 格红色攻击范围圈**（见 [Satellite.md](Satellite.md) §5.1）。
**轨迹 + 攻击圈就是射程表**——轨迹压到哪些区域，就能预判它接下来 50 秒的打击窗口；完全不经过敌方基地，那就得等下一圈。

**它依然是隐身的**：挂了武器不改变"别人找它"——`targetable/hittable = false` 依旧生效，
原版与 mod 的任何炮塔都不会索敌它，子弹也会穿透。能打它的只有反卫星拦截塔，以及开启了「对星」开关的敌方 LOIC
（两者的索敌与伤害都绕过那两个旗标）。详见 [Satellite.md](Satellite.md) §3.1。

## 6. 平衡

| LOIC 一侧 | 量 |
|---|---|
| 生产 | 硅 8000 · 钍 3000 · 塑钢 2000 · 巨浪合金 2000（+ 冷冻液 2000） |
| 生产耗时 | **120 秒**（信号卫星的两倍） |
| 发射 | 轨道燃油（LEO 1000）+ 10000 缓冲电力 |
| 爆发 | 5 发连射 = **5 秒内 10000 伤害** |
| 持续输出 | 1 发 / 30 秒 ≈ **67 伤害/秒** |
| 生存性 | **400 血，被反卫星拦截塔两发击落**，且 LEO 的锁定难度是 ×1.0（最好打） |

**数值沿革**：最早是"3000 伤害 / 60 秒"（≈50 伤害/秒），改成长弹夹后为 ≈333 伤害/秒，
现按需求把单发伤害下调至 2000，持续输出回到 **≈67 伤害/秒**——比最早的版本略高，但不再是爆发秒杀。
若实战中仍偏强或偏弱，最容易调的三个旋钮是：

1. `ION_DAMAGE`（单发伤害，最直接）；
2. `ION_RECHARGE_TICKS`（弹药恢复速度，决定持续输出上限）；
3. `ION_MAGAZINE`（爆发窗口长度）。

它是**最容易被反制**的那一档轨道，且只能沿 LEO 扫描线活动，所以攻防循环仍然是闭合的：

```
LOIC 威胁地面  →  地面建定位器 + 拦截塔  →  拦截塔威胁卫星（LOIC 与对方的信号卫星）
```

## 7. 常量速查

| 常量 | 值 |
|---|---|
| `SatelliteUnits.ION_DAMAGE` | 2000（中心值） |
| `SatelliteUnits.ION_RADIUS_TILES` | 10（溅射半径，格） |
| `SatelliteUnits.ION_COOLDOWN_TICKS` | 60（= 1 秒） |
| `SatelliteUnits.ION_MAGAZINE` | 5（弹夹） |
| `SatelliteUnits.ION_RECHARGE_TICKS` | 1800（= 30 秒 / 发） |
| `SatelliteUnits.ION_RANGE_TILES` | 80（索敌射程，与反卫星拦截塔一致） |
| `LoicWeapon.LOIC_JAM_THRESHOLD` | 22（敌方地面干扰穹顶屏蔽阈值） |
| `LoicWeapon.PRIO_NORMAL / PRIO_SEAD / PRIO_ANTI_SAT` | 0 / 1 / 2（3 档打击教范） |
| 机型 | `SatelliteUnits.ionLeo`（内容名 `silicon-satellite-loic`，LEO 专用） |
| 状态类 | `silicon.util.LoicWeapon.State`（ammo / autoFire / attackSats / priority / uplinkLost / manualTargetX,Y / manualTargetUnitId） |

## 8. 验证手段

改完这个武器之后，除了 `gradlew clean jar` 与 `tests/` 三套件，还可以跑一个**运行时探针**：
`tools/LoicProbe.java`。它不启动 UI，直接在真实类路径下反射检查注册结果与引擎契约。

```
javac -encoding UTF-8 -cp "Mindustry.jar;%APPDATA%\Mindustry\mods\Silicon.jar" -d . tools\LoicProbe.java
java -Dfile.encoding=UTF-8 -cp ".;Mindustry.jar;%APPDATA%\Mindustry\mods\Silicon.jar" LoicProbe
```

它断言的内容：

- `SatelliteUnits` 可加载、六个机型字段（含 `targetSatellite`）存在、七个常量**值与规格一致**，`isSatellite`/`orbitOf` 支持 null 安全；
- `LoicWeapon` 是 `Weapon` 子类，`State` 三字段默认值正确（ammo=5 / autoFire=true / attackSats=true），
  `state()` 对同一 id 返回同一实例、对不同 id 隔离；
- `SatelliteTrajectory.PREVIEW_SECONDS == 50`；
- 第二阶段配套常量与入口（`SatelliteLocator.DETECT_RANGE_TILES == 80`、`AsatInterceptor.ORBIT_LOCK_FACTOR == {1, 1.5, 2.5, 1}`、`SatelliteIntel.STALE_TICKS == 180` 与 `clearPublisher`）；
- 引擎契约：`UnitType.weapons` 是 `Seq`、`Unit.mounts` 是 `WeaponMount[]`、
  `Weapon.findTarget` / `Weapon.shoot` 均为 `protected`（可覆写）、`Unit.canShoot` / `Unit.update` 来自 `Unitc`。

探针证明的是"内容注册正确、常量正确、覆写点成立"；**开火、弹药消耗、两个开关的实际拦截效果
仍然只能在游戏里跑一局确认**（探针不会启动世界）。
