package silicon.world.blocks.satellite;

import arc.Core;
import arc.func.Boolp;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.scene.Element;
import arc.scene.ui.Image;
import arc.scene.ui.Label;
import arc.scene.ui.layout.Table;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Time;
import arc.util.io.Reads;
import arc.util.io.Writes;
import mindustry.entities.Effect;

import java.util.Locale;
import mindustry.content.Items;
import mindustry.content.Liquids;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Groups;
import mindustry.graphics.Drawf;
import mindustry.graphics.Pal;
import mindustry.type.Item;
import mindustry.type.ItemStack;
import mindustry.type.Liquid;
import mindustry.ui.Bar;
import mindustry.ui.Styles;
import mindustry.Vars;
import mindustry.world.Block;
import mindustry.world.meta.Stat;
import mindustry.world.meta.StatUnit;
import silicon.ui.SatelliteLauncherDialog;
import silicon.ui.SatelliteUiTheme;
import silicon.util.MessageSystem;
import silicon.util.SatelliteLaunchVfx;
import silicon.util.SatelliteManager;
import silicon.world.blocks.signal.SignalChannel;

import static mindustry.type.ItemStack.with;

/**
 * 卫星发射中枢（3×3）：选择卫星种类并生产卫星，同时负责发射所需的燃料与电力储备。
 * - 生产材料（选择种类后开始生产时一次性消耗）：铜 5000、硅 5000、塑钢 1250、巨浪合金 1250、冷冻液 1000
 * - 生产阶段消耗 5000 电力/秒（电网）；每中枢同时只能生产 1 颗，完成后停止耗电并显示「可发射卫星」提示
 * - 内置 10000 发射缓冲（电网供电充电）；发射燃料石油（1000）亦储存在本中枢
 * - 卫星由卫星控制台点击发射
 */
public class SatelliteLauncher extends Block {
    /** 信号卫星生产耗时（tick），60 秒 */
    public static final float PRODUCE_TIME_SIGNAL = 60f * 60f;
    /** 生产阶段耗电（/秒，Mindustry 按 /60 tick 计） */
    public static final float POWER_CONSUMPTION = 5000f / 60f;
    /** 发射所需缓冲电力 */
    public static final float LAUNCH_POWER = 10000f;
    /** 缓冲充电速率（/秒）：电网供电时向缓冲充电 */
    public static final float CHARGE_RATE = 2000f / 60f;
    /** 石油储油上限（按最高轨道需求 SSO 8000 设计；发射实际消耗按控制台所选轨道 1000~8000） */
    public static final int OIL_CAPACITY = SatelliteConsole.ORBIT_MAX_FUEL;
    /** 生产所需冷冻液 */
    public static final int COST_CRYOFLUID = 1000;
    /** 离子炮卫星所需冷冻液（比信号卫星多一倍：它是武器，产线也更重） */
    public static final int COST_CRYOFLUID_ION = 2000;
    /** 离子炮卫星生产耗时（120 秒，是信号卫星的两倍） */
    public static final float PRODUCE_TIME_ION = 60f * 120f;
    /** 生产所需物品材料（信号卫星） */
    public static final ItemStack[] PRODUCTION_ITEMS = with(
            Items.copper, 5000,
            Items.silicon, 5000,
            Items.plastanium, 1250,
            Items.surgeAlloy, 1250
    );

    /**
     * 所有类型配方的材料**并集**：发射中枢的输入过滤与容量按它算。
     * <p>
     * 之前输入过滤用的是 {@link #PRODUCTION_ITEMS}（信号卫星那一套：铜/硅/塑钢/巨浪），
     * 于是**离子炮需要的钍被 {@code acceptItem} 直接拒收**——表现为"钍送不进去、配方永远凑不齐"。
     * 数量取各类型的最大值，仅用于容量核算（过滤只看材料种类）。
     */
    public static final ItemStack[] ALL_PRODUCTION_ITEMS = with(
            Items.copper, 5000,
            Items.silicon, 8000,
            Items.thorium, 3000,
            Items.plastanium, 2000,
            Items.surgeAlloy, 2000
    );

