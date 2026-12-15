package dev.ruikoto.gtnhmonitor.bootstrap;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Predicate;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.event.ClickEvent;
import net.minecraft.event.HoverEvent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatStyle;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;

import dev.ruikoto.gtnhmonitor.config.MonitorConfig;
import dev.ruikoto.gtnhmonitor.model.FaultObservation;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Change;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.qq.QqStore;
import dev.ruikoto.gtnhmonitor.storage.MonitorDatabase;
import dev.ruikoto.gtnhmonitor.storage.MonitorHistory;

/** 管理游戏内聊天报警记录、触发过滤、线程安全派发与带传送链接的聊天组件渲染。 */
final class InGameAlerts {

    private static final int MAX_PENDING = 2048;
    private static final int MAX_BROADCAST_PER_TICK = 64;
    private static final long OUTBOX_TTL_MS = 60_000;

    private final ArrayBlockingQueue<Alert> pending = new ArrayBlockingQueue<>(MAX_PENDING);
    private final ConcurrentLinkedQueue<Long> deliveredRuleStarts = new ConcurrentLinkedQueue<>();
    private volatile boolean closed;

    /** 初始化游戏内报警活跃记录表。 */
    static void initialize(Connection connection) throws SQLException {
        try (Statement sql = connection.createStatement()) {
            sql.execute("CREATE TABLE IF NOT EXISTS chat_alert_incidents (incident_id INTEGER PRIMARY KEY)");
            sql.execute("CREATE TABLE IF NOT EXISTS chat_rule_outbox (event_id INTEGER NOT NULL, change TEXT NOT NULL,"
                + " machine_id TEXT NOT NULL, name TEXT NOT NULL, dimension INTEGER NOT NULL, x INTEGER NOT NULL,"
                + " y INTEGER NOT NULL, z INTEGER NOT NULL, kind TEXT NOT NULL, detail TEXT, observed_at INTEGER NOT NULL,"
                + " expires_at INTEGER NOT NULL, recipient TEXT, notice INTEGER NOT NULL, rule_id INTEGER NOT NULL DEFAULT 0,"
                + " PRIMARY KEY(event_id,change))");
            boolean hasRuleId = false;
            try (ResultSet columns = sql.executeQuery("PRAGMA table_info(chat_rule_outbox)")) {
                while (columns.next()) hasRuleId |= "rule_id".equals(columns.getString("name"));
            }
            if (!hasRuleId) sql.execute("ALTER TABLE chat_rule_outbox ADD COLUMN rule_id INTEGER NOT NULL DEFAULT 0");
        }
    }

