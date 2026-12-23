# 方块搜索（Block Search）实现文档

> 适用版本：Mindustry **v160.5+**
> 实现文件：`src/silicon/ui/BlockSearch.java` + 纯逻辑模块 `src/silicon/ui/BlockSearchLogic.java`

## 1. 概述

在原版**方块选单**（HUD 右下角的 `PlacementFragment`）顶部注入一个搜索栏，支持：

- 跨**全部分类**搜索所有**合法方块**（与原版菜单判定规则一致），按**匹配相关度**分层排序
- 内部名（含连字符分段前缀）/ 显示名 / **空格多关键词（AND）** / **多音字中文拼音搜索**（首字母、音节边界前缀、无噪音模糊链）
- **键盘快捷流**：默认 `/` 聚焦搜索框（可在按键设置重绑定）、`Enter` 选中首个结果、`Esc` 清空并退出焦点（不误触暂停菜单）
- **历史记录**下拉（最多 8 条，持久化，支持单条删除与一键清空）
- 不破坏原版交互：点击右侧分类按钮或使用热键切分类时自动退出搜索，数字键选块、鼠标中键取色、悬停信息等均保持原样

## 2. 整体集成方式

游戏不提供任何"向方块选单添加控件"的扩展点，因此采用**反射 + UI 树重组 + 自愈监听**的方案：

1. 通过公开入口 `Vars.ui.hudfrag.blockfrag` 拿到 `PlacementFragment` 实例；
2. 用**反射**访问其私有字段（`blockCatTable`、`blockTable` 等）；
3. 把搜索栏插入原版表格的最上方（重排 `blockCatTable` 的子表格）；
4. 由于原版会在世界加载 / 科技解锁时**整体重建**选单 UI，注册事件监听 + 每帧自愈检查，保证搜索栏始终存在。

## 3. 实现逻辑详解

### 3.1 初始化 `BlockSearch.init()`

在模组 `init()` 中调用，做三件事：

```java
// ① 缓存反射 Field（避免每帧查找）
blockCatTableF   = PlacementFragment.class.getDeclaredField("blockCatTable"); // 方块格+分类按钮所在表格
blockTableF      = PlacementFragment.class.getDeclaredField("blockTable");    // 方块格子表格（搜索结果渲染处）
blockPaneF       = PlacementFragment.class.getDeclaredField("blockPane");     // 格子滚动面板
togglerF         = PlacementFragment.class.getDeclaredField("toggler");       // 铺满屏幕的容器（用于全局点击监听）
selectedBlocksF  = PlacementFragment.class.getDeclaredField("selectedBlocks");// 每个分类记住的选中方块
menuHoverBlockF  = PlacementFragment.class.getDeclaredField("menuHoverBlock");// 菜单内悬停的方块

// ② 原版重建选单的时机：世界加载、解锁新方块 → 重建后重新注入（双重 post 保证顺序）
Events.on(EventType.WorldLoadEvent.class, e -> Core.app.post(() -> Core.app.post(BlockSearch::inject)));
Events.on(EventType.UnlockEvent.class, e -> {
    if(e.content instanceof Block) Core.app.post(() -> Core.app.post(BlockSearch::inject));
});

// ③ 每帧自愈 + 被原版覆盖后的过滤网格恢复
Events.run(Trigger.update, BlockSearch::update);
```

### 3.2 自愈机制（关键）`update()`

原版 `PlacementFragment.rebuild()` 会 `remove()` 整个 `toggler` 并全新 `build()`。此时旧搜索栏虽然还挂在旧 `blockCatTable` 上（`parent != null`），但已**脱离舞台**。单纯判断 `parent == null` 会误以为"搜索栏还在"，导致搜索栏永久消失（早期 bug）。

正确判断：**`searchRow.getScene() == null`**（arc 的 `Element.getScene()` 返回所在舞台，脱离舞台即为 null）：

```java
static void update(){
    PlacementFragment frag = fragment();
    if(frag == null) return;

    // 孤儿检测：原版重建后旧搜索栏脱离舞台 → 向新 UI 重新注入
    if(searchRow == null || searchRow.getScene() == null){
        inject();
        return;
    }

    // 若正在搜索，而原版重建把过滤网格覆盖了（如热键触发了 rebuildCategory），重新应用过滤
    if(searching && field != null && !field.getText().trim().isEmpty()){
        Table blockTable = getField(blockTableF, frag);
        if(blockTable != null && blockTable.find(resultName) == null){
            applyFilter(field.getText());
        }
    }
}
```

### 3.3 UI 注入 `inject()`

原版 `blockCatTable` 布局为一行两列：`[blocksSelect（方块网格区） | categories（分类按钮列）]`。

注入时先把这 2 个子表格取出，清空 `blockCatTable`，再按新顺序放回：

