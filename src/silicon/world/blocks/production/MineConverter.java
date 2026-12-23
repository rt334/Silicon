package silicon.world.blocks.production;

import arc.Core;
import arc.Events;
import arc.math.Mathf;
import arc.scene.ui.layout.Table;
import arc.struct.EnumSet;
import arc.struct.ObjectFloatMap;
import arc.struct.Seq;
import arc.util.Strings;
import arc.util.Time;
import arc.util.io.Reads;
import arc.util.io.Writes;
import mindustry.game.EventType;
import mindustry.gen.Building;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Player;
import mindustry.gen.Sounds;
import mindustry.graphics.Pal;
import mindustry.type.Item;
import mindustry.ui.Bar;
import mindustry.world.blocks.ItemSelection;
import mindustry.world.blocks.production.Drill;
import mindustry.world.meta.BlockFlag;
import mindustry.world.meta.Stat;
import mindustry.world.meta.Stats;
import silicon.util.SiliconLog;
import silicon.world.blocks.FrameBlock;
import silicon.world.meta.StatValues;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import static mindustry.Vars.*;
import static mindustry.content.Blocks.blastDrill;
import static silicon.Vars.costs;

public class MineConverter extends FrameBlock {
    private static final float RECOUNT_INTERVAL = 60f * 5f;

    public float craftTime = 60;
    public float consumeTime = 60;
    public float consumptionMultiples = 0.1f;
    private static long lastCostsWorldChange = -1;
    private static float lastRecountTime = -RECOUNT_INTERVAL;
    private static boolean costsDirty = true;
    final Seq<StatValues.ScaledItem> scaled = new Seq<>();

    // The world costs must be identical on every machine, otherwise the host and the other
    // players show different bars/selection lists and even simulate the machine differently.
    // They are therefore computed once on the server (which has the authoritative world) and
    // broadcast to every client; clients only use the received data.
    private static MineConverter instance;
    private static boolean costsSynced = false; // true once authoritative costs arrived from the server
    private static boolean networkingInitialized, clientHandlerRegistered, serverHandlerRegistered;
    private static final ObjectFloatMap<String> costsReqCooldowns = new ObjectFloatMap<>();
    private static final float COSTS_REQ_COOLDOWN_TICKS = 60f;
    private static byte[] cachedCostsPayload = null;

    public static final String costsPacket = "silicon-mine-converter-costs";
    public static final String costsRequestPacket = "silicon-mine-converter-costs-request";

    public MineConverter(String name) {
        super(name);
        configurable = true;
        update = true;
        solid = true;
        hasItems = true;
        ambientSound = Sounds.loopMachine;
        sync = true;
        ambientSoundVolume = 0.03f;
        flags = EnumSet.of(BlockFlag.factory);
        drawArrow = false;
        saveConfig = true;
        selectionRows = 6;
        selectionColumns = 6;

        instance = this;

        // A new map must never inherit the previous map's mineral costs or the item the player
        // last picked (Block.lastConfig would otherwise be applied to newly placed converters).
        // The server immediately recomputes and pushes the fresh data to every client.
        Events.on(EventType.WorldLoadEvent.class, e -> onWorldLoad());
        Events.on(EventType.ResetEvent.class, e -> clearCosts());

        config(Item.class, (MineConverterBuild b, Item item) -> {
            // 不再直接丢弃已在炉内扣除库存的 b.consume，允许其融完当前周期再按新 craft 重新挑选
            b.craft = item;
        });
        configClear((MineConverterBuild b) -> b.craft = null);
    }

    /** Registers the multiplayer hooks; safe to call from the mod's init(). */
    public static void initNetworking() {
        if (networkingInitialized) return;
        networkingInitialized = true;

        if (netServer != null) registerServerHandler();
        if (netClient != null) registerClientHandler();

        // players joining mid-game need the current costs immediately
        Events.on(EventType.PlayerJoin.class, e -> {
            if (net.server()) sendCostsTo(e.player);
        });
    }

