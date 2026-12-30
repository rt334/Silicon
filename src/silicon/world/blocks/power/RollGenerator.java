package silicon.world.blocks.power;

import arc.Core;
import arc.Events;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Lines;
import arc.math.Mathf;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Strings;
import arc.util.Time;
import arc.util.io.Reads;
import arc.util.io.Writes;
import mindustry.game.EventType;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.graphics.Pal;
import mindustry.logic.LAccess;
import mindustry.ui.Bar;
import mindustry.world.blocks.power.PowerGenerator;
import mindustry.world.blocks.power.PowerGraph;
import mindustry.world.blocks.sandbox.PowerVoid;
import mindustry.world.meta.Env;
import mindustry.world.meta.Stat;

/**
 * RollGenerator - A dynamic power generator that produces power based on
 * current stored power and power change rates in the network
 * Power generation scales with network conditions and has adaptive limits
 */
public class RollGenerator extends PowerGenerator {
    private static final Color EFFECT_COLOR = Color.valueOf("f8c266");
    private static final float INV_60 = 1f / 60f;
    private static final int MAX_POOL_SIZE = 64;

    private static final ObjectMap<PowerGraph, GraphSnapshot> graphCache = new ObjectMap<>();
    private static final Seq<GraphSnapshot> activeSnaps = new Seq<>(false, 16);
    private static final Seq<GraphSnapshot> snapPool = new Seq<>(false, 16);
    private static final GraphSnapshot scratchSnap = new GraphSnapshot();
    private static GraphSnapshot hotSnap = null;
    private static float lastCachedTime = Float.NaN;
    private static boolean cacheHooksRegistered = false;

    /**
     * Per-tick cached snapshot of a PowerGraph's RollGenerator count, PowerVoid presence,
     * stored battery energy, and net power delta. Reduces per-tick cost from O(R * (G + B))
     * to O(G + B + R) with zero steady-state allocations.
     */
    private static final class GraphSnapshot {
        PowerGraph graph;
        Team team;
        int rollCount;
        boolean hasPowerVoid;
        float stored;
        float changed;

        void reset() {
            graph = null;
            team = null;
            rollCount = 0;
            hasPowerVoid = false;
            stored = 0f;
            changed = 0f;
        }
    }

    private static void registerCacheHooks() {
        if (cacheHooksRegistered) return;
        cacheHooksRegistered = true;
        Events.run(EventType.Trigger.update, RollGenerator::beginTick);
        Events.on(EventType.ResetEvent.class, e -> clearGraphCache());
        Events.on(EventType.WorldLoadEvent.class, e -> clearGraphCache());
    }

    private static void beginTick() {
        lastCachedTime = Time.time;
        if (hotSnap == null && activeSnaps.size == 0) {
            scratchSnap.graph = null;
            scratchSnap.team = null;
            return;
        }
        hotSnap = null;
        scratchSnap.reset();
        if (graphCache.size > 0) {
            graphCache.clear();
        }
        for (int k = 0, n = activeSnaps.size; k < n; k++) {
            GraphSnapshot snap = activeSnaps.get(k);
            snap.reset();
            if (snapPool.size < MAX_POOL_SIZE) {
                snapPool.add(snap);
            }
        }
        activeSnaps.clear();
    }

    private static void clearGraphCache() {
        beginTick();
        lastCachedTime = Float.NaN;
    }

    private static GraphSnapshot getGraphSnapshot(PowerGraph graph, Team team) {
        if (lastCachedTime != Time.time) {
            beginTick();
        }
        GraphSnapshot hot = hotSnap;
        if (hot != null && hot.graph == graph && hot.team == team) {
            return hot;
        }
        GraphSnapshot cached = graphCache.get(graph);
        if (cached != null) {
            if (cached.team == team) {
                hotSnap = cached;
                return cached;
            }
            // Rare fallback when multiple teams share a PowerGraph instance
            fillSnapshot(scratchSnap, graph, team);
            return scratchSnap;
        }
        GraphSnapshot snap = snapPool.size > 0 ? snapPool.pop() : new GraphSnapshot();
        fillSnapshot(snap, graph, team);
        graphCache.put(graph, snap);
        activeSnaps.add(snap);
        hotSnap = snap;
        return snap;
    }

