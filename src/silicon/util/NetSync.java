package silicon.util;

import arc.Core;
import arc.math.geom.Point2;
import mindustry.Vars;
import mindustry.gen.Building;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Player;

/**
 * 联机同步辅助：真正按队 / 按单人定向下发建筑配置。
 * <p>
 * 原版 {@code Call.tileConfig(player, build, value)} 是全员广播（参数 {@code player} 仅表示触发者而非接收连接），
 * 此前在循环里逐人调用既会把同队中枢快照、信号信道与中继激活态泄漏给敌队，又会按队友人数产生 O(K×N) 冗余广播。
 * 本工具改走 {@code Call.clientPacketReliable(p.con, PACKET, ...)} 严格定向单播给同队客机，客机侧以
 * {@link Building#configured(mindustry.gen.Unit, Object)} 本地应用（不回传服务器），同时支持单人补发（入服/拓扑对账）。
 */
public class NetSync {
    public static final String PACKET = "silicon-team-cfg";
    private static final int MAX_SYNC_POINTS = 256;
    private static boolean clientHandlerRegistered = false;

    private NetSync() {
    }

    /** 注册客户端定向配置接收处理器（应在 mod init() 中调用；专用服务器无 netClient 时安全跳过）。 */
    public static void init() {
        if (clientHandlerRegistered || Vars.netClient == null) return;
        clientHandlerRegistered = true;
        Vars.netClient.addPacketHandler(PACKET, NetSync::applyPacket);
    }

    /** 把建筑配置仅下发到该建筑所属队伍的在线客机（不泄漏给敌队，不重复广播，主机本地状态本来就是权威值）。 */
    public static void sendTeamConfig(Building build, Object value) {
        if (Vars.net == null || !Vars.net.server() || build == null || build.tile == null || Groups.player == null) return;
        String payload = encode(build, value);
        if (payload == null) return;
        for (Player p : Groups.player) {
            if (p == null || p.con == null || p == Vars.player) continue;
            if (p.team() == build.team) {
                Call.clientPacketReliable(p.con, PACKET, payload);
            }
        }
    }

    /** 把建筑配置仅单播给指定客机（用于玩家入服补发或拓扑失同步定点纠偏）。 */
    public static void sendPlayerConfig(Player target, Building build, Object value) {
        if (Vars.net == null || !Vars.net.server() || target == null || target.con == null || target == Vars.player) return;
        if (build == null || build.tile == null) return;
        String payload = encode(build, value);
        if (payload == null) return;
        Call.clientPacketReliable(target.con, PACKET, payload);
    }

    private static String encode(Building build, Object value) {
        int tx = build.tile.x;
        int ty = build.tile.y;
        if (value instanceof Boolean b) {
            return "B|" + tx + "," + ty + "|" + (b ? "1" : "0");
        }
        if (value instanceof Integer n) {
            return "I|" + tx + "," + ty + "|" + n;
        }
        if (value instanceof String s) {
            return "S|" + tx + "," + ty + "|" + s;
        }
        if (value instanceof Point2[] pts) {
            int len = Math.min(pts.length, MAX_SYNC_POINTS);
            StringBuilder sb = new StringBuilder(24 + len * 8);
            sb.append("P|").append(tx).append(',').append(ty).append('|');
            boolean first = true;
            for (int i = 0; i < len; i++) {
                Point2 pt = pts[i];
                if (pt == null) continue;
                if (!first) sb.append(';');
                first = false;
                sb.append(pt.x).append(',').append(pt.y);
            }
            return sb.toString();
        }
        return null;
    }

    private static void applyPacket(String data) {
        if (data == null || data.length() < 6) return;
        Core.app.post(() -> {
            if (Vars.net == null || Vars.net.server() || Vars.world == null) return;
            int sep1 = data.indexOf('|');
            if (sep1 != 1) return;
            int sep2 = data.indexOf('|', sep1 + 1);
            if (sep2 < 0) return;

            char kind = data.charAt(0);
            String coord = data.substring(sep1 + 1, sep2);
            int comma = coord.indexOf(',');
            if (comma <= 0 || comma >= coord.length() - 1) return;

            int tx, ty;
            try {
                tx = Integer.parseInt(coord.substring(0, comma));
                ty = Integer.parseInt(coord.substring(comma + 1));
            } catch (NumberFormatException ignored) {
                return;
            }

            Building b = Vars.world.build(tx, ty);
            if (b == null || !b.isValid()) return;

            // payload 允许本身包含 '|'（例如 SatelliteLauncher 的 "battery|progress|produced|lockedType" 快照）
            String body = data.substring(sep2 + 1);
            try {
                switch (kind) {
                    case 'B' -> b.configured(null, "1".equals(body));
                    case 'I' -> b.configured(null, Integer.valueOf(Integer.parseInt(body)));
                    case 'S' -> b.configured(null, body);
                    case 'P' -> {
                        if (body.isEmpty()) {
                            b.configured(null, new Point2[0]);
                            return;
                        }
                        String[] items = body.split(";");
                        int n = Math.min(items.length, MAX_SYNC_POINTS);
                        Point2[] pts = new Point2[n];
                        int k = 0;
                        for (int i = 0; i < n; i++) {
                            int c = items[i].indexOf(',');
                            if (c <= 0 || c >= items[i].length() - 1) continue;
                            pts[k++] = new Point2(
                                    Integer.parseInt(items[i].substring(0, c)),
                                    Integer.parseInt(items[i].substring(c + 1)));
                        }
                        if (k < n) {
                            Point2[] trimmed = new Point2[k];
                            System.arraycopy(pts, 0, trimmed, 0, k);
                            pts = trimmed;
                        }
                        b.configured(null, pts);
                    }
                    default -> {
                    }
                }
            } catch (NumberFormatException ignored) {
            }
        });
    }
}