    /** 卫星种类：信号卫星 */
    public static final int TYPE_SIGNAL = 0;
    /**
     * 卫星种类：**近地轨道离子炮（LOIC）**——对地武器卫星。
     * <p>
     * "近地"二字就是它的轨道约束：只能发射到 {@code SatelliteConsole.ORBIT_LEO}（见 {@code orbitAllowed}）。
     * 它是本阶段循环的进攻端：LOIC 威胁地面建筑，地面的反卫星拦截塔反过来威胁它，而它只有 400 血、
     * 两发拦截就掉——武器卫星本身是需要保护的资产。
     * <p>
     * 编号保持 2：编号 1 是已删除的"测试卫星"，为不改动存档里的类型编号而留空。
     */
    public static final int TYPE_ION = 2;
    /** 类型编号上界（含已废弃编号；读档夹取越界值时用） */
    public static final int TYPE_COUNT = 3;
    /** 全部**有效**类型（UI 遍历用；不含已废弃的编号 1） */
    public static final int[] TYPES = {TYPE_SIGNAL, TYPE_ION};
    /**
     * 类型是否有效。
     * <p>编号 1 是已删除的"测试卫星"：旧存档里可能残留，读档时一律按信号卫星处理。
     */
    public static boolean isValidType(int type) {
        return type == TYPE_SIGNAL || type == TYPE_ION;
    }

    /** 将越界或已废弃的编号（如旧版测试卫星 1）归一化为信号卫星，避免配置/快照/读档落入无效档位 */
    public static int normalizeType(int type) {
        return isValidType(type) ? type : TYPE_SIGNAL;
    }

    /** 每队卫星发射中枢缓存（建筑增删/换队/世界加载时失效重建，避免高频扫描全图 Groups.build） */
    private static final ObjectMap<Team, Seq<SatelliteLauncherBuild>> launcherCache = new ObjectMap<>();
    private static final Seq<SatelliteLauncherBuild> EMPTY_LAUNCHERS = new Seq<>(0);
    private static boolean cacheDirty = true;

    public static void markDirty() {
        cacheDirty = true;
    }

    private static void rebuildCache() {
        if (!cacheDirty) return;
        cacheDirty = false;
        launcherCache.clear();
        if (Groups.build == null) return;
        for (Building b : Groups.build) {
            if (b instanceof SatelliteLauncherBuild lb && !lb.removed) {
                launcherCache.get(lb.team, Seq::new).add(lb);
            }
        }
    }

    /** 某队全部存活卫星发射中枢（零分配只读视图；自愈剔除已移除/换队实例） */
    public static Seq<SatelliteLauncherBuild> allLaunchers(Team team) {
        if (team == null) return EMPTY_LAUNCHERS;
        rebuildCache();
        Seq<SatelliteLauncherBuild> list = launcherCache.get(team);
        if (list == null) return EMPTY_LAUNCHERS;
        for (int i = list.size - 1; i >= 0; i--) {
            SatelliteLauncherBuild lb = list.get(i);
            if (lb.removed || !lb.isValid() || lb.team != team) {
                list.remove(i);
            }
        }
        return list;
    }

    /** 离子炮卫星的生产材料：硅与钍打底，再叠塑钢与巨浪——它是武器，门槛要压住 */
    public static final ItemStack[] ION_PRODUCTION_ITEMS = with(
            Items.silicon, 8000,
            Items.thorium, 3000,
            Items.plastanium, 2000,
            Items.surgeAlloy, 2000
    );

    /** 按种类返回生产所需物品材料 */
    public static ItemStack[] productionItems(int type) {
        if (type == TYPE_ION) return ION_PRODUCTION_ITEMS;
        return PRODUCTION_ITEMS;
    }

    /** 按种类返回生产所需冷冻液 */
    public static int productionCryofluid(int type) {
        if (type == TYPE_ION) return COST_CRYOFLUID_ION;
        return COST_CRYOFLUID;
    }

    /** 按种类返回生产耗时（信号卫星 60 秒，离子炮 120 秒） */
    public static float produceTime(int type) {
        if (type == TYPE_ION) return PRODUCE_TIME_ION;
        return PRODUCE_TIME_SIGNAL;
    }

    /** 数量格式化（原版风格）：>=1000 显示为 x.xk（5000→5.0k、1250→1.3k、1000→1.0k，k 后缀灰色），小于 1000 原样显示 */
    static String formatCount(int amount) {
        return amount >= 1000
                ? String.format(Locale.ROOT, "%.1f[gray]k[]", amount / 1000f)
                : String.valueOf(amount);
    }

    /** 物品不足指示（原版缺失样式）：当条件成立时，在物品图标上绘制一条左上到右下的红色斜线 */
    static class InsufficientLine extends Element {
        /** 不足判断条件（每帧求值） */
        final Boolp condition;

        InsufficientLine(Boolp condition) {
            this.condition = condition;
        }

        @Override
        public void draw() {
            if (!condition.get()) return;
            Draw.color(Pal.remove);
            Draw.rect(Core.atlas.find("white"), x + width / 2f, y + height / 2f, Math.max(2f, width * 0.07f), height * 1.35f, 45f);
            Draw.color();
        }
    }

