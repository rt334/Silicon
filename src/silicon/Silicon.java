package silicon;

import arc.Core;
import arc.Events;
import arc.func.Cons;
import arc.graphics.Color;
import arc.graphics.g2d.TextureRegion;
import arc.input.KeyBind;
import arc.input.KeyCode;
import arc.scene.event.InputEvent;
import arc.scene.event.InputListener;
import arc.scene.style.Drawable;
import arc.scene.style.TextureRegionDrawable;
import arc.scene.ui.ScrollPane;
import arc.scene.ui.TextButton;
import arc.scene.ui.TextField;
import arc.struct.ObjectMap;
import arc.util.Time;
import mindustry.core.GameState;
import mindustry.game.EventType;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Icon;
import mindustry.gen.Player;
import mindustry.gen.Tex;
import mindustry.graphics.Pal;
import mindustry.input.Binding;
import mindustry.mod.Mod;
import mindustry.mod.Mods;
import mindustry.ui.Styles;
import mindustry.ui.dialogs.BaseDialog;
import mindustry.ui.dialogs.SettingsMenuDialog;
import silicon.content.SatelliteUnits;
import silicon.content.block.Blocks;
import silicon.content.item.Items;
import silicon.util.NetSync;
import silicon.util.SatelliteManager;
import silicon.util.MessageSync;
import silicon.util.MessageSystem;
import silicon.util.SiliconLog;
import silicon.util.SignalOverlay;
import silicon.util.UpdateChecker;
import silicon.world.blocks.distribution.ItemTransferHub;
import silicon.world.blocks.production.MineConverter;
import silicon.world.blocks.signal.SignalRelay;
import silicon.world.blocks.signal.SignalSource;
import silicon.ui.BlockSearch;
import silicon.ui.MessagePanel;

import static mindustry.Vars.*;


public class Silicon extends Mod {
    public static Mods.LoadedMod MOD;
    /** 信号覆盖视角按键绑定（默认 H，官方 KeyBind 通道；覆盖绘制的切换/按住判定经此绑定，可在设置中重绑定） */
    public static KeyBind keySignalView;
    /** 常驻屏幕左边缘的消息面板实例（游戏中显示，PR #58 消息系统） */
    public static MessagePanel messagePanel;
    /** 消息面板开关按键绑定（默认 I，可在按键设置中重绑定） */
    public static KeyBind keyToggleMessagePanel;
    /** 方块搜索聚焦按键绑定（默认 /，可在按键设置中重绑定） */
    public static KeyBind keyBlockSearch;

    /**
     * 自定义设置项：在设置表中插入任意内容（分隔线、按钮等）。
     * 通过 SettingsTable.pref() 注册进设置列表，rebuild（恢复默认/切换分类）时自动保留；
     * name 传 null，恢复默认设置时不会被删除。
     */
    public static class CustomSetting extends SettingsMenuDialog.SettingsTable.Setting {
        private final Cons<SettingsMenuDialog.SettingsTable> cons;

        public CustomSetting(Cons<SettingsMenuDialog.SettingsTable> cons) {
            super(null);
            this.cons = cons;
        }

        @Override
        public void add(SettingsMenuDialog.SettingsTable table) {
            cons.get(table);
            table.row();
        }
    }

    /** 卫星状态周期广播计时（约 30 tick / 0.5s） */
    private static int satelliteBroadcastTick = 0;
    /** sat-launch 速率限制（tick）：同一控制台两次请求的最小间隔，挡客户端重放刷扫描。
     *  单位是 tick 而非秒（与 {@code Time.time} 的量纲一致），30 tick ≈ 0.5 秒。 */
    public static final int LAUNCH_REQUEST_COOLDOWN_TICKS = 30;
    /** 同上，换算为毫秒（限流改用挂钟时间 Time.millis()，不受暂停冻结 Time.time 影响） */
    public static final long LAUNCH_REQUEST_COOLDOWN_MS = (long) (LAUNCH_REQUEST_COOLDOWN_TICKS * 1000f / 60f);
    /** 服务端自定义包按玩家限流表（key = uuid + "|" + channel → 上次受理的 Time.millis()；
     *  必须用挂钟时间：游戏暂停时 Time.time 冻结，用它限流会让暂停后的“取消暂停”包永远被判过频而丢弃） */
    private static final ObjectMap<String, Long> serverPacketCooldowns = new ObjectMap<>();
    private static final int MAX_PAUSE_WHITELIST = 128;
    private static final int MAX_PAUSE_NAME_LEN = 64;
    /** 远端服务器同步来的暂停白名单镜像（仅客机连接服务器时使用，避免覆写本机房主持久化白名单） */
    private static final arc.struct.Seq<String> remotePauseWhitelist = new arc.struct.Seq<>();
    private static Runnable activeWhitelistRebuild = null;

    /** 校验某玩家是否具备多人暂停管理权限（仅服务端管理员或本机听服房主，禁止凭可伪造的玩家名匹配地图作者越权）。 */
    private static boolean isPauseAdmin(Player p) {
        if (p == null) return false;
        return p.admin || (!headless && p == player);
    }

    /** 将服务端权威暂停白名单编码为文本包（首行模式 0..2，后续每行一个 UUID 条目）。 */
    private static String encodePauseSyncPayload() {
        StringBuilder sb = new StringBuilder();
        sb.append(Vars.pauseMode);
        for (int i = 0; i < Vars.pauseWhitelist.size; i++) {
            String entry = Vars.pauseWhitelist.get(i);
            if (entry == null) continue;
            entry = entry.replace("\r", "").replace("\n", "").trim();
            if (!entry.isEmpty()) sb.append('\n').append(entry);
        }
        return sb.toString();
    }

    /** 仅向具备暂停管理权限的远端玩家发送白名单镜像。 */
    private static void sendPauseWhitelist(Player p) {
        if (!net.server() || p == null || p.con == null || !isPauseAdmin(p)) return;
        Call.clientPacketReliable(p.con, "pause-sync", encodePauseSyncPayload());
    }

    /** 白名单或模式变动后，推送给全部在线远端管理员客户端。 */
    private static void broadcastPauseWhitelistToAdmins() {
        if (!net.server() || Groups.player == null) return;
        String payload = encodePauseSyncPayload();
        for (Player q : Groups.player) {
            if (q != null && q.con != null && isPauseAdmin(q)) {
                Call.clientPacketReliable(q.con, "pause-sync", payload);
            }
        }
    }

    /** 服务端自定义包基础限流：防止恶意客机高频重放引发全图扫描、全队广播风暴或日志刷屏。 */
    private static boolean allowServerPacket(Player p, String channel, float cooldownTicks) {
        if (p == null) return false;
        if (serverPacketCooldowns.size > 512) serverPacketCooldowns.clear();
        String id = p.uuid();
        if (id == null || id.isEmpty()) id = String.valueOf(p.id);
        String key = id + "|" + channel;
        long now = Time.millis();
        long cooldownMs = (long) Math.max(1f, cooldownTicks * 1000f / 60f);
        Long last = serverPacketCooldowns.get(key);
        if (last != null && now >= last && now - last < cooldownMs) {
            return false;
        }
        serverPacketCooldowns.put(key, now);
        return true;
    }

    public Silicon() {
        Events.on(EventType.ClientLoadEvent.class, e -> {
            MOD = mods.getMod(Silicon.class);
            if (MOD != null) MOD.meta.subtitle = MOD.meta.version;
        });
    }

    @Override
    public void loadContent() {
        Items.load();
        Blocks.load();
        SatelliteUnits.load();
        SiliconLog.info("Loading contents.");
    }