    /** 登记一次已通过过滤的异常通知；仅首次登记成功返回 true，防止重叠规则重复刷屏。 */
    static boolean tryClaimStart(Connection connection, long incidentId) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(
            "INSERT OR IGNORE INTO chat_alert_incidents(incident_id) VALUES (?)")) {
            sql.setLong(1, incidentId);
            return sql.executeUpdate() == 1;
        }
    }

    /** 消费一次活跃故障登记；仅此前确实发过异常通知时返回 true。 */
    static boolean consumeActive(Connection connection, long incidentId) throws SQLException {
        return deleteIncident(connection, incidentId) == 1;
    }

    /** 静默清除故障的游戏内通知登记（机器拆除、规则删改或孤儿清理时不发恢复通知）。 */
    static void removeIncident(Connection connection, long incidentId) throws SQLException {
        deleteIncident(connection, incidentId);
    }

    private static int deleteIncident(Connection connection, long incidentId) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement(
            "DELETE FROM chat_alert_incidents WHERE incident_id=?")) {
            sql.setLong(1, incidentId);
            return sql.executeUpdate();
        }
    }

    /** 定期清理已结束故障的残留关联行。 */
    static void maintain(Connection connection) throws SQLException {
        try (Statement sql = connection.createStatement()) {
            sql.execute("DELETE FROM chat_alert_incidents WHERE incident_id NOT IN"
                + " (SELECT id FROM fault_incidents WHERE ended_at IS NULL)");
        }
    }

    /** 在故障写入事务内记录内置 GT 故障的游戏内报警，结果追加到 out，待事务提交后再入队广播。 */
    static void recordNative(Connection connection, MonitorConfig config, long incidentId, MachineSnapshot machine,
        String machineName, FaultObservation event, String detail, long now, List<Alert> out) throws SQLException {
        if (event.change == Change.REMOVED) {
            removeIncident(connection, incidentId);
            return;
        }
        if (event.baseline || machine == null || event.kind == null) return;
        if (event.change == Change.STARTED) {
            if (config == null || !config.qq.allowedFaultKinds.contains(event.kind)) return;
            if (MonitorHistory.isSilenced(connection, event.machineId, event.kind, now)) return;
            if (!tryClaimStart(connection, incidentId)) return;
            out.add(new Alert(incidentId, event.machineId, machineName, machine.dimension, machine.x, machine.y,
                machine.z, event.kind, Change.STARTED, detail, event.observedAt));
            return;
        }
        if (event.change == Change.RECOVERED) {
            if (!consumeActive(connection, incidentId)) return;
            if (MonitorHistory.isSilenced(connection, event.machineId, event.kind, now)) return;
            out.add(new Alert(incidentId, event.machineId, machineName, machine.dimension, machine.x, machine.y,
                machine.z, event.kind, Change.RECOVERED, null, event.observedAt));
        }
    }

    /** 和规则变更共用事务。个人消息必须有明确的游戏收件人，单次规则还要求至少一名收件人在线。 */
    static boolean queueRule(Connection connection, Alert alert, boolean requireOnline, Set<UUID> online, long now)
        throws SQLException {
        if (requireOnline && (alert.recipient == null ? online.isEmpty() : !online.contains(alert.recipient))) return false;
        try (PreparedStatement expired = connection.prepareStatement("DELETE FROM chat_rule_outbox WHERE expires_at<=?")) {
            expired.setLong(1, now);
            expired.executeUpdate();
        }
        try (PreparedStatement sql = connection.prepareStatement("INSERT OR IGNORE INTO chat_rule_outbox"
            + "(event_id,change,machine_id,name,dimension,x,y,z,kind,detail,observed_at,expires_at,recipient,notice,rule_id)"
            + " SELECT ?,?,?,?,?,?,?,?,?,?,?,?,?,?,? WHERE (SELECT COUNT(*) FROM chat_rule_outbox)<?")) {
            sql.setLong(1, alert.incidentId);
            sql.setString(2, alert.change.name());
            sql.setString(3, alert.machineId.toString());
            sql.setString(4, alert.machineName);
            sql.setInt(5, alert.dimension);
            sql.setInt(6, alert.x);
            sql.setInt(7, alert.y);
            sql.setInt(8, alert.z);
            sql.setString(9, alert.kind.name());
            sql.setString(10, alert.detail);
            sql.setLong(11, alert.observedAt);
            sql.setLong(12, now + OUTBOX_TTL_MS);
            sql.setString(13, alert.recipient == null ? null : alert.recipient.toString());
            sql.setBoolean(14, alert.notice);
            sql.setLong(15, alert.ruleId);
            sql.setInt(16, MAX_PENDING);
            return sql.executeUpdate() == 1;
        }
    }

    static void cancelRule(Connection connection, long eventId) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement("DELETE FROM chat_rule_outbox WHERE event_id=?")) {
            sql.setLong(1, eventId);
            sql.executeUpdate();
        }
    }

    /** 只改尚未领取的消息。已取出的消息仍按原事件编号登记送达，不重发。 */
    synchronized void reconcileIdentities(Map<UUID, UUID> changes, List<Alert> committed) {
        if (closed) return;
        if (changes.isEmpty()) {
            enqueueAll(committed);
            return;
        }
        // 新消息完成身份核对前绝不进入可领取队列，旧消息仍排在新消息前面。
        List<Alert> queued = new ArrayList<>();
        pending.drainTo(queued);
        queued.addAll(committed);
        for (Alert alert : queued) {
            if (!changes.containsKey(alert.machineId)) pending.offer(alert);
            else {
                UUID current = changes.get(alert.machineId);
                if (current != null) pending.offer(new Alert(alert.incidentId, current, alert.machineName,
                    alert.dimension, alert.x, alert.y, alert.z, alert.kind, alert.change, alert.detail,
                    alert.observedAt, alert.recipient, alert.notice, alert.ruleId));
            }
        }
    }

    /** 持久取消提交后，移除已经领取但还未发出的游戏内通知。 */
    void discardPendingRuleAlerts(Set<Long> eventIds) {
        if (!eventIds.isEmpty()) pending.removeIf(alert -> eventIds.contains(alert.incidentId));
    }

    /** 撤销规则的未发消息，包括触发条件已结束、仍在等待收件人的通知。 */
    static void cancelRuleDeliveries(Connection connection, long ruleId) throws SQLException {
        try (PreparedStatement sql = connection.prepareStatement("DELETE FROM chat_rule_outbox WHERE rule_id=?")) {
            sql.setLong(1, ruleId);
            sql.executeUpdate();
        }
    }

    void discardPendingRuleDeliveries(Set<Long> ruleIds) {
        if (!ruleIds.isEmpty()) pending.removeIf(alert -> ruleIds.contains(alert.ruleId));
    }

    /** 由单写线程领取已经提交的任务，随后交给游戏线程。领取后不会因重启重复发送。 */
    void transferRuleAlerts(Connection connection, Set<UUID> verifiedOnline, Set<UUID> publicOnline, long now)
        throws SQLException {
        int limit = Math.min(pending.remainingCapacity(), MAX_BROADCAST_PER_TICK);
        if (closed || limit == 0 || publicOnline.isEmpty()) return;
        List<Alert> claimed = MonitorDatabase.transact(connection, () -> {
            List<Alert> alerts = new ArrayList<>();
            try (PreparedStatement select = connection.prepareStatement(
                "SELECT rowid,* FROM chat_rule_outbox WHERE expires_at>? ORDER BY rowid");
                PreparedStatement remove = connection.prepareStatement("DELETE FROM chat_rule_outbox WHERE rowid=?")) {
                select.setLong(1, now);
                try (ResultSet rows = select.executeQuery()) {
                    while (alerts.size() < limit && rows.next()) {
                        String recipientText = rows.getString("recipient");
                        UUID recipient = recipientText == null ? null : UUID.fromString(recipientText);
                        if (recipient != null && !verifiedOnline.contains(recipient)) continue;
                        UUID machine = UUID.fromString(rows.getString("machine_id"));
                        Kind kind = Kind.valueOf(rows.getString("kind"));
                        remove.setLong(1, rows.getLong("rowid"));
                        remove.addBatch();
                        if (MonitorHistory.isSilenced(connection, machine, kind, now)) continue;
                        alerts.add(new Alert(rows.getLong("event_id"), machine, rows.getString("name"),
                            rows.getInt("dimension"), rows.getInt("x"), rows.getInt("y"), rows.getInt("z"), kind,
                            Change.valueOf(rows.getString("change")), rows.getString("detail"),
                            rows.getLong("observed_at"), recipient, rows.getBoolean("notice"), rows.getLong("rule_id")));
                    }
                }
                remove.executeBatch();
            }
            return alerts;
        });
        enqueueAll(claimed);
    }

    /** 将游戏线程已发出的规则异常写回存储，供本轮恢复判定使用。提交失败时保留回执重试。 */
    void persistDeliveredStarts(Connection connection) throws SQLException {
        List<Long> delivered = new ArrayList<>(deliveredRuleStarts);
        if (delivered.isEmpty()) return;
        MonitorDatabase.transact(connection, () -> {
            RuleAlertEvents.markChatDispatched(connection, delivered);
            return null;
        });
        for (int i = 0; i < delivered.size(); i++) deliveredRuleStarts.remove();
    }

    /** 事务提交后将本轮确认的通知放入广播队列。队列满时非阻塞丢弃，避免卡住存储线程。 */
    synchronized void enqueueAll(List<Alert> alerts) {
        if (closed || alerts == null || alerts.isEmpty()) return;
        for (Alert alert : alerts) {
            if (alert != null) pending.offer(alert);
        }
    }

    /** 停服时停止接收新广播并清空队列，避免向正在关闭的服务端发送消息。 */
    synchronized void close() {
        closed = true;
        pending.clear();
    }

    /** 模拟当前所有待发通知均已经发给收件人，供测试验证消息。 */
    List<Alert> drainPending() {
        List<Alert> drained = new ArrayList<>();
        pending.drainTo(drained);
        drained.forEach(this::confirmDelivery);
        return drained;
    }

    /** 由服务端主线程在 tick 末尾调用，按事件收件范围发送通知。 */
    void broadcastPending(MinecraftServer server) {
        if (closed || server == null || server.getConfigurationManager() == null) return;
        @SuppressWarnings("unchecked")
        List<EntityPlayerMP> players = server.getConfigurationManager().playerEntityList;
        if (players == null || players.isEmpty()) {
            pending.clear();
            return;
        }
        deliverPending(alert -> {
            boolean sent = false;
            for (EntityPlayerMP player : players) {
                if (player != null && player.playerNetServerHandler != null
                    && (alert.recipient == null || alert.recipient.equals(player.getUniqueID()))) {
                    // 按玩家分别构造独立组件，避免多条 Netty IO 线程并发序列化时写懒初始化样式字段。
                    player.addChatMessage(format(alert));
                    sent = true;
                }
            }
            return sent;
        });
    }

    /** 逐条调用游戏线程的发送动作，只有至少一名收件人实际被发送才登记确认。 */
    void deliverPending(Predicate<Alert> send) {
        for (int count = 0; count < MAX_BROADCAST_PER_TICK; count++) {
            Alert alert = pending.poll();
            if (alert == null) break;
            if (send.test(alert)) confirmDelivery(alert);
        }
    }

    private void confirmDelivery(Alert alert) {
        if (!alert.notice && alert.kind.isCustomAlert() && alert.change == Change.STARTED) {
            deliveredRuleStarts.add(alert.incidentId);
        }
    }

    /** 将单条报警渲染为带可点击 [传送] 链接的 MC 1.7.10 聊天组件。 */
    static IChatComponent format(Alert alert) {
        String cleanName = cleanText(alert.machineName, 80);
        if (cleanName.isEmpty()) cleanName = alert.machineId.toString();
        String location = formatDimension(alert.dimension) + " (" + alert.x + ", " + alert.y + ", " + alert.z + ")";
        boolean started = alert.change == Change.STARTED;

        // 根节点保持空白无样式，防止 ClickEvent/HoverEvent/下划线向所有兄弟子组件继承。
        ChatComponentText root = new ChatComponentText("");
        root.appendSibling(styled("[GTNH Monitor] ", EnumChatFormatting.GOLD, false, false));
        root.appendSibling(styled(alert.notice ? "通知" : started ? "异常" : "恢复",
            alert.notice ? EnumChatFormatting.AQUA : started ? EnumChatFormatting.RED : EnumChatFormatting.GREEN,
            true, false));
        root.appendSibling(styled(" " + cleanName, EnumChatFormatting.WHITE, false, false));
        root.appendSibling(styled(" · ", EnumChatFormatting.DARK_GRAY, false, false));

        StringBuilder reason = new StringBuilder(QqStore.faultKindLabel(alert.kind));
        if (alert.detail != null) {
            String cleanDetail = cleanText(alert.detail, 80);
            if (!cleanDetail.isEmpty()) reason.append("（").append(cleanDetail).append("）");
        }
        root.appendSibling(styled(reason.toString(),
            started ? EnumChatFormatting.YELLOW : EnumChatFormatting.GRAY, false, false));
        root.appendSibling(styled(" · " + location, EnumChatFormatting.GRAY, false, false));

        if (!(alert.kind == Kind.MACHINE_REMOVED && started)) {
            root.appendSibling(styled(" ", EnumChatFormatting.GRAY, false, false));
            ChatComponentText teleport = styled("[传送]", EnumChatFormatting.AQUA, false, true);
            ChatStyle linkStyle = teleport.getChatStyle();
            linkStyle.setChatClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/gtmon tp " + alert.machineId));
            ChatComponentText hoverText = new ChatComponentText("点击传送到 " + cleanName + "\n" + location);
            hoverText.setChatStyle(new ChatStyle());
            linkStyle.setChatHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, hoverText));
            root.appendSibling(teleport);
        }
        return root;
    }

    private static ChatComponentText styled(String text, EnumChatFormatting color, boolean bold, boolean underlined) {
        ChatComponentText part = new ChatComponentText(text);
        ChatStyle style = new ChatStyle();
        style.setColor(color);
        style.setBold(bold);
        style.setUnderlined(underlined);
        part.setChatStyle(style);
        return part;
    }

    static String formatDimension(int dimension) {
        if (dimension == 0) return "主世界";
        if (dimension == -1) return "下界";
        if (dimension == 1) return "末地";
        return "维度 " + dimension;
    }

    static String cleanText(String text, int limit) {
        if (text == null) return "";
        String cleaned = text.replaceAll("§[0-9A-FK-ORa-fk-or]", "")
            .replace('§', ' ')
            .replaceAll("[\\p{Cc}\\p{Cf}]", " ")
            .trim();
        int points = cleaned.codePointCount(0, cleaned.length());
        return points <= limit ? cleaned : cleaned.substring(0, cleaned.offsetByCodePoints(0, limit)) + "…";
    }

    /** 一条待发或已格式化渲染的游戏内机器报警/恢复通知。 */
    static final class Alert {

        final long incidentId;
        final UUID machineId;
        final String machineName;
        final int dimension;
        final int x;
        final int y;
        final int z;
        final Kind kind;
        final Change change;
        final String detail;
        final long observedAt;
        final UUID recipient;
        final boolean notice;
        final long ruleId;

        Alert(long incidentId, UUID machineId, String machineName, int dimension, int x, int y, int z,
            Kind kind, Change change, String detail, long observedAt) {
            this(incidentId, machineId, machineName, dimension, x, y, z, kind, change, detail, observedAt, null, false);
        }

        Alert(long incidentId, UUID machineId, String machineName, int dimension, int x, int y, int z,
            Kind kind, Change change, String detail, long observedAt, UUID recipient, boolean notice) {
            this(incidentId, machineId, machineName, dimension, x, y, z, kind, change, detail, observedAt, recipient,
                notice, 0);
        }

        Alert(long incidentId, UUID machineId, String machineName, int dimension, int x, int y, int z,
            Kind kind, Change change, String detail, long observedAt, UUID recipient, boolean notice, long ruleId) {
            if (incidentId <= 0 || observedAt < 0 || (change != Change.STARTED && change != Change.RECOVERED)) {
                throw new IllegalArgumentException("无效的游戏内通知事件");
            }
            this.incidentId = incidentId;
            this.machineId = Objects.requireNonNull(machineId);
            this.machineName = Objects.requireNonNull(machineName);
            this.dimension = dimension;
            this.x = x;
            this.y = y;
            this.z = z;
            this.kind = Objects.requireNonNull(kind);
            this.change = change;
            this.detail = detail == null || detail.trim().isEmpty() ? null : detail.trim();
            this.observedAt = observedAt;
            this.recipient = recipient;
            this.notice = notice;
            this.ruleId = ruleId;
        }
    }
}