    /** 开井底座贴图（用于实机内动态绘制机械爪、组装全息与发射井余热；缺图时回落到默认 region） */
    public TextureRegion baseRegion;

    public SatelliteLauncher(String name) {
        super(name);
        buildType = SatelliteLauncherBuild::new;
        size = 3;
        solid = true;
        destructible = true;
        update = true;
        configurable = true;
        // 卫星升空光柱与入轨星芒高达 380px+，放大裁剪半径防止镜头微移时特效被提前裁切
        clipSize = 900f;
        // 生产阶段耗电（电网直耗）；发射用 10000 缓冲由本方块充电积累
        consumePower(POWER_CONSUMPTION);
        // 材料储存（物品 + 液体：石油/冷冻液）
        hasItems = true;
        acceptsItems = true;
        /** 物品容量：按所有类型里最大的那套配方算（离子炮 硅8000+钍3000+塑钢2000+巨浪2000 = 15000） */
        itemCapacity = 15000;
        hasLiquids = true;
        // 液体容量必须按「最高轨道石油 + 最贵配方冷冻液」算：LOIC 要 2000 冷冻液，
        // 原先只加 COST_CRYOFLUID（1000）→ 油满 8000 时冷冻液最多存到 9000 上限的一千，
        // 表现为「冷冻液怎么也凑不到 2000，离子炮永远开不了工」。
        liquidCapacity = OIL_CAPACITY + Math.max(COST_CRYOFLUID, COST_CRYOFLUID_ION);
        // 卫星种类走 configure 同步（服务器权威下发，各端选中类型一致）
        config(Integer.class, (SatelliteLauncherBuild b, Integer v) ->
                b.selectedType = normalizeType(v == null ? TYPE_SIGNAL : v));
        // 运行时快照（battery|progress|produced|lockedType）：服务器周期下发，客机应用镜像，使面板/提示与主机一致
        config(String.class, (SatelliteLauncherBuild b, String s) -> b.applySnapshot(s));
    }

    @Override
    public void load() {
        super.load();
        baseRegion = Core.atlas.find(name + "-base");
        if (!baseRegion.found()) {
            baseRegion = Core.atlas.find("satellite-launcher-base");
        }
    }

    /** 快照字段分隔符 */
    private static final char SNAP_SEP = '|';

    /** 生产进度/缓冲/完成状态同步周期（tick） */
    private static final int SNAPSHOT_INTERVAL = 15;

    @Override
    public void setStats() {
        super.setStats();
        stats.add(Stat.powerCapacity, LAUNCH_POWER, StatUnit.powerSecond);
        // 两种卫星的配方与耗时不同，必须分别列出：此前只写信号卫星口径，
        // 离子炮的 120 秒 / 冷冻液 2000 在图鉴里完全看不到。
        stats.add(Stat.productionTime, Core.bundle.format("block.silicon-satellite-launcher.stat.time",
                (int) (produceTime(TYPE_SIGNAL) / 60f), (int) (produceTime(TYPE_ION) / 60f)));
        for (ItemStack stack : ALL_PRODUCTION_ITEMS) {
            stats.add(Stat.input, stack);
        }
        stats.add(Stat.input, Liquids.cryofluid,
                Math.max(COST_CRYOFLUID, COST_CRYOFLUID_ION), false);
    }

    public class SatelliteLauncherBuild extends Building {
        /** 当前选择的卫星种类（0=信号卫星） */
        public int selectedType = TYPE_SIGNAL;
        /**
         * 本次生产锁定的类型：在**生产开始**（首次扣材料）时确定，之后切换选择器不影响这一颗。
         * <p>
         * 没有它的时候，类型的唯一来源是 {@link #selectedType}（当前选择），于是"用 A 的配方生产、
         * 切成 B 再发射"会发射出 B —— 材料与成品不符，离子炮那套贵配方（硅 8000 · 钍 3000 …）
         * 尤其明显。生产面板、发射与存档都改用本字段。
         */
        public int lockedType = TYPE_SIGNAL;
        /** 生产进度（tick） */
        public float progress = 0f;
        /** 发射缓冲电量（0~10000，电网供电时充电积累，发射时一次性消耗） */
        public float battery = 0f;
        /** 本中枢是否已生产完成一颗（待发射） */
        public boolean produced = false;
        /** 发射动画计时（tick，-1=未在发射）：权威端发射成功时启动，联机客机由 sat-launch-fx 同步启动 */
        public float launchAnim = -1f;
        /** 本次发射动画对应的卫星种类与轨道（纯客户端表现字段，不落存档） */
        public int launchType = TYPE_SIGNAL;
        public int launchOrbit = SatelliteConsole.ORBIT_LEO;
        /** 是否已进入拆除流程（onRemoved 置位）：避免拆除瞬间触发缓存重建时回流 */
        public boolean removed = false;

