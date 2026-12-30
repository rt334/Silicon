package silicon.world.blocks.power;

import arc.Core;
import arc.func.Boolf;
import arc.func.Cons;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.math.Mathf;
import arc.math.geom.Point2;
import arc.struct.Seq;
import arc.util.*;
import arc.util.io.Reads;
import arc.util.io.Writes;
import mindustry.core.Renderer;
import mindustry.core.UI;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.graphics.Layer;
import mindustry.graphics.Pal;
import mindustry.io.TypeIO;
import mindustry.logic.LAccess;
import mindustry.ui.Bar;
import mindustry.world.Edges;
import mindustry.world.Tile;
import mindustry.world.blocks.power.BeamNode;
import mindustry.world.blocks.power.PowerGenerator;
import mindustry.world.blocks.power.PowerNode;
import mindustry.world.blocks.sandbox.PowerVoid;
import mindustry.world.meta.Env;
import mindustry.world.meta.Stat;
import mindustry.world.meta.StatUnit;
import silicon.util.SiliconLog;

import java.util.concurrent.atomic.AtomicBoolean;

import static silicon.Vars.*;

/**
 * PowerProtector - A block that protects the power network when power drops to 0,
 * locks power >= 1, exits protection after 5 minutes or after 30 seconds of
 * continuous power growth, records spent power, and enters recovery mode after exiting.
 */
public class PowerProtector extends PowerGenerator {
    /**
     * Protection time in ticks (5 minutes)
     */
    public float protectionTime = 5 * 60 * 60f;
    /**
     * Time required for continuous power growth to exit protection (30 seconds)
     */
    public float exitGrowthTime = 30 * 60f;
    /**
     * Recovery rate per second (0.1%)
     */
    public float secondRecoveryRate = 0.001f;
    /**
     * Speed of warmup animation transition
     */
    public float warmupSpeed = 0.1f;

    /**
     * Constructor for PowerProtector
     * Sets up basic properties for the block
     */
    public PowerProtector(String name) {
        super(name);
        // Basic properties setup
        update = true;           // Needs updating
        solid = true;            // Is solid
        consumesPower = true;
        outputsPower = true;     // Outputs power
        size = 2;                // Size of the block
        health = 600;            // Health points
        envEnabled = Env.any;    // Effective in any environment
        configurable = false;    // Not configurable
        saveConfig = false;      // Don't save configuration
        displayFlow = false;     // Don't display flow
        drawArrow = false;  // Don't draw arrow
        // 禁止超速穹顶缩放：PowerGraph 注入/抽取按 timeScale 放大，而电网净变化记账基于 1x
        canOverdrive = false;
        consumePowerDynamic((entity) -> ((PowerProtectorBuild) entity).tickRPower).optional(false, false);
    }

    /**
     * Sets up statistics for the block
     */
    @Override
    public void setStats() {
        super.setStats();
        stats.add(Stat.repairTime, protectionTime / (60 * 60), StatUnit.minutes);
    }

    /**
     * Sets up status bars for the block
     */
    @Override
    public void setBars() {
        super.setBars();
        addBar("power", (PowerProtectorBuild entity) -> new Bar(() ->
                Core.bundle.format("bar.power1", entity.status == 1 ?
                        Strings.fixed(entity.getPowerProduction() * 60 * entity.timeScale(), 1) :
                        Strings.fixed(entity.tickRPower * 60 * entity.timeScale() * entity.repayStatus(), 1)),
                () -> Pal.powerBar,
                () -> entity.status == 1 ? 1f : entity.status == -1 ? entity.repayStatus() : 0f));

        addBar("spent-power", (PowerProtectorBuild entity) -> new Bar(
                () -> Core.bundle.format("bar.spent-power", UI.formatAmount((long) (entity.totalSpentPower))),
                () -> Pal.powerBar,
                () -> entity.recoveryInitialDebt > 0d
                        ? Mathf.clamp((float) (entity.totalSpentPower / entity.recoveryInitialDebt))
                        : (entity.totalSpentPower > 0d ? 1f : 0f)
        ));

        addBar("protection", (PowerProtectorBuild entity) -> new Bar(
                () -> entity.isInRecoveryMode() ? Core.bundle.get("block.silicon-power-protector.recovery") :
                        entity.isError() ? Core.bundle.get("block.silicon-power-protector.error") :
                                entity.isInProtectionMode() ? Core.bundle.get("block.silicon-power-protector.protection")
                                        + " (" + UI.formatTime(Math.max(0f, protectionTime - entity.protectionTimer)) + ")" :
                                        Core.bundle.get("block.silicon-power-protector.normal"),
                () -> entity.isInRecoveryMode() ? Color.orange : entity.isError() ? Color.red :
                        entity.isInProtectionMode() ? Color.green : Color.white,
                () -> entity.isInProtectionMode() ? Mathf.clamp(1f - entity.protectionTimer / Math.max(protectionTime, 1f)) :
                        entity.isInRecoveryMode() && entity.recoveryInitialDebt > 0d
                                ? Mathf.clamp((float) (entity.totalSpentPower / entity.recoveryInitialDebt)) : 1f)
        );
    }