    private static void fillSnapshot(GraphSnapshot snap, PowerGraph graph, Team team) {
        snap.graph = graph;
        snap.team = team;
        int rollCount = 0;
        boolean hasVoid = false;

        Seq<Building> all = graph.all;
        for (int k = 0, n = all.size; k < n; k++) {
            Building b = all.get(k);
            if (b.team != team) continue;
            if (b.block instanceof RollGenerator) {
                rollCount++;
            } else if (b.block instanceof PowerVoid) {
                hasVoid = true;
                break;
            }
        }

        snap.rollCount = rollCount;
        snap.hasPowerVoid = hasVoid;
        if (hasVoid) {
            snap.stored = 0f;
            snap.changed = 0f;
        } else {
            snap.stored = graph.getBatteryStored();
            snap.changed = graph.getLastScaledPowerIn() - graph.getLastScaledPowerOut();
        }
    }

    /**
     * Percentage of stored power used for base power generation per second
     */
    public float powerStoredProductionPercentage = 0.01f;
    /**
     * Percentage of power change used for additional power generation
     */
    public float powerChangedProductionPercentage = 0.05f;
    /**
     * Speed of warmup animation transition
     */
    public float warmupSpeed = 0.1f;


    /**
     * Constructor for RollGenerator block
     * @param name The name identifier for this block
     */
    public RollGenerator(String name) {
        super(name);
        registerCacheHooks();
        // Basic properties setup
        update = true;           // Needs updating
        solid = true;            // Is solid
        hasPower = true;         // Requires power module
        outputsPower = true;     // Outputs power
        consumesPower = true;
        size = 3;                // Size of the block
        health = 800;            // Health points
        envEnabled = Env.any;    // Effective in any environment
        configurable = false;    // Not configurable
        saveConfig = false;      // Don't save configuration
        displayFlow = false;     // Don't display flow
        drawArrow = false;       // Don't draw arrow
        consumePowerDynamic((entity) -> ((RollGeneratorBuild) entity).getPowerConsumptionPerTick()).optional(false, false);

    }

    /**
     * Sets up statistics for the block
     */
    @Override
    public void setStats() {
        super.setStats();
        stats.add(Stat.productionTime, "1s");
    }

    /**
     * Sets up status bars for the block
     */
    @Override
    public void setBars() {
        super.setBars();

        // Add power status bar
        addBar("power", (RollGeneratorBuild entity) -> new Bar(() ->
                Core.bundle.format("bar.power1", Strings.fixed((entity.currentPowerProduction * 60 * entity.timeScale()), 1)),
                () -> Pal.powerBar,
                () -> entity.roll > 0 ? entity.currentPowerProduction / entity.roll : 0f));
    }

    /**
     * Building class for RollGenerator
     * Manages dynamic power generation based on network conditions
     */
    public class RollGeneratorBuild extends GeneratorBuild {
        /** Current power production rate */
        private float currentPowerProduction = 0f;
        /** Maximum allowed power generation */
        private float maxPowerGeneration = 0f;
        /** Previous power production value for smooth transitions */
        private float lastCurrentPowerProduction = 0f;
        private float warmupProgress = 0f;
        private float roll = 0f;

        /**
         * Updates the tile each frame
         * Calculates dynamic power generation based on network conditions
         */
        @Override
        public void updateTile() {
            // 提前 return 前必须归零:currentPowerProduction 是上一帧缓存,
            // getPowerProduction() 无门控直接返回它——禁用/PowerVoid 后若不归零,幽灵供电会持续进入电网;
            // 该值还会随存档读写（见本类 write/read），读档后直接成为电网看到的初值。
            // 注:断电不等于停止 updateTile（引擎只在 !enabled && block.noUpdateDisabled 时才跳过），
            // 所以只需覆盖 enabled 与 PowerVoid 这两个显式出口。
            if (!enabled || power == null || power.graph == null) {
                currentPowerProduction = 0f;
                return;
            }

            // 按 (PowerGraph, Team) 每帧共享一次快照: 将大量利滚利同网时的 O(R*(G+B)) 降至 O(G+B+R)
            GraphSnapshot snap = getGraphSnapshot(power.graph, team);
            if (snap.hasPowerVoid) {
                currentPowerProduction = 0f;
                return;
            }

            lastCurrentPowerProduction = (Float.isFinite(currentPowerProduction) && currentPowerProduction > 0f)
                    ? currentPowerProduction : 0f;
            if (!Float.isFinite(maxPowerGeneration) || maxPowerGeneration < 0f) {
                maxPowerGeneration = 0f;
            }
            currentPowerProduction = 0f;

            float changed = snap.changed;
            roll = snap.stored * powerStoredProductionPercentage * INV_60 +
                    changed * powerChangedProductionPercentage;

            float add = roll * 60f;
            if (changed < 0.01f * add && maxPowerGeneration <= roll) {
                maxPowerGeneration += Time.delta * INV_60;
            } else if (changed > 0.02f * add && changed >= 0f) {
                // 等价于原 Interval(0) 在触发后立即 clear() 的语义（仅在开局首秒内跳过，避免每实例分配 Interval + float[1]）
                if (Time.time >= 60f || Time.time < 0f) {
                    int rollCount = snap.rollCount;
                    if (maxPowerGeneration > 0f && rollCount > 0) {
                        // 乘以 Time.delta * INV_60 使回调速率按秒平滑收敛，消除高帧率放大与单帧打穿归零
                        maxPowerGeneration -= (changed - 0.015f * add) / rollCount * warmupProgress * Time.delta * INV_60;
                    }
                    if (maxPowerGeneration < 0f) {
                        maxPowerGeneration = 0f;
                    }
                }
            }

            // Update warmup progress（钳制下限为 0：电网亏电时只降产停发，不反向倒抽电网加剧雪崩）
            float target = Math.max(0f, Math.min(roll, maxPowerGeneration));
            warmupProgress = Mathf.approachDelta(warmupProgress, target > 0f ? 1f : 0f, warmupSpeed);

            // Calculate new power generation: 以固定响应率平滑逼近 target，避免 warmupProgress 归零时把
            // lastCurrentPowerProduction 永久锁死在非零值（幽灵发电）
            currentPowerProduction = Math.max(0f, Mathf.lerpDelta(lastCurrentPowerProduction, target, warmupSpeed));
            if (target <= 0f && currentPowerProduction < 1e-4f) {
                currentPowerProduction = 0f;
            }
        }

