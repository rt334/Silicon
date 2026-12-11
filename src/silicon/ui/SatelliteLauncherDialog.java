package silicon.ui;

import arc.Core;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.scene.Element;
import arc.scene.ui.ButtonGroup;
import arc.scene.ui.Image;
import arc.scene.ui.Label;
import arc.scene.ui.ScrollPane;
import arc.scene.ui.TextButton;
import arc.scene.ui.layout.Scl;
import arc.scene.ui.layout.Table;
import arc.struct.IntSeq;
import arc.struct.Seq;
import arc.util.Time;
import mindustry.Vars;
import mindustry.content.Liquids;
import mindustry.game.Team;
import mindustry.gen.Icon;
import mindustry.gen.Tex;
import mindustry.graphics.Pal;
import mindustry.type.ItemStack;
import mindustry.type.UnitType;
import mindustry.ui.Bar;
import mindustry.ui.Styles;
import mindustry.ui.dialogs.BaseDialog;
import silicon.content.SatelliteUnits;
import silicon.util.SatelliteManager;
import silicon.world.blocks.satellite.SatelliteConsole;
import silicon.world.blocks.satellite.SatelliteLauncher;
import silicon.world.blocks.signal.SignalChannel;
import silicon.world.blocks.signal.SignalSource;

import java.util.Locale;

/**
 * 卫星发射中枢终端界面（{@link SatelliteLauncher} 专用）。
 * <p>
 * 视觉与信息架构与 {@link SatelliteConsoleDialog} 保持一致（轨道任务控制暗青风格）：
 * <ul>
 *   <li>顶部遥测状态栏：在线指示灯、坐标、配对控制台链路胶囊与当前总装状态摘要；</li>
 *   <li>左栏（总装舱与发射储备）：总装视口（载荷预览与装配进度环）、制造进度条、
 *       石油储备条 + 四轨道燃油就绪矩阵、10000 缓冲电力条与 4 项自检胶囊；</li>
 *   <li>右栏（载荷规划与控制台联动）：载荷类型选择器（信号卫星 / LOIC，清晰区分“下颗”与“本颗已锁定”）、
 *       动态材料需求明细（物品 + 冷冻液实时库存与差额）、配对控制台联动卡（定位 / 一键打开控制台）。</li>
 * </ul>
 */
public class SatelliteLauncherDialog extends BaseDialog {
    private final SatelliteLauncher.SatelliteLauncherBuild launcher;
    private final Team team;

    private SatelliteConsole.SatelliteConsoleBuild boundConsole;
    private int refreshTick = 0;

    private Table materialRowsTable;
    private int lastMaterialType = -1;

    private final Seq<TextButton> typeButtons = new Seq<>();
    private final IntSeq typeButtonIds = new IntSeq();

    public SatelliteLauncherDialog(SatelliteLauncher.SatelliteLauncherBuild launcher) {
        super("");
        SatelliteUiTheme.ensureSkins();
        this.launcher = launcher;
        this.team = launcher.team;
        this.boundConsole = launcher.findBoundConsole();

        setFillParent(false);
        setMovable(true);
        closeOnBack();

        // 隐藏 BaseDialog 默认粗标题栏，复用与控制台一致的紧凑任务控制顶栏
        titleTable.clear();
        titleTable.setBackground(SatelliteUiTheme.bgHeader());
        buildTopTelemetryBar(titleTable);

        buildBody();

        buttons.clear();
        buttons.setBackground(SatelliteUiTheme.bgHeader());
        buildFooterBar(buttons);

        // 周期刷新配对控制台与材料行（若方块在打开期间被拆毁，自动关闭）
        update(() -> {
            if (launcher.dead() || !launcher.isValid() || Vars.state == null || Vars.state.isMenu()) {
                hide();
                return;
            }
            if (launcher.selectedType != lastMaterialType && materialRowsTable != null) {
                rebuildMaterialRows();
            }
            if (++refreshTick >= 15) {
                refreshTick = 0;
                boundConsole = launcher.findBoundConsole();
            }
        });
    }

    // =========================================================================
    // 顶栏与底栏
    // =========================================================================