    @Override
    public boolean canBreak(Tile tile) {
        return tile.build instanceof PowerProtectorBuild b && b.status == 0;
    }

    @Override
    public boolean canPlaceOn(Tile tile, Team team, int rotation) {
        AtomicBoolean canPlace = new AtomicBoolean(true);
        PowerNode.getNodeLinks(tile, this, team, other -> {
            if (!canPlace.get() || other == null || other.power == null || other.power.graph == null) return;
            Seq<Building> consumers = other.power.graph.consumers;
            for (int i = 0; i < consumers.size; i++) {
                if (consumers.items[i] instanceof PowerProtectorBuild) {
                    canPlace.set(false);
                    return;
                }
            }
        });
        if (!canPlace.get()) return false;
        BeamNode.getNodeLinks(tile, this, team, other -> {
            if (!canPlace.get() || other == null || other.power == null || other.power.graph == null) return;
            Seq<Building> consumers = other.power.graph.consumers;
            for (int i = 0; i < consumers.size; i++) {
                if (consumers.items[i] instanceof PowerProtectorBuild) {
                    canPlace.set(false);
                    return;
                }
            }
        });
        if (!canPlace.get()) return false;
        for (Point2 p : Edges.getEdges(size)) {
            Tile t = tile.nearby(p);
            if (t != null && t.build != null && t.build.team == team
                    && t.build.power != null && t.build.power.graph != null) {
                Seq<Building> consumers = t.build.power.graph.consumers;
                for (int i = 0; i < consumers.size; i++) {
                    if (consumers.items[i] instanceof PowerProtectorBuild) {
                        return false;
                    }
                }
            }
        }

        return canPlace.get();
    }

    @Override
    public void drawPlace(int x, int y, int rotation, boolean valid) {
        super.drawPlace(x, y, rotation, valid);
    }

    /**
     * Internal building class for PowerProtector
     */
    public class PowerProtectorBuild extends GeneratorBuild {
        /** 恢复期自动寻路连线节流计时（避免无可用电力节点时每帧全队扫建筑排序） */
        private float linkRetryTimer = 0f;
        private byte status = 0;
        private float protectionTimer = 0f;
        private float growthTimer = 0f;
        private double totalSpentPower = 0f;
        private double recoveryInitialDebt = 0d;
        private float tickPPower = 0f;
        private float lastTickPPower = 0f;
        private double rPowerPrincipal = 0f;
        private float tickRPower = 0f;
        private float lastTickRPower = 0f;
        private boolean error = false;
        private Building node = null;
        /** 当前 node 是否为恢复期临时自动连线（仅临时连接在恢复完成时才自动断开，避免误断玩家自带节点） */
        private boolean tempLinked = false;
        /** 读档后延迟解析的节点位置（避免按格序读取时目标建筑尚未创建导致临时连线丢失） */
        private int pendingNodePos = -1;