        /** 启动五阶段发射特效并触发近场震屏（单机/主机/客机统一入口） */
        public void triggerLaunchAnim(int type, int orbit) {
            this.launchType = isValidType(type) ? type : TYPE_SIGNAL;
            this.launchOrbit = Mathf.clamp(orbit, SatelliteConsole.ORBIT_LEO, SatelliteConsole.ORBIT_SSO);
            this.launchAnim = 0f;
            if (!Vars.headless) {
                Effect.shake(7.5f, 45f, x, y);
            }
        }
        /** 石油需求显示用轨道：绑定本中枢的唯一控制台的所选轨道（无唯一绑定控制台为 -1 → 面板显示区间） */
        private int displayOrbit = -1;
        /** 控制台轨道扫描节流（显示面板帧） */
        private int orbitScanTick = 0;
        /** 是否已登记到待发射队列 */
        private boolean registered = false;
        /** 选中面板需求材料行（切换种类时重建） */
        private final Table materialTable = new Table();
        /** 上次显示的种类（用于检测切换并重建材料行） */
        private int lastShownType = -1;
        /** 运行状态快照同步计时（服务器每 SNAPSHOT_INTERVAL tick 向客机下发一次） */
        private int snapshotTimer = 0;

        /** 服务器构造本中枢运行快照（整数化减小包体；v2 追加 lockedType） */
        String snapshot() {
            return (int) battery + "" + SNAP_SEP + (int) progress + SNAP_SEP + (produced ? "1" : "0")
                    + SNAP_SEP + lockedType;
        }

        /** 客机应用主机下发的运行快照（battery|progress|produced|lockedType）；解析失败忽略 */
        void applySnapshot(String s) {
            // 主机权威守卫:该处理器挂在 tileConfig 双向通道上,任何同队客户端都能向服务器
            // 发包走这里——若不拦截,发一条 "10000|0|1" 即可在主机上凭空造出跳过全部
            // 材料与充电的"已就绪"卫星。快照只允许 服务器下发→客机应用 单向流动:
            // 服务器侧(含主机自身本地回环)一律忽略,权威值本来就在服务器字段里。
            if (Vars.net != null && Vars.net.server()) return;
            try {
                String[] p = s.split("\\" + SNAP_SEP, -1);
                if (p.length != 3 && p.length != 4) return;
                battery = Math.max(0f, Math.min(LAUNCH_POWER, Integer.parseInt(p[0])));
                if (p.length == 4) {
                    lockedType = normalizeType(Integer.parseInt(p[3]));
                }
                produced = p[2].equals("1");
                int progressType = produced ? lockedType : (p.length == 4 ? lockedType : selectedType);
                progress = Math.max(0f, Math.min(produceTime(progressType), Integer.parseInt(p[1])));
            } catch (NumberFormatException ignored) {
            }
        }