    @Override
    public void init() {
        // 信号覆盖视角键（默认 H）+ 消息面板开关键（默认 I，PR #58）：走官方 KeyBind 系统，可在 设置→按键 重绑定；
        // KeyBind 属客户端 UI 资源——dedicated 服务器没有输入子系统，必须 headless 守卫
        if (!headless) {
            keySignalView = KeyBind.add("silicon_signal_view", KeyCode.h, "silicon");
            keyToggleMessagePanel = KeyBind.add("silicon_toggle_panel", KeyCode.i, "silicon");
            keyBlockSearch = KeyBind.add("silicon_block_search", KeyCode.slash, "silicon");
        }
        // 信号源/中继器按队缓存也在世界加载时失效重建（读档后建筑重新加入 Groups.build）。
        // 注:hub network id 计数器不再在此 reset——读档顺序是构造(占号)→read 用存档 id
        // 覆盖→WorldLoadEvent,reset 反而制造撞号;现由 ItemTransferHubBuild.read() 调
        // ItemTransferHubNetwork.updateCounterAfterLoad 按 max 推进。
        // 卫星名册的清空挂在 ResetEvent（存档读入前/返回主菜单/新开局都会触发）——
        // 读档流程是 ResetEvent 清空 → 控制台存档块（map 区域）读入重建名册 → WorldLoadEvent
        // （此时单位实体尚未读入！）→ entities 区域读入单位 → app.post 延迟一拍做真正生效的对账。
        Events.on(EventType.ResetEvent.class, e -> {
            SatelliteManager.reset();
            SignalSource.markDirty();
            SignalRelay.markDirty();
            silicon.world.blocks.signal.SignalJammer.markDirty();
            silicon.world.blocks.signal.SignalDetector.markDirty();
            silicon.util.SignalOverlay.reset();
            silicon.world.blocks.satellite.SatelliteConsole.markDirty();
            silicon.world.blocks.satellite.SatelliteLauncher.markDirty();
            silicon.world.blocks.signal.SatelliteLocator.markDirty();
            silicon.world.blocks.defense.AsatInterceptor.markDirty();
            serverPacketCooldowns.clear();
            Vars.pause = new Vars.Pause("", true);
        });
        Events.on(EventType.WorldLoadEvent.class, e -> {
            serverPacketCooldowns.clear();
            Vars.pause = new Vars.Pause("", true);
            SignalSource.markDirty();
            SignalRelay.markDirty();
            silicon.world.blocks.signal.SignalJammer.markDirty();
            silicon.world.blocks.signal.SignalDetector.markDirty();
            silicon.world.blocks.satellite.SatelliteConsole.markDirty();
            silicon.world.blocks.satellite.SatelliteLauncher.markDirty();
            silicon.world.blocks.signal.SatelliteLocator.markDirty();
            silicon.world.blocks.defense.AsatInterceptor.markDirty();
            // 诊断：世界加载探针（不依赖是否已发射卫星）——用来区分"世界没加载"与"加载了但没有卫星"
            silicon.util.LoicWeapon.diagWorldLoaded();
            // 名册↔卫星实体对账：存档读入时 WorldLoadEvent 早于单位读入（readMap→endMapLoad→readEntities），
            // 此刻 Groups.unit 还没有卫星，这里的调用只覆盖"实体先于事件"的路径（如直接进新图）
            SatelliteManager.onWorldLoaded();
            // 存档读档真正生效的对账：entities 区域已读完（WorldLoadEvent 早于单位读入），
            // 因此这一拍可以顺带剪除「名册有记录但实体不存在」的死行
            Core.app.post(() -> SatelliteManager.onWorldLoaded(true));
            SignalOverlay.reset(); // 清颜色缓存/色相分配/显示状态，防跨世界累积
        });
        // 卫星实体被击落（伤害仅可能来自 scripted unit.damage()）→ 名册除名并广播
        Events.on(EventType.UnitDestroyEvent.class, e -> SatelliteManager.onUnitDestroyed(e.unit));
        // 玩家中途加入时：主机向新玩家补发卫星状态 + 中继器激活状态
        Events.on(EventType.PlayerJoin.class, e -> {
            if (net.server() && e.player != null) {
                SatelliteManager.broadcastState(e.player.team());
                // 定向单播补发该队所有中继器当前 active（不向敌队泄漏，也不发冗余全服广播）
                for (SignalRelay.SignalRelayBuild rb : SignalRelay.allRelays(e.player.team())) {
                    NetSync.sendPlayerConfig(e.player, rb, rb.active);
                }
                // 补发该队当前处于定时发射倒计时状态的控制台排程（同队隔离，不泄漏给敌队）
                if (e.player.con != null) {
                    arc.struct.Seq<silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild> consoles =
                            silicon.world.blocks.satellite.SatelliteConsole.allConsoles(e.player.team());
                    for (int i = 0; i < consoles.size; i++) {
                        silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild cb = consoles.get(i);
                        if (cb.scheduleActive) {
                            Call.clientPacketReliable(e.player.con, "sat-schedule-sync",
                                    cb.encodeScheduleSync(silicon.world.blocks.satellite.SatelliteConsole.ABORT_NONE));
                        }
                    }
                }
            }
            // PowerProtector 无全局静态状态，数据随存档保存，无需重置
        });

        BlockSearch.init();
        NetSync.init();
        MineConverter.initNetworking();
        ItemTransferHub.initNetworking();
        SignalOverlay.init();
        silicon.util.SatelliteTrajectory.init(); // 悬停卫星时预览 ±50 秒轨迹（挂 Trigger.drawOver，与信号覆盖同层）
        // 消息系统多人联网同步（nop 当不在服务器上时，仅注册事件处理器）
        MessageSync.init();

        // 卫星发射请求（客机 → 服务器）：注册在 init 而非 ClientLoadEvent——dedicated 服务器（无客户端，
        // 不触发 ClientLoadEvent）也必须能处理发射请求。主机权威执行，失败原因定向回发，成功走全图播报+状态广播
        netServer.addPacketHandler("sat-launch", (p, data) -> {
            if (p == null || data == null || world == null) return;
            // 按玩家限流最先执行（先于任何 tile 查找）：否则改造客户端可高频扫描坐标、刷日志
            if (!allowServerPacket(p, "sat-launch", 10f)) {
                Call.clientPacketReliable(p.con, "sat-result", "busy");
                return;
            }
            try {
                String[] parts = data.split("\\|", -1);
                // 以下三条是**畸形/无效包**的快路径：只回包、不记日志。
                // 理由：它们在限流之前（限流需要 cb，而 cb 要先解析出 tile），改造客户端可用
                // 畸形包或"有效坐标但不指向控制台"的包高频刷屏，把每包一条日志变成绕过 0.5s
                // 窗口的日志放大。合法客户端根本不会走到这里，所以不给线索也不影响排查。
                if (parts.length != 3 && parts.length != 7) {
                    // 所有失败路径都必须回包,否则请求方 UI 一直等待
                    Call.clientPacketReliable(p.con, "sat-result", "fail");
                    return;
                }
                String[] xy = parts[0].split(",");
                if (xy.length != 2) {
                    Call.clientPacketReliable(p.con, "sat-result", "fail");
                    return;
                }
                mindustry.world.Tile tile = world.tile(
                        Integer.parseInt(xy[0].trim()), Integer.parseInt(xy[1].trim()));
                if (tile == null || !(tile.build instanceof silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild)) {
                    Call.clientPacketReliable(p.con, "sat-result", "fail");
                    return;
                }
                silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild cb =
                        (silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild) tile.build;
                // 速率限制提前到**拿到 cb 之后的第一件事**：下面 team/enabled/orbit/编码四条校验
                // 都会记日志，若限流留在它们之后，改造客户端可用越权/畸形请求绕开 0.5s 窗口刷日志。
                // 这里按控制台限流（合法双击本来也会因 produced 已清空而失败，限流只挡重放）。
                // 限流必须与"真实失败"用不同回包：都回 "fail" 会让合法双击的第二次弹「发射失败」，
                // 把"点太快"误导成"配置有问题"。
                // 队伍校验必须先于控制台冷却的读写：越权请求既不能刷新敌方控制台的冷却（DoS），
                // 也不能靠 busy/fail 回包差异探测迷雾中敌方控制台的坐标。
                if (cb.team != p.team()) {
                    // 只能操作本队控制台;越权请求回笼统 fail(细节只进日志,不向可疑客户端透露原因)
                    SiliconLog.info("sat-launch: team mismatch from " + p.name);
                    Call.clientPacketReliable(p.con, "sat-result", "fail");
                    return;
                }
                long launchNow = Time.millis();
                if (launchNow >= cb.lastLaunchRequest && launchNow - cb.lastLaunchRequest < LAUNCH_REQUEST_COOLDOWN_MS) {
                    Call.clientPacketReliable(p.con, "sat-result", "busy");
                    return;
                }
                cb.lastLaunchRequest = launchNow;
                if (!cb.isOperational()) {
                    Call.clientPacketReliable(p.con, "sat-result", "disabled");
                    return;
                }
                int orbit;
                try {
                    orbit = Integer.parseInt(parts[2].trim());
                    if (orbit < silicon.world.blocks.satellite.SatelliteConsole.ORBIT_LEO
                            || orbit > silicon.world.blocks.satellite.SatelliteConsole.ORBIT_SSO) {
                        Call.clientPacketReliable(p.con, "sat-result", "fail");
                        SiliconLog.info("sat-launch: orbit out of range from " + p.name);
                        return;
                    }
                } catch (NumberFormatException e) {
                    Call.clientPacketReliable(p.con, "sat-result", "fail");
                    SiliconLog.info("sat-launch: malformed packet (orbit) from " + p.name);
                    return;
                }
                // 信号编码校验：4 位字母数字或空（空=沿用控制台默认），防畸形输入进入管理器
                String sig = parts[1];
                if (!sig.isEmpty() && !sig.matches("[A-Za-z0-9]{4}")) {
                    Call.clientPacketReliable(p.con, "sat-result", "fail");
                    SiliconLog.info("sat-launch: malformed signal code from " + p.name);
                    return;
                }
                // 空编码 = 沿用控制台当前绑定的编码：客机在 tileConfig 到达前的首帧、或本地
                // selectedSignal 被 updateTile 清空而主机尚未清时，传空串会让服务端按"未绑定"处理
                // （launch 首行即返回 LAUNCH_NO_HUB）——把同步时序问题伪装成"没绑中枢/无信号"。
                // cb 就在手里，直接用它的真值。见 SatelliteConsole.launch 的注释（同一个约定）。
                String effSig = (sig == null || sig.isEmpty()) ? cb.selectedSignal : sig;
                SatelliteManager.LaunchPlan plan = null;
                if (parts.length == 7 && Integer.parseInt(parts[3].trim()) != 0) {
                    float tx = Float.parseFloat(parts[4].trim());
                    float ty = Float.parseFloat(parts[5].trim());
                    int corridor = SatelliteManager.clampCorridor(Integer.parseInt(parts[6].trim()));
                    if (!Float.isNaN(tx) && !Float.isNaN(ty) && !Float.isInfinite(tx) && !Float.isInfinite(ty)) {
                        float worldW = world == null ? tx : Math.max(8f, world.unitWidth());
                        float worldH = world == null ? ty : Math.max(8f, world.unitHeight());
                        plan = SatelliteManager.LaunchPlan.immediate(
                                arc.math.Mathf.clamp(tx, 0f, worldW),
                                arc.math.Mathf.clamp(ty, 0f, worldH),
                                corridor);
                    }
                }
                int result = SatelliteManager.launch(p.team(),
                        (effSig == null || effSig.isEmpty()) ? null : effSig, orbit, cb.x, cb.y, plan);
                if (result != SatelliteManager.LAUNCH_OK) {
                    Call.clientPacketReliable(p.con, "sat-result", String.valueOf(result));
                }
            } catch (NumberFormatException ignored) {
                try {
                    Call.clientPacketReliable(p.con, "sat-result", "fail");
                } catch (Throwable ignored2) {
                }
            } catch (Exception e) {
                SiliconLog.err("sat-launch: handler error", e);
                // 异常路径也必须回包;再兜一层防止回包本身抛异常
                try {
                    Call.clientPacketReliable(p.con, "sat-result", "fail");
                } catch (Throwable ignored) {
                }
            }
        });

        // 离子炮开关请求（客机 → 服务器）：只传控制台坐标、目标 unitId 与期望的两个开关值。
        // 校验与 sat-launch 同级：坐标→控制台存在→队伍匹配→enabled，另加"该 unitId 确实是本队的
        // 离子炮卫星"（否则等于让任意客户端改别人卫星的武器状态）。权威端写入后回执最终状态。
        netServer.addPacketHandler("sat-loic", (p, data) -> {
            if (p == null || data == null || world == null || !allowServerPacket(p, "sat-loic", 6f)) return;
            try {
                String[] parts = data.split("\\|", -1);
                if (parts.length != 4) return;
                String[] xy = parts[0].split(",");
                if (xy.length != 2) return;
                mindustry.world.Tile tile = world.tile(
                        Integer.parseInt(xy[0].trim()), Integer.parseInt(xy[1].trim()));
                if (tile == null || !(tile.build instanceof silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild cb)) {
                    return;
                }
                if (cb.team != p.team() || !cb.isOperational()) return;
                int unitId = Integer.parseInt(parts[1].trim());
                mindustry.gen.Unit su = mindustry.gen.Groups.unit.getByID(unitId);
                if (su == null || su.team != p.team()) return;
                silicon.util.SatelliteManager.SatelliteRecord rec = silicon.util.SatelliteManager.recordOf(unitId);
                if (rec == null || rec.type != silicon.world.blocks.satellite.SatelliteLauncher.TYPE_ION) return;

                silicon.util.LoicWeapon.State st = silicon.util.LoicWeapon.state(unitId);
                st.autoFire = Integer.parseInt(parts[2].trim()) != 0;
                st.attackSats = Integer.parseInt(parts[3].trim()) != 0;
                Call.clientPacketReliable(p.con, "sat-loic-result",
                        unitId + "|" + (st.autoFire ? 1 : 0) + "|" + (st.attackSats ? 1 : 0));
                SatelliteManager.broadcastState(p.team());
            } catch (NumberFormatException ignored) {
            } catch (Exception ex) {
                SiliconLog.err("sat-loic: handler error", ex);
            }
        });

        // 离子炮手动优先打击标定请求（客机 → 服务器）：格式 "tx,ty|unitId|mode|p1|p2"
        // 鉴权与 sat-loic 同级：控制台存在→同队→enabled→unitId 确属本队离子炮卫星。
        netServer.addPacketHandler("sat-loic-target", (p, data) -> {
            if (p == null || data == null || world == null || !allowServerPacket(p, "sat-loic-target", 6f)) return;
            try {
                String[] parts = data.split("\\|", -1);
                if (parts.length != 5) return;
                String[] xy = parts[0].split(",");
                if (xy.length != 2) return;
                mindustry.world.Tile tile = world.tile(
                        Integer.parseInt(xy[0].trim()), Integer.parseInt(xy[1].trim()));
                if (tile == null || !(tile.build instanceof silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild cb)) {
                    return;
                }
                if (cb.team != p.team() || !cb.isOperational()) return;
                int unitId = Integer.parseInt(parts[1].trim());
                mindustry.gen.Unit su = mindustry.gen.Groups.unit.getByID(unitId);
                if (su == null || su.team != p.team()) return;
                silicon.util.SatelliteManager.SatelliteRecord rec = silicon.util.SatelliteManager.recordOf(unitId);
                if (rec == null || rec.type != silicon.world.blocks.satellite.SatelliteLauncher.TYPE_ION) return;

                int mode = Integer.parseInt(parts[2].trim());
                silicon.util.LoicWeapon.State st = silicon.util.LoicWeapon.state(unitId);
                if (mode == silicon.util.LoicWeapon.MANUAL_GROUND) {
                    float wx = Float.parseFloat(parts[3].trim());
                    float wy = Float.parseFloat(parts[4].trim());
                    if (!Float.isFinite(wx) || !Float.isFinite(wy)) return;
                    float worldW = Math.max(8f, world.unitWidth());
                    float worldH = Math.max(8f, world.unitHeight());
                    st.setManualGround(arc.math.Mathf.clamp(wx, 0f, worldW), arc.math.Mathf.clamp(wy, 0f, worldH));
                } else if (mode == silicon.util.LoicWeapon.MANUAL_UNIT) {
                    int targetId = Integer.parseInt(parts[3].trim());
                    mindustry.gen.Unit tu = mindustry.gen.Groups.unit.getByID(targetId);
                    if (tu == null || !tu.isValid() || tu.id == unitId
                            || !silicon.util.LoicWeapon.isLowOrbitSatellite(tu)
                            || tu.team == mindustry.game.Team.derelict) {
                        return;
                    }
                    if (tu.team == p.team()) {
                        if (!SatelliteManager.isSandboxTarget(tu)) return;
                    } else if (!silicon.util.SatelliteIntel.isReported(p.team(), tu, Time.time)) {
                        // 严格遵守定位器情报边界：禁止改造客机穿透迷雾点名未探测敌星或枚举 ID
                        return;
                    }
                    st.setManualUnit(targetId);
                    if (!st.attackSats) {
                        st.attackSats = true;
                        rec.loicAttackSats = true;
                        SatelliteManager.broadcastState(p.team());
                    }
                } else if (mode == silicon.util.LoicWeapon.MANUAL_NONE) {
                    st.clearManualTarget();
                } else {
                    return;
                }
                silicon.world.blocks.satellite.SatelliteConsole.broadcastLoicTarget(p.team(), unitId, st);
            } catch (NumberFormatException ignored) {
            } catch (Exception ex) {
                SiliconLog.err("sat-loic-target: handler error", ex);
            }
        });


        // 卫星退役请求（客机 → 服务器）：主动击落本队一颗在轨卫星。
        // 鉴权与 sat-loic 同级：坐标→控制台存在→队伍匹配→enabled→unitId 确属本队卫星→限流。
        netServer.addPacketHandler("sat-retire", (p, data) -> {
            if (p == null || data == null || world == null) return;
            try {
                String[] parts = data.split("\\|", -1);
                if (parts.length != 2) return;
                String[] xy = parts[0].split(",");
                if (xy.length != 2) return;
                mindustry.world.Tile tile = world.tile(
                        Integer.parseInt(xy[0].trim()), Integer.parseInt(xy[1].trim()));
                if (tile == null || !(tile.build instanceof silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild cb)) {
                    return;
                }
                if (cb.team != p.team() || !cb.isOperational()) return;
                long retireNow = Time.millis();
                if (retireNow >= cb.lastRetireRequest && retireNow - cb.lastRetireRequest < LAUNCH_REQUEST_COOLDOWN_MS) return;
                cb.lastRetireRequest = retireNow;
                int unitId = Integer.parseInt(parts[1].trim());
                mindustry.gen.Unit su = mindustry.gen.Groups.unit.getByID(unitId);
                if (su == null || su.team != p.team()) return;
                // 只允许退役真正的卫星实体：否则这条包等于"任意客户端可击杀本队任意单位"
                if (!silicon.content.SatelliteUnits.isSatellite(su)) return;
                su.kill();
            } catch (NumberFormatException ignored) {
            } catch (Exception ex) {
                SiliconLog.err("sat-retire: handler error", ex);
            }
        });

        // 在轨卫星重绑信号编码请求（客机 → 服务器）：把本队一颗在轨卫星切到新的存活信号源编码（或解绑）。
        // 鉴权与 sat-loic 同级：坐标→控制台存在→队伍匹配→enabled→rebindSignal 内校验名册归属与活源。
        netServer.addPacketHandler("sat-rebind", (p, data) -> {
            if (p == null || data == null || world == null || !allowServerPacket(p, "sat-rebind", 10f)) return;
            try {
                String[] parts = data.split("\\|", -1);
                if (parts.length != 3) return;
                String[] xy = parts[0].split(",");
                if (xy.length != 2) return;
                mindustry.world.Tile tile = world.tile(
                        Integer.parseInt(xy[0].trim()), Integer.parseInt(xy[1].trim()));
                if (tile == null || !(tile.build instanceof silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild cb)) {
                    return;
                }
                if (cb.team != p.team() || !cb.isOperational()) return;
                int unitId = Integer.parseInt(parts[1].trim());
                String newCode = parts[2].trim();
                if (!newCode.isEmpty() && !silicon.world.meta.Signal.isValidCode(newCode)) return;
                SatelliteManager.rebindSignal(p.team(), unitId, newCode);
            } catch (NumberFormatException ignored) {
            } catch (Exception ex) {
                SiliconLog.err("sat-rebind: handler error", ex);
            }
        });

        // 全域 LOIC 火控批处理请求（客机 → 服务器）：一键停火 / 一键开火 / 全员对星开关。
        // 协议：tx,ty|auto|sats（-1=不变，0=关，1=开）；服务端广播 sat-state 同步所有同队客机。
        netServer.addPacketHandler("sat-loic-all", (p, data) -> {
            if (p == null || data == null || world == null || !allowServerPacket(p, "sat-loic-all", 15f)) return;
            try {
                String[] parts = data.split("\\|", -1);
                if (parts.length != 3) return;
                String[] xy = parts[0].split(",");
                if (xy.length != 2) return;
                mindustry.world.Tile tile = world.tile(
                        Integer.parseInt(xy[0].trim()), Integer.parseInt(xy[1].trim()));
                if (tile == null || !(tile.build instanceof silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild cb)) {
                    return;
                }
                if (cb.team != p.team() || !cb.isOperational()) return;
                int autoCode = Integer.parseInt(parts[1].trim());
                int satsCode = Integer.parseInt(parts[2].trim());
                Boolean autoVal = autoCode < 0 ? null : (autoCode != 0);
                Boolean satsVal = satsCode < 0 ? null : (satsCode != 0);
                SatelliteManager.setAllLoic(p.team(), autoVal, satsVal);
            } catch (NumberFormatException ignored) {
            } catch (Exception ex) {
                SiliconLog.err("sat-loic-all: handler error", ex);
            }
        });

        // 全域 LOIC 一键清除手动点名标定请求（客机 → 服务器）：格式 "tx,ty"
        netServer.addPacketHandler("sat-loic-clear", (p, data) -> {
            if (p == null || data == null || world == null || !allowServerPacket(p, "sat-loic-clear", 15f)) return;
            try {
                String[] xy = data.split(",");
                if (xy.length != 2) return;
                mindustry.world.Tile tile = world.tile(
                        Integer.parseInt(xy[0].trim()), Integer.parseInt(xy[1].trim()));
                if (tile == null || !(tile.build instanceof silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild cb)) {
                    return;
                }
                if (cb.team != p.team() || !cb.isOperational()) return;
                SatelliteManager.clearAllLoicTargets(p.team());
            } catch (NumberFormatException ignored) {
            } catch (Exception ex) {
                SiliconLog.err("sat-loic-clear: handler error", ex);
            }
        });

        // 防空阵地批量信号同步请求（客机 → 服务器）：格式 "tx,ty|CODE|onlyUnbound(0/1)"
        netServer.addPacketHandler("sat-aa-bind", (p, data) -> {
            if (p == null || data == null || world == null || !allowServerPacket(p, "sat-aa-bind", 20f)) return;
            try {
                String[] parts = data.split("\\|", -1);
                if (parts.length != 3) return;
                String[] xy = parts[0].split(",");
                if (xy.length != 2) return;
                mindustry.world.Tile tile = world.tile(
                        Integer.parseInt(xy[0].trim()), Integer.parseInt(xy[1].trim()));
                if (tile == null || !(tile.build instanceof silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild cb)) {
                    return;
                }
                if (cb.team != p.team() || !cb.isOperational()) return;
                String code = parts[1].trim();
                if (!silicon.world.meta.Signal.isValidCode(code)) return;
                boolean onlyUnbound = Integer.parseInt(parts[2].trim()) != 0;
                silicon.util.SignalAutoBind.batchBindAirDefense(p.team(), code, onlyUnbound);
            } catch (NumberFormatException ignored) {
            } catch (Exception ex) {
                SiliconLog.err("sat-aa-bind: handler error", ex);
            }
        });

        // 全队反卫星拦截塔目标优先策略批量切换请求（客机 → 服务器）：格式 "tx,ty|priority(0..3)"
        netServer.addPacketHandler("sat-aa-prio", (p, data) -> {
            if (p == null || data == null || world == null || !allowServerPacket(p, "sat-aa-prio", 20f)) return;
            try {
                String[] parts = data.split("\\|", -1);
                if (parts.length != 2) return;
                String[] xy = parts[0].split(",");
                if (xy.length != 2) return;
                mindustry.world.Tile tile = world.tile(
                        Integer.parseInt(xy[0].trim()), Integer.parseInt(xy[1].trim()));
                if (tile == null || !(tile.build instanceof silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild cb)) {
                    return;
                }
                if (cb.team != p.team() || !cb.isOperational()) return;
                int prio = silicon.world.blocks.defense.AsatInterceptor.clampPriority(Integer.parseInt(parts[1].trim()));
                silicon.util.SignalAutoBind.batchSetAsatPriority(p.team(), prio);
            } catch (NumberFormatException ignored) {
            } catch (Exception ex) {
                SiliconLog.err("sat-aa-prio: handler error", ex);
            }
        });

        // 定时/TOT 发射排程请求（客机 → 服务器）：格式 "tx,ty|arm(1/0)|orbit|hasTarget|targetX|targetY|corridor|timingMode|delaySec"
        netServer.addPacketHandler("sat-schedule", (p, data) -> {
            if (p == null || data == null || world == null || !allowServerPacket(p, "sat-schedule", 15f)) return;
            try {
                String[] parts = data.split("\\|", -1);
                if (parts.length != 9) return;
                String[] xy = parts[0].split(",");
                if (xy.length != 2) return;
                mindustry.world.Tile tile = world.tile(
                        Integer.parseInt(xy[0].trim()), Integer.parseInt(xy[1].trim()));
                if (tile == null || !(tile.build instanceof silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild cb)) {
                    return;
                }
                if (cb.team != p.team() || !cb.isOperational()) return;
                boolean arm = Integer.parseInt(parts[1].trim()) != 0;
                if (!arm) {
                    cb.cancelScheduleAuthority(silicon.world.blocks.satellite.SatelliteConsole.ABORT_MANUAL);
                    return;
                }
                int orbit = arc.math.Mathf.clamp(Integer.parseInt(parts[2].trim()),
                        silicon.world.blocks.satellite.SatelliteConsole.ORBIT_LEO,
                        silicon.world.blocks.satellite.SatelliteConsole.ORBIT_SSO);
                boolean hasTarget = Integer.parseInt(parts[3].trim()) != 0;
                float tx = Float.parseFloat(parts[4].trim());
                float ty = Float.parseFloat(parts[5].trim());
                if (hasTarget && (!Float.isFinite(tx) || !Float.isFinite(ty))) return;
                int corridor = SatelliteManager.clampCorridor(Integer.parseInt(parts[6].trim()));
                int timingMode = Integer.parseInt(parts[7].trim());
                float delaySec = Float.parseFloat(parts[8].trim());
                if (!Float.isFinite(delaySec)) return;
                cb.armSchedule(hasTarget, tx, ty, corridor, timingMode, delaySec, orbit);
            } catch (NumberFormatException ignored) {
            } catch (Exception ex) {
                SiliconLog.err("sat-schedule: handler error", ex);
            }
        });

        // LOIC 目标优先种类切换请求（客机 → 服务器）：格式 "tx,ty|unitId(-1=全队)|priority(0..6)"
        netServer.addPacketHandler("sat-loic-prio", (p, data) -> {
            if (p == null || data == null || world == null || !allowServerPacket(p, "sat-loic-prio", 10f)) return;
            try {
                String[] parts = data.split("\\|", -1);
                if (parts.length != 3) return;
                String[] xy = parts[0].split(",");
                if (xy.length != 2) return;
                mindustry.world.Tile tile = world.tile(
                        Integer.parseInt(xy[0].trim()), Integer.parseInt(xy[1].trim()));
                if (tile == null || !(tile.build instanceof silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild cb)) {
                    return;
                }
                if (cb.team != p.team() || !cb.isOperational()) return;
                int unitId = Integer.parseInt(parts[1].trim());
                int prio = silicon.util.LoicWeapon.clampPriority(Integer.parseInt(parts[2].trim()));
                if (unitId < 0) {
                    SatelliteManager.setAllLoicPriority(p.team(), prio);
                } else {
                    SatelliteManager.setLoicPriority(p.team(), unitId, prio);
                }
            } catch (NumberFormatException ignored) {
            } catch (Exception ex) {
                SiliconLog.err("sat-loic-prio: handler error", ex);
            }
        });

        // 启动时加载持久化的多人暂停模式与白名单（主机与专用服务器均可生效）
        loadPauseSettings();

        // 多人暂停的服务端包处理器：必须注册在 init()——dedicated 服务器只触发 ServerLoadEvent、
        // 不触发 ClientLoadEvent，原先注册在 ClientLoadEvent 里时这四个处理器在专属服务器上
        // 永远不会生效（与 sat-launch 同因，故移到同一位置）
        netServer.addPacketHandler("pause", (p, time) -> {
            if (p == null || time == null || !state.isGame() || !allowServerPacket(p, "pause", 15f)) return;
            boolean isHost = isPauseAdmin(p);
            if (isHost) {
                state.set(state.isPaused() ? GameState.State.playing : GameState.State.paused);
                Call.clientPacketReliable(p.con, "paused", time);
                SiliconLog.info(p.name + " pause");
                return;
            }

            // 白名单按 UUID 鉴权（玩家显示名可任意伪造，绝不能用来授权）
            String pauseUuid = p.uuid();
            if (Vars.pauseMode == 1 || (Vars.pauseMode == 2 && pauseUuid != null && !pauseUuid.isEmpty()
                    && Vars.pauseWhitelist.contains(pauseUuid))) {
                state.set(state.isPaused() ? GameState.State.playing : GameState.State.paused);
                Call.clientPacketReliable(p.con, "paused", time);
                SiliconLog.info(p.name + " pause");
                return;
            }

            // 拒绝时显式回包，终止客户端重试并提示无权限
            Call.clientPacketReliable(p.con, "pause-denied", time);
        });

        netServer.addPacketHandler("pause-setmode", (p, data) -> {
            if (p == null || data == null || !isPauseAdmin(p) || !allowServerPacket(p, "pause-cfg", 10f)) return;
            try {
                Vars.pauseMode = Integer.parseInt(data.trim());
                if (Vars.pauseMode < 0 || Vars.pauseMode > 2) Vars.pauseMode = 0;
                savePauseSettings();
                broadcastPauseWhitelistToAdmins();
            } catch (NumberFormatException ignored) {}
        });

        netServer.addPacketHandler("pause-grant", (p, data) -> {
            if (p == null || data == null || !isPauseAdmin(p) || !allowServerPacket(p, "pause-cfg", 10f)) return;
            String target = resolvePauseTarget(data.replace("\r", "").replace("\n", ""));
            if (target == null || target.isEmpty() || target.length() > MAX_PAUSE_NAME_LEN) return;
            if (Vars.pauseWhitelist.size >= MAX_PAUSE_WHITELIST) return;
            if (!Vars.pauseWhitelist.contains(target)) {
                Vars.pauseWhitelist.add(target);
                savePauseSettings();
            }
            broadcastPauseWhitelistToAdmins();
        });

        netServer.addPacketHandler("pause-revoke", (p, data) -> {
            if (p == null || data == null || !isPauseAdmin(p) || !allowServerPacket(p, "pause-cfg", 10f)) return;
            String target = resolvePauseTarget(data.replace("\r", "").replace("\n", ""));
            if (target != null && Vars.pauseWhitelist.remove(target)) {
                savePauseSettings();
            }
            broadcastPauseWhitelistToAdmins();
        });

        netServer.addPacketHandler("pause-req-sync", (p, data) -> {
            if (p == null || !isPauseAdmin(p) || !allowServerPacket(p, "pause-sync", 10f)) return;
            sendPauseWhitelist(p);
        });

        Events.on(EventType.PlayerJoin.class, e -> {
            if (net.server() && e.player != null && isPauseAdmin(e.player)) {
                sendPauseWhitelist(e.player);
            }
        });

        Events.on(EventType.ResetEvent.class, e -> {
            remotePauseWhitelist.clear();
            if (!net.server() && Core.settings != null) {
                int m = Core.settings.getInt("pauseMode", 0);
                Vars.pauseMode = (m < 0 || m > 2) ? 0 : m;
            }
        });

        // 主界面自动检查 GitHub 更新（可在设置中关闭；有更新才显示横幅，初始隐藏）
        Events.on(EventType.ClientLoadEvent.class, e -> {
            if (Core.settings.getBool("updatecheck.autoCheck", true)) {
                UpdateChecker.check();
            }
            UpdateChecker.setupBanner();
        });

        Events.on(EventType.ClientLoadEvent.class, e -> {
            Drawable catIcon = (Silicon.MOD != null && Silicon.MOD.iconTexture != null)
                    ? new TextureRegionDrawable(new TextureRegion(Silicon.MOD.iconTexture))
                    : Icon.settings;
            ui.settings.addCategory("@settings.silicon.meta.category.name", catIcon, st -> {
                // rebuild（含点击「恢复默认设置」）时同步将持久化值写回运行期状态
                st.pref(new CustomSetting(t -> syncSettingsToRuntime()));

                // —— 方块搜索 ——
                addSection(st, "setting.silicon.group.blocksearch", false);
                st.checkPref("blocksearch.showHistory", true);
                st.checkPref("blocksearch.clearOnSelect", true);
                st.pref(new CustomSetting(t -> {
                    TextButton btn = t.button("", Styles.defaultt, () -> {
                        BlockSearch.clearAllHistory();
                        if (ui != null) {
                            ui.showInfoToast(Core.bundle.get("setting.blocksearch.clearHistory.done"), 2f);
                        }
                    }).width(240f).height(42f).padTop(4f).left().get();
                    btn.update(() -> {
                        int n = BlockSearch.historyCount();
                        btn.setText(Core.bundle.format("setting.blocksearch.clearHistory.btn", n));
                        btn.setDisabled(n <= 0);
                    });
                }));

                // —— 卫星与轨道 ——
                addSection(st, "setting.silicon.group.satellite", true);
                st.checkPref("satellite.pickSnapBuilding", true);
                st.checkPref("satellite.hoverTrajectory", true);
                st.pref(new CustomSetting(t -> {
                    TextButton btn = t.button("", Styles.defaultt, () -> {
                        silicon.util.SatelliteTrajectory.clearPins();
                        if (ui != null) {
                            ui.showInfoToast(Core.bundle.get("setting.satellite.clearPins.done"), 2f);
                        }
                    }).width(240f).height(42f).padTop(4f).left().get();
                    btn.update(() -> {
                        int pins = silicon.util.SatelliteTrajectory.pinnedCount();
                        btn.setText(Core.bundle.format("setting.satellite.clearPins.btn", pins));
                        btn.setDisabled(pins <= 0);
                    });
                }));

                // —— 信号显示 ——
                addSection(st, "setting.silicon.group.signal", true);
                st.checkPref("signal.hkey.toggle", true);
                // 数字模式 / 范围模式透明度（0~100%）
                st.sliderPref("signal.digitAlpha", 80, 0, 100, 5,
                        i -> Core.bundle.format("setting.signal.digitAlpha.value", i));
                st.sliderPref("signal.rangeAlpha", 45, 0, 100, 5,
                        i -> Core.bundle.format("setting.signal.rangeAlpha.value", i));

                // —— 物流中枢 ——
                addSection(st, "setting.silicon.group.hub", true);
                st.sliderPref("hubLinkOpacity", 100, 0, 100, 5, i -> i + "%");

                // —— 界面设置 ——
                addSection(st, "setting.silicon.group.ui", true);
                st.checkPref("universal-junction.newUI", true);
                st.checkPref("universal-junction.directWorkbench", false);

                // —— 消息面板 ——
                addSection(st, "setting.silicon.group.messagepanel", true);
                // 宽度（屏幕宽百分比，20%~50%）与最高位置（屏幕高百分比，20%~80%）
                st.sliderPref(MessagePanel.SET_WIDTH, (int) MessagePanel.DEFAULT_WIDTH_PERCENT,
                        (int) MessagePanel.MIN_WIDTH_PERCENT, (int) MessagePanel.MAX_WIDTH_PERCENT, 5,
                        i -> i + "%", i -> MessagePanel.applySettings());
                st.sliderPref(MessagePanel.SET_TOP, (int) MessagePanel.DEFAULT_TOP_PERCENT,
                        (int) MessagePanel.MIN_TOP_PERCENT, (int) MessagePanel.MAX_TOP_PERCENT, 5,
                        i -> i + "%", i -> MessagePanel.applySettings());
                st.sliderPref(MessageSystem.SET_MAX_MESSAGES, MessageSystem.DEFAULT_MAX_MESSAGES,
                        MessageSystem.MIN_MAX_MESSAGES, MessageSystem.MAX_MAX_MESSAGES, 5,
                        i -> i + "", i -> MessagePanel.applySettings());

                // —— 多人暂停 ——
                addSection(st, "setting.silicon.group.pause", true);
                st.sliderPref("pauseMode", 0, 0, 2, 1,
                        i -> Core.bundle.get("setting.pauseMode.value." + i, String.valueOf(i)),
                        i -> {
                            Vars.pauseMode = i;
                            if (net.client()) {
                                Call.serverPacketReliable("pause-setmode", String.valueOf(i));
                            } else if (net.server()) {
                                broadcastPauseWhitelistToAdmins();
                            }
                        });
                st.checkPref("pauseRequest", true);
                st.pref(new CustomSetting(t -> {
                    TextButton btn = t.button("", Styles.defaultt, Silicon::showWhitelistDialog)
                            .width(240f).height(42f).padTop(4f).left().get();
                    btn.update(() -> btn.setText(Core.bundle.format(
                            "setting.pauseWhitelist.btn",
                            (net.client() ? remotePauseWhitelist : Vars.pauseWhitelist).size)));
                }));

                // —— 快捷按键 ——
                addSection(st, "setting.silicon.group.keybinds", true);
                st.pref(new CustomSetting(t -> {
                    t.add(Core.bundle.get("setting.silicon.keybinds.summary"))
                            .color(Color.lightGray).wrap().growX().left().padBottom(4f);
                    t.row();
                    t.button(Core.bundle.get("setting.silicon.keybinds.open"), Styles.defaultt, () -> {
                        if (ui != null && ui.controls != null) ui.controls.show();
                    }).width(240f).height(42f).padTop(2f).left();
                }));

                // —— 更新与关于 ——
                addSection(st, "setting.silicon.group.update", true);
                st.pref(new CustomSetting(t -> {
                    String ver = (MOD != null && MOD.meta != null && MOD.meta.version != null)
                            ? MOD.meta.version : "unknown";
                    t.add(Core.bundle.format("setting.updatecheck.version", ver))
                            .color(Color.lightGray).left().padBottom(2f);
                }));
                st.checkPref("updatecheck.autoCheck", true);
                st.pref(new CustomSetting(t -> t.button(Core.bundle.get("setting.checkUpdate.name"),
                        Styles.defaultt, () -> UpdateChecker.check(true)).width(240f).height(42f).padTop(4f).left()));

                // —— 开发者调试 ——
                addSection(st, "setting.silicon.group.debug", true);
                st.checkPref("hubDebugLog", false, v -> silicon.world.blocks.distribution.ItemTransferHub.debugFlows = v);
                st.checkPref("loicDebugLog", false, v -> silicon.util.LoicWeapon.debug = v);

                // 灰色细线：与「恢复默认设置」分隔（注册为设置项，rebuild 时保留）
                st.pref(new CustomSetting(t -> t.image(Tex.whiteui).growX().height(2f).color(Pal.gray).padTop(10f).padBottom(8f)));

                SiliconLog.info("Loading settings.");
            });
        });

        Events.on(EventType.ClientLoadEvent.class, e -> {
            // 初始化常驻左边缘的消息面板，加入 HUD 组
            messagePanel = new MessagePanel();
            MessagePanel.setInstance(messagePanel);
            ui.hudGroup.addChild(messagePanel);
        });

        Events.on(EventType.ClientLoadEvent.class, e -> {
            // 启动时从持久化设置恢复运行期开关状态
            syncSettingsToRuntime();

            // 卫星状态广播（服务器 → 客机）：应用主机权威状态（在轨数/归属信号/待发射数镜像）。
            // 包处理器在网络线程回调——一切状态/UI 操作必须 post 回主线程
            netClient.addPacketHandler("sat-state", s -> Core.app.post(() -> SatelliteManager.applyState(s)));
            // 卫星发射五阶段动画同步（服务器 → 全员客机）：格式 "ltx,lty|type|orbit|ctx,cty"
            netClient.addPacketHandler("sat-launch-fx", s -> Core.app.post(() -> {
                if (s == null || world == null) return;
                try {
                    String[] parts = s.split("\\|", -1);
                    if (parts.length < 3) return;
                    String[] lxy = parts[0].split(",");
                    if (lxy.length != 2) return;
                    int ltx = Integer.parseInt(lxy[0].trim());
                    int lty = Integer.parseInt(lxy[1].trim());
                    int type = Integer.parseInt(parts[1].trim());
                    int orbit = Integer.parseInt(parts[2].trim());
                    mindustry.world.Tile lt = world.tile(ltx, lty);
                    float soundX = ltx * 8f, soundY = lty * 8f;
                    if (lt != null && lt.build instanceof silicon.world.blocks.satellite.SatelliteLauncher.SatelliteLauncherBuild lb
                            && type >= 0 && orbit >= 0) {
                        lb.triggerLaunchAnim(type, orbit);
                        soundX = lb.x;
                        soundY = lb.y;
                    } else if (lt != null) {
                        soundX = lt.worldx();
                        soundY = lt.worldy();
                    }
                    silicon.util.SiliconSounds.playOrFallback("satellite-launch", mindustry.gen.Sounds.coreLaunch,
                            soundX, soundY, 1f, 1f);
                    if (parts.length >= 4) {
                        String[] cxy = parts[3].split(",");
                        if (cxy.length == 2) {
                            mindustry.world.Tile ct = world.tile(
                                    Integer.parseInt(cxy[0].trim()), Integer.parseInt(cxy[1].trim()));
                            if (ct != null && ct.build instanceof silicon.world.blocks.satellite.SatelliteConsole.SatelliteConsoleBuild cb) {
                                cb.triggerUplinkPulse();
                            }
                        }
                    }
                } catch (NumberFormatException ignoredBadFx) {
                }
            }));
            // 离子炮开关回执（服务器 → 请求者）：用权威值覆盖客机的乐观更新
            netClient.addPacketHandler("sat-loic-result", s -> Core.app.post(() -> {
                if (s == null) return;
                try {
                    String[] f = s.split("\\|", -1);
                    if (f.length != 3) return;
                    silicon.world.blocks.satellite.SatelliteConsole.applyLoicState(
                            Integer.parseInt(f[0].trim()),
                            Integer.parseInt(f[1].trim()),
                            Integer.parseInt(f[2].trim()));
                } catch (NumberFormatException ignoredBadResult) {
                }
            }));
            // 离子炮手动优先打击标定广播（服务器 → 同队客机）：格式 "unitId|mode|p1|p2"
            netClient.addPacketHandler("sat-loic-target", s -> Core.app.post(() -> {
                if (s == null) return;
                try {
                    String[] f = s.split("\\|", -1);
                    if (f.length != 4) return;
                    int unitId = Integer.parseInt(f[0].trim());
                    int mode = Integer.parseInt(f[1].trim());
                    float p1 = Float.parseFloat(f[2].trim());
                    float p2 = Float.parseFloat(f[3].trim());
                    if (!Float.isFinite(p1) || !Float.isFinite(p2)) return;
                    silicon.world.blocks.satellite.SatelliteConsole.applyLoicTarget(unitId, mode, p1, p2);
                } catch (NumberFormatException ignoredBadTarget) {
                }
            }));
            // 定时/TOT 排程同步（服务器 → 同队客机）
            netClient.addPacketHandler("sat-schedule-sync", s -> Core.app.post(() ->
                    silicon.world.blocks.satellite.SatelliteConsole.applyScheduleSync(s)));
            // LOIC 反星光束特效（服务器 → 客机）：格式 "sx,sy|hx,hy"
            netClient.addPacketHandler("sat-loic-beam", s -> Core.app.post(() -> {
                if (s == null) return;
                try {
                    String[] parts = s.split("\\|", -1);
                    if (parts.length != 2) return;
                    String[] sxy = parts[0].split(",", -1);
                    String[] hxy = parts[1].split(",", -1);
                    if (sxy.length != 2 || hxy.length != 2) return;
                    float sx = Float.parseFloat(sxy[0].trim());
                    float sy = Float.parseFloat(sxy[1].trim());
                    float hx = Float.parseFloat(hxy[0].trim());
                    float hy = Float.parseFloat(hxy[1].trim());
                    if (!Float.isFinite(sx) || !Float.isFinite(sy) || !Float.isFinite(hx) || !Float.isFinite(hy)) return;
                    float rot = arc.math.Angles.angle(sx, sy, hx, hy);
                    silicon.util.SiliconSounds.playOrFallback("loic-beam", mindustry.gen.Sounds.shootForeshadow,
                            sx, sy, arc.math.Mathf.random(0.95f, 1.05f), 0.9f);
                    silicon.util.LoicWeapon.playLoicBeamFx(sx, sy, hx, hy, rot);
                } catch (NumberFormatException ignoredBadBeam) {
                }
            }));
            // LOIC 自动对地打击视觉同步（服务器 → 可见远端客机）：格式 "unitId|teamId|sx,sy|ax,ay"
            netClient.addPacketHandler("sat-loic-ground", s -> Core.app.post(() -> {
                if (s == null) return;
                try {
                    String[] parts = s.split("\\|", -1);
                    if (parts.length != 4) return;
                    int unitId = Integer.parseInt(parts[0].trim());
                    int teamId = Integer.parseInt(parts[1].trim());
                    String[] sxy = parts[2].split(",", -1);
                    String[] axy = parts[3].split(",", -1);
                    if (sxy.length != 2 || axy.length != 2) return;
                    float sx = Float.parseFloat(sxy[0].trim());
                    float sy = Float.parseFloat(sxy[1].trim());
                    float ax = Float.parseFloat(axy[0].trim());
                    float ay = Float.parseFloat(axy[1].trim());
                    if (!Float.isFinite(sx) || !Float.isFinite(sy) || !Float.isFinite(ax) || !Float.isFinite(ay)) return;
                    silicon.util.LoicWeapon.playLoicGroundShotFx(unitId, teamId, sx, sy, ax, ay);
                } catch (NumberFormatException ignoredBadGround) {
                }
            }));
            // ASAT 拦截炮开火特效同步（服务器 → 远端客机）：格式 "tx,ty|ux,uy|killed"
            netClient.addPacketHandler("sat-asat-shot", s -> Core.app.post(() -> {
                if (s == null || world == null) return;
                try {
                    String[] parts = s.split("\\|", -1);
                    if (parts.length != 3) return;
                    String[] txy = parts[0].split(",", -1);
                    String[] uxy = parts[1].split(",", -1);
                    if (txy.length != 2 || uxy.length != 2) return;
                    int tx = Integer.parseInt(txy[0].trim());
                    int ty = Integer.parseInt(txy[1].trim());
                    float ux = Float.parseFloat(uxy[0].trim());
                    float uy = Float.parseFloat(uxy[1].trim());
                    boolean killed = "1".equals(parts[2].trim());
                    if (!Float.isFinite(ux) || !Float.isFinite(uy)) return;
                    mindustry.world.Tile tile = world.tile(tx, ty);
                    if (tile != null && tile.build instanceof silicon.world.blocks.defense.AsatInterceptor.AsatInterceptorBuild ab) {
                        ab.triggerShotVisuals(ux, uy, killed);
                    }
                } catch (NumberFormatException ignoredBadShot) {
                }
            }));
            // 高价值卫星被动 ECM 诱饵爆闪特效与客机拦截塔失锁镜像（服务器 → 全员客机）：格式 "x|y[|unitId]"
            netClient.addPacketHandler("sat-ecm-fx", s -> Core.app.post(() -> {
                if (s == null) return;
                try {
                    String[] f = s.split("\\|", -1);
                    if (f.length < 2) return;
                    float ex = Float.parseFloat(f[0].trim());
                    float ey = Float.parseFloat(f[1].trim());
                    if (!Float.isFinite(ex) || !Float.isFinite(ey)) return;
                    silicon.util.SatelliteLaunchVfx.triggerEcmFx(ex, ey);
                    if (f.length >= 3 && mindustry.gen.Groups.unit != null) {
                        int uid = Integer.parseInt(f[2].trim());
                        mindustry.gen.Unit u = mindustry.gen.Groups.unit.getByID(uid);
                        if (u != null) {
                            arc.struct.Seq<silicon.world.blocks.defense.AsatInterceptor.AsatInterceptorBuild> asats =
                                    silicon.world.blocks.defense.AsatInterceptor.allInterceptors();
                            for (int i = 0; i < asats.size; i++) {
                                silicon.world.blocks.defense.AsatInterceptor.AsatInterceptorBuild ab = asats.get(i);
                                if (ab.target == u) {
                                    ab.lockTimer = 0f;
                                    ab.ecmBlindTimer = SatelliteManager.ECM_BLIND_TICKS;
                                }
                            }
                        }
                    }
                } catch (NumberFormatException ignoredBadEcm) {
                }
            }));
            // 发射失败反馈（服务器 → 请求者）
            netClient.addPacketHandler("sat-result", s -> Core.app.post(() -> {
                if (s == null || ui == null) return;
                if (s.equals("disabled")) {
                    ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.disabled"), 3f);
                    return;
                }
                if (s.equals("fail")) {
                    // 服务端通用失败（包格式/越权/控制台失效/处理异常等，细节只留在服务器日志）
                    ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.fail"), 3f);
                    return;
                }
                if (s.equals("busy")) {
                    // 请求过快被限流（与真实失败区分，见服务端 sat-launch 的限流分支）
                    ui.showInfoToast(Core.bundle.get("block.silicon-satellite-console.busy"), 3f);
                    return;
                }
                try {
                    int result = Integer.parseInt(s.trim());
                    if (result == SatelliteManager.LAUNCH_OK) return;
                    String key;
                    switch (result) {
                        case SatelliteManager.LAUNCH_NO_READY: key = "block.silicon-satellite-console.noready"; break;
                        case SatelliteManager.LAUNCH_NO_FUEL: key = "block.silicon-satellite-console.nofuel"; break;
                        case SatelliteManager.LAUNCH_NO_POWER: key = "block.silicon-satellite-console.nopower"; break;
                        case SatelliteManager.LAUNCH_ORBIT_FORBIDDEN: key = "block.silicon-satellite-console.orbitForbidden"; break;
                        case SatelliteManager.LAUNCH_NO_HUB: key = "block.silicon-satellite-console.nohub"; break;
                        case SatelliteManager.LAUNCH_MULTI_HUB: key = "block.silicon-satellite-console.multihub"; break;
                        case SatelliteManager.LAUNCH_MULTI_CONSOLE: key = "block.silicon-satellite-console.multiconsole"; break;
                        default: key = "block.silicon-satellite-console.fail"; break;
                    }
                    ui.showInfoToast(Core.bundle.get(key), 3f);
                } catch (NumberFormatException ignored) {
                }
            }));

            // 暂停请求的确认/拒绝回包（服务器 → 请求者）
            netClient.addPacketHandler("paused", s -> Vars.pause.complete = true);
            netClient.addPacketHandler("pause-denied", s -> Core.app.post(() -> {
                Vars.pause.complete = true;
                if (ui != null) ui.showInfoToast(Core.bundle.get("pause.denied"), 3f);
            }));
            // 服务端权威暂停白名单镜像同步（服务器 → 远端管理员客户端，不覆写本机持久化配置）
            netClient.addPacketHandler("pause-sync", s -> Core.app.post(() -> {
                if (s == null || !net.client()) return;
                String[] lines = s.split("\n", -1);
                if (lines.length == 0) return;
                try {
                    int m = Integer.parseInt(lines[0].trim());
                    if (m >= 0 && m <= 2) Vars.pauseMode = m;
                } catch (NumberFormatException ignored) {}
                remotePauseWhitelist.clear();
                for (int i = 1; i < lines.length && remotePauseWhitelist.size < MAX_PAUSE_WHITELIST; i++) {
                    String entry = lines[i].replace("\r", "").trim();
                    if (!entry.isEmpty() && !remotePauseWhitelist.contains(entry)) {
                        remotePauseWhitelist.add(entry);
                    }
                }
                if (activeWhitelistRebuild != null) activeWhitelistRebuild.run();
            }));
        });

        Events.run(EventType.Trigger.update, () -> {
            if (!state.isGame()) return;
            // 卫星状态周期广播（控制台卫星名称/制造中字段保鲜，约 0.5s；服务器端）
            if (net.server() && ++satelliteBroadcastTick >= 30) {
                satelliteBroadcastTick = 0;
                SatelliteManager.periodicBroadcastAll();
            }
            if (net.client() && Core.settings.getBool("pauseRequest", true)) {
                boolean typing = (Core.scene != null && Core.scene.hasKeyboard())
                        || (ui != null && ui.chatfrag != null && ui.chatfrag.shown());
                if (!typing && Core.input.keyTap(Binding.pause)) {
                    String time = String.valueOf(Time.millis());
                    Call.serverPacketReliable("pause", time);
                    Vars.pause = new Vars.Pause(time);
                } else if (!Vars.pause.complete && Vars.pause.time != null && !Vars.pause.time.isEmpty()) {
                    try {
                        long sentAt = Long.parseLong(Vars.pause.time);
                        long now = Time.millis();
                        if (now - sentAt > 60_000L || now < sentAt) {
                            if (Vars.pause.retries >= 2) {
                                // 兼容不回包 pause-denied 的旧服务器：最多重试 2 次即停止，防止无休止重发
                                Vars.pause.complete = true;
                            } else {
                                String time = String.valueOf(now);
                                Call.serverPacketReliable("pause", time);
                                Vars.pause.time = time;
                                Vars.pause.retries++;
                            }
                        }
                    } catch (NumberFormatException ignored) {
                        Vars.pause.complete = true;
                    }
                }
            }
        });

        Events.on(EventType.PlayerChatEvent.class, e -> {
            String msg = e.message;
            if (msg == null || !msg.startsWith("!pause")) return;
            // !pause 命令只在服务器进程上处理（客机/单机没有服务端权限，也没有 NetConnection 可回信）
            if (!net.server()) return;
            handlePauseCommand(e.player, msg);
        });

        // —— 消息面板开关按键 ——
        // 默认 I 键切换面板展开/收起（可在按键设置中重绑定，仅游戏内且非输入态生效）
        Events.run(EventType.Trigger.update, () -> {
            if (!state.isGame()) return;
            boolean typing = (Core.scene != null && Core.scene.hasKeyboard())
                    || (ui != null && ui.chatfrag != null && ui.chatfrag.shown());
            if (!typing && messagePanel != null && keyToggleMessagePanel != null
                && Core.input.keyTap(keyToggleMessagePanel)) {
                messagePanel.toggle();
            }
        });
    }