        /**
         * Updates the tile every frame
         */
        @Override
        public void updateTile() {
            if (power == null || power.graph == null) {
                tickPPower = 0f;
                lastTickPPower = 0f;
                tickRPower = 0f;
                lastTickRPower = 0f;
                return;
            }
            if (pendingNodePos != -1 && mindustry.Vars.world != null) {
                Building resolved = mindustry.Vars.world.build(pendingNodePos);
                pendingNodePos = -1;
                if (resolved != null && resolved.isValid() && resolved.team == team) {
                    node = resolved;
                } else {
                    node = null;
                    tempLinked = false;
                }
            }
            {
                // #23 保护/恢复期间免疫外部关停（开关方块、逻辑控制等）：
                // 被关停会把 status 清零进入空闲态，进而可被直接拆除
                if (isInProtectionMode() || isInRecoveryMode()) {
                    if (!enabled) enabled = true;
                }
                if (!enabled && status == 0) {
                    tickPPower = 0f;
                    lastTickPPower = 0f;
                    tickRPower = 0f;
                    lastTickRPower = 0f;
                    return;
                }
                if (!enabled && status != 0) { status = 0; }
                boolean hasOtherProtector = false;
                boolean hasPowerVoid = false;
                Seq<Building> all = power.graph.all;
                for (int i = 0; i < all.size; i++) {
                    Building b = all.items[i];
                    if (b == self()) continue;
                    if (b instanceof PowerProtectorBuild) {
                        hasOtherProtector = true;
                        break;
                    }
                    if (b.block instanceof PowerVoid) {
                        hasPowerVoid = true;
                    }
                }
                if (hasOtherProtector) {
                    error = true;
                    tickPPower = 0f;
                    lastTickPPower = 0f;
                    tickRPower = 0f;
                    lastTickRPower = 0f;
                    return;
                }
                error = false;
                if (hasPowerVoid) {
                    tickPPower = 0f;
                    lastTickPPower = 0f;
                    tickRPower = 0f;
                    lastTickRPower = 0f;
                    return;
                }
            }

            // Check if we should enter protection mode (when power is 0 or negative)
            if (status == 0 && powerStored.get(self()) <= Mathf.FLOAT_ROUNDING_ERROR &&
                    power.graph.all.size > 0 && powerChanged.get(self()) < 0f && powerCapacity.get(self()) > 0 && !error) {
                enterProtectionMode();
            }

            // Handle protection mode
            if (status == 1) {
                handleProtectionMode();

                // Exit conditions for protection mode:
                // 1. After 5 minutes have passed
                // 2. After 30 seconds of continuous power growth
                if (protectionTimer >= protectionTime || growthTimer >= exitGrowthTime
                        || totalSpentPower >= Float.MAX_VALUE || power.graph.all.size == 0
                        || powerCapacity.get(self()) == 0 || Double.isNaN(totalSpentPower)) {
                    exitProtectionMode(); // Exit protection mode
                }
            } else if (status == -1) {
                handleRecoveryMode();
            }
        }

        /**
         * Enters protection mode
         */
        private void enterProtectionMode() {
            lastTickPPower = tickPPower = tickRPower = lastTickRPower = growthTimer = protectionTimer = 0f;
            status = 1;
            SiliconLog.info("Power Protector entered protection mode.");
        }

        private void handleProtectionMode() {
            protectionTimer += Time.delta;
            lastTickPPower = tickPPower;
            if (status == 1 && powerChanged.get(self()) > 0f) {
                growthTimer += Time.delta;
            } else {
                growthTimer = 0f;
            }

            float dt = Math.max(delta(), Mathf.FLOAT_ROUNDING_ERROR);
            tickPPower = Math.max(-(powerChanged.get(self()) - lastTickPPower) - powerStored.get(self()), 0f);

            // PowerGraph 按 delta() 注入能量，债务累加必须同步乘 dt，消除 30/60/144 FPS 偏差
            totalSpentPower = Math.min(Float.MAX_VALUE, Math.max(Mathf.FLOAT_ROUNDING_ERROR,
                    totalSpentPower + (double) tickPPower * dt));
        }