        @Override
        public void updateTile() {
            if (launchAnim >= 0f) {
                launchAnim += Time.delta;
                if (launchAnim >= SatelliteLaunchVfx.DURATION_TICKS) {
                    launchAnim = -1f;
                }
            }
            // 材料行随种类实时更新（切换种类即时重建；无头服务端 Styles.outlineLabel 为 null，严禁构造 UI Label）
            if (!Vars.headless && selectedType != lastShownType) {
                lastShownType = selectedType;
                rebuildMaterialTable();
            }
            // 运行快照周期下发（仅服务器，按队定向——不再 tileConfig(null) 全员广播，
            // 敌队客户端不再收到我方中枢电量/进度明文）。客机 updateTile 照常运行(v159 Logic.java
            // 的 Groups.build.update 不排除 net.client()),客机进入本分支但 net.server() 为假不会发送;
            // 即便伪造 tileConfig 顶到服务器,applySnapshot 的服务端守卫也会拦截
            if (Vars.net != null && Vars.net.server() && ++snapshotTimer >= SNAPSHOT_INTERVAL) {
                snapshotTimer = 0;
                silicon.util.NetSync.sendTeamConfig(this, snapshot());
            }
            // 关闭（enabled=false，逻辑门/开关控制）：不充电、不生产（进度与已生产状态保留）
            if (!enabled) return;
            // 客机不做本地生产/充电：材料、进度、缓冲电全部以服务器快照（applySnapshot）为准，
            // 否则快照到达前会本地扣料、推进进度，与主机短暂分叉
            if (!silicon.util.SatelliteManager.isAuthority()) return;
            // 电网有电时向发射缓冲充电（按实际供电比 power.status 缩放，避免单块 12 电太阳能板满速充能）
            float powerDelta = power != null ? delta() * power.status : 0f;
            if (power != null && power.status > 0.001f && battery < LAUNCH_POWER) {
                battery = Math.min(LAUNCH_POWER, battery + CHARGE_RATE * powerDelta);
            }
            if (produced) {
                // 保持登记（发射后由 SatelliteManager 重置）
                register();
                return;
            }
            // 断电不生产（进度保留）
            if (power == null || power.status <= 0.001f) return;
            // 生产开始：检查并一次性扣除材料（进度 > 0 表示已扣）。
            // **同时锁定这一颗的类型**：否则会出现"用离子炮的材料生产完、切到信号卫星再发射"
            // （或者反过来），材料与成品不符。锁定后，切换类型选择器只影响下一颗。
            if (progress <= 0f) {
                if (!hasProductionMaterials()) return;
                consumeProductionMaterials();
                lockedType = selectedType;
            }
            progress += powerDelta;
            if (progress >= produceTime(lockedType)) {
                progress = produceTime(lockedType);
                produced = true;
                String typeKey = lockedType == TYPE_ION
                        ? "block.silicon-satellite-launcher.type.ion"
                        : "block.silicon-satellite-launcher.type.signal";
                // 生产完成提示属于队内私有情报：权威端按队投递（.team(team)），由 MessageSync 定向同步给本队客机（兼容无头专用服，不泄露给敌队）
                if (!Vars.net.active() || SatelliteManager.isAuthority()) {
                    MessageSystem.instance.post(MessageSystem.info(
                            Core.bundle.get("block.silicon-satellite-launcher.complete.title"),
                            Core.bundle.format("block.silicon-satellite-launcher.complete",
                                    Core.bundle.get(typeKey)), 8f).team(team));
                }
                register();
            }
        }

        /** 仅在发射缓冲未满或正在/可以生产时耗电，空闲与生产完成后不再持续消耗 5000/s */
        @Override
        public boolean shouldConsume() {
            if (!enabled) return false;
            boolean needsCharge = battery < LAUNCH_POWER;
            boolean canProduce = !produced && (progress > 0f || hasProductionMaterials());
            return needsCharge || canProduce;
        }

        /** 生产材料是否充足（按当前所选种类：物品 + 冷冻液） */
        public boolean hasProductionMaterials() {
            for (ItemStack stack : productionItems(selectedType)) {
                if (items.get(stack.item) < stack.amount) return false;
            }
            return liquids.get(Liquids.cryofluid) >= productionCryofluid(selectedType);
        }

        /** 扣除生产材料（一次性，按当前所选种类） */
        public void consumeProductionMaterials() {
            for (ItemStack stack : productionItems(selectedType)) {
                items.remove(stack.item, stack.amount);
            }
            liquids.remove(Liquids.cryofluid, productionCryofluid(selectedType));
        }

        void register() {
            if (!registered) {
                SatelliteManager.addReady(this);
                registered = true;
            }
        }

        void unregister() {
            if (registered) {
                SatelliteManager.removeReady(this);
                registered = false;
            }
        }

        /** 物品输入：接受**所有类型**的生产材料（并集，含离子炮要的钍），且未满库存 */
        @Override
        public boolean acceptItem(Building source, Item item) {
            if (items.get(item) >= itemCapacity) return false;
            for (ItemStack stack : ALL_PRODUCTION_ITEMS) {
                if (stack.item == item) return true;
            }
            return false;
        }

        /** 液体输入：仅接受石油（燃料）与冷冻液（生产材料） */
        @Override
        public boolean acceptLiquid(Building source, Liquid liquid) {
            if (liquids.get(liquid) >= liquidCapacity) return false;
            return liquid == Liquids.oil || liquid == Liquids.cryofluid;
        }

        /** 发射前资源检查（按所选轨道所需石油）：返回 LAUNCH_OK 或缺失原因 */
        public int checkLaunchResources(int fuelOil) {
            if (liquids.get(Liquids.oil) < fuelOil) return SatelliteManager.LAUNCH_NO_FUEL;
            if (battery < LAUNCH_POWER) return SatelliteManager.LAUNCH_NO_POWER;
            return SatelliteManager.LAUNCH_OK;
        }

        /** 发射：扣除该轨道所需石油与缓冲电力，重置本中枢使其可再生产（由 SatelliteManager 调用） */
        public void consumeLaunchResources(int fuelOil) {
            liquids.remove(Liquids.oil, fuelOil);
            battery = Math.max(0f, battery - LAUNCH_POWER);
            // 同步从电网电池扣除（模拟真实消耗，电网无电池则仅清空本缓冲）
            if (power != null) power.graph.useBatteries(LAUNCH_POWER);
            resetForLaunch();
        }

