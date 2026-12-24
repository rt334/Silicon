package silicon.util;

import arc.Core;
import arc.func.Cons;
import arc.func.Prov;
import arc.graphics.Color;
import arc.scene.ui.ButtonGroup;
import arc.scene.ui.ScrollPane;
import arc.scene.ui.TextButton;
import arc.scene.ui.TextField;
import arc.scene.ui.layout.Table;
import arc.struct.ObjectSet;
import arc.struct.Seq;
import mindustry.game.Team;
import mindustry.ui.Styles;
import silicon.world.blocks.satellite.SatelliteConsole;
import silicon.world.blocks.signal.SignalSource;

/**
 * 信号绑定选择器：子序列模糊搜索框 + 限高滚动编码网格（含信道标签） + 清除 + 实时自动刷新。
 * <p>
 * 交互与卫星控制台 / 信号中继器保持一致（同一套 {@link SignalSource} 列表、子序列模糊搜索
 * 与 {@link Styles#flatTogglet} 按钮），供**卫星定位器**与**反卫星拦截塔**共用：
 * <ul>
 *   <li>定位器：把探测结果发布到它绑定的编码；</li>
 *   <li>拦截塔：只读取它绑定的编码的情报。</li>
 * </ul>
 * 两侧绑定同一编码即建立连接，一个定位器可以服务多座塔（传感器共享）。
 */
public class SignalBindUI {
    private static final int PER_ROW = 4;

    /**
     * 在 table 内构建完整选择器。
     *
     * @param current  提供当前绑定的编码（null = 未绑定）
     * @param onSelect 选中回调；收到 null 表示清除绑定
     */
    public static void build(Table table, Team team, Prov<String> current, Cons<String> onSelect) {
        Table grid = new Table();
        @SuppressWarnings("unchecked")
        ButtonGroup<TextButton>[] groupRef = new ButtonGroup[1];

        TextField search = table.field("", text ->
                groupRef[0] = rebuild(grid, team, current.get(), onSelect, text.trim()))
                .width(260f).padTop(2f).get();
        search.setMessageText(Core.bundle.get("block.silicon-signal-bind.search"));
        search.setMaxLength(4);
        table.row();

        ScrollPane pane = new ScrollPane(grid, Styles.noBarPane);
        pane.setScrollingDisabled(true, false);
        table.add(pane).height(128f).minWidth(432f).growX().pad(2f).row();

        table.button(Core.bundle.get("block.silicon-signal-bind.clear"), Styles.defaultt, () -> {
            onSelect.get(null);
            syncChecked(groupRef[0], null);
        }).size(160f, 36f).pad(2f).row();

        String[] lastSignature = {sourceSignature(team)};
        groupRef[0] = rebuild(grid, team, current.get(), onSelect, "");

        // 实时刷新：地图上新增/拆除信号源或修改信道时自动重建列表，选中高亮始终与 current 同步（5 tick 节流避免逐帧拼接签名）
        int[] sigTick = {0};
        pane.update(() -> {
            if (++sigTick[0] >= 5) {
                sigTick[0] = 0;
                String sig = sourceSignature(team);
                if (!sig.equals(lastSignature[0])) {
                    lastSignature[0] = sig;
                    groupRef[0] = rebuild(grid, team, current.get(), onSelect, search.getText().trim());
                    return;
                }
            }
            syncChecked(groupRef[0], current.get());
        });
    }

    /** 构造本队信号源列表签名（数量 + 编码 + 信道），用于判断是否需要重建按钮网格 */
    static String sourceSignature(Team team) {
        Seq<SignalSource.SignalSourceBuild> srcs = SignalSource.allSources(team);
        StringBuilder sb = new StringBuilder(srcs.size * 8);
        sb.append(srcs.size).append(':');
        for (int i = 0; i < srcs.size; i++) {
            SignalSource.SignalSourceBuild s = srcs.get(i);
            if (s.signal == null) continue;
            sb.append(s.signal.name).append('#').append(s.channel).append(',');
        }
        return sb.toString();
    }

    /** 同步按钮组的选中态，避免点击清除或外部批量同步后残留错误高亮 */
    private static void syncChecked(ButtonGroup<TextButton> group, String current) {
        if (group == null) return;
        for (TextButton btn : group.getButtons()) {
            btn.setChecked(current != null && current.equals(btn.name));
        }
    }

    /** 重建编码按钮网格（支持子序列模糊过滤与信道标签；无匹配显示提示） */
    static ButtonGroup<TextButton> rebuild(Table grid, Team team, String current, Cons<String> onSelect, String filter) {
        grid.clearChildren();
        grid.center();
        Seq<SignalSource.SignalSourceBuild> srcs = SignalSource.allSources(team);
        boolean any = false;
        // 允许未选择信号：默认 minCheckCount=1 会在 add() 时强制勾选第一个按钮
        ButtonGroup<TextButton> group = new ButtonGroup<>();
        group.setMinCheckCount(0);
        ObjectSet<String> seen = new ObjectSet<>();
        int count = 0;
        for (SignalSource.SignalSourceBuild sb : srcs) {
            if (sb.signal == null) continue;
            String code = sb.signal.name;
            if (!seen.add(code)) continue;
            if (!filter.isEmpty() && !SatelliteConsole.fuzzyMatch(code, filter)) continue;
            any = true;
            String label = code + " [lightgray]#" + sb.channel + "[]";
            TextButton btn = new TextButton(label, Styles.flatTogglet);
            btn.name = code;
            btn.setChecked(code.equals(current));
            btn.clicked(() -> {
                onSelect.get(code);
                syncChecked(group, code);
            });
            group.add(btn);
            grid.add(btn).size(104f, 38f).pad(1f);
            if (++count % PER_ROW == 0) grid.row();
        }
        if (!any) {
            grid.add(Core.bundle.get("block.silicon-signal-bind.none")).color(Color.lightGray).pad(2f);
        }
        return group;
    }
}