```java
Table blocksSelect = (Table)blockCatTable.getChildren().get(0);
Table categories   = (Table)blockCatTable.getChildren().get(1);
blockCatTable.clearChildren();
blockCatTable.add(searchRow).colspan(2).growX().row();  // 搜索栏独占首行，跨两列
blockCatTable.add(blocksSelect).fillY().bottom().touchable(Touchable.enabled);
blockCatTable.add(categories).fillY().bottom().touchable(Touchable.enabled);
```

搜索栏结构（两行）：

```
[🔍] [输入框(growX)] [✕清除] [▾历史]      ← 第一行
[历史记录下拉列表（Tex.pane2 面板）]        ← 第二行，默认空表（0 高度 = 视觉空白）
```

要点：
- 历史列表是**空表格时高度为 0**，无需 `visible()` 切换（arc Table 布局不因不可见而收缩，空表格才真正不占空间）；
- 在 `toggler`（铺满屏幕的表格）上挂一个 `ClickListener`：点击搜索栏以外的任何地方 → 关闭历史列表 + 释放输入框键盘焦点，保证原版数字键选块热键不受影响；
- `toggler` 每次重建都是新对象，用 `lastToggler` 去重，避免重复挂监听。

### 3.4 搜索流程

```
输入变化 onChanged(text)
├── 空文本  → restore()（恢复原版分类网格）
└── 非空    → closeHistory()（收起历史列表）
           → applyFilter(text)（渲染搜索结果）
```

`applyFilter()` 核心：

1. **查询归一化与多词拆分**：由 `BlockSearchLogic.normalizeQuery` / `splitTokens` 去首尾空白、压连续空白、转小写并按空格拆分为多关键词（AND 语义，如 `卫星 发射`、`wx 中枢`）；
2. **语言切换检测与负缓存**：检测当前语言/bundle 变化自动失效 `pinyinCache`；无中文方块缓存共享 `PinyinEntry.EMPTY`，避免重复扫描；
3. **候选收集与相关度打分**：遍历 `Vars.content.blocks()`（沿用原版 `unlocked()` 规则），调用 `BlockSearchLogic.scoreBlock()` 按档打分：
   - 展示名精确 > 内部名精确 > 展示名前缀 > 内部名前缀 / 连字符分段前缀 > 展示名包含 > 内部名包含 > 拼音首字母精确/前缀 > 全拼精确/音节边界前缀 > 首字母包含 > 音节边界子串 > 全拼包含（≥2 字母） > 音节前缀跳字链 / 首字母子序列；
   - 严格禁止全拼跨音节散乱子序列（例如 `si` 不会再误命中 `沙石` `sha shi`）；
   - 同分档下再按「分类顺序 → 可放置优先 → 本地化名称」稳定排序；
4. **渲染与防死循环**：清空原版 `blockTable`，按 4 列铺搜索结果按钮（46px、`Styles.selecti`）；无结果时的提示标签同样打上 `resultName` 标记，防止 `update()` 每帧重复重建；
5. **键盘快捷流**：
   - `Silicon.keyBlockSearch`（默认 `/`）通过 `Core.app.post` 聚焦输入框并全选文本，避免触发字符被输入；
   - 输入框通过 capture `InputListener` 拦截 `Enter`（选中首项并失焦）与 `Esc`（清空并退出焦点），延后到下一帧释放焦点以防止同帧误触聊天框或暂停菜单。

### 3.5 多音字与拼音异步预加载

- 资源文件 `/pinyin.txt`（约 44,435 行）在 `init()` 中由守护线程 `silicon-pinyin-loader` 异步预加载，消除首次按键时的 UI 线程卡顿；加载完成后若已处于搜索中会自动刷新结果；
- `BlockSearchLogic.POLYPHONES` 为高频多音字（如 重/长/传/弹/调/行/率/校/削/给/系/塞/降/壳/脉/模/数/参/差 等）补充多读音，支持 `chonggou` / `cg` 命中「重构工厂」等场景。

### 3.6 历史记录（重复搜索）

- **持久化**：`Core.settings.getJson / putJson`，键 `blocksearch-history`，`Seq<String>`，最多 **8 条**、去重、新条目置顶；
- **记录时机**：在搜索结果上点击（或按 `Enter`）选中方块时记录当前查询词；
- **展示与管理**：点击 `▾` 展开下拉列表，每条记录支持点击直接搜索或点右侧 `×` 单条删除，底部提供「清空历史」按钮；
- **点击外部与切分类**：`toggler` 使用舞台坐标 `event.stageX / stageY` 做命中检测；点击右侧 `categories` 分类按钮或快捷键切分类时自动退出搜索模式，不再与原版分类切换冲突。

### 3.7 选中与恢复

```java
static void select(PlacementFragment frag, Block block){
    control.input.block = control.input.block == block ? null : block; // 与点击原版格子行为一致
    selectedBlocks.put(block.category, control.input.block);           // 记住该分类的选中
    frag.currentCategory = block.category;                             // 切到该方块所属分类
    addHistory(当前查询词);
    clearSearch();  // 清空输入 + 释放焦点 + restore()
}

static void restore(){
    if(!searching) return;
    searching = false;
    Core.app.post(() -> ui.hudfrag.blockfrag.rebuild()); // 下一帧调用原版公开方法 rebuild()
}
```