    private void buildTopTelemetryBar(Table bar) {
        bar.margin(8f, 12f, 8f, 12f);
        bar.table(left -> {
            left.left();
            left.label(() -> launcher.enabled ? "[#66e38f]●[]" : "[#ff5a4a]●[]").padRight(6f);
            left.add(Core.bundle.get("block.silicon-satellite-launcher.ui.header"))
                    .color(SatelliteUiTheme.COL_CYAN).padRight(10f);
            left.label(() -> String.format(Locale.ROOT, "[#7c8ea3](%d, %d)[]",
                    launcher.tileX(), launcher.tileY())).padRight(10f);
            left.label(() -> formatConsoleTopCapsule());
        }).left().growX();

        bar.table(right -> {
            right.right();
            right.label(() -> formatTopStateBadge()).padRight(6f);
        }).right();

        bar.row();
        bar.image(Tex.whiteui, SatelliteUiTheme.COL_CYAN.cpy().a(0.45f))
                .colspan(2).growX().height(2f).padTop(6f);
    }

    private void buildFooterBar(Table bar) {
        bar.margin(6f, 12f, 8f, 12f);
        bar.table(left -> {
            left.left();
            left.label(() -> Core.bundle.get("block.silicon-satellite-launcher.ui.footer.hint"))
                    .color(SatelliteUiTheme.COL_DIM);
        }).left().growX();

        bar.button(Core.bundle.get("block.silicon-satellite-console.close"), Icon.cancel, Styles.defaultt, this::hide)
                .size(120f, 38f);
    }

    // =========================================================================
    // 主体双栏布局
    // =========================================================================

    private void buildBody() {
        float scl = Math.max(0.5f, Scl.scl(1f));
        float availW = Core.graphics.getWidth() / scl;
        float availH = Core.graphics.getHeight() / scl;

        // 终端界面按"整屏可读"设计：宽度上限放开到 1600，高度取屏幕高减去顶栏/底栏/边距的
        // 固定开销（实测约 150），这样常见窗口下一屏就能看完左栏自动检修与右栏三个区块，
        // 不需要滚动。上限只防止超宽屏上对话框拉得过宽。
        float totalW = Mathf.clamp(availW * 0.90f, 540f, 1600f);
        float bodyH = Mathf.clamp(availH - 150f, 430f, 1400f);
        boolean wide = totalW >= 620f;

        cont.clear();
        cont.setBackground(SatelliteUiTheme.bgDeck());
        cont.margin(8f);

        if (wide) {
            float leftW = Mathf.clamp(totalW * 0.43f, 300f, 460f);
            float rightW = totalW - leftW - 10f;

            cont.table(body -> {
                body.table(left -> buildLeftColumn(left, leftW, bodyH))
                        .width(leftW).height(bodyH).top().padRight(8f);
                body.table(right -> buildRightColumn(right, rightW, bodyH))
                        .width(rightW).height(bodyH).top();
            }).width(totalW).height(bodyH);
        } else {
            float colW = totalW - 16f;
            cont.pane(Styles.noBarPane, stack -> {
                stack.top();
                stack.table(left -> buildLeftColumn(left, colW, 430f))
                        .width(colW).top().padBottom(8f).row();
                stack.table(right -> buildRightColumn(right, colW, Math.max(380f, bodyH * 0.58f)))
                        .width(colW).top();
            }).width(totalW).height(bodyH);
        }
    }

    // =========================================================================
    // 左栏：总装舱视口 + 制造进度 + 发射储备（石油/缓冲电）与 4 项自检
    // =========================================================================

