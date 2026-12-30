package silicon.ui;

import arc.Core;
import arc.graphics.Color;
import arc.math.Mathf;
import arc.scene.event.Touchable;
import arc.scene.ui.Label;
import arc.scene.ui.ScrollPane;
import arc.scene.ui.TextButton;
import arc.scene.ui.layout.Table;
import arc.struct.ObjectSet;
import arc.struct.Seq;
import mindustry.Vars;
import mindustry.game.Team;
import mindustry.ui.Styles;
import silicon.util.SatelliteManager;
import silicon.util.SignalOverlay;
import silicon.world.blocks.signal.SignalChannel;
import silicon.world.blocks.signal.SignalJammer;
import silicon.world.blocks.signal.SignalSource;
import silicon.world.blocks.signal.SignalSource.SignalSourceBuild;

/**
 * H 键信号视角底部交互栏：
 * <ul>
 *   <li>第一行：当前视角模式（自动 / 悬停 / 锁定编码 / 信道筛选） + 光标所在格的实时探针读数；</li>
 *   <li>第二行：信道筛选按钮（全部 / #1~#5） + 本队彩色编码图例条（点击锁定单码，再点或点「自动」解除）。</li>
 * </ul>
 * 仅在客户端初始化；非可见时隐藏且不拦截地图点击。
 */
public class SignalOverlayHud {
    private static Table root;
    private static Label statusLabel;
    private static Label probeLabel;
    private static Table legendRow;
    private static final TextButton[] channelButtons = new TextButton[SignalJammer.CHANNEL_MAX + 1];
    private static final Seq<TextButton> legendButtons = new Seq<>();
    private static TextButton autoButton;
    private static String lastLegendSig = "";
    /** 本帧是否需要重新 pack（只在图例重建/初始化后置位；文本读数变化不再触发布局） */
    private static boolean needPack = true;
    /** 复用字符串与集合缓冲，消除 H 键开启时的每帧堆分配 */
    private static final StringBuilder statusBuf = new StringBuilder(96);
    private static final StringBuilder legendSigBuf = new StringBuilder(96);
    private static final ObjectSet<String> legendSeen = new ObjectSet<>();

    /**
     * 固定列宽：光标读数每帧都在变（坐标位数、强度数字都会变），如果让 Label 决定宽度，
     * root.pack() 后整条 HUD 的宽度每帧变化，居中位置随之左右跳动——这就是"奇怪的抖动"。
     * 固定这两列宽度后，HUD 外框宽度恒定，读数变化只影响文字本身。
     */
    private static final float STATUS_WIDTH = 320f;
    private static final float PROBE_WIDTH = 500f;
    private static final float LEGEND_WIDTH = 520f;
    /**
     * 图例按钮固定宽度（实测原因：Arc 的 Label 在用 {@code setFontScale(0.76)} 之后，
     * {@code getPrefWidth()} 会在两帧之间来回跳（同一段「自动」文字 12.92 ↔ 25.08），
     * TextButton 的 prefWidth 跟着变 → 图例行重排 → 自动 / 编码按钮左右抖动。
     * 按钮显式给死宽度后，布局不再读取那个不稳定的 prefWidth）。
     */
    private static final float AUTO_BUTTON_WIDTH = 44f;
    private static final float LEGEND_BUTTON_WIDTH = 84f;