    /**
     * 判断玩家 UUID 是否有效。
     * Mindustry 客机端上所有玩家的 {@code Player.con} 为 {@code null}，导致 {@code Player.uuid()}
     * 恒返回占位符 {@code "[LOCAL]"}，绝不能把该占位符当作真实白名单 UUID。
     */
    private static boolean isValidPlayerUuid(String uid) {
        return uid != null && !uid.isEmpty() && !"[LOCAL]".equals(uid);
    }

    /**
     * 把管理员输入（玩家名或 UUID）解析成白名单条目（UUID）。
     * 在线玩家按 UUID 精确匹配或按名字（忽略颜色码与大小写）匹配后取其 UUID；
     * 找不到（或本端拿不到 UUID，如客户端）时原样返回，由服务端再次解析。
     * 注意：旧版本按玩家名保存的白名单条目不再生效，需要重新授权。
     */
    private static String resolvePauseTarget(String input) {
        if (input == null) return null;
        String in = input.trim();
        if (in.isEmpty()) return null;
        if (mindustry.gen.Groups.player != null) {
            String plain = arc.util.Strings.stripColors(in);
            for (Player q : mindustry.gen.Groups.player) {
                if (q == null) continue;
                String uid = q.uuid();
                if (!isValidPlayerUuid(uid)) continue;
                if (in.equals(uid) || plain.equalsIgnoreCase(arc.util.Strings.stripColors(q.name))) return uid;
            }
        }
        return in;
    }