        /**
         * Gets the current power production amount
         * @return Power production in power units per tick
         */
        @Override
        public float getPowerProduction() {
            // Return current power generation
            return (currentPowerProduction > 0f) ? currentPowerProduction : 0f;
        }

        /**
         * Gets the power consumption per tick
         * @return Negative power consumption when producing power
         */
        public float getPowerConsumptionPerTick() {
            return (currentPowerProduction < 0f) ? -currentPowerProduction : 0f;
        }

        /**
         * Gets the save version for this building
         * @return The version number
         */
        @Override
        public byte version() {
            return 8;
        }

        /**
         * Gets the warmup progress for animations
         * @return Warmup progress from 0 to 1
         */
        @Override
        public float warmup() {
            return warmupProgress;
        }

        /**
         * Draws the building and visual effects
         */
        @Override
        public void draw() {
            super.draw();

            // Draw generation effect
            if (enabled && currentPowerProduction > 0f) {
                Draw.color(EFFECT_COLOR);
                Lines.stroke(0.8f);
                Lines.circle(x, y, 3f + Mathf.absin(Time.time, 10f, 1f));
                Draw.reset();
            }
        }

        /**
         * Called when proximity changes
         */
        @Override
        public void onProximityUpdate() {
            if (power != null) {
                power.status = 1;
            }
            super.onProximityUpdate();
        }

        /**
         * Provides sensor access to power network data
         * @param sensor The sensor type to query
         * @return The requested sensor value
         */
        @Override
        public double sense(LAccess sensor) {
            if (power != null && power.graph != null) {
                if (sensor == LAccess.powerNetStored) return power.graph.getBatteryStored();
                if (sensor == LAccess.powerNetCapacity) return power.graph.getTotalBatteryCapacity();
            }
            return super.sense(sensor);
        }

        /**
         * Writes building data to save a file
         * @param write The writer object
         */
        @Override
        public void write(Writes write) {
            super.write(write);
            write.f(currentPowerProduction);
            write.f(maxPowerGeneration);
            write.f(lastCurrentPowerProduction);
            write.f(warmupProgress);
        }

        /**
         * Reads building data from a save file
         * @param read The reader object
         * @param revision The save revision
         */
        @Override
        public void read(Reads read, byte revision) {
            super.read(read, revision);
            currentPowerProduction = read.f();
            maxPowerGeneration = read.f();
            lastCurrentPowerProduction = read.f();
            if (!Float.isFinite(currentPowerProduction) || currentPowerProduction < 0f) currentPowerProduction = 0f;
            if (!Float.isFinite(maxPowerGeneration) || maxPowerGeneration < 0f) maxPowerGeneration = 0f;
            if (!Float.isFinite(lastCurrentPowerProduction) || lastCurrentPowerProduction < 0f) lastCurrentPowerProduction = 0f;
            if (revision >= 8) {
                warmupProgress = read.f();
                if (!Float.isFinite(warmupProgress)) warmupProgress = 0f;
                warmupProgress = Mathf.clamp(warmupProgress, 0f, 1f);
            } else {
                warmupProgress = currentPowerProduction > 0f ? 1f : 0f;
            }
        }
    }
}