    private static void registerServerHandler() {
        if (serverHandlerRegistered) return;
        serverHandlerRegistered = true;
        netServer.addBinaryPacketHandler(costsRequestPacket, (player, data) -> {
            if (player == null) return;
            if (costsReqCooldowns.size > 256) costsReqCooldowns.clear();
            String key = player.uuid();
            if (key == null || key.isEmpty()) key = String.valueOf(player.id);
            float now = Time.time;
            float last = costsReqCooldowns.get(key, Float.NEGATIVE_INFINITY);
            if (now >= last && now - last < COSTS_REQ_COOLDOWN_TICKS) return;
            costsReqCooldowns.put(key, now);
            sendCostsTo(player);
        });
    }

    private static void registerClientHandler() {
        if (clientHandlerRegistered) return;
        clientHandlerRegistered = true;
        netClient.addBinaryPacketHandler(costsPacket, MineConverter::applyCosts);
    }

    /** Called when a new world loads; discards everything derived from the previous map. */
    void onWorldLoad() {
        if (netServer != null) registerServerHandler(); // dedicated servers may not have netServer at mod init
        if (netClient != null) registerClientHandler(); // clients may not have netClient at mod init
        lastConfig = null; // forget the previous map's selected item
        clearCosts();
        costsSynced = false;
        if (net.server()) {
            // The server recomputes for the new map and pushes the fresh data (even an empty
            // result must be broadcast so clients stop using their local fallback).
            countWorldCosts(true);
            broadcastCosts();
            setStats();
        } else if (net.client()) {
            // 客机加载完新地图后主动向服务端请求当前权威成本，覆盖 PlayerJoin/广播早于 WorldLoadEvent 到达的竞态
            Call.serverBinaryPacketReliable(costsRequestPacket, new byte[0]);
        } else {
            // 单人模式在加载地图时立即计算，确保未建转换器前图鉴换算表与 itemFilter 已就绪
            countWorldCosts(true);
            setStats();
        }
    }

    static void clearCosts() {
        if (instance != null) {
            for (Item i : costs.keys()) {
                if (i != null && i.id >= 0 && i.id < instance.itemFilter.length) {
                    instance.itemFilter[i.id] = false;
                }
            }
            instance.scaled.clear();
        }
        costs.clear();
        cachedCostsPayload = null;
        costsReqCooldowns.clear();
        lastCostsWorldChange = -1;
        lastRecountTime = -RECOUNT_INTERVAL;
        costsDirty = true;
    }

    @Override
    public void setBars() {
        super.setBars();
        addBar("mine-progress", (MineConverterBuild b) -> new Bar(
                () -> Core.bundle.get("bar.mine-progress"),
                () -> Pal.accent,
                () -> b.consume != null && consumeTime > 0f ? Math.min(b.consumeProgress / consumeTime, 1f) : 0f)
        );
        addBar("craft-progress", (MineConverterBuild b) -> new Bar(
                () -> {
                    if (b.craft != null) {
                        float divisor = costs.get(b.craft, 0) * (1 + consumptionMultiples);
                        return divisor > 0 ? Core.bundle.format("bar.craft-progress",
                                Strings.fixed(b.craftValue / divisor, 1),
                                Strings.fixed(b.mineValue / divisor, 1)) : Core.bundle.get("bar.craft-progress.waiting");
                    }
                    return Core.bundle.get("bar.craft-progress.waiting");
                },
                () -> Pal.powerBar,
                () -> {
                    if (b.craft != null) {
                        float divisor = costs.get(b.craft, 0) * (1 + consumptionMultiples);
                        return divisor > 0 ? Math.min(b.craftValue / divisor, 1f) : 0f;
                    }
                    return 0f;
                })
        );
    }

    @Override
    public void setStats() {
        stats = new Stats();
        super.setStats();
        stats.add(Stat.productionTime, Strings.autoFixed(craftTime / 60f, 2) + "s");
        stats.add(silicon.world.meta.Stat.itemsScaled, StatValues.itemsScaled(false, scaled));
    }

    /** Recomputes the map's mineral costs from the current world; returns whether they changed. */
    public boolean countWorldCosts() {
        return countWorldCosts(false);
    }