    /** 白名单条目的显示文字：在线玩家显示“名字 (UUID)”，其余原样显示。 */
    private static String pauseEntryLabel(String entry) {
        if (isValidPlayerUuid(entry) && mindustry.gen.Groups.player != null) {
            for (Player q : mindustry.gen.Groups.player) {
                if (q != null && isValidPlayerUuid(q.uuid()) && entry.equals(q.uuid())) {
                    return q.name + " (" + entry + ")";
                }
            }
        }
        return entry;
    }

    public static void showWhitelistDialog() {
        BaseDialog dialog = new BaseDialog(Core.bundle.get("hubWhitelist.title"));
        dialog.cont.top();

        final boolean remote = net.client();
        final arc.struct.Seq<String> entries = remote ? remotePauseWhitelist : Vars.pauseWhitelist;
        if (remote) {
            Call.serverPacketReliable("pause-req-sync", "");
        }

        final Runnable[] rebuild = new Runnable[1];
        final arc.func.Cons<String> grantName = raw -> {
            String cleaned = raw == null ? "" : raw.replace("\r", "").replace("\n", "").trim();
            // 远端管理员无权读取其他玩家的真实 UUID（Player.uuid() 在客机恒返回 "[LOCAL]"），
            // 直接把清洗后的玩家名或 UUID 发给服务端，由服务端完成真实 UUID 解析与去重。
            String input = remote ? cleaned : resolvePauseTarget(cleaned);
            if (input == null || input.isEmpty()) return;
            if (input.length() > MAX_PAUSE_NAME_LEN) {
                if (ui != null) ui.showInfoToast(Core.bundle.get("hubWhitelist.tooLong"), 2f);
                return;
            }
            if (entries.contains(input)) {
                if (ui != null) ui.showInfoToast(Core.bundle.get("hubWhitelist.exists"), 2f);
                return;
            }
            if (entries.size >= MAX_PAUSE_WHITELIST) {
                if (ui != null) ui.showInfoToast(Core.bundle.format("hubWhitelist.full", MAX_PAUSE_WHITELIST), 2f);
                return;
            }
            if (remote) {
                // 远端管理员只发服务端请求，由服务端解析 UUID 后经 pause-sync 回推刷新镜像
                Call.serverPacketReliable("pause-grant", input);
            } else {
                entries.add(input);
                savePauseSettings();
                broadcastPauseWhitelistToAdmins();
                rebuild[0].run();
            }
        };

        rebuild[0] = () -> {
            dialog.cont.clearChildren();
            dialog.cont.top();

            float paneW = Math.min(460f, Math.max(300f, Core.graphics.getWidth() * 0.65f));
            dialog.cont.add(Core.bundle.format("hubWhitelist.count", entries.size, MAX_PAUSE_WHITELIST))
                    .color(Pal.accent).left().width(paneW).padBottom(6f).row();

            ScrollPane listPane = dialog.cont.pane(Styles.noBarPane, list -> {
                list.top().left();
                if (entries.isEmpty()) {
                    list.add(Core.bundle.get("hubWhitelist.empty")).color(Color.lightGray).pad(16f).center().growX();
                } else {
                    for (int i = 0; i < entries.size; i++) {
                        final String name = entries.get(i);
                        list.table(Styles.black6, row -> {
                            row.margin(4f, 8f, 4f, 6f);
                            row.add(pauseEntryLabel(name)).growX().left();
                            row.button(Core.bundle.get("hubWhitelist.remove"), Styles.flatBordert, () -> {
                                entries.remove(name);
                                if (remote) {
                                    Call.serverPacketReliable("pause-revoke", name);
                                } else {
                                    savePauseSettings();
                                    broadcastPauseWhitelistToAdmins();
                                }
                                rebuild[0].run();
                            }).size(64f, 30f).padLeft(8f);
                        }).growX().padBottom(4f).row();
                    }
                }
            }).width(paneW).maxHeight(260f).padBottom(8f).get();
            listPane.setScrollingDisabled(true, false);
            dialog.cont.row();

            // 手动输入添加（支持回车提交）
            dialog.cont.table(t -> {
                TextField field = t.field("", text -> {}).growX().height(38f).padRight(6f).get();
                field.setMessageText(Core.bundle.get("hubWhitelist.placeholder"));
                field.setMaxLength(MAX_PAUSE_NAME_LEN);
                Runnable submit = () -> {
                    String text = field.getText();
                    field.clearText();
                    grantName.get(text);
                };
                field.addListener(new InputListener() {
                    @Override
                    public boolean keyDown(InputEvent event, KeyCode keycode) {
                        if (keycode == KeyCode.enter) {
                            submit.run();
                            return true;
                        }
                        return false;
                    }
                });
                t.button(Core.bundle.get("hubWhitelist.add"), Styles.flatBordert, submit).size(72f, 38f);
            }).width(paneW).padBottom(8f).row();

            // 在线玩家一键快捷添加（多人局中免手动敲颜色代码或长名字；主机按 UUID 授权防昵称伪造，远端传名字由服务端解析）
            if (state != null && state.isGame() && Groups.player != null && Groups.player.size() > 0) {
                int addable = 0;
                for (Player p : Groups.player) {
                    if (p == null || p.name == null) continue;
                    String pname = p.name.trim();
                    if (pname.isEmpty()) continue;
                    String uid = p.uuid();
                    String key = (!remote && isValidPlayerUuid(uid)) ? uid : pname;
                    if (!entries.contains(key)) {
                        addable++;
                    }
                }
                if (addable > 0) {
                    dialog.cont.add(Core.bundle.get("hubWhitelist.online"))
                            .color(Color.lightGray).left().width(paneW).padBottom(4f).row();
                    dialog.cont.pane(Styles.noBarPane, online -> {
                        online.left();
                        for (Player p : Groups.player) {
                            if (p == null || p.name == null) continue;
                            final String pname = p.name.trim();
                            if (pname.isEmpty()) continue;
                            final String uid = p.uuid();
                            final String key = (!remote && isValidPlayerUuid(uid)) ? uid : pname;
                            if (entries.contains(key)) continue;
                            online.button("+ " + pname, Styles.cleart, () -> grantName.get(key))
                                    .height(32f).padRight(4f).padBottom(2f);
                        }
                    }).width(paneW).height(42f).padBottom(4f);
                }
            }
        };

        activeWhitelistRebuild = rebuild[0];
        dialog.hidden(() -> {
            if (activeWhitelistRebuild == rebuild[0]) activeWhitelistRebuild = null;
        });
        rebuild[0].run();
        dialog.addCloseButton();
        dialog.show();
    }