    private void buildLeftColumn(Table col, float width, float height) {
        col.top();
        col.setBackground(SatelliteUiTheme.bgCard());
        col.margin(6f);
        // 左栏同样包一层 pane：正常窗口下内容高度远小于可见高度（不出现滚动条），
        // 只有在极小窗口里才会退化成可滚动，避免内容被直接裁掉
        col.pane(Styles.noBarPane, root -> {
        root.top();
        root.defaults().growX().padBottom(4f);

        // —— 区块 1：总装舱实时遥测 ——
        root.table(SatelliteUiTheme.bgCardAlt(), bay -> {
            bay.margin(6f);
            bay.top().left();

            bay.table(hdr -> {
                hdr.left();
                hdr.add(Core.bundle.get("block.silicon-satellite-launcher.ui.bay.title"))
                        .color(SatelliteUiTheme.COL_CYAN).left().growX();
                hdr.label(() -> {
                    if (launcher.produced || launcher.progress > 0f) {
                        return "[#ffb35c]" + Core.bundle.format("block.silicon-satellite-console.type.locked",
                                typeShortName(launcher.lockedType)) + "[]";
                    }
                    return "[#7c8ea3]" + Core.bundle.format("block.silicon-satellite-launcher.ui.bay.next",
                            typeShortName(launcher.selectedType)) + "[]";
                }).right();
            }).growX().padBottom(4f).row();

            // 总装视口（正方形居中或宽条自适应）
            float bayH = Mathf.clamp(height * 0.28f, 120f, 180f);
            bay.table(frame -> {
                frame.setBackground(SatelliteUiTheme.bgRadar());
                frame.add(new AssemblyBayView()).grow();
            }).height(bayH).growX().padBottom(6f).row();

            // 制造进度条
            bay.add(new Bar(
                    () -> formatProductionBar(),
                    () -> {
                        if (!launcher.enabled) return SatelliteUiTheme.COL_CRIMSON;
                        if (launcher.produced) return SatelliteUiTheme.COL_OK;
                        if (launcher.progress > 0f) {
                            return hasGridPower() ? SatelliteUiTheme.COL_CYAN : SatelliteUiTheme.COL_AMBER;
                        }
                        return launcher.hasProductionMaterials() && hasGridPower()
                                ? SatelliteUiTheme.COL_CYAN : SatelliteUiTheme.COL_DIM;
                    },
                    () -> {
                        if (launcher.produced) return 1f;
                        float total = SatelliteLauncher.produceTime(activeType());
                        return Mathf.clamp(launcher.progress / Math.max(total, 1f));
                    })).height(20f).growX().padBottom(4f).row();

            Label powerLine = bay.label(() -> formatPowerLine()).left().wrap().growX().get();
            powerLine.setFontScale(0.86f);
        }).row();

        // —— 区块 2：发射储备与四轨道油量矩阵 ——
        root.table(SatelliteUiTheme.bgCardAlt(), res -> {
            res.margin(6f);
            res.top().left();

            res.table(hdr -> {
                hdr.left();
                hdr.add(Core.bundle.get("block.silicon-satellite-launcher.ui.reserves.title"))
                        .color(SatelliteUiTheme.COL_CYAN).left().growX();
                hdr.label(() -> {
                    int targetOrbit = targetOrbitOrLeo();
                    String tag = boundConsole != null
                            ? SatelliteConsole.orbitKeyShort(targetOrbit) + " · " + SatelliteConsole.fuelFor(targetOrbit)
                            : Core.bundle.get("block.silicon-satellite-launcher.ui.reserves.max8k");
                    return "[#7c8ea3]" + tag + "[]";
                }).right();
            }).growX().padBottom(3f).row();

            // 石油储备条（总储量 0~8000，着色按配对轨道或 LEO 达标判断）
            res.add(new Bar(
                    () -> Core.bundle.format("block.silicon-satellite-launcher.fuel",
                            (int) launcher.liquids.get(Liquids.oil), SatelliteLauncher.OIL_CAPACITY),
                    () -> hasTargetOrbitFuel() ? SatelliteUiTheme.COL_AMBER : SatelliteUiTheme.COL_CRIMSON,
                    () -> Mathf.clamp(launcher.liquids.get(Liquids.oil) / SatelliteLauncher.OIL_CAPACITY)))
                    .height(18f).growX().padBottom(3f).row();

            // 四轨道油量门槛一行矩阵
            Label orbitFuelLbl = res.label(() -> formatOrbitFuelMatrix())
                    .left().wrap().growX().padBottom(3f).get();
            orbitFuelLbl.setFontScale(0.84f);
            res.row();

            // 发射缓冲电力条（0~10000）
            res.add(new Bar(
                    () -> Core.bundle.format("block.silicon-satellite-console.ui.hub.power",
                            (int) launcher.battery, (int) SatelliteLauncher.LAUNCH_POWER),
                    () -> launcher.battery >= SatelliteLauncher.LAUNCH_POWER
                            ? Pal.power : SatelliteUiTheme.COL_CRIMSON,
                    () -> Mathf.clamp(launcher.battery / SatelliteLauncher.LAUNCH_POWER)))
                    .height(18f).growX().padBottom(3f).row();

            // 四项就绪胶囊
            Label checkLbl = res.label(() -> formatReadinessChecklist())
                    .left().wrap().growX().get();
            checkLbl.setFontScale(0.88f);
        }).growY().top();
        }).grow().top();
    }

    // =========================================================================
    // 右栏：载荷选择 + 生产材料明细 + 配对控制台联动
    // =========================================================================