    public static void init() {
        if (Vars.headless || Vars.ui == null || Vars.ui.hudGroup == null) return;
        if (root != null) root.remove();

        root = new Table(Styles.black6);
        root.margin(4f, 8f, 4f, 8f);
        root.touchable = Touchable.childrenOnly;
        root.visible = false;

        // 第 1 行：模式状态 + 光标探针读数
        root.table(top -> {
            statusLabel = new Label("", Styles.outlineLabel);
            statusLabel.setFontScale(0.75f);
            probeLabel = new Label("", Styles.outlineLabel);
            probeLabel.setFontScale(0.75f);
            top.left();
            top.add(statusLabel).width(STATUS_WIDTH).left().padRight(14f);
            top.add(probeLabel).width(PROBE_WIDTH).left();
        }).row();

        // 第 2 行：信道筛选（全部 / #1~#5） + 彩色编码图例（点击锁定）
        root.table(bar -> {
            // 信道按钮
            for (int ch = 0; ch <= SignalJammer.CHANNEL_MAX; ch++) {
                final int c = ch;
                String text = c == 0 ? Core.bundle.get("signal.overlay.filter.all") : "#" + c;
            TextButton btn = new TextButton(text, Styles.flatTogglet);
                btn.getLabel().setFontScale(0.76f);
                btn.clicked(() -> SignalOverlay.toggleFilterChannel(c));
                channelButtons[c] = btn;
                bar.add(btn).size(c == 0 ? 44f : 32f, 24f).padRight(2f);
            }
            bar.add("|").color(Color.gray).padLeft(4f).padRight(6f);

            legendRow = new Table();
            ScrollPane pane = new ScrollPane(legendRow, Styles.noBarPane);
            pane.setScrollingDisabled(false, true);
            bar.add(pane).width(LEGEND_WIDTH).height(26f);
        }).padTop(3f).row();

        Vars.ui.hudGroup.addChild(root);
        root.pack();
        needPack = false;
        lastLegendSig = "";
    }

    public static void reset() {
        lastLegendSig = "";
        needPack = true;
        if (root != null) root.visible = false;
    }

    public static void hide() {
        if (root != null) root.visible = false;
    }

    public static void update(Team team, String viewCode, String lockedCode, int filterChannel, SignalOverlay.ProbeResult probe) {
        if (root == null) return;

        // 1) 状态行文本
        statusBuf.setLength(0);
        statusBuf.append(Core.bundle.get("signal.overlay.hint"));
        if (lockedCode != null) {
            statusBuf.append(Core.bundle.format("signal.overlay.view.locked", lockedCode));
        } else if (viewCode != null) {
            statusBuf.append(Core.bundle.format("signal.overlay.view.code", viewCode));
        } else {
            statusBuf.append(Core.bundle.get("signal.overlay.view.auto"));
        }
        if (filterChannel >= 1 && filterChannel <= SignalJammer.CHANNEL_MAX) {
            statusBuf.append(Core.bundle.format("signal.overlay.view.channel", filterChannel));
        }
        statusLabel.setText(statusBuf);

        // 2) 光标探针读数
        if (probe != null) {
            if (probe.totalEff > 0f) {
                String codeTag = probe.code == null ? "---" : probe.code;
                String relayTag = Core.bundle.get(probe.relayCapable
                        ? "signal.overlay.probe.relayOk" : "signal.overlay.probe.relayWeak");
                probeLabel.setText(Core.bundle.format("signal.overlay.probe.active",
                        probe.gx, probe.gy, codeTag, probe.channel,
                        Mathf.round(probe.totalEff), relayTag,
                        Mathf.round(probe.groundEff), Mathf.round(probe.satEff),
                        Mathf.round(probe.interference)));
            } else if (probe.jammed) {
                probeLabel.setText(Core.bundle.format("signal.overlay.probe.jammed",
                        probe.gx, probe.gy, Mathf.round(probe.interference)));
            } else {
                probeLabel.setText(Core.bundle.format("signal.overlay.probe.none", probe.gx, probe.gy));
            }
        }

        // 3) 同步信道按钮选中态
        for (int ch = 0; ch <= SignalJammer.CHANNEL_MAX; ch++) {
            if (channelButtons[ch] != null) {
                channelButtons[ch].setChecked(filterChannel == ch);
            }
        }

        // 4) 按签名按需重建彩色编码图例条
        String sig = legendSignature(team);
        if (!sig.equals(lastLegendSig)) {
            lastLegendSig = sig;
            rebuildLegend(team);
            needPack = true;
        }
        syncLegendChecked(lockedCode);

        // 5) 居中停靠在底部：列宽固定 + 只在布局变化时 pack（读数变化不再让整条 HUD 左右跳）
        root.visible = true;
        if (needPack) {
            needPack = false;
            root.pack();
        }
        float x = Core.graphics.getWidth() * 0.5f - root.getWidth() * 0.5f;
        root.setPosition(Mathf.round(Mathf.clamp(x, 8f, Math.max(8f, Core.graphics.getWidth() - root.getWidth() - 8f))), 34f);
    }