    /**
     * Recomputes the map's mineral costs from the current world; returns whether they changed.
     * When {@code force} is false, tileChanges-driven rescans are throttled to avoid full-map scans
     * on every placed or destroyed block during gameplay.
     */
    public boolean countWorldCosts(boolean force) {
        if (world == null || world.tiles == null) return false;
        if (!force) {
            if (!costsDirty && lastCostsWorldChange == world.tileChanges) return false;
            if (!costsDirty && Time.time - lastRecountTime < RECOUNT_INTERVAL && Time.time >= lastRecountTime) {
                return false;
            }
        }
        costsDirty = false;
        lastCostsWorldChange = world.tileChanges;
        lastRecountTime = Time.time;

        ObjectFloatMap<Item> oldCosts = new ObjectFloatMap<>(costs);
        for (Item i : oldCosts.keys()) {
            if (i != null && i.id >= 0 && i.id < itemFilter.length) {
                itemFilter[i.id] = false;
            }
        }
        costs.clear();
        world.tiles.eachTile(tile -> {
            Item drop = tile.drop();
            if (drop == null) drop = tile.wallDrop();
            if (drop == null) return;
            costs.increment(drop, 0f, 1f);
        });
        ObjectFloatMap<Item> newCosts = new ObjectFloatMap<>();
        Drill drill = blastDrill instanceof Drill d ? d : null;
        costs.each((o) -> {
            if (o.value <= 0f) return;
            float drillTime = drill != null ? drill.getDrillTime(o.key) : 1f;
            float cost = 1e4f / o.value * drillTime;
            if (Float.isFinite(cost) && cost > 0f) {
                newCosts.put(o.key, cost);
            }
        });
        costs.clear();
        newCosts.each((o) -> costs.put(o.key, o.value));
        for (Item i : costs.keys()) {
            if (i != null && i.id >= 0 && i.id < itemFilter.length) {
                itemFilter[i.id] = true;
            }
        }
        rebuildScaled();
        cachedCostsPayload = null;
        boolean changed = !oldCosts.equals(costs);
        if (changed) SiliconLog.info("Recount the number of minerals");
        return changed;
    }

    /** Rebuilds the scaled display values (used by the stats screen) from the current costs. */
    void rebuildScaled() {
        scaled.clear();
        float max = 0f;
        for (ObjectFloatMap.Entry<Item> entry : costs.entries()) {
            if (Float.isFinite(entry.value) && entry.value > max) {
                max = entry.value;
            }
        }
        if (max > 0f) {
            for (ObjectFloatMap.Entry<Item> entry : costs.entries()) {
                if (entry.key != null && Float.isFinite(entry.value) && entry.value > 0f) {
                    scaled.add(new StatValues.ScaledItem(entry.key, max / entry.value));
                }
            }
            scaled.sort((a, b) -> {
                int cmp = Float.compare(a.amount, b.amount);
                return cmp != 0 ? cmp : Short.compare(a.item.id, b.item.id);
            });
        }
    }

    // ---------- multiplayer: world costs are computed on the server and broadcast ----------