    private void buildRightColumn(Table col, float width, float height) {
        col.top();
        col.setBackground(SatelliteUiTheme.bgCard());
        col.margin(6f);

        col.pane(Styles.noBarPane, root -> {
            root.top().left();
            root.defaults().growX().padBottom(4f);

            // —— 区块 1：载荷类型选择 ——
            root.table(SatelliteUiTheme.bgCardAlt(), typeBox -> {
                typeBox.margin(6f);
                typeBox.top().left();

                typeBox.table(hdr -> {
                    hdr.left();
                    hdr.add(Core.bundle.get("block.silicon-satellite-launcher.type"))
                            .color(SatelliteUiTheme.COL_CYAN).left().growX();
                    hdr.label(() -> {
                        if (launcher.produced || launcher.progress > 0f) {
                            return "[#7c8ea3]" + Core.bundle.get("block.silicon-satellite-launcher.ui.type.nextHint") + "[]";
                        }
                        return "";
                    }).right();
                }).growX().padBottom(4f).row();

                typeButtons.clear();
                typeButtonIds.clear();
                ButtonGroup<TextButton> group = new ButtonGroup<>();
                group.setMinCheckCount(1);

                typeBox.table(cards -> {
                    cards.defaults().growX().pad(2f);
                    for (int t : SatelliteLauncher.TYPES) {
                        final int type = t;
                        TextButton btn = buildPayloadCardButton(type);
                        btn.setChecked(launcher.selectedType == type);
                        btn.clicked(() -> {
                            launcher.selectedType = type;
                            launcher.configure(type);
                            rebuildMaterialRows();
                        });
                        group.add(btn);
                        typeButtons.add(btn);
                        typeButtonIds.add(type);
                        cards.add(btn).minHeight(60f);
                    }
                    cards.update(() -> {
                        for (int i = 0; i < typeButtons.size; i++) {
                            TextButton b = typeButtons.get(i);
                            boolean want = launcher.selectedType == typeButtonIds.get(i);
                            if (b.isChecked() != want) b.setChecked(want);
                        }
                    });
                }).growX();
            }).row();

            // —— 区块 2：生产材料需求与库存 ——
            root.table(SatelliteUiTheme.bgCardAlt(), matBox -> {
                matBox.margin(6f);
                matBox.top().left();

                matBox.table(hdr -> {
                    hdr.left();
                    hdr.add(Core.bundle.get("block.silicon-satellite-launcher.ui.materials.title"))
                            .color(SatelliteUiTheme.COL_CYAN).left().padRight(8f);
                    hdr.label(() -> "[#7c8ea3]" + Core.bundle.format("block.silicon-satellite-launcher.ui.materials.preview",
                            typeShortName(launcher.selectedType),
                            (int) (SatelliteLauncher.produceTime(launcher.selectedType) / 60f)) + "[]")
                            .left().growX();
                    hdr.label(() -> formatMaterialReadySummary()).right();
                }).growX().padBottom(4f).row();

                materialRowsTable = new Table();
                matBox.add(materialRowsTable).growX();
                rebuildMaterialRows();
            }).row();

            // —— 区块 3：配对卫星控制台联动 ——
            root.table(SatelliteUiTheme.bgCardAlt(), linkBox -> {
                linkBox.margin(6f);
                linkBox.top().left();

                linkBox.table(hdr -> {
                    hdr.left();
                    hdr.add(Core.bundle.get("block.silicon-satellite-launcher.ui.console.title"))
                            .color(SatelliteUiTheme.COL_CYAN).left().growX();

                    TextButton focusBtn = new TextButton(
                            Core.bundle.get("block.silicon-satellite-launcher.ui.console.focus"), Styles.cleart);
                    focusBtn.getLabel().setFontScale(0.84f);
                    focusBtn.clicked(() -> {
                        if (boundConsole != null) SatelliteUiTheme.panToWorld(boundConsole.x, boundConsole.y);
                    });
                    focusBtn.update(() -> focusBtn.setDisabled(boundConsole == null));
                    hdr.add(focusBtn).size(92f, 28f).padRight(4f);

                    TextButton openBtn = new TextButton(
                            Core.bundle.get("block.silicon-satellite-launcher.ui.console.open"), Styles.defaultt);
                    openBtn.getLabel().setFontScale(0.84f);
                    openBtn.clicked(() -> {
                        if (boundConsole != null && boundConsole.isValid()) {
                            SatelliteConsole.SatelliteConsoleBuild target = boundConsole;
                            hide();
                            target.openDialog();
                        }
                    });
                    openBtn.update(() -> openBtn.setDisabled(boundConsole == null || !boundConsole.isValid()));
                    hdr.add(openBtn).size(104f, 28f);
                }).growX().padBottom(3f).row();

                Label consoleDetail = linkBox.label(() -> formatConsoleDetails())
                        .left().wrap().growX().get();
                consoleDetail.setFontScale(0.88f);
            }).row();
        }).grow();
    }