        /**
         * Handles recovery mode logic.
         * 修复：恢复期间不再频繁断开/重连电网，避免电网波动导致物品传输中枢等消费者跳变。
         * 改为：进入恢复时一次性连接电网并保持，直到恢复完成才断开。
         */
        private void handleRecoveryMode() {

            // In recovery mode, consume spent power using equal principal method at 1% per second
            if (totalSpentPower > 0) {
                // Calculate equal principal amount to consume per second
                updateTick();
            }

            // 进入恢复时仅在自身电网无正余电时才建立临时连接（避免误并入其他保护器电网或误断玩家原有节点）
            if (node != null && (!node.isValid() || node.team != team)) {
                node = null;
                pendingNodePos = -1;
                tempLinked = false;
            }
            boolean ownHasPower = (powerCapacity.get(self()) > Mathf.FLOAT_ROUNDING_ERROR
                    && powerStored.get(self()) > Mathf.FLOAT_ROUNDING_ERROR)
                    || powerChanged.get(self()) > Mathf.FLOAT_ROUNDING_ERROR;
            if (!ownHasPower && (node == null || !power.graph.all.contains(node))) {
                if (linkRetryTimer <= 0f) {
                    linkRetryTimer = 30f;
                    // 尝试连接电网（如果尚未连接）
                    getLink(team, other -> {
                        node = other;
                        tempLinked = true;
                        other.power.links.addUnique(pos());
                        if (team == other.team) {
                            power.links.addUnique(other.pos());
                        }
                        power.graph.addGraph(other.power.graph);
                        linkRetryTimer = 0f;
                    });
                } else {
                    linkRetryTimer = Math.max(0f, linkRetryTimer - Time.delta);
                }
            } else {
                linkRetryTimer = 0f;
            }

            // Exit recovery mode when time is up or all spent power is consumed
            if (totalSpentPower <= 0 || Double.isNaN(totalSpentPower)) {
                status = 0;
                totalSpentPower = 0f;
                recoveryInitialDebt = 0d;
                tickRPower = 0f;
                lastTickRPower = 0f;
                linkRetryTimer = 0f;
                // 恢复完成：仅由权威端断开本轮临时创建的连接（避免多人客机与服务端反复 toggle）
                if (tempLinked && node != null && !mindustry.Vars.net.client()) {
                    if (node.isValid() && node.team == team && node.power != null && node.power.links.contains(pos())) {
                        node.configureAny(pos());
                    }
                }
                node = null;
                pendingNodePos = -1;
                tempLinked = false;
            }
        }

        private void exitProtectionMode() {
            growthTimer = tickPPower = lastTickPPower = 0f;
            linkRetryTimer = 0f;
            status = -1;
            recoveryInitialDebt = Math.max(totalSpentPower, 0d);
            // The Recovery period is the same as the protection period
            // How long the recovery period should last
            float rTime = Math.max(protectionTimer, 1f);
            protectionTimer = 0f;
            rPowerPrincipal = totalSpentPower / rTime; // Convert ticks to seconds
        }

        /**
         * Calculates the amount of power to recover per tick
         */
        private void updateTick() {
            if (status != -1) {
                tickRPower = 0f;
                return;
            }
            float dt = Math.max(delta(), Mathf.FLOAT_ROUNDING_ERROR);
            lastTickRPower = tickRPower * repayStatus(); // #1 按电网实际交付比例偿还（本块为纯消费，generator efficiency 恒 0 曾致恢复期不耗电）
            // PowerGraph 按 delta() 扣电，债务抵扣同步乘 dt
            totalSpentPower -= (double) lastTickRPower * dt;

            // Add interest at secondRecoveryRate (0.1%/s) scaled by Time.delta
            double interestThisFrame = totalSpentPower > 0d
                    ? (totalSpentPower * secondRecoveryRate * Time.delta) / 60.0 : 0d;
            totalSpentPower += interestThisFrame;
            if (totalSpentPower > recoveryInitialDebt) {
                recoveryInitialDebt = totalSpentPower;
            }
            if (totalSpentPower <= 0d) {
                tickRPower = 0f;
                return;
            }
            double maxRate = Math.min(totalSpentPower / dt, Float.MAX_VALUE);
            double interestRate = interestThisFrame / dt;
            double dP = Math.min(rPowerPrincipal + interestRate, maxRate);
            if (dP < Float.MAX_VALUE) {
                // powerStored 是总储能量（power·ticks），折算为 2 秒（120 ticks）摊还速率，避免把整库能量当单 tick 功率瞬抽打崩电网
                double desired = powerStored.get(self()) / 120.0 + powerChanged.get(self()) + lastTickRPower;
                tickRPower = (float) Math.min(maxRate,
                        Math.max(Math.max(Mathf.FLOAT_ROUNDING_ERROR, dP), desired));
            } else {
                tickRPower = Float.MAX_VALUE;
            }
        }