    /** Serializes the current world costs into a small binary payload. */
    public static byte[] serializeCosts() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(costs.size);
            for (Item item : costs.keys()) {
                out.writeShort(item.id);
                out.writeFloat(costs.get(item, 0));
            }
        } catch (IOException e) {
            SiliconLog.info("Failed to serialize world costs: " + e);
        }
        return bytes.toByteArray();
    }

    /** Applies the authoritative world costs received from the server. */
    public static void applyCosts(byte[] data) {
        if (data == null || data.length < 4) return;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
            int n = in.readInt();
            if (n < 0 || n > 2048) return; // sanity check
            ObjectFloatMap<Item> map = new ObjectFloatMap<>();
            for (int i = 0; i < n; i++) {
                short id = in.readShort();
                float value = in.readFloat();
                if (id >= 0 && id < content.items().size) {
                    Item item = content.items().get(id);
                    if (item != null && Float.isFinite(value) && value > 0f) {
                        map.put(item, value);
                    }
                }
            }
            MineConverter mc = instance;
            for (Item i : costs.keys()) {
                if (mc != null && i != null && i.id >= 0 && i.id < mc.itemFilter.length) {
                    mc.itemFilter[i.id] = false;
                }
            }
            costs.clear();
            map.each((entry) -> costs.put(entry.key, entry.value));
            if (mc != null) {
                for (Item i : costs.keys()) {
                    if (i != null && i.id >= 0 && i.id < mc.itemFilter.length) {
                        mc.itemFilter[i.id] = true;
                    }
                }
                mc.rebuildScaled();
                mc.setStats();
            }
            costsSynced = true;
            costsDirty = false;
            lastCostsWorldChange = world != null ? world.tileChanges : -1;
            lastRecountTime = Time.time;
        } catch (Exception e) {
            SiliconLog.info("Failed to apply world costs: " + e);
        }
    }

    /** Sends the current world costs to every connected client (server side only). */
    public static void broadcastCosts() {
        if (!net.server()) return;
        byte[] data = getSerializedCosts();
        for (Player p : Groups.player) {
            if (p.con != null) Call.clientBinaryPacketReliable(p.con, costsPacket, data);
        }
    }

    /** Sends the current world costs to one player (server side only). */
    public static void sendCostsTo(Player p) {
        if (!net.server() || p == null) return;
        if (costsDirty && instance != null) {
            instance.countWorldCosts(true);
        }
        if (p.con != null) {
            Call.clientBinaryPacketReliable(p.con, costsPacket, getSerializedCosts());
        }
    }

    private static byte[] getSerializedCosts() {
        byte[] cached = cachedCostsPayload;
        if (cached == null) {
            cached = serializeCosts();
            cachedCostsPayload = cached;
        }
        return cached;
    }

    public class MineConverterBuild extends FrameBuild {
        public float mineValue = 0;
        public float consumeProgress = 0;
        public float craftValue = 0;
        public float warmup;
        public Item craft = null, consume = null;
        public int lastChange;
        private float animProgress = 0f;

        private boolean hasValidInput() {
            if (items.empty()) return false;
            for (int i = 0, len = items.length(); i < len; i++) {
                if (items.get(i) <= 0) continue;
                Item item = content.item(i);
                if (item != null && item != craft && costs.get(item, 0f) > 0f) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public void updateTile() {
            super.updateTile();
            if (!enabled) {
                warmup = Mathf.approachDelta(warmup, 0f, 0.05f);
                animProgress += Time.delta * warmup;
                return;
            }

            if (lastCostsWorldChange != world.tileChanges) {
                if (net.server()) {
                    // authoritative: recompute on the server (throttled) and push to every client
                    if (countWorldCosts(false)) {
                        broadcastCosts();
                        block.setStats();
                    }
                } else if (!net.client() || !costsSynced) {
                    // single-player or client that hasn't received server data yet
                    if (countWorldCosts(false)) block.setStats();
                }
                if (lastCostsWorldChange == world.tileChanges) {
                    lastChange = world.tileChanges;
                }
            }
            if (costsDirty && (net.server() || !net.client() || !costsSynced)) {
                if (countWorldCosts(true)) {
                    if (net.server()) broadcastCosts();
                    block.setStats();
                }
            }

            if (craft == null) {
                warmup = Mathf.approachDelta(warmup, 0f, 0.05f);
                animProgress += Time.delta * warmup;
                return;
            }

            float c = costs.get(craft, 0f) * (1f + consumptionMultiples);
            if (c <= 0f) {
                warmup = Mathf.approachDelta(warmup, 0f, 0.05f);
                animProgress += Time.delta * warmup;
                return;
            }

            if (items.get(craft) >= itemCapacity) {
                dump(craft);
                warmup = Mathf.approachDelta(warmup, 0f, 0.05f);
                animProgress += Time.delta * warmup;
                return;
            }

            boolean active = false;
            float ed = edelta();

            // 消耗阶段：仅在目标有效、未满仓且 mineValue 不足单份产物成本时吸纳新原料，避免空囤与满仓吞矿
            if (consume == null && mineValue < c && ed > 0f) {
                consumeProgress = 0f;
                for (int i = 0, len = items.length(); i < len; i++) {
                    int count = items.get(i);
                    if (count <= 0) continue;
                    Item item = content.item(i);
                    if (item != null && item != craft && costs.get(item, 0f) > 0f
                            && (consume == null || count > items.get(consume))) {
                        consume = item;
                    }
                }
                if (consume != null) {
                    items.remove(consume, 1);
                }
            }

            if (consume != null) {
                float itemCost = costs.get(consume, 0f);
                if (itemCost <= 0f) {
                    // 矿脉被修改导致当前消耗物已无价值，立即释放槽位
                    consume = null;
                    consumeProgress = 0f;
                } else if (ed > 0f) {
                    float remaining = consumeTime - consumeProgress;
                    float step = Math.min(ed, remaining);
                    if (step > 0f) {
                        consumeProgress += step;
                        mineValue += itemCost * (step / consumeTime);
                        active = true;
                    }
                    if (consumeProgress >= consumeTime - 1e-4f) {
                        consume = null;
                        consumeProgress = 0f;
                    }
                }
            }

            // 制作阶段：将 mineValue 转化为 craftValue 并在达标时产出 1 个目标矿物
            if (craftValue >= c) {
                craftValue -= c;
                items.add(craft, 1);
                active = true;
            }
            if (mineValue > 0f && ed > 0f && items.get(craft) < itemCapacity) {
                float del = Math.min(mineValue, c / craftTime * ed);
                if (del > 0f) {
                    mineValue -= del;
                    craftValue += del;
                    active = true;
                }
            }

            warmup = Mathf.approachDelta(warmup, active ? 1f : 0f, 0.05f);
            animProgress += (ed > 0f ? ed : Time.delta) * warmup;

            dump(craft);
        }

        @Override
        protected int frameIndex() {
            return Mathf.mod((int) (animProgress * frameTime / 60f), frame);
        }

        @Override
        public float warmup() {
            return warmup;
        }

        @Override
        public void buildConfiguration(Table table) {
            if (costsDirty && (net.server() || !net.client() || !costsSynced)) {
                countWorldCosts(true);
            }
            Seq<Item> available = costs.keys().toSeq();
            available.sort((a, b) -> Short.compare(a.id, b.id));
            ItemSelection.buildTable(MineConverter.this, table, available,
                    () -> craft, this::configure, selectionRows, selectionColumns);
        }

        @Override
        public boolean acceptItem(Building source, Item item) {
            return item != null && craft != item && costs.get(item, 0f) > 0f
                    && !(source instanceof MineConverterBuild && source != self())
                    && super.acceptItem(source, item);
        }

        @Override
        public boolean shouldConsume() {
            if (craft == null) return false;
            float c = costs.get(craft, 0f) * (1f + consumptionMultiples);
            if (c <= 0f || items.get(craft) >= itemCapacity) return false;
            return consume != null || mineValue > 0f || craftValue >= c || hasValidInput();
        }

        @Override
        public Item config() {
            return craft;
        }

        @Override
        public byte version() {
            return 2;
        }

        @Override
        public void drawSelect() {
            super.drawSelect();
            drawItemSelection(craft);
        }


        /**
         * Writes building data to save a file
         *
         * @param write The writer object
         */
        @Override
        public void write(Writes write) {
            super.write(write);
            write.f(mineValue);
            write.f(craftValue);
            write.f(consumeProgress);
            write.f(warmup);
            write.s(craft == null ? -1 : craft.id);
            write.s(consume == null ? -1 : consume.id);
        }

        /**
         * Reads building data from a save file
         *
         * @param read     The reader object
         * @param revision The save revision
         */
        @Override
        public void read(Reads read, byte revision) {
            super.read(read, revision);
            mineValue = read.f();
            craftValue = read.f();
            consumeProgress = read.f();
            warmup = read.f();
            if (!Float.isFinite(mineValue) || mineValue < 0f) mineValue = 0f;
            if (!Float.isFinite(craftValue) || craftValue < 0f) craftValue = 0f;
            if (!Float.isFinite(consumeProgress) || consumeProgress < 0f) consumeProgress = 0f;
            if (!Float.isFinite(warmup) || warmup < 0f) warmup = 0f;
            short craftId = read.s();
            craft = (craftId >= 0 && craftId < content.items().size) ? content.items().get(craftId) : null;
            short consumeId = read.s();
            consume = (consumeId >= 0 && consumeId < content.items().size) ? content.items().get(consumeId) : null;
        }
    }
}