        /** 卫星发射后重置，使本中枢可再生产 */
        public void resetForLaunch() {
            produced = false;
            progress = 0f;
            registered = false;
        }

        @Override
        public void placed() {
            super.placed();
            removed = false;
            markDirty();
        }

        @Override
        public void onProximityAdded() {
            super.onProximityAdded();
            removed = false;
            markDirty();
            // 读档恢复：已生产完成的中枢重新登记
            if (produced) register();
        }

        @Override
        public void onRemoved() {
            removed = true;
            for (Seq<SatelliteLauncherBuild> list : launcherCache.values()) {
                list.remove(this, true);
            }
            markDirty();
            super.onRemoved();
            unregister();
        }

        @Override
        public void changeTeam(mindustry.game.Team next) {
            // 必须在 super.changeTeam 之前从旧队待发射列表摘除，再按新队重新登记，
            // 否则旧队 readyLaunchers 永久残留幽灵项且新队看不到这台已就绪中枢。
            unregister();
            displayOrbit = -1;
            super.changeTeam(next);
            markDirty();
            if (produced) register();
        }

        /** 绘制：开井底座 + 井内实时生产/就绪载荷与四臂机械爪 + 五阶段电影级发射特效 */
        @Override
        public void draw() {
            if (baseRegion != null && baseRegion.found()) {
                Draw.rect(baseRegion, x, y);
            } else {
                super.draw();
            }
            boolean hasPow = power != null && power.status > 0.001f;
            int shownType = (produced || progress > 0f) ? lockedType : selectedType;
            float total = produceTime(shownType);
            float prodFrac = produced ? 1f : (total > 0f ? Mathf.clamp(progress / total) : 0f);
            float batFrac = Mathf.clamp(battery / LAUNCH_POWER);

            SatelliteLaunchVfx.drawSiloState(x, y, hasPow, enabled, produced, prodFrac, batFrac, shownType, launchAnim);

            // 定时发射最后 5 秒井口暖红预热与泄压蒸汽（仅同队/本地可见，零目标坐标泄露）
            if (launchAnim < 0f && (Vars.player == null || Vars.player.team() == team)) {
                if (Time.time - lastSelectConsoleScan >= 15f || Time.time < lastSelectConsoleScan) {
                    lastSelectConsoleScan = Time.time;
                    cachedSelectConsole = findBoundConsole();
                }
                if (cachedSelectConsole != null && cachedSelectConsole.isValid()
                        && cachedSelectConsole.team == team && cachedSelectConsole.isPreheating()) {
                    float preheatP = 1f - Mathf.clamp(cachedSelectConsole.scheduleRemainingTicks / SatelliteConsole.PREHEAT_TICKS);
                    SatelliteLaunchVfx.drawSiloPreheat(x, y, preheatP);
                }
            }

            if (launchAnim >= 0f) {
                SatelliteLaunchVfx.drawLaunchSequence(x, y, launchAnim, launchType, launchOrbit);
            }
        }

        /** 点击方块直接打开卫星发射中枢终端窗口（与卫星控制台一致） */
        @Override
        public void buildConfiguration(Table table) {
            table.clearChildren();
            table.top();
            if (Vars.control != null && Vars.control.input != null) {
                Vars.control.input.config.hideConfig();
            }
            if (silicon.util.WorldLaunchPicker.isActive()) return;
            openDialog();
        }

        /** 打开卫星发射中枢终端窗口 */
        public void openDialog() {
            new SatelliteLauncherDialog(this).show();
        }

        private SatelliteConsole.SatelliteConsoleBuild cachedSelectConsole = null;
        private float lastSelectConsoleScan = Float.NEGATIVE_INFINITY;

        /** 悬停/选中时高亮与配对卫星控制台之间的 1:1 链路连线（仅同队可见） */
        @Override
        public void drawSelect() {
            super.drawSelect();
            if (Vars.player != null && Vars.player.team() != team) return;
            if (Time.time - lastSelectConsoleScan >= 15f || Time.time < lastSelectConsoleScan) {
                lastSelectConsoleScan = Time.time;
                cachedSelectConsole = findBoundConsole();
            }
            if (cachedSelectConsole != null && cachedSelectConsole.isValid() && cachedSelectConsole.team == team) {
                Drawf.dashLine(SatelliteUiTheme.COL_CYAN, x, y, cachedSelectConsole.x, cachedSelectConsole.y);
                Drawf.select(cachedSelectConsole.x, cachedSelectConsole.y,
                        cachedSelectConsole.block.size * 4f + 2f, SatelliteUiTheme.COL_CYAN);
                Draw.reset();
            }
        }