        /**
         * Checks if the protector is in protection mode
         */
        public boolean isInProtectionMode() {
            return status == 1;
        }

        /** #1 恢复偿还的电网交付比例（0~1）：动态消费的实际满足率，替代恒为 0 的 generator efficiency。 */
        public float repayStatus(){
            return power == null ? 0f : Mathf.clamp(power.status);
        }


        /**
         * Checks if the protector is in recovery mode
         */
        public boolean isInRecoveryMode() {
            return status == -1;
        }

        public boolean isError() {
            return error;
        }

        @Override
        public float getPowerProduction() {
            // Return current power generation
            return tickPPower;
        }

        @Override
        public float warmup() {
            return warmupSpeed;
        }

        @Override
        public byte version() {
            return 10;
        }

        @Override
        public void draw() {
            super.draw();

            if (Mathf.zero(Renderer.laserOpacity) || isPayload() || team == Team.derelict
                    || power == null || power.graph == null) return;

            Draw.z(Layer.power);
            setupColor(power.graph.getSatisfaction());

            if (node != null && node.isValid() && node.team == team) {
                if (node instanceof PowerNode.PowerNodeBuild p)
                    ((PowerNode) p.block).drawLaser(x, y, node.x, node.y, size, node.block.size);
                if (node instanceof BeamNode.BeamNodeBuild p) {
                    ((BeamNode) p.block).drawLaser(x, y, node.x, node.y, size, node.block.size);

                }
            }


            Draw.reset();
        }

        protected void setupColor(float satisfaction) {
            Draw.color(Tmp.c1.set(Color.white).lerp(Pal.powerLight, (1f - satisfaction) * 0.86f + Mathf.absin(3f, 0.1f)).a(Renderer.laserOpacity));
        }


        /**
         * Provides sensor access to power network data
         */
        @Override
        public double sense(LAccess sensor) {
            if (sensor == LAccess.powerNetStored) return powerStored.get(self());
            if (sensor == LAccess.powerNetCapacity) return powerCapacity.get(self());
            if (sensor == LAccess.efficiency) return shouldConsume() ? efficiency : 0f;
            return super.sense(sensor);
        }

        private void getLink(Team team, Cons<Building> others) {
            Boolf<Building> valid = other -> (powerCapacity.get(other) > Mathf.FLOAT_ROUNDING_ERROR &&
                    powerStored.get(other) > Mathf.FLOAT_ROUNDING_ERROR) ||
                    powerChanged.get(other) > Mathf.FLOAT_ROUNDING_ERROR;

            tempBuilds.clear();

            Seq<Building> buildings = team.data().buildings;
            if (buildings != null) {
                // Only PowerNode supports arbitrary pos() link toggling; BeamNode uses orthogonal beams
                // and cannot be cast to PowerNode.
                for (int i = 0; i < buildings.size; i++) {
                    Building b = buildings.items[i];
                    if (b instanceof PowerNode.PowerNodeBuild p && p.power != null && p.power.graph != null
                            && p.power.links.size < ((PowerNode) p.block).maxNodes) {
                        if (p.power.graph == power.graph || p.power.links.contains(pos())) continue;
                        // 跳过已含其他 PowerProtector 或 PowerVoid 的电网，防止并网触发永久 error 死锁
                        boolean forbidden = false;
                        Seq<Building> all = p.power.graph.all;
                        for (int j = 0; j < all.size; j++) {
                            Building gb = all.items[j];
                            if ((gb instanceof PowerProtectorBuild && gb != self()) || gb.block instanceof PowerVoid) {
                                forbidden = true;
                                break;
                            }
                        }
                        if (forbidden) continue;
                        if (!valid.get(p)) continue;
                        tempBuilds.add(p);
                    }
                }
            }

            tempBuilds.sort((a, b) -> {
                int type = -Boolean.compare(valid.get(a), valid.get(b));
                if (type != 0) return type;
                if (a.power.graph == b.power.graph) return 0;
                float pA = powerStored.get(a) + powerChanged.get(a) * 60f;
                float pB = powerStored.get(b) + powerChanged.get(b) * 60f;
                if (a.power.graph == power.graph) pA += lastTickRPower * 60f;
                if (b.power.graph == power.graph) pB += lastTickRPower * 60f;
                return -Float.compare(pA, pB);
            });

            if (tempBuilds.size > 0 && tempBuilds.first() instanceof PowerNode.PowerNodeBuild p) {
                others.get(p);
            }
        }