    private TextButton buildPayloadCardButton(int type) {
        TextButton btn = new TextButton("", Styles.flatTogglet);
        btn.clearChildren();
        btn.margin(8f);
        btn.left();

        UnitType unitType = SatelliteUnits.typeFor(type, SatelliteConsole.ORBIT_LEO);
        if (unitType != null && unitType.uiIcon != null && unitType.uiIcon.found()) {
            btn.add(new Image(unitType.uiIcon)).size(34f).padRight(8f);
        }

        btn.table(info -> {
            info.left().top();
            String title = typeShortName(type);
            int sec = (int) (SatelliteLauncher.produceTime(type) / 60f);
            String orbits = type == SatelliteLauncher.TYPE_ION ? "LEO" : "LEO/MEO/GEO";
            String accent = type == SatelliteLauncher.TYPE_ION ? "[#ffb35c]" : "[#6fd8ff]";
            info.add(accent + title + "[]  [#7c8ea3]" + sec + "s · " + orbits + "[]")
                    .left().wrap().growX().row();
            String descKey = type == SatelliteLauncher.TYPE_ION
                    ? "block.silicon-satellite-launcher.ui.type.ionDesc"
                    : "block.silicon-satellite-launcher.ui.type.signalDesc";
            Label desc = info.add(Core.bundle.get(descKey)).color(Color.lightGray).left().wrap().growX().padTop(2f).get();
            desc.setFontScale(0.82f);
        }).growX().left();

        return btn;
    }

    private void rebuildMaterialRows() {
        if (materialRowsTable == null) return;
        materialRowsTable.clearChildren();
        materialRowsTable.top().left();
        lastMaterialType = launcher.selectedType;

        for (ItemStack stack : SatelliteLauncher.productionItems(lastMaterialType)) {
            final ItemStack st = stack;
            addMaterialRow(
                    st.item.uiIcon,
                    st.item.localizedName,
                    () -> launcher.items.get(st.item),
                    st.amount);
        }

        int cryoNeed = SatelliteLauncher.productionCryofluid(lastMaterialType);
        if (cryoNeed > 0) {
            addMaterialRow(
                    Liquids.cryofluid.uiIcon,
                    Liquids.cryofluid.localizedName,
                    () -> (int) launcher.liquids.get(Liquids.cryofluid),
                    cryoNeed);
        }
    }

    private void addMaterialRow(TextureRegion icon, String name, arc.func.Intp currentProv, int required) {
        materialRowsTable.table(row -> {
            row.left();
            if (icon != null && icon.found()) {
                row.add(new Image(icon)).size(24f).padRight(6f);
            }
            row.add(name).color(Color.lightGray).width(96f).left().padRight(6f);

            row.add(new Bar(
                    () -> SatelliteUiTheme.formatCompact(currentProv.get())
                            + " / " + SatelliteUiTheme.formatCompact(required),
                    () -> currentProv.get() >= required ? SatelliteUiTheme.COL_OK : SatelliteUiTheme.COL_CYAN,
                    () -> Mathf.clamp(currentProv.get() / Math.max(1f, (float) required))))
                    .height(18f).growX().padRight(8f);

            Label stateLbl = row.label(() -> {
                int have = currentProv.get();
                if (have >= required) {
                    return "[#66e38f]" + Core.bundle.get("block.silicon-satellite-launcher.ui.materials.ok") + "[]";
                }
                return "[#ff5a4a]-" + SatelliteUiTheme.formatCompact(required - have) + "[]";
            }).width(72f).right().get();
            stateLbl.setFontScale(0.86f);
        }).growX().padBottom(4f).row();
    }

    // =========================================================================
    // 文案与状态计算
    // =========================================================================

    private int activeType() {
        return (launcher.produced || launcher.progress > 0f) ? launcher.lockedType : launcher.selectedType;
    }

    private boolean hasGridPower() {
        return launcher.power != null && launcher.power.status > 0.001f;
    }

    private int targetOrbitOrLeo() {
        return boundConsole != null ? boundConsole.selectedOrbit : SatelliteConsole.ORBIT_LEO;
    }

    private boolean hasTargetOrbitFuel() {
        int need = SatelliteConsole.fuelFor(targetOrbitOrLeo());
        return launcher.liquids.get(Liquids.oil) >= need;
    }

    private String typeShortName(int type) {
        return type == SatelliteLauncher.TYPE_ION
                ? Core.bundle.get("block.silicon-satellite-console.type.short.ion")
                : Core.bundle.get("block.silicon-satellite-console.type.short.signal");
    }