    /** 将持久化设置同步到运行期状态（启动与「恢复默认设置」触发 SettingsTable.rebuild 时调用）。 */
    private static void syncSettingsToRuntime() {
        if (Core.settings == null) return;
        int m = Core.settings.getInt("pauseMode", 0);
        Vars.pauseMode = (m < 0 || m > 2) ? 0 : m;
        silicon.world.blocks.distribution.ItemTransferHub.debugFlows = Core.settings.getBool("hubDebugLog", false);
        silicon.util.LoicWeapon.debug = Core.settings.getBool("loicDebugLog", false);
        MessagePanel.applySettings();
    }

    /** 从持久化设置恢复多人暂停模式与白名单。 */
    private static void loadPauseSettings() {
        if (Core.settings == null) return;
        int m = Core.settings.getInt("pauseMode", 0);
        Vars.pauseMode = (m < 0 || m > 2) ? 0 : m;
        Vars.pauseWhitelist.clear();
        String saved = Core.settings.getString("pauseWhitelist", "");
        if (saved != null && !saved.isEmpty()) {
            for (String line : saved.split("\n")) {
                String name = line.trim();
                if (!name.isEmpty() && !Vars.pauseWhitelist.contains(name)) {
                    Vars.pauseWhitelist.add(name);
                }
            }
        }
    }