        /** 选中面板（与控制台终端配色对齐）：当前载荷、需求材料+石油、制造进度条、石油条、缓冲电力条 */
        @Override
        public void display(Table table) {
            super.display(table);
            if (Vars.player != null && Vars.player.team() != team) return;
            table.row();
            // info 表撑满面板宽度，使各 bar 长度与原版（生命值等）bar 一致，而非随物品行宽度变化
            table.table(info -> {
                info.left();
                info.label(() -> {
                    boolean locked = produced || progress > 0f;
                    int type = locked ? lockedType : selectedType;
                    String typeKey = type == TYPE_ION
                            ? "block.silicon-satellite-console.type.short.ion"
                            : "block.silicon-satellite-console.type.short.signal";
                    String name = Core.bundle.get(typeKey);
                    if (locked) {
                        return "[#ffb35c]" + Core.bundle.format("block.silicon-satellite-console.type.locked", name) + "[]";
                    }
                    return "[#6fd8ff]" + Core.bundle.format("block.silicon-satellite-launcher.type.current", name) + "[]";
                }).left().padBottom(4f);
                info.row();
                // 需求材料 + 石油（图标横排，需求数量角标覆盖在物品下边缘居中；切换种类即时重建）
                info.add(materialTable);
                info.row();
                // 卫星制造进度条（上方留白与原版一致，避免与材料行/相邻 bar 挤在一起）
                // 已开始生产（或已生产完）的那一颗按**锁定类型**算时长；尚未开始时按当前选择预览。
                // 必须在 lambda 内动态求值：若在打开面板时捕获局部变量，切类型或开始生产后进度条分母会陈旧。
                info.add(new Bar(
                        () -> {
                            float total = produceTime(progress > 0f || produced ? lockedType : selectedType);
                            return produced ? Core.bundle.get("block.silicon-satellite-launcher.ready")
                                    : Core.bundle.format("block.silicon-satellite-launcher.progress", (int) (Math.min(1f, progress / total) * 100f));
                        },
                        () -> produced ? SatelliteUiTheme.COL_OK : SatelliteUiTheme.COL_CYAN,
                        () -> {
                            float total = produceTime(progress > 0f || produced ? lockedType : selectedType);
                            return produced ? 1f : Math.min(1f, progress / total);
                        }))
                        .height(18f).growX().padTop(8f);
                info.row();
                // 石油储备条（储量到最高轨道需求；实际发射消耗按控制台所选轨道）
                info.add(new Bar(
                        () -> Core.bundle.format("block.silicon-satellite-launcher.fuel", (int) liquids.get(Liquids.oil), OIL_CAPACITY),
                        () -> SatelliteUiTheme.COL_AMBER,
                        () -> Math.min(1f, liquids.get(Liquids.oil) / OIL_CAPACITY)))
                        .height(18f).growX().padTop(8f);
                info.row();
                // 电力条（单独显示：发射缓冲 Bar，与其他 bar 长度统一，带说明文字：发射缓冲 xx%）
                info.add(new Bar(
                        () -> Core.bundle.format("block.silicon-satellite-launcher.power", (int) (battery / LAUNCH_POWER * 100f)),
                        () -> Pal.power,
                        () -> battery / LAUNCH_POWER))
                        .height(18f).growX().padTop(8f);
            }).growX().left();
        }

        /** 重建需求材料行（按原版：图标 + 需求数量角标（左下角，千位 k 格式），不足时红色斜线；切换种类即时重建） */
        void rebuildMaterialTable() {
            if (Vars.headless) return;
            materialTable.clearChildren();
            materialTable.left();
            for (ItemStack stack : productionItems(selectedType)) {
                materialTable.table(r -> {
                    r.left();
                    r.stack(
                            new Image(stack.item.uiIcon),
                            new InsufficientLine(() -> items.get(stack.item) < stack.amount),
                            new Table(t -> t.add(new Label(formatCount(stack.amount), Styles.outlineLabel) {{
                                setFontScale(0.95f);
                            }}).expand().bottom().left().padBottom(2f).padLeft(2f))
                    ).size(40f);
                }).padRight(4f);
            }
            int cryoCost = productionCryofluid(selectedType);
            if (cryoCost > 0) {
                materialTable.table(r -> {
                    r.left();
                    r.stack(
                            new Image(Liquids.cryofluid.uiIcon),
                            new InsufficientLine(() -> liquids.get(Liquids.cryofluid) < cryoCost),
                            new Table(t -> t.add(new Label(formatCount(cryoCost), Styles.outlineLabel) {{
                                setFontScale(0.95f);
                            }}).expand().bottom().left().padBottom(2f).padLeft(2f))
                    ).size(40f);
                }).padRight(4f);
            }
            // 石油（发射燃料）：与材料同栏同风格展示——数量取自绑定本中枢的唯一控制台的所选轨道
            // （与控制台侧 boundHub 判定对称，节流 30 帧扫描）；无唯一绑定控制台时回退最低轨道 LEO（1.0k），
            // 不足判断取该轨道需求
            materialTable.table(r -> {
                r.left();
                r.stack(
                        new Image(Liquids.oil.uiIcon),
                        new InsufficientLine(() -> liquids.get(Liquids.oil) < SatelliteConsole.fuelFor(displayOrbit >= 0 ? displayOrbit : SatelliteConsole.ORBIT_LEO)),
                        new Table(t -> {
                            Label l = new Label("", Styles.outlineLabel);
                            l.setFontScale(0.95f);
                            l.update(() -> {
                                if ((orbitScanTick = (orbitScanTick + 1) % 30) == 0) refreshDisplayOrbit();
                                l.setText(formatCount(SatelliteConsole.fuelFor(displayOrbit >= 0 ? displayOrbit : SatelliteConsole.ORBIT_LEO)));
                            });
                            t.add(l).expand().bottom().left().padBottom(2f).padLeft(2f);
                        })
                ).size(40f);
            }).padRight(4f);
        }