    private String formatConsoleTopCapsule() {
        if (boundConsole == null) {
            return "[#ffb35c]" + Core.bundle.get("block.silicon-satellite-launcher.ui.console.noneShort") + "[]";
        }
        String sig = boundConsole.selectedSignal == null ? "----" : boundConsole.selectedSignal;
        return Core.bundle.format("block.silicon-satellite-launcher.ui.top.console",
                boundConsole.tileX(), boundConsole.tileY(), sig);
    }

    private String formatTopStateBadge() {
        if (!launcher.enabled) {
            return "[#ff5a4a]" + Core.bundle.get("block.silicon-satellite-launcher.ui.state.disabled") + "[]";
        }
        if (launcher.produced) {
            return "[#66e38f]" + Core.bundle.format("block.silicon-satellite-launcher.ui.state.ready",
                    typeShortName(launcher.lockedType)) + "[]";
        }
        if (launcher.progress > 0f) {
            float total = SatelliteLauncher.produceTime(launcher.lockedType);
            int pct = (int) Mathf.clamp(launcher.progress / Math.max(total, 1f) * 100f, 0f, 100f);
            return "[#6fd8ff]" + Core.bundle.format("block.silicon-satellite-launcher.ui.state.producing", pct) + "[]";
        }
        if (!hasGridPower()) {
            return "[#ff5a4a]" + Core.bundle.get("block.silicon-satellite-launcher.ui.state.noPower") + "[]";
        }
        if (!launcher.hasProductionMaterials()) {
            return "[#ffb35c]" + Core.bundle.get("block.silicon-satellite-launcher.ui.state.noMat") + "[]";
        }
        return "[#7c8ea3]" + Core.bundle.get("block.silicon-satellite-launcher.ui.state.standby") + "[]";
    }

    private String formatProductionBar() {
        if (launcher.produced) {
            return Core.bundle.format("block.silicon-satellite-console.ui.hub.ready",
                    typeShortName(launcher.lockedType));
        }
        if (launcher.progress > 0f) {
            float total = SatelliteLauncher.produceTime(launcher.lockedType);
            int pct = (int) Mathf.clamp(launcher.progress / Math.max(total, 1f) * 100f, 0f, 100f);
            int rem = Math.max(0, (int) Math.ceil((total - launcher.progress) / 60f));
            return Core.bundle.format("block.silicon-satellite-console.ui.hub.producing",
                    typeShortName(launcher.lockedType), pct, rem);
        }
        if (!launcher.enabled) {
            return Core.bundle.get("block.silicon-satellite-launcher.ui.state.disabled");
        }
        if (!launcher.hasProductionMaterials()) {
            return Core.bundle.get("block.silicon-satellite-launcher.ui.bay.waitingMaterials");
        }
        if (!hasGridPower()) {
            return Core.bundle.get("block.silicon-satellite-launcher.ui.state.noPower");
        }
        return Core.bundle.format("block.silicon-satellite-console.ui.hub.standby",
                typeShortName(launcher.selectedType));
    }

    private String formatPowerLine() {
        int pct = launcher.power == null ? 0 : (int) Mathf.clamp(launcher.power.status * 100f, 0f, 100f);
        String gridBadge = hasGridPower()
                ? "[#66e38f]" + pct + "%[]"
                : "[#ff5a4a]" + pct + "%[]";
        String queueBadge = launcher.produced
                ? "[#66e38f]" + Core.bundle.get("block.silicon-satellite-launcher.ui.bay.queued") + "[]"
                : "[#7c8ea3]" + Core.bundle.get("block.silicon-satellite-launcher.ui.bay.notQueued") + "[]";
        return Core.bundle.format("block.silicon-satellite-launcher.ui.bay.powerLine",
                gridBadge, (int) (SatelliteLauncher.POWER_CONSUMPTION * 60f), queueBadge);
    }

    private String formatOrbitFuelMatrix() {
        int oil = (int) launcher.liquids.get(Liquids.oil);
        int payloadType = activeType();
        int targetOrbit = boundConsole != null ? boundConsole.selectedOrbit : -1;
        StringBuilder sb = new StringBuilder();
        for (int o = SatelliteConsole.ORBIT_LEO; o < SatelliteConsole.ORBIT_COUNT; o++) {
            if (o > 0) sb.append("  |  ");
            int need = SatelliteConsole.fuelFor(o);
            boolean allowed = SatelliteConsole.orbitAllowed(payloadType, o);
            boolean enough = oil >= need;
            String prefix = o == targetOrbit ? "[#6fd8ff]▶[]" : "";
            String col;
            if (!allowed) col = "[#556270]";
            else if (enough) col = "[#66e38f]";
            else col = "[#ff5a4a]";
            sb.append(prefix).append(col).append(SatelliteConsole.orbitKeyShort(o))
                    .append(' ').append(SatelliteUiTheme.formatCompact(need)).append("[]");
        }
        return sb.toString();
    }