    private static String legendSignature(Team team) {
        Seq<SignalSourceBuild> srcs = SignalSource.allSources(team);
        legendSigBuf.setLength(0);
        legendSeen.clear();
        legendSigBuf.append(team == null ? -1 : team.id).append('|');
        for (int i = 0; i < srcs.size; i++) {
            SignalSourceBuild s = srcs.get(i);
            if (s.signal == null) continue;
            legendSeen.add(s.signal.name);
            legendSigBuf.append(s.signal.name).append('#').append(s.channel).append(',');
        }
        // 失去地面源但处于 18s 通信星应急维持期的编码同样纳入图例，避免 H 键图例突然消失
        if (team != null) {
            Seq<SatelliteManager.SatelliteRecord> sats = SatelliteManager.satellites(team);
            for (int i = 0; i < sats.size; i++) {
                SatelliteManager.SatelliteRecord r = sats.get(i);
                if (r.code == null || r.code.isEmpty() || !legendSeen.add(r.code)) continue;
                if (!SignalChannel.hasUplink(team, r.code)) continue;
                legendSigBuf.append('~').append(r.code).append('#').append(r.channel).append(',');
            }
        }
        return legendSigBuf.toString();
    }

    private static void rebuildLegend(Team team) {
        legendRow.clearChildren();
        legendButtons.clear();

        autoButton = new TextButton(Core.bundle.get("signal.overlay.filter.auto"), Styles.flatTogglet);
        autoButton.getLabel().setFontScale(0.76f);
        autoButton.clicked(() -> SignalOverlay.setLockedCode(null));
        legendRow.add(autoButton).size(AUTO_BUTTON_WIDTH, 24f).padRight(3f);

        legendSeen.clear();
        Seq<SignalSourceBuild> srcs = SignalSource.allSources(team);
        for (int i = 0; i < srcs.size; i++) {
            SignalSourceBuild sb = srcs.get(i);
            if (sb.signal == null) continue;
            String code = sb.signal.name;
            if (!legendSeen.add(code)) continue;
            Color col = SignalOverlay.sourceColor(sb);
            String label = "[#" + col + "]●[] " + code + " [lightgray]#" + sb.channel + "[]";
            TextButton btn = new TextButton(label, Styles.flatTogglet);
            btn.name = code;
            btn.getLabel().setFontScale(0.76f);
            btn.clicked(() -> SignalOverlay.toggleLockedCode(code));
            legendButtons.add(btn);
            legendRow.add(btn).size(LEGEND_BUTTON_WIDTH, 24f).padRight(3f);
        }
        if (team != null) {
            Seq<SatelliteManager.SatelliteRecord> sats = SatelliteManager.satellites(team);
            for (int i = 0; i < sats.size; i++) {
                SatelliteManager.SatelliteRecord r = sats.get(i);
                if (r.code == null || r.code.isEmpty() || !legendSeen.add(r.code)) continue;
                if (!SignalChannel.hasUplink(team, r.code)) continue;
                final String code = r.code;
                Color col = SignalOverlay.signalColor(code, -1f);
                String label = "[#" + col + "]◌[] " + code + " [#ffb35c]#" + r.channel + "[]";
                TextButton btn = new TextButton(label, Styles.flatTogglet);
                btn.name = code;
                btn.getLabel().setFontScale(0.76f);
                btn.clicked(() -> SignalOverlay.toggleLockedCode(code));
                legendButtons.add(btn);
                legendRow.add(btn).size(LEGEND_BUTTON_WIDTH, 24f).padRight(3f);
            }
        }
    }

    private static void syncLegendChecked(String lockedCode) {
        if (autoButton != null) autoButton.setChecked(lockedCode == null);
        for (int i = 0; i < legendButtons.size; i++) {
            TextButton btn = legendButtons.get(i);
            btn.setChecked(lockedCode != null && lockedCode.equals(btn.name));
        }
    }
}