    /** 持久化多人暂停模式与白名单，避免重启服务器/客户端后配置丢失。 */
    private static void savePauseSettings() {
        if (Core.settings == null) return;
        Core.settings.put("pauseMode", Vars.pauseMode);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Vars.pauseWhitelist.size; i++) {
            String n = Vars.pauseWhitelist.get(i);
            if (n == null) continue;
            n = n.replace("\r", "").replace("\n", "").trim();
            if (n.isEmpty()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(n);
        }
        Core.settings.put("pauseWhitelist", sb.toString());
    }

    /** 回复暂停命令的执行者：远程玩家走 infoMessage；听服房主 con 为 null，改为本地弹窗（无头服务器无 UI，直接忽略） */
    private static void sendPauseInfo(Player p, String text) {
        if (p == null) return;
        if (p.con != null) {
            Call.infoMessage(p.con, text);
        } else if (!headless && ui != null) {
            ui.showInfo(text);
        }
    }

    private void handlePauseCommand(Player p, String msg) {
        if (p == null) return;
        // 最多拆成 3 段：命令 / 子命令 / 其余（玩家名可含空格）
        String[] parts = msg.split(" ", 3);
        if (parts.length < 2) return;

        boolean isHost = isPauseAdmin(p);

        switch (parts[1]) {
            case "on":
                if (!isHost) return;
                Vars.pauseMode = 1;
                savePauseSettings();
                broadcastPauseWhitelistToAdmins();
                sendPauseInfo(p, "[accent]Pause mode: All players");
                break;
            case "off":
                if (!isHost) return;
                Vars.pauseMode = 0;
                savePauseSettings();
                broadcastPauseWhitelistToAdmins();
                sendPauseInfo(p, "[accent]Pause mode: Admins only");
                break;
            case "custom":
                if (!isHost) return;
                Vars.pauseMode = 2;
                savePauseSettings();
                broadcastPauseWhitelistToAdmins();
                sendPauseInfo(p, "[accent]Pause mode: Custom whitelist");
                break;
            case "grant":
                if (!isHost || parts.length < 3) return;
                String grantTarget = resolvePauseTarget(parts[2].replace("\r", "").replace("\n", ""));
                if (grantTarget != null && !grantTarget.isEmpty() && grantTarget.length() <= MAX_PAUSE_NAME_LEN
                        && Vars.pauseWhitelist.size < MAX_PAUSE_WHITELIST
                        && !Vars.pauseWhitelist.contains(grantTarget)) {
                    Vars.pauseWhitelist.add(grantTarget);
                    savePauseSettings();
                    broadcastPauseWhitelistToAdmins();
                }
                sendPauseInfo(p, "[accent]Granted pause to: " + grantTarget);
                break;
            case "revoke":
                if (!isHost || parts.length < 3) return;
                String revokeTarget = resolvePauseTarget(parts[2]);
                if (revokeTarget != null && Vars.pauseWhitelist.remove(revokeTarget)) {
                    savePauseSettings();
                    broadcastPauseWhitelistToAdmins();
                }
                sendPauseInfo(p, "[accent]Revoked pause from: " + revokeTarget);
                break;
            case "list":
                if (!isHost) return;
                String list = Vars.pauseWhitelist.isEmpty() ? "(empty)" : Vars.pauseWhitelist.toString(", ");
                sendPauseInfo(p, "[accent]Whitelist: " + list);
                break;
        }
    }

    /**
     * 在设置表中插入一个「分类标题」：可选上方分隔横线 + 强调色分类名（左对齐）。
     * 注册为设置项，rebuild（恢复默认/切换分类）时自动保留。
     */
    private static void addSection(SettingsMenuDialog.SettingsTable st, String labelKey, boolean topDivider) {
        st.pref(new CustomSetting(t -> {
            if (topDivider) {
                t.image(Tex.whiteui).growX().height(2f).color(Pal.gray).padTop(10f).padBottom(4f);
                t.row();
            }
            t.add(Core.bundle.get(labelKey)).color(Pal.accent).fontScale(1.08f).padTop(topDivider ? 2f : 4f).padBottom(4f).left();
        }));
    }
}