    private String formatReadinessChecklist() {
        boolean cPower = launcher.enabled && hasGridPower();
        boolean cMat = launcher.produced || launcher.progress > 0f || launcher.hasProductionMaterials();
        boolean cBuffer = launcher.battery >= SatelliteLauncher.LAUNCH_POWER;
        boolean cFuel = hasTargetOrbitFuel();
        return SatelliteUiTheme.checkPill(cPower, "block.silicon-satellite-launcher.ui.check.power") + "   "
                + SatelliteUiTheme.checkPill(cMat, "block.silicon-satellite-launcher.ui.check.materials") + "\n"
                + SatelliteUiTheme.checkPill(cBuffer, "block.silicon-satellite-console.ui.check.buffer") + "   "
                + SatelliteUiTheme.checkPill(cFuel, "block.silicon-satellite-console.ui.check.fuel");
    }

    private String formatMaterialReadySummary() {
        ItemStack[] items = SatelliteLauncher.productionItems(launcher.selectedType);
        int cryo = SatelliteLauncher.productionCryofluid(launcher.selectedType);
        int total = items.length + (cryo > 0 ? 1 : 0);
        int ready = 0;
        for (ItemStack st : items) {
            if (launcher.items.get(st.item) >= st.amount) ready++;
        }
        if (cryo > 0 && launcher.liquids.get(Liquids.cryofluid) >= cryo) ready++;
        String col = ready == total ? "[#66e38f]" : "[#ffb35c]";
        return col + Core.bundle.format("block.silicon-satellite-launcher.ui.materials.count", ready, total) + "[]";
    }

    private String formatConsoleDetails() {
        if (boundConsole == null) {
            return "[#7c8ea3]" + Core.bundle.get("block.silicon-satellite-launcher.ui.console.noneDetail") + "[]";
        }
        String sig = boundConsole.selectedSignal == null ? "----" : boundConsole.selectedSignal;
        int ch = findSourceChannel(sig);
        String chTag = ch >= 1 ? " (CH" + ch + ")" : "";
        String orbitName = SatelliteConsole.orbitName(boundConsole.selectedOrbit);
        int needFuel = SatelliteConsole.fuelFor(boundConsole.selectedOrbit);
        boolean orbitOk = SatelliteConsole.orbitAllowed(activeType(), boundConsole.selectedOrbit);
        String orbitTag = orbitOk
                ? "[#6fd8ff]" + orbitName + "[]"
                : "[#ff5a4a]" + orbitName + "[]";
        String stateTag = boundConsole.enabled
                ? "[#66e38f]" + Core.bundle.get("block.silicon-satellite-launcher.ui.console.online") + "[]"
                : "[#ff5a4a]" + Core.bundle.get("block.silicon-satellite-launcher.ui.console.offline") + "[]";
        return Core.bundle.format("block.silicon-satellite-launcher.ui.console.detail",
                boundConsole.tileX(), boundConsole.tileY(), stateTag, sig + chTag, orbitTag, needFuel);
    }

    private int findSourceChannel(String code) {
        if (code == null || code.isEmpty()) return -1;
        for (SignalSource.SignalSourceBuild sb : SignalSource.allSources(team)) {
            if (sb.signal != null && code.equals(sb.signal.name)) return sb.channel;
        }
        return -1;
    }

    // =========================================================================
    // 总装舱实时视口（暗青战术底格 + 进度环 + 卫星预览）
    // =========================================================================