        /** 查找绑定本中枢的唯一卫星控制台（与控制台侧 boundHub 判定对称），同时刷新石油显示轨道 */
        public SatelliteConsole.SatelliteConsoleBuild findBoundConsole() {
            displayOrbit = -1;
            Seq<SatelliteConsole.SatelliteConsoleBuild> consoles = SatelliteConsole.allConsoles(team);
            for (int i = 0; i < consoles.size; i++) {
                SatelliteConsole.SatelliteConsoleBuild cb = consoles.get(i);
                String sig = cb.selectedSignal;
                if (sig == null || sig.isEmpty()) continue;
                if (!SignalChannel.inSignalRange(team, sig, cb.x, cb.y)) continue;
                Seq<SatelliteLauncher.SatelliteLauncherBuild> hubs = SatelliteManager.hubsInSignal(team, sig);
                if (hubs.size == 1 && hubs.first() == this && SatelliteManager.consolesInSignal(team, sig) <= 1) {
                    displayOrbit = cb.selectedOrbit;
                    return cb;
                }
            }
            return null;
        }

        /** 刷新石油需求显示轨道 */
        void refreshDisplayOrbit() {
            findBoundConsole();
        }

        /** 供蓝图/复制粘贴带走所选卫星种类 */
        @Override
        public Object config() {
            return selectedType;
        }

        @Override
        public void write(Writes write) {
            super.write(write);
            write.i(selectedType);
            write.i(lockedType);
            write.f(progress);
            write.bool(produced);
            write.f(battery);
        }

        /**
         * 存档版本：v0 = 历史（当初未覆写本方法，revision 恒为 0）；v1 = 显式声明；
         * v2 = 新增 {@code lockedType}（生产锁定的类型）。
         * 与 {@code SatelliteConsole} 的 v3 机制对齐——**将来增删字段必须新增 revision 分支**，
         * 否则多读/少读的字节会让后续 tile 的 chunk 前缀被当数据读（引擎的 readChunk 不做按长度对齐，
         * 与 SatelliteConsole 名册那条是同一类问题）。
         */
        @Override
        public byte version() {
            return 2;
        }

        @Override
        public void read(Reads read, byte revision) {
            super.read(read, revision);
            if (revision <= 1) {
                // v0 与 v1 的字段集相同：selectedType → progress → produced → battery
                selectedType = normalizeType(read.i()); // 越界或已废弃档位夹回，避免畸形档污染 UI
                progress = read.f();
                produced = read.bool();
                battery = read.f();
                // 旧档没有锁定类型：退化为"当前选择"。旧档生产出的那一颗本就按 selectedType 发射，
                // 所以这与旧行为一致；只有"存档前刚切换过选择器"这种边缘情况会退化。
                lockedType = selectedType;
            } else {
                // v2：selectedType → lockedType → progress → produced → battery（与 write 严格同序）
                selectedType = normalizeType(read.i());
                lockedType = normalizeType(read.i());
                progress = read.f();
                produced = read.bool();
                battery = read.f();
            }
            float maxProd = produceTime(produced || progress > 0f ? lockedType : selectedType);
            progress = Float.isFinite(progress) ? Mathf.clamp(progress, 0f, maxProd) : 0f;
            battery = Float.isFinite(battery) ? Mathf.clamp(battery, 0f, LAUNCH_POWER) : 0f;
        }
    }
}