`rebuild()` 是 `PlacementFragment` 的**公开**方法，直接调用即可恢复原版分类网格（当前分类 + 高亮选中方块），随后自愈机制（3.2）自动把搜索栏重新注入到新 UI 上。

### 3.8 与键盘热键的共存

- 输入框持有键盘焦点时，原版 `gridUpdate()` 会因 `Core.scene.hasKeyboard()` 直接返回——数字键进入输入框而不是触发选块，符合预期；
- 点击搜索栏以外区域时，`toggler` 上的监听器**释放键盘焦点**，原版热键立即恢复可用；
- 搜索结果按钮与原版格子按钮共用 `ButtonGroup`，选中高亮逻辑一致。

## 4. 版本适配踩坑记录（v159.7）

| 问题 | 结论 |
|---|---|
| 方块选单不是旧版 `BlockSelectDialog` | v159.7 是 HUD 内的 `PlacementFragment`（`ui.hudfrag.blockfrag`） |
| `Category` 不在 `mindustry.world.meta` | 在 `mindustry.type` |
| `TextureRegionDrawable` 不在 `arc.graphics.g2d` | 在 `arc.scene.style` |
| `Element.name` 不是方法 | 是**公开字段**（`table.name = "..."`；方法 `name(String)` 只存在于 `Cell` 上） |
| `ClickListener.touchDown` 签名 | 5 参数：`(InputEvent, float, float, int pointer, KeyCode)`，返回 `boolean` |
| `PlacementFragment.unlocked()` 是包私有 | 在模组内复刻其判定逻辑 |
| arc 无 `StringMap` | 用 `String[0x10000]` 按下标索引拼音 |
| arc `Table` 无 `insert()` / 无 `wrap()` | 用 `clearChildren()` + 重新 `add()` 重排；历史列表用下拉面板而非横向 chips |
| 判断 UI 是否还在舞台 | `Element.getScene()`（不是 libGDX 的 `getStage()`） |
| `TextField.setText()` 不触发 change 监听 | 历史条目点击需显式调用 `applyFilter()` |
| **模组资源必须在 jar 根目录** | `Mods.buildFiles()` 用 `mod.root.child("bundles")` 读取，`assets/` 前缀无效；`icon.png` 也必须在根目录（否则 `iconTexture == null` 启动崩溃） |
| `build.gradle` 中 `from("assets/")` 已包含 icon.png | 不要再在 `from(projectDir)` 里重复 `include "icon.png"`（CI 会报 duplicate entry） |

## 5. 打包与构建

### 5.1 jar 结构（游戏要求的正确结构）

```
Silicon.jar / BlockSearch.jar
├── mod.hjson          （模组元数据）
├── icon.png           （模组图标，根目录！）
├── pinyin.txt         （拼音表，根目录资源，getResourceAsStream("/pinyin.txt") 读取）
├── bundles/           （语言包，根目录！）
├── sprites/           （方块贴图，根目录！）
└── silicon/…          （编译后的类）
```

### 5.2 构建方式

- **一键脚本**：`C:\dsh\build-mods.ps1` —— javac（Java 17 目标）编译 + 按上述结构打包，输出到 `C:\dsh\new\`；
- **gradle**：`gradlew jar` —— `build.gradle` 中 `from("assets/"){ include "**" }` 会自动把 assets 内容平铺到 jar 根目录（Gradle `from(目录)` 不带目录前缀）。

## 6. 已知限制

1. **反射耦合**：字段名与 Mindustry v159.7/v160.5 绑定，大版本更新若重命名字段，`init()` 会捕获异常并整体禁用搜索（不会崩溃）；
2. **多音字覆盖范围**：高频工程/游戏多音字已由 `BlockSearchLogic.POLYPHONES` 补充多读音，极少数生僻多音字仍取词表首读音；
3. 拼音表体积约 455KB，随 jar 分发（已改为后台守护线程异步预加载）。

## 7. 相关文件清单

| 文件 | 说明 |
|---|---|
| `src/silicon/ui/BlockSearch.java` | UI 注入、快捷键、异步拼音加载与历史交互 |
| `src/silicon/ui/BlockSearchLogic.java` | 纯逻辑模块（分词、多音字拼音、相关度评分、历史管理，零运行时依赖） |
| `tests/BlockSearchLogicTest.java` | 纯逻辑无头单元测试 |
| `pinyin.txt` | 汉字→拼音表（构建时随 jar 打包） |
| `assets/bundles/bundle.properties` | 英文文案（含按键与历史删除/清空键） |
| `assets/bundles/bundle_zh_CN.properties` | 中文文案 |
| `build.gradle` | jar 打包规则（含 pinyin.txt，不含重复 icon.png） |