    private class AssemblyBayView extends Element {
        @Override
        public void draw() {
            float rw = width, rh = height;
            if (rw < 8f || rh < 8f) return;

            if (!clipBegin(x, y, rw, rh)) return;

            // 底格与四角战术标尺
            SatelliteUiTheme.drawTacticalGrid(x, y, rw, rh, 6, parentAlpha);

            float cx = x + rw * 0.5f;
            float cy = y + rh * 0.5f;
            float baseR = Math.min(rw, rh) * 0.34f;

            int shownType = activeType();
            float total = Math.max(1f, SatelliteLauncher.produceTime(shownType));
            float prog = launcher.produced ? 1f : Mathf.clamp(launcher.progress / total);

            // 外环基座圈
            Lines.stroke(Scl.scl(2f));
            Draw.color(SatelliteUiTheme.COL_GRID, 0.75f * parentAlpha);
            Lines.circle(cx, cy, baseR);

            // 进度弧（从正上方顺时针扫过）
            if (prog > 0.001f) {
                Color ringCol = launcher.produced
                        ? SatelliteUiTheme.COL_OK
                        : (shownType == SatelliteLauncher.TYPE_ION
                        ? SatelliteUiTheme.COL_AMBER : SatelliteUiTheme.COL_CYAN);
                Lines.stroke(Scl.scl(3f));
                Draw.color(ringCol, 0.9f * parentAlpha);
                int segs = Math.max(2, (int) (48 * prog));
                float prevX = cx;
                float prevY = cy + baseR;
                for (int i = 1; i <= segs; i++) {
                    float f = (float) i / segs * prog;
                    float ang = Mathf.pi * 0.5f - f * (Mathf.pi * 2f);
                    float nx = cx + Mathf.cos(ang) * baseR;
                    float ny = cy + Mathf.sin(ang) * baseR;
                    Lines.line(prevX, prevY, nx, ny);
                    prevX = nx;
                    prevY = ny;
                }
            }

            // 发射缓冲外环虚刻度（4 段表示 0..10000）
            float bufFrac = Mathf.clamp(launcher.battery / SatelliteLauncher.LAUNCH_POWER);
            float outerR = baseR + Scl.scl(8f);
            Lines.stroke(Scl.scl(1.5f));
            for (int q = 0; q < 4; q++) {
                float qStart = q * 0.25f;
                boolean active = bufFrac >= qStart + 0.24f;
                Draw.color(active ? Pal.power : SatelliteUiTheme.COL_GRID,
                        (active ? 0.85f : 0.45f) * parentAlpha);
                float a0 = Mathf.pi * 0.5f - (qStart + 0.02f) * (Mathf.pi * 2f);
                float a1 = Mathf.pi * 0.5f - (qStart + 0.23f) * (Mathf.pi * 2f);
                int steps = 10;
                float px = cx + Mathf.cos(a0) * outerR;
                float py = cy + Mathf.sin(a0) * outerR;
                for (int s = 1; s <= steps; s++) {
                    float a = Mathf.lerp(a0, a1, (float) s / steps);
                    float nx = cx + Mathf.cos(a) * outerR;
                    float ny = cy + Mathf.sin(a) * outerR;
                    Lines.line(px, py, nx, ny);
                    px = nx;
                    py = ny;
                }
            }

            // 卫星中心预览（贴图优先，缺失时程序化兜底）
            float pulse = launcher.produced ? (0.85f + 0.15f * Mathf.sin(Time.time * 0.08f)) : 1f;
            float iconSize = baseR * 1.15f;
            UnitType ut = SatelliteUnits.typeFor(shownType, SatelliteConsole.ORBIT_LEO);
            TextureRegion reg = ut == null ? null : (ut.fullIcon != null && ut.fullIcon.found() ? ut.fullIcon : ut.uiIcon);
            if (reg != null && reg.found()) {
                float rwTex = Math.max(1f, reg.width);
                float rhTex = Math.max(1f, reg.height);
                float fit = iconSize / Math.max(rwTex, rhTex);
                Draw.color(Color.white, (launcher.produced ? 1f : 0.88f) * pulse * parentAlpha);
                Draw.rect(reg, cx, cy, rwTex * fit, rhTex * fit);
            } else {
                Color coreCol = shownType == SatelliteLauncher.TYPE_ION
                        ? SatelliteUiTheme.COL_AMBER : SatelliteUiTheme.COL_CYAN;
                Draw.color(coreCol, 0.9f * parentAlpha);
                float s = iconSize * 0.22f;
                Fill.square(cx, cy, s, 45f);
                Fill.rect(cx - s * 2.2f, cy, s * 1.4f, s * 0.65f);
                Fill.rect(cx + s * 2.2f, cy, s * 1.4f, s * 0.65f);
            }

            // 左上 / 右下状态小角标指示点
            Draw.color(launcher.produced ? SatelliteUiTheme.COL_OK : SatelliteUiTheme.COL_CYAN,
                    0.85f * parentAlpha);
            Fill.circle(x + Scl.scl(12f), y + rh - Scl.scl(12f), Scl.scl(3f));

            Draw.reset();
            clipEnd();
        }
    }
}