        @Override
        public void write(Writes write) {
            super.write(write);
            write.b(status);
            write.f(protectionTimer);
            write.f(growthTimer);
            write.d(totalSpentPower);
            write.f(tickPPower);
            write.f(lastTickPPower);
            write.d(rPowerPrincipal);
            write.f(tickRPower);
            write.f(lastTickRPower);
            write.b(error ? 1 : 0);
            TypeIO.writeBuilding(write, node);
            write.i(node != null && node.isValid() ? node.pos() : pendingNodePos);
            write.bool(tempLinked);
            write.d(recoveryInitialDebt);
        }

        @Override
        public void read(Reads read, byte revision) {
            super.read(read, revision);
            status = read.b();
            if (status != -1 && status != 0 && status != 1) status = 0;
            protectionTimer = read.f();
            if (!Float.isFinite(protectionTimer) || protectionTimer < 0f) protectionTimer = 0f;
            growthTimer = read.f();
            if (!Float.isFinite(growthTimer) || growthTimer < 0f) growthTimer = 0f;
            totalSpentPower = read.d();
            if (!Double.isFinite(totalSpentPower) || totalSpentPower < 0d) totalSpentPower = 0d;
            tickPPower = read.f();
            if (!Float.isFinite(tickPPower) || tickPPower < 0f) tickPPower = 0f;
            lastTickPPower = read.f();
            if (!Float.isFinite(lastTickPPower) || lastTickPPower < 0f) lastTickPPower = 0f;
            rPowerPrincipal = read.d();
            if (!Double.isFinite(rPowerPrincipal) || rPowerPrincipal < 0d) rPowerPrincipal = 0d;
            tickRPower = read.f();
            if (!Float.isFinite(tickRPower) || tickRPower < 0f) tickRPower = 0f;
            lastTickRPower = read.f();
            if (!Float.isFinite(lastTickRPower) || lastTickRPower < 0f) lastTickRPower = 0f;
            error = read.b() == 1;
            Building legacyNode = TypeIO.readBuilding(read);
            if (revision >= 9) {
                int savedPos = read.i();
                tempLinked = read.bool();
                node = null;
                pendingNodePos = savedPos;
                // 世界已就绪（例如多人快照同步）时立即解析 node，避免每次同步把激光连线清空闪烁
                if (savedPos >= 0 && mindustry.Vars.world != null && !mindustry.Vars.world.isGenerating()) {
                    Building resolved = mindustry.Vars.world.build(savedPos);
                    if (resolved instanceof PowerNode.PowerNodeBuild && resolved.isValid() && resolved.team == team) {
                        node = resolved;
                        pendingNodePos = -1;
                    }
                }
            } else {
                node = legacyNode;
                pendingNodePos = -1;
                tempLinked = false;
            }
            linkRetryTimer = 0f;
            if (revision >= 10) {
                recoveryInitialDebt = read.d();
                if (!Double.isFinite(recoveryInitialDebt) || recoveryInitialDebt < 0d) recoveryInitialDebt = 0d;
                if (status == -1 && recoveryInitialDebt < totalSpentPower) recoveryInitialDebt = totalSpentPower;
            } else {
                recoveryInitialDebt = status == -1 ? Math.max(totalSpentPower, 0d) : 0d;
            }
        }
    }
}