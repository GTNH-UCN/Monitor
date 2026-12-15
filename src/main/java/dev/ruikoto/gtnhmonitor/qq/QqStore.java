package dev.ruikoto.gtnhmonitor.qq;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import dev.ruikoto.gtnhmonitor.gt.MaintenanceDetail;
import dev.ruikoto.gtnhmonitor.model.FaultObservation;
import dev.ruikoto.gtnhmonitor.qq.QqTransport.SendResult;
import dev.ruikoto.gtnhmonitor.qq.QqTransport.Target;
import dev.ruikoto.gtnhmonitor.storage.ActivityLog;
import dev.ruikoto.gtnhmonitor.storage.MonitorDatabase;

/** QQ 业务表及事务操作。由监控数据库的单写线程执行。 */
public final class QqStore {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long CHALLENGE_MS = 10 * 60000L;
    private static final int MAX_FAULTS_PER_BATCH = 512;
    private static final int MAX_MESSAGE_ITEMS = 8;
    // 群接口未公布精确长度上限。长批次收紧动态字段预算，保留所有展示项和完整指令。
    private static final int MESSAGE_BUDGET = 2000;
    private static final int MAX_PRIVATE_TARGETS = 256;
    private static final int MAX_GROUP_TARGETS = 32;
    private static final String TERMINAL_PHASES = "('DONE','CANCELLED','EXPIRED')";
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("MM月dd日 HH:mm:ss")
        .withZone(ZoneId.of("Asia/Shanghai"));

    private QqStore() {}

    /** 单写线程上的查询或更新。 */
    @FunctionalInterface
    public interface Transaction<T> {

        T run(Connection connection) throws Exception;
    }

    /** 故障实际投递前执行的静音检查。 */
    @FunctionalInterface
    public interface MuteCheck {

        boolean isMuted(Connection connection, UUID machineId, FaultObservation.Kind kind, long now)
            throws SQLException;
    }

    public static final class Binding {

        public final UUID playerId;
        public final boolean bound;
        public final boolean enabled;
        public final boolean available;
        public final String maskedOpenId;

        private Binding(UUID playerId, boolean bound, boolean enabled, boolean available, String maskedOpenId) {
            this.playerId = playerId;
            this.bound = bound;
            this.enabled = enabled;
            this.available = available;
            this.maskedOpenId = maskedOpenId;
        }
    }

    public static final class Group {

        public final String id;
        public final String alias;
        public final boolean enabled;
        public final boolean available;

        private Group(String id, String alias, boolean enabled, boolean available) {
            this.id = id;
            this.alias = alias;
            this.enabled = enabled;
            this.available = available;
        }
    }

    public static final class Delivery {

        public final long id;
        public final String target;
        public final String kind;
        public final String status;
        public final String platformCode;
        public final String traceId;
        public final Long attemptedAt;

        private Delivery(long id, String target, String kind, String status, String platformCode, String traceId,
            Long attemptedAt) {
            this.id = id;
            this.target = target;
            this.kind = kind;
            this.status = status;
            this.platformCode = platformCode;
            this.traceId = traceId;
            this.attemptedAt = attemptedAt;
        }
    }

    /** 初始化本模块表。无论是否启用网关，都可以在监控数据库初始化期间调用。 */
    public static void initialize(Connection connection) throws SQLException {
        try (Statement sql = connection.createStatement()) {
            sql.execute("CREATE TABLE IF NOT EXISTS qq_bindings (app TEXT NOT NULL, player TEXT NOT NULL,"
                + " openid TEXT NOT NULL, enabled INTEGER NOT NULL DEFAULT 1, available INTEGER NOT NULL DEFAULT 1,"
                + " PRIMARY KEY(app,player), UNIQUE(app,openid))");
            sql.execute("CREATE TABLE IF NOT EXISTS qq_groups (app TEXT NOT NULL, id TEXT NOT NULL,"
                + " openid TEXT NOT NULL, alias TEXT NOT NULL, enabled INTEGER NOT NULL DEFAULT 1,"
                + " available INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(app,id), UNIQUE(app,openid), UNIQUE(app,alias))");
            sql.execute("CREATE TABLE IF NOT EXISTS qq_challenges (app TEXT NOT NULL, scope TEXT NOT NULL,"
                + " owner TEXT NOT NULL, digest TEXT NOT NULL, expires INTEGER NOT NULL, alternate_alias TEXT,"
                + " PRIMARY KEY(app,scope,owner), UNIQUE(app,digest))");
            sql.execute("CREATE TABLE IF NOT EXISTS qq_receipts (app TEXT NOT NULL, message_id TEXT NOT NULL,"
                + " actor TEXT NOT NULL, seen_at INTEGER NOT NULL, result TEXT, PRIMARY KEY(app,message_id))");
            sql.execute("CREATE INDEX IF NOT EXISTS qq_receipt_rate ON qq_receipts(app,actor,seen_at)");
            sql.execute("CREATE TABLE IF NOT EXISTS qq_gateway_state (app TEXT PRIMARY KEY,"
                + " session_id TEXT NOT NULL, sequence INTEGER NOT NULL)");
            sql.execute("CREATE TABLE IF NOT EXISTS qq_batches (id INTEGER PRIMARY KEY, app TEXT NOT NULL,"
                + " phase TEXT NOT NULL, route TEXT NOT NULL, send_at INTEGER NOT NULL, expires INTEGER NOT NULL,"
                + " personal_player TEXT, is_notice INTEGER NOT NULL DEFAULT 0)");
            sql.execute("CREATE INDEX IF NOT EXISTS qq_batch_due ON qq_batches(app,phase,send_at,id)");
            sql.execute("CREATE TABLE IF NOT EXISTS qq_faults (incident_id INTEGER NOT NULL, app TEXT NOT NULL,"
                + " batch INTEGER NOT NULL REFERENCES qq_batches(id), machine TEXT NOT NULL, name TEXT NOT NULL,"
                + " dimension INTEGER NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,"
                + " kind TEXT NOT NULL, detail TEXT, started INTEGER NOT NULL, recovered INTEGER,"
                + " recovery_allowed INTEGER NOT NULL DEFAULT 0, removed INTEGER NOT NULL DEFAULT 0,"
                + " alert_rule_id INTEGER NOT NULL DEFAULT 0, tracks_recovery INTEGER NOT NULL DEFAULT 1,"
                + " projected_incident INTEGER,"
                + " PRIMARY KEY(app,incident_id))");
            sql.execute("CREATE INDEX IF NOT EXISTS qq_fault_batch ON qq_faults(batch,incident_id)");
            sql.execute("CREATE INDEX IF NOT EXISTS qq_recoverable ON qq_faults(app,recovered)"
                + " WHERE recovery_allowed=1");
            sql.execute("CREATE TABLE IF NOT EXISTS qq_delivery (id INTEGER PRIMARY KEY, app TEXT NOT NULL,"
                + " batch INTEGER NOT NULL REFERENCES qq_batches(id), target_kind TEXT NOT NULL,"
                + " target_id TEXT NOT NULL, openid TEXT NOT NULL, label TEXT NOT NULL, operation TEXT NOT NULL,"
                + " state TEXT NOT NULL, next_at INTEGER NOT NULL, expires INTEGER NOT NULL, attempts INTEGER NOT NULL"
                + " DEFAULT 0, attempted_at INTEGER, message_id TEXT, platform_code TEXT, trace_id TEXT,"
                + " source_delivery INTEGER, recovery_incident INTEGER, UNIQUE(source_delivery,recovery_incident))");
            sql.execute("CREATE INDEX IF NOT EXISTS qq_next_delivery ON qq_delivery(app,state,next_at,id)");
            sql.execute("CREATE INDEX IF NOT EXISTS qq_batch_delivery ON qq_delivery(batch,operation,target_kind,state)");
            sql.execute("CREATE TABLE IF NOT EXISTS qq_delivery_faults (delivery INTEGER NOT NULL"
                + " REFERENCES qq_delivery(id) ON DELETE CASCADE, incident_id INTEGER NOT NULL,"
                + " state TEXT NOT NULL, included_recovery INTEGER NOT NULL DEFAULT 0,"
                + " PRIMARY KEY(delivery,incident_id))");
            sql.execute("CREATE INDEX IF NOT EXISTS qq_delivery_incident ON qq_delivery_faults(incident_id,delivery)");
            sql.execute("CREATE TABLE IF NOT EXISTS qq_cooldowns (app TEXT NOT NULL, machine TEXT NOT NULL,"
                + " kind TEXT NOT NULL, target_kind TEXT NOT NULL, openid TEXT NOT NULL, committed_at INTEGER,"
                + " reservation INTEGER, PRIMARY KEY(app,machine,kind,target_kind,openid))");
            sql.execute("CREATE TABLE IF NOT EXISTS qq_dispatch (app TEXT NOT NULL, target_kind TEXT NOT NULL,"
                + " openid TEXT NOT NULL, attempted_at INTEGER NOT NULL, reservation INTEGER)");
            sql.execute("CREATE INDEX IF NOT EXISTS qq_dispatch_times ON qq_dispatch(app,attempted_at)");
        }
        ensureColumn(connection, "qq_challenges", "alternate_alias", "TEXT");
        ensureColumn(connection, "qq_faults", "removed", "INTEGER NOT NULL DEFAULT 0");
        ensureColumn(connection, "qq_faults", "detail", "TEXT");
        ensureColumn(connection, "qq_faults", "alert_rule_id", "INTEGER NOT NULL DEFAULT 0");
        ensureColumn(connection, "qq_faults", "tracks_recovery", "INTEGER NOT NULL DEFAULT 1");
        ensureColumn(connection, "qq_faults", "projected_incident", "INTEGER");
        ensureColumn(connection, "qq_batches", "personal_player", "TEXT");
        ensureColumn(connection, "qq_batches", "is_notice", "INTEGER NOT NULL DEFAULT 0");
        ensureColumn(connection, "qq_delivery", "plain_fallback", "INTEGER NOT NULL DEFAULT 0");
        ensureColumn(connection, "qq_dispatch", "reservation", "INTEGER");
        ensureColumn(connection, "qq_cooldowns", "reservation", "INTEGER");
        try (Statement sql = connection.createStatement()) {
            sql.execute("CREATE INDEX IF NOT EXISTS qq_fault_projection ON qq_faults(projected_incident)"
                + " WHERE projected_incident IS NOT NULL");
        }
    }

    private static void ensureColumn(Connection connection, String table, String column, String definition)
        throws SQLException {
        try (Statement statement = connection.createStatement()) {
            try (ResultSet rows = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
                while (rows.next()) {
                    if (column.equals(rows.getString("name"))) return;
                }
            }
            statement.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
        }
    }

    static <T> T inTransaction(Connection connection, Transaction<T> operation) throws Exception {
        return MonitorDatabase.transact(connection, () -> operation.run(connection));
    }

    static String newCode(Connection connection, String app, UUID owner, boolean group, long now) throws SQLException {
        return newCode(connection, app, owner, group, null, now);
    }

    static String newCode(Connection connection, String app, UUID owner, boolean group, String alias, long now)
        throws SQLException {
        execute(connection, "DELETE FROM qq_challenges WHERE expires<=?", now);
        String scope = group ? "GROUP" : "PRIVATE";
        if (alias != null) {
            if (alias.trim().isEmpty() || alias.length() > 48 || !alias.equals(cleanText(alias, 48))) {
                throw new IllegalArgumentException("请填写不超过 48 个字符的群别名");
            }
            if (number(connection, "SELECT 1 FROM qq_groups WHERE app=? AND alias=?", app, alias) != 0) {
                throw new IllegalArgumentException("群通知别名已存在");
            }
        }
        if (number(connection, "SELECT COUNT(*) FROM qq_challenges WHERE app=?", app) >= 512
            && number(connection, "SELECT COUNT(*) FROM qq_challenges WHERE app=? AND scope=? AND owner=?",
                app, scope, owner) == 0) {
            throw new IllegalStateException("当前申请数量已满，请稍后重试");
        }
        byte[] secret = new byte[18];
        RANDOM.nextBytes(secret);
        String code = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        execute(connection, "INSERT INTO qq_challenges(app,scope,owner,digest,expires,alternate_alias) VALUES(?,?,?,?,?,?)"
            + " ON CONFLICT(app,scope,owner) DO UPDATE SET digest=excluded.digest,expires=excluded.expires,"
            + " alternate_alias=excluded.alternate_alias", app, scope, owner, digest(code), now + CHALLENGE_MS, alias);
        return code;
    }

    /** 判断指定玩家在当前机器人账号下是否已完成 QQ 绑定（供只读查询连接直接检查）。 */
    public static boolean isBound(Connection connection, String app, UUID player) throws SQLException {
        if (app == null || app.isEmpty() || player == null) return false;
        try (PreparedStatement query = query(connection, "SELECT 1 FROM qq_bindings WHERE app=? AND player=? LIMIT 1",
            app, player); ResultSet row = query.executeQuery()) {
            return row.next();
        }
    }

    static Binding binding(Connection connection, String app, UUID player) throws SQLException {
        try (PreparedStatement query = query(connection, "SELECT openid,enabled,available FROM qq_bindings"
            + " WHERE app=? AND player=?", app, player); ResultSet row = query.executeQuery()) {
            if (!row.next()) return new Binding(player, false, false, false, null);
            return new Binding(player, true, row.getBoolean(2), row.getBoolean(3), mask(row.getString(1)));
        }
    }

    static List<Binding> bindings(Connection connection, String app) throws SQLException {
        List<Binding> result = new ArrayList<>();
        try (PreparedStatement query = query(connection, "SELECT player,openid,enabled,available FROM qq_bindings"
            + " WHERE app=? ORDER BY player LIMIT 512", app); ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
                result.add(new Binding(UUID.fromString(rows.getString(1)), true, rows.getBoolean(3),
                    rows.getBoolean(4), mask(rows.getString(2))));
            }
        }
        return result;
    }

    static Binding preferences(Connection connection, String app, UUID player, boolean enabled) throws SQLException {
        execute(connection, "UPDATE qq_bindings SET enabled=? WHERE app=? AND player=?", enabled, app, player);
        return binding(connection, app, player);
    }

    static boolean unbind(Connection connection, String app, UUID player) throws SQLException {
        execute(connection, "DELETE FROM qq_challenges WHERE app=? AND scope='PRIVATE' AND owner=?", app, player);
        return execute(connection, "DELETE FROM qq_bindings WHERE app=? AND player=?", app, player) == 1;
    }

    static List<Group> groups(Connection connection, String app) throws SQLException {
        List<Group> result = new ArrayList<>();
        try (PreparedStatement query = query(connection, "SELECT id,alias,enabled,available FROM qq_groups WHERE app=?"
            + " ORDER BY alias", app); ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
                result.add(new Group(rows.getString(1), rows.getString(2), rows.getBoolean(3), rows.getBoolean(4)));
            }
        }
        return result;
    }

    static Group group(Connection connection, String app, String id) throws SQLException {
        try (PreparedStatement query = query(connection, "SELECT alias,enabled,available FROM qq_groups"
            + " WHERE app=? AND id=?", app, id); ResultSet row = query.executeQuery()) {
            return row.next() ? new Group(id, row.getString(1), row.getBoolean(2), row.getBoolean(3)) : null;
        }
    }

    static boolean groupEnabled(Connection connection, String app, String id, boolean enabled) throws SQLException {
        return execute(connection, "UPDATE qq_groups SET enabled=? WHERE app=? AND id=?", enabled, app, id) == 1;
    }

    static boolean removeGroup(Connection connection, String app, String id) throws SQLException {
        return execute(connection, "DELETE FROM qq_groups WHERE app=? AND id=?", app, id) == 1;
    }

    static String consume(Connection connection, String app, boolean group, String code, String openId, long now,
        Predicate<UUID> groupCodeIssuer) throws SQLException {
        String scope = group ? "GROUP" : "PRIVATE";
        String hash = digest(code);
        String owner = string(connection, "SELECT owner FROM qq_challenges"
            + " WHERE app=? AND scope=? AND digest=? AND expires>?", app, scope, hash, now);
        if (owner == null) return "绑定码无效或已过期，请重新申请";
        UUID issuer = UUID.fromString(owner);
        if (group) {
            if (!groupCodeIssuer.test(issuer)) {
                execute(connection, "DELETE FROM qq_challenges WHERE app=? AND scope=? AND digest=?", app, scope, hash);
                return "群登记码签发者已无监控管理权限，请重新申请";
            }
            String existing = string(connection, "SELECT alias FROM qq_groups WHERE app=? AND openid=?", app, openId);
            if (existing == null) {
                if (number(connection, "SELECT COUNT(*) FROM qq_groups WHERE app=?", app) >= MAX_GROUP_TARGETS) {
                    return "QQ 群通知目标数量已满";
                }
                String id = UUID.randomUUID().toString();
                String alias = string(connection,
                    "SELECT alternate_alias FROM qq_challenges WHERE app=? AND scope='GROUP' AND digest=?", app, hash);
                if (alias != null && number(connection, "SELECT 1 FROM qq_groups WHERE app=? AND alias=?", app, alias)
                    != 0) return "该群别名已被登记，请重新申请群登记码";
                existing = alias == null ? "QQ群 " + id.substring(0, 8) : alias;
                execute(connection, "INSERT INTO qq_groups(app,id,openid,alias) VALUES(?,?,?,?)", app, id, openId,
                    existing);
            } else {
                // 在目标群成功登记可重新确认机器人可以访问该群，保留管理员的启用设置。
                setAvailability(connection, app, new Target(Target.Kind.GROUP, openId), true);
            }
            execute(connection, "DELETE FROM qq_challenges WHERE app=? AND scope=? AND digest=?", app, scope, hash);
            boolean console = QqService.CONSOLE_OWNER.equals(issuer);
            ActivityLog.record(connection, console ? null : issuer, console ? "服务器控制台" : null, now, "admin",
                "qq_group_registered", existing, "done");
            return "群通知目标已登记：" + existing + "。请在 QQ 中允许机器人主动发送消息";
        }
        String oldOwner = string(connection, "SELECT player FROM qq_bindings WHERE app=? AND openid=?", app, openId);
        String oldId = string(connection, "SELECT openid FROM qq_bindings WHERE app=? AND player=?", app, owner);
        if ((oldOwner != null && !owner.equals(oldOwner)) || (oldId != null && !openId.equals(oldId))) {
            return "这个 QQ 或游戏身份已有绑定，需要先解除原绑定";
        }
        execute(connection, "INSERT INTO qq_bindings(app,player,openid) VALUES(?,?,?)"
            + " ON CONFLICT(app,player) DO UPDATE SET available=1", app, owner, openId);
        execute(connection, "DELETE FROM qq_challenges WHERE app=? AND scope=? AND digest=?", app, scope, hash);
        ActivityLog.record(connection, issuer, null, now, "personal", "qq_bound", "QQ 私聊", "done");
        return "已绑定游戏身份，可以在监控网页查看当前状态";
    }

    static void setAvailability(Connection connection, String app, Target target, boolean available) throws SQLException {
        String table = target.kind == Target.Kind.GROUP ? "qq_groups" : "qq_bindings";
        execute(connection, "UPDATE " + table + " SET available=? WHERE app=? AND openid=?", available, app,
            target.openId);
    }

    static boolean newEvent(Connection connection, String app, String messageId, Target target, long now)
        throws SQLException {
        String actor = target.kind + ":" + target.openId;
        if (number(connection, "SELECT COUNT(*) FROM qq_receipts WHERE app=? AND actor=? AND seen_at>?", app, actor,
            now - 60000) >= 6) return false;
        return execute(connection, "INSERT INTO qq_receipts(app,message_id,actor,seen_at) VALUES(?,?,?,?)"
            + " ON CONFLICT(app,message_id) DO NOTHING", app, messageId, actor, now) == 1;
    }

    static void eventResult(Connection connection, String app, String messageId, String result) throws SQLException {
        execute(connection, "UPDATE qq_receipts SET result=? WHERE app=? AND message_id=?", result, app, messageId);
    }

    static QqGateway.Session loadSession(Connection connection, String app) throws SQLException {
        try (PreparedStatement query = query(connection, "SELECT session_id,sequence FROM qq_gateway_state WHERE app=?",
            app); ResultSet row = query.executeQuery()) {
            return row.next() ? new QqGateway.Session(row.getString(1), row.getLong(2)) : null;
        }
    }

    static void saveSession(Connection connection, String app, QqGateway.Session session) throws SQLException {
        if (session == null) {
            execute(connection, "DELETE FROM qq_gateway_state WHERE app=?", app);
        } else {
            execute(connection, "INSERT INTO qq_gateway_state(app,session_id,sequence) VALUES(?,?,?)"
                + " ON CONFLICT(app) DO UPDATE SET session_id=excluded.session_id,sequence=excluded.sequence",
                app, session.id, session.sequence);
        }
    }

    static boolean recordFault(Connection connection, QqConfig config, QqFault fault, long now) throws SQLException {
        return recordFault(connection, config, fault, now, config.notificationsEnabled());
    }

    static boolean recordFault(Connection connection, QqConfig config, QqFault fault, long now, boolean allowSending)
        throws SQLException {
        if (fault.change == FaultObservation.Change.RECOVERED) {
            recordRecovery(connection, config, fault, allowSending);
            return true;
        }
        if (!allowSending) return true;
        if (!fault.bypassAllowedFilter && !config.allowedFaultKinds.contains(fault.kind)) return true;
        if (fault.observedAt + config.queueMaxAgeMinutes * 60000L <= now) return true;
        return queueStart(connection, config, fault, now, config.route.name(), null, false, 0, true);
    }

    static boolean recordCustomAlert(Connection connection, QqConfig config, QqFault event, long now,
        boolean allowSending, long ruleId, UUID personalPlayer, String qqMode, boolean notice, boolean oneShot,
        Set<UUID> online) throws SQLException {
        if (event.change == FaultObservation.Change.RECOVERED) {
            recordRecovery(connection, config, event, allowSending);
            return true;
        }
        if (!allowSending || event.observedAt + config.queueMaxAgeMinutes * 60000L <= now) return false;
        String route = "INHERIT".equals(qqMode) ? config.route.name() : "RULE_" + qqMode;
        if (oneShot && !hasReachableTarget(connection, config.appId, route, personalPlayer, online)) return false;
        return queueStart(connection, config, event, now, route, personalPlayer, notice, ruleId, !notice && !oneShot);
    }

    private static void recordRecovery(Connection connection, QqConfig config, QqFault event, boolean allowSending)
        throws SQLException {
        // 停用或更换账号期间也结束原关联，仅为仍启用的当前账号排队恢复。
        execute(connection, "UPDATE qq_faults SET recovered=?,recovery_allowed=CASE WHEN app=? AND ? THEN 1 ELSE 0 END"
            + " WHERE incident_id=? AND removed=0 AND recovered IS NULL AND tracks_recovery=1",
            event.observedAt, config.appId, allowSending && config.sendRecovery, event.incidentId);
    }

    private static boolean queueStart(Connection connection, QqConfig config, QqFault fault, long now, String route,
        UUID personalPlayer, boolean notice, long ruleId, boolean tracksRecovery) throws SQLException {
        long existing = number(connection, "SELECT CASE WHEN removed=0 THEN 1 ELSE 2 END FROM qq_faults"
            + " WHERE app=? AND incident_id=?", config.appId, fault.incidentId);
        if (existing != 0) return existing == 1 || ruleId == 0;
        long expires = fault.observedAt + config.queueMaxAgeMinutes * 60000L;
        long batch = number(connection, "SELECT b.id FROM qq_batches b WHERE app=? AND phase='COLLECTING'"
            + " AND route=? AND personal_player IS ? AND is_notice=? AND send_at>=? AND expires>?"
            + " AND (SELECT COUNT(*) FROM qq_faults f WHERE f.batch=b.id)<?"
            + " ORDER BY id DESC LIMIT 1", config.appId, route, personalPlayer, notice, fault.observedAt, now,
            notice ? MAX_MESSAGE_ITEMS : MAX_FAULTS_PER_BATCH);
        if (batch == 0) {
            // 存储不可用或 QQ 长时间离线时限制未发送批次，避免故障风暴占满监控数据库。
            if (number(connection, "SELECT COUNT(*) FROM qq_batches WHERE app=? AND phase NOT IN " + TERMINAL_PHASES,
                config.appId) >= 128) {
                return false;
            }
            batch = number(connection,
                "INSERT INTO qq_batches(app,phase,route,send_at,expires,personal_player,is_notice)"
                    + " VALUES(?,'COLLECTING',?,?,?,?,?) RETURNING id", config.appId, route,
                fault.observedAt + config.aggregateWindowSeconds * 1000L, expires, personalPlayer, notice);
        }
        execute(connection,
            "INSERT INTO qq_faults"
                + "(incident_id,app,batch,machine,name,dimension,x,y,z,kind,detail,started,alert_rule_id,tracks_recovery)"
                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)", fault.incidentId, config.appId, batch, fault.machineId,
            cleanText(fault.machineName, 80), fault.dimension, fault.x, fault.y, fault.z, fault.kind,
            fault.detail == null ? null : cleanText(fault.detail, 80), fault.observedAt, ruleId, tracksRecovery);
        return true;
    }

    static void removeFault(Connection connection, long incidentId) throws SQLException {
        execute(connection, "UPDATE qq_faults SET removed=1,recovery_allowed=0"
            + " WHERE incident_id=? OR projected_incident=?", incidentId, incidentId);
    }

    static void removeAlertEvent(Connection connection, long eventId) throws SQLException {
        execute(connection, "UPDATE qq_faults SET removed=1,recovery_allowed=0 WHERE incident_id=?", eventId);
    }

    static void removeRuleDeliveries(Connection connection, long ruleId) throws SQLException {
        execute(connection, "UPDATE qq_faults SET removed=1,recovery_allowed=0 WHERE alert_rule_id=? AND removed=0",
            ruleId);
    }

    static void associateCustomFault(Connection connection, long eventId, long incidentId) throws SQLException {
        execute(connection, "UPDATE qq_faults SET projected_incident=? WHERE incident_id=? AND alert_rule_id<>0",
            incidentId, eventId);
    }

    static void cancelPending(Connection connection, String app) throws SQLException {
        if (app == null) return;
        execute(connection, "UPDATE qq_delivery SET state='CANCELLED',platform_code='qq_disabled' WHERE app=?"
            + " AND state IN ('PENDING','STANDBY')", app);
        execute(connection, "UPDATE qq_batches SET phase='CANCELLED' WHERE app=? AND phase NOT IN " + TERMINAL_PHASES,
            app);
        execute(connection, "UPDATE qq_faults SET recovery_allowed=0 WHERE app=?", app);
    }

    /** 首次应用配置时取消其他账号遗留的未完成投递。保留绑定与历史结果。 */
    static void cancelPendingOtherAccounts(Connection connection, String keepAccount) throws SQLException {
        List<String> accounts = new ArrayList<>();
        try (PreparedStatement query = query(connection,
            "SELECT app FROM qq_batches WHERE phase NOT IN " + TERMINAL_PHASES + " AND app IS NOT ?"
                + " UNION SELECT app FROM qq_delivery WHERE state IN ('PENDING','STANDBY','SENDING') AND app IS NOT ?"
                + " UNION SELECT app FROM qq_faults WHERE recovery_allowed<>0 AND app IS NOT ?",
            keepAccount, keepAccount, keepAccount);
            ResultSet rows = query.executeQuery()) {
            while (rows.next()) accounts.add(rows.getString(1));
        }
        for (String app : accounts) {
            recoverInterrupted(connection, app);
            cancelPending(connection, app);
        }
    }

    /** 身份关联事务内按账号、故障或规则、接收人合并冷却。发送中的任务仍以原投递编号结算。 */
    public static void transferCooldowns(Connection connection, String old, String current) throws SQLException {
        // 主库迁移早于本模块初始化。
        ensureColumn(connection, "qq_cooldowns", "reservation", "INTEGER");
        execute(connection, "INSERT INTO qq_cooldowns(app,machine,kind,target_kind,openid,committed_at,reservation)"
            + " SELECT app,?,kind,target_kind,openid,committed_at,reservation FROM qq_cooldowns WHERE machine=?"
            + " ON CONFLICT(app,machine,kind,target_kind,openid) DO UPDATE SET"
            + " committed_at=coalesce(max(committed_at,excluded.committed_at),committed_at,excluded.committed_at),"
            + " reservation=coalesce(reservation,excluded.reservation)", current, old);
        // 两个身份若各有不同投递在途，保留旧占位供 finish 或崩溃恢复独立结算。领取时同时检查该行。
        execute(connection, "DELETE FROM qq_cooldowns AS old WHERE machine=? AND (reservation IS NULL OR EXISTS"
            + " (SELECT 1 FROM qq_cooldowns c WHERE c.app=old.app AND c.machine=? AND c.kind=old.kind"
            + " AND c.target_kind=old.target_kind AND c.openid=old.openid AND c.reservation=old.reservation))",
            old, current);
    }

    static void recoverInterrupted(Connection connection, String app) throws SQLException {
        execute(connection, "UPDATE qq_cooldowns SET committed_at=(SELECT coalesce(max(committed_at,attempted_at),"
            + " committed_at,attempted_at) FROM qq_delivery WHERE id=reservation),reservation=NULL WHERE app=? AND reservation IN"
            + " (SELECT id FROM qq_delivery WHERE app=? AND state='SENDING')", app, app);
        execute(connection, "UPDATE qq_dispatch SET reservation=NULL WHERE app=? AND reservation IN"
            + " (SELECT id FROM qq_delivery WHERE app=? AND state='SENDING')", app, app);
        execute(connection, "UPDATE qq_delivery SET state='DELIVERY_UNKNOWN',platform_code='interrupted'"
            + " WHERE app=? AND state='SENDING'", app);
    }

    /** 确认尚未发出平台请求时释放冷却和限流占位，仍有效的任务可重新领取。 */
    static void releaseUnsentClaim(Connection connection, String app, long now) throws SQLException {
        execute(connection, "UPDATE qq_cooldowns SET reservation=NULL WHERE app=? AND reservation IN"
            + " (SELECT id FROM qq_delivery WHERE app=? AND state='SENDING')", app, app);
        execute(connection, "DELETE FROM qq_dispatch WHERE app=? AND reservation IN"
            + " (SELECT id FROM qq_delivery WHERE app=? AND state='SENDING')", app, app);
        execute(connection, "UPDATE qq_delivery SET state=CASE WHEN expires<=? THEN 'EXPIRED' ELSE 'PENDING' END,"
            + " attempts=max(0,attempts-1),attempted_at=NULL,next_at=?,"
            + " platform_code=CASE WHEN expires<=? THEN 'queue_expired' ELSE 'claim_interrupted' END"
            + " WHERE app=? AND state='SENDING'", now, now, now, app);
    }

    /** 在单写线程的维护事务内清理 QQ 历史，包括停用期间。 */
    public static void maintain(Connection connection, String appliedAccount, String desiredAccount, long now)
        throws SQLException {
        execute(connection, "DELETE FROM qq_dispatch WHERE attempted_at<=?", now - 60000);
        execute(connection, "DELETE FROM qq_receipts WHERE seen_at<?", now - 86400000L);
        execute(connection, "DELETE FROM qq_challenges WHERE expires<=?", now);
        execute(connection, "DELETE FROM qq_cooldowns WHERE reservation IS NULL AND"
            + " (committed_at IS NULL OR committed_at<=?)", now - 86400000L);
        // 顺序保留最长冷却和最近的通知诊断，长期故障仍由主故障表掌握。
        long limit = now - 30L * 86400000;
        execute(connection, "DELETE FROM qq_delivery WHERE batch IN"
            + " (SELECT id FROM qq_batches WHERE phase IN " + TERMINAL_PHASES + " AND expires<?)"
            + " AND state NOT IN ('PENDING','STANDBY','SENDING') AND expires<?"
            + " AND NOT ((app IS ? OR app IS ?) AND state='SENT' AND operation='FAULT' AND EXISTS"
            + " (SELECT 1 FROM qq_delivery_faults df JOIN qq_faults f ON f.app=qq_delivery.app"
            + " AND f.incident_id=df.incident_id WHERE df.delivery=qq_delivery.id AND df.state='INCLUDED'"
            + " AND f.removed=0 AND f.tracks_recovery=1 AND (f.recovered IS NULL OR f.recovered>?)))",
            limit, limit, appliedAccount,
            desiredAccount, now - 7_200_000L);
        execute(connection, "DELETE FROM qq_faults WHERE batch IN (SELECT id FROM qq_batches"
            + " WHERE phase IN " + TERMINAL_PHASES + " AND expires<?)"
            + " AND NOT EXISTS(SELECT 1 FROM qq_delivery d WHERE d.batch=qq_faults.batch)"
            + " AND NOT EXISTS(SELECT 1 FROM qq_delivery_faults df JOIN qq_delivery d ON d.id=df.delivery"
            + " WHERE d.app=qq_faults.app AND df.incident_id=qq_faults.incident_id)",
            limit);
        execute(connection, "DELETE FROM qq_batches WHERE phase IN " + TERMINAL_PHASES + " AND expires<?"
            + " AND NOT EXISTS (SELECT 1 FROM qq_faults f WHERE f.batch=qq_batches.id)"
            + " AND NOT EXISTS (SELECT 1 FROM qq_delivery d WHERE d.batch=qq_batches.id)", limit);
    }

    static void prepare(Connection connection, QqConfig config, Set<UUID> online, long now) throws SQLException {
        execute(connection, "UPDATE qq_delivery SET state='EXPIRED',platform_code='queue_expired'"
            + " WHERE app=? AND state IN ('PENDING','STANDBY') AND expires<=?", config.appId, now);
        execute(connection, "UPDATE qq_batches SET phase='EXPIRED' WHERE app=? AND expires<=? AND phase NOT IN "
            + TERMINAL_PHASES, config.appId, now);
        prepareCollecting(connection, config.appId, online, now);
        progressBatches(connection, config.appId);
        prepareRecoveries(connection, config, now);
    }

    private static void prepareCollecting(Connection connection, String app, Set<UUID> online, long now)
        throws SQLException {
        long batch;
        String route;
        String personalPlayer;
        try (PreparedStatement query = query(connection,
            "SELECT id,route,personal_player FROM qq_batches WHERE app=? AND phase='COLLECTING'"
                + " AND send_at<=? ORDER BY send_at,id LIMIT 1", app, now); ResultSet row = query.executeQuery()) {
            if (!row.next()) return;
            batch = row.getLong(1);
            route = row.getString(2);
            personalPlayer = row.getString(3);
        }
        if (groupsOnly(route)) {
            addGroups(connection, app, batch, "PENDING", now);
            execute(connection, "UPDATE qq_batches SET phase='GROUP' WHERE id=?", batch);
        } else if ("PRIVATE_AND_GROUP".equals(route)) {
            addPrivatePlayers(connection, app, batch, online, now);
            addGroups(connection, app, batch, "PENDING", now);
            execute(connection, "UPDATE qq_batches SET phase='GROUP' WHERE id=?", batch);
        } else {
            Set<UUID> targets = personalPlayer == null ? online : Collections.singleton(UUID.fromString(personalPlayer));
            addPrivatePlayers(connection, app, batch, targets, now);
            if ("RULE_PREFER_PRIVATE".equals(route) || "ONLINE_PRIVATE_FALLBACK_GROUP".equals(route)) {
                addGroups(connection, app, batch, "STANDBY", now);
            }
            execute(connection, "UPDATE qq_batches SET phase='PRIVATE' WHERE id=?", batch);
        }
    }

    private static boolean hasReachableTarget(Connection connection, String app, String route, UUID personalPlayer,
        Set<UUID> online) throws SQLException {
        if (!groupsOnly(route)) {
            if (personalPlayer != null && privateOpenId(connection, app, personalPlayer) != null) return true;
            if (personalPlayer == null) {
                for (UUID player : online) {
                    if (privateOpenId(connection, app, player) != null) return true;
                }
            }
        }
        return !"PRIVATE_ONLY".equals(route) && !"RULE_PRIVATE_ONLY".equals(route) && number(connection,
            "SELECT 1 FROM qq_groups WHERE app=? AND enabled=1 AND available=1 LIMIT 1", app) != 0;
    }

    private static boolean groupsOnly(String route) {
        return "GROUP_ONLY".equals(route) || "RULE_GROUP_ONLY".equals(route);
    }

    private static String privateOpenId(Connection connection, String app, UUID player) throws SQLException {
        return string(connection, "SELECT openid FROM qq_bindings WHERE app=? AND player=? AND enabled=1 AND available=1",
            app, player);
    }

    private static void addPrivatePlayers(Connection connection, String app, long batch, Set<UUID> players, long now)
        throws SQLException {
        int added = 0;
        for (UUID player : players) {
            String openId = privateOpenId(connection, app, player);
            if (openId != null) {
                addFaultDelivery(connection, app, batch, Target.Kind.PRIVATE, player.toString(), openId,
                    "QQ 私聊 " + mask(openId), "PENDING", now);
                if (++added >= MAX_PRIVATE_TARGETS) break;
            }
        }
    }

    private static void addGroups(Connection connection, String app, long batch, String initial, long now)
        throws SQLException {
        try (PreparedStatement query = query(connection,
            "SELECT id,openid,alias FROM qq_groups WHERE app=? AND enabled=1 AND available=1 ORDER BY id", app);
            ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
                addFaultDelivery(connection, app, batch, Target.Kind.GROUP, rows.getString(1), rows.getString(2),
                    rows.getString(3), initial, now);
            }
        }
    }

    private static void addFaultDelivery(Connection connection, String app, long batch, Target.Kind kind, String id,
        String openId, String label, String initial, long now) throws SQLException {
        long delivery = number(connection, "INSERT INTO qq_delivery"
            + "(app,batch,target_kind,target_id,openid,label,operation,state,next_at,expires)"
            + " SELECT app,id,?,?,?,?, 'FAULT',?,?,expires FROM qq_batches WHERE id=? AND app=? RETURNING id",
            kind, id, openId, label, initial, now, batch, app);
        execute(connection, "INSERT INTO qq_delivery_faults(delivery,incident_id,state)"
            + " SELECT ?,incident_id,'CANDIDATE' FROM qq_faults WHERE batch=?", delivery, batch);
    }

    private static void progressBatches(Connection connection, String app) throws SQLException {
        // 旧路由沿用批次级回退。显式优先私聊仅回退明确未被私聊覆盖的事件。
        prepareCustomFallback(connection, app);
        execute(connection, "UPDATE qq_delivery SET state='PENDING' WHERE app=? AND state='STANDBY' AND batch IN"
            + " (SELECT b.id FROM qq_batches b WHERE b.app=? AND b.phase='PRIVATE'"
            + " AND b.route='ONLINE_PRIVATE_FALLBACK_GROUP' AND NOT EXISTS"
            + " (SELECT 1 FROM qq_delivery d WHERE d.batch=b.id AND d.target_kind='PRIVATE' AND d.operation='FAULT'"
            + " AND d.state IN ('PENDING','SENDING','SENT','SUPPRESSED')))", app, app);
        execute(connection, "UPDATE qq_batches SET phase='GROUP' WHERE app=? AND phase='PRIVATE' AND EXISTS"
            + " (SELECT 1 FROM qq_delivery d WHERE d.batch=qq_batches.id AND d.target_kind='GROUP' AND d.state='PENDING')",
            app);
        execute(connection, "UPDATE qq_batches SET phase='DONE' WHERE app=? AND phase IN ('PRIVATE','GROUP')"
            + " AND NOT EXISTS(SELECT 1 FROM qq_delivery d WHERE d.batch=qq_batches.id AND d.operation='FAULT'"
            + " AND d.state IN ('PENDING','SENDING'))", app);
        execute(connection, "UPDATE qq_delivery SET state='CANCELLED',platform_code='fallback_not_needed'"
            + " WHERE app=? AND state='STANDBY' AND batch IN (SELECT id FROM qq_batches WHERE app=? AND phase='DONE')",
            app, app);
    }

    private static void prepareCustomFallback(Connection connection, String app) throws SQLException {
        String settled = " FROM qq_delivery g JOIN qq_batches b ON b.id=g.batch"
            + " WHERE g.app=? AND b.route='RULE_PREFER_PRIVATE' AND b.phase='PRIVATE' AND g.state='STANDBY'"
            + " AND NOT EXISTS (SELECT 1 FROM qq_delivery p WHERE p.batch=g.batch AND p.target_kind='PRIVATE'"
            + " AND p.operation='FAULT' AND p.state IN ('PENDING','SENDING'))";
        execute(connection, "UPDATE qq_delivery_faults AS group_event SET state='PRIVATE_HANDLED'"
            + " WHERE group_event.delivery IN (SELECT g.id" + settled + ") AND group_event.state='CANDIDATE'"
            + " AND EXISTS (SELECT 1 FROM qq_delivery g JOIN qq_delivery p ON p.batch=g.batch"
            + " JOIN qq_delivery_faults private_event ON private_event.delivery=p.id"
            + " AND private_event.incident_id=group_event.incident_id AND g.id=group_event.delivery"
            + " WHERE p.target_kind='PRIVATE' AND p.operation='FAULT'"
            + " AND (private_event.state='SUPPRESSED' OR (private_event.state='INCLUDED'"
            + " AND p.state IN ('SENT','DELIVERY_UNKNOWN'))))", app);
        execute(connection, "UPDATE qq_delivery SET state='PENDING' WHERE id IN (SELECT g.id" + settled
            + " AND EXISTS (SELECT 1 FROM qq_delivery_faults df JOIN qq_faults f"
            + " ON f.app=g.app AND f.incident_id=df.incident_id"
            + " WHERE df.delivery=g.id AND df.state='CANDIDATE' AND f.removed=0))", app);
    }

    private static void prepareRecoveries(Connection connection, QqConfig config, long now) throws SQLException {
        if (!config.sendRecovery) return;
        long queueMaxAgeMs = config.queueMaxAgeMinutes * 60000L;
        long windowMs = config.aggregateWindowSeconds * 1000L;
        Map<String, List<PendingRecovery>> grouped = new LinkedHashMap<>();
        try (PreparedStatement query = query(connection, "SELECT d.id, d.batch, d.target_kind, d.target_id, d.openid,"
            + " d.label, f.incident_id, f.recovered, b.route, b.personal_player FROM qq_faults f JOIN qq_delivery_faults df"
            + " ON f.incident_id=df.incident_id JOIN qq_delivery d ON df.delivery=d.id AND d.app=f.app AND d.batch=f.batch"
            + " JOIN qq_batches b ON b.id=d.batch"
            + " WHERE d.app=? AND d.state='SENT' AND d.operation='FAULT' AND df.state='INCLUDED'"
            + " AND df.included_recovery=0 AND f.recovered IS NOT NULL AND f.recovery_allowed=1 AND f.recovered>?"
            + " AND NOT EXISTS(SELECT 1 FROM qq_delivery r JOIN qq_delivery_faults rdf ON rdf.delivery=r.id"
            + " WHERE r.app=d.app AND r.operation='RECOVERY' AND r.target_kind=d.target_kind"
            + " AND r.target_id=d.target_id AND r.openid=d.openid AND rdf.incident_id=f.incident_id)"
            + " ORDER BY f.recovered, f.incident_id LIMIT ?",
            config.appId, now - queueMaxAgeMs, MAX_FAULTS_PER_BATCH); ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
                PendingRecovery item = new PendingRecovery(
                    rows.getLong(1), rows.getLong(2), rows.getString(3), rows.getString(4),
                    rows.getString(5), rows.getString(6), rows.getLong(7), rows.getLong(8), rows.getString(9),
                    rows.getString(10));
                String key = item.targetKind + '\0' + item.targetId + '\0' + item.openId + '\0' + item.route
                    + '\0' + item.personalPlayer;
                grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(item);
            }
        }
        for (List<PendingRecovery> items : grouped.values()) {
            PendingRecovery head = items.get(0);
            // 优先并入同一目标仍在聚合窗口内的待发恢复投递，避免集群同时恢复时触发刷屏或被限流拆单。
            long deliveryId = findOpenRecoveryDelivery(connection, config.appId, head, now);
            int attached = deliveryId == 0 ? 0
                : (int) number(connection, "SELECT COUNT(*) FROM qq_delivery_faults WHERE delivery=?", deliveryId);
            for (PendingRecovery item : items) {
                long itemExpires = item.recovered + queueMaxAgeMs;
                if (deliveryId == 0 || attached >= MAX_FAULTS_PER_BATCH) {
                    long sendAt = Math.min(item.recovered, now) + windowMs;
                    deliveryId = number(connection, "INSERT INTO qq_delivery"
                        + "(app,batch,target_kind,target_id,openid,label,operation,state,next_at,expires,"
                        + " source_delivery,recovery_incident) VALUES(?,?,?,?,?,?,'RECOVERY','PENDING',?,?,?,?)"
                        + " RETURNING id",
                        config.appId, item.batch, item.targetKind, item.targetId, item.openId, item.label,
                        sendAt, itemExpires, item.sourceDelivery, item.incidentId);
                    attached = 0;
                } else {
                    // 较新恢复并入已有待发批次时同步延长截止时间，避免继承较早恢复记录的临期 expires。
                    execute(connection, "UPDATE qq_delivery SET expires=max(expires,?) WHERE id=?",
                        itemExpires, deliveryId);
                }
                attached += execute(connection,
                    "INSERT OR IGNORE INTO qq_delivery_faults(delivery,incident_id,state) VALUES(?,?,'CANDIDATE')",
                    deliveryId, item.incidentId);
            }
        }
    }

    private static long findOpenRecoveryDelivery(Connection connection, String app, PendingRecovery head, long now)
        throws SQLException {
        return number(connection, "SELECT d.id FROM qq_delivery d JOIN qq_batches b ON b.id=d.batch"
            + " WHERE d.app=? AND d.operation='RECOVERY' AND b.route=? AND b.personal_player IS ?"
            + " AND d.state='PENDING' AND d.attempts=0 AND d.target_kind=? AND d.target_id=? AND d.openid=?"
            + " AND d.next_at>? AND d.expires>? AND d.next_at<d.expires"
            + " AND (SELECT COUNT(*) FROM qq_delivery_faults df WHERE df.delivery=d.id)<?"
            + " ORDER BY d.id DESC LIMIT 1",
            app, head.route, head.personalPlayer, head.targetKind, head.targetId, head.openId, now, now,
            MAX_FAULTS_PER_BATCH);
    }

    static Work claim(Connection connection, QqConfig config, Set<UUID> online, MuteCheck mute, long now)
        throws SQLException {
        Work work = next(connection, config.appId, now);
        if (work == null) return null;
        boolean recovery = "RECOVERY".equals(work.operation);
        if (!eligible(connection, config.appId, work, online, recovery)) {
            setState(connection, work.id, "CANCELLED", "target_unavailable", null, null);
            return null;
        }
        long retryAt = limitUntil(connection, config, work.target, now);
        if (retryAt > now) {
            if (retryAt >= work.expires) {
                setState(connection, work.id, "EXPIRED", "queue_expired", null, null);
            } else {
                execute(connection, "UPDATE qq_delivery SET next_at=? WHERE id=?", retryAt, work.id);
            }
            return null;
        }
        List<Incident> toSend = new ArrayList<>();
        boolean suppressed = false;
        for (Incident incident : loadIncidents(connection, work.id)) {
            if (mute.isMuted(connection, incident.machineId, incident.kind, now)) {
                setIncidentState(connection, work.id, incident.id, "MUTED", false);
                execute(connection, "UPDATE qq_delivery_faults SET state='MUTED' WHERE incident_id=? AND delivery IN"
                    + " (SELECT d.id FROM qq_delivery d JOIN qq_delivery origin ON origin.id=?"
                    + " WHERE d.batch=origin.batch AND d.state='STANDBY')", incident.id, work.id);
            } else if (recovery || reserve(connection, config, work, incident, now)) {
                setIncidentState(connection, work.id, incident.id, "INCLUDED", !recovery && incident.recovered != null);
                toSend.add(incident);
            } else {
                setIncidentState(connection, work.id, incident.id, "SUPPRESSED", false);
                suppressed = true;
            }
        }
        if (toSend.isEmpty()) {
            setState(connection, work.id, suppressed ? "SUPPRESSED" : "CANCELLED", suppressed ? "cooldown" : "muted",
                null, null);
            return null;
        }
        execute(connection, "UPDATE qq_delivery SET state='SENDING',attempts=attempts+1,attempted_at=? WHERE id=?",
            now, work.id);
        logDispatch(connection, config.appId, work.target, now, work.id);
        work.content = content(config.serverName, toSend, recovery, work.notice, work.markdown());
        return work;
    }

    static void finish(Connection connection, String app, Work work, SendResult result, long now) throws SQLException {
        // 格式被拒的请求占用发送配额，但不消耗网络重试次数。
        int failures = work.attempts + (work.plainFallback ? 0 : 1);
        boolean fallback = work.markdown() && result.markdownRejected();
        execute(connection, "UPDATE qq_dispatch SET reservation=NULL WHERE app=? AND reservation=?", app, work.id);
        if (result.state == SendResult.State.TARGET_UNAVAILABLE) setAvailability(connection, app, work.target, false);
        if (result.state == SendResult.State.SENT || result.state == SendResult.State.DELIVERY_UNKNOWN) {
            execute(connection, "UPDATE qq_cooldowns SET committed_at=max(coalesce(committed_at,?1),?1),"
                + "reservation=NULL WHERE app=?2 AND reservation=?3", now, app, work.id);
        } else {
            // 平台已明确未送达。释放占用，重试仍沿用同一投递任务并重新核验冷却。
            execute(connection, "UPDATE qq_cooldowns SET reservation=NULL WHERE app=? AND reservation=?", app, work.id);
        }
        if ((fallback || result.state == SendResult.State.RETRY) && now >= work.expires) {
            setState(connection, work.id, "EXPIRED", "queue_expired", null, result.traceId);
        } else if (fallback) {
            // 保留原投递和过期时间。再次领取时重新检查配额、目标、静音及事件状态。
            execute(connection, "UPDATE qq_delivery SET state='PENDING',plain_fallback=1,next_at=?,"
                + " platform_code=?,trace_id=? WHERE id=?", now, result.platformCode, result.traceId, work.id);
        } else if (result.state == SendResult.State.RETRY && failures < 4) {
            long delay = Math.max(result.retryAfterMillis, 1000L << failures);
            if (delay >= work.expires - now) {
                setState(connection, work.id, "EXPIRED", "queue_expired", null, result.traceId);
            } else {
                execute(connection, "UPDATE qq_delivery SET state='PENDING',next_at=?,platform_code=?,trace_id=?"
                    + " WHERE id=?", now + delay, result.platformCode, result.traceId, work.id);
            }
        } else {
            String state = result.state == SendResult.State.RETRY ? "REJECTED" : result.state.name();
            setState(connection, work.id, state, result.platformCode, result.messageId, result.traceId);
        }
    }

    private static Work next(Connection connection, String app, long now) throws SQLException {
        try (PreparedStatement query = query(connection, "SELECT d.id,d.target_kind,d.target_id,d.openid,d.operation,"
            + " d.attempts,d.expires,b.personal_player,b.is_notice,b.route,d.plain_fallback"
            + " FROM qq_delivery d JOIN qq_batches b ON b.id=d.batch"
            + " WHERE d.app=? AND d.state='PENDING' AND d.next_at<=? AND d.expires>?"
            + " ORDER BY d.next_at,d.id LIMIT 1", app, now, now); ResultSet row = query.executeQuery()) {
            return row.next() ? new Work(
                row.getLong(1), new Target(Target.Kind.valueOf(row.getString(2)), row.getString(4)), row.getString(3),
                row.getString(5), row.getInt(6), row.getLong(7), row.getString(8), row.getBoolean(9),
                row.getString(10).startsWith("RULE_"), row.getBoolean(11)) : null;
        }
    }

    private static boolean eligible(Connection connection, String app, Work work, Set<UUID> online, boolean recovery)
        throws SQLException {
        if (work.target.kind == Target.Kind.GROUP) {
            return number(connection, "SELECT 1 FROM qq_groups WHERE app=? AND id=? AND openid=? AND enabled=1"
                + " AND available=1", app, work.targetId, work.target.openId) != 0;
        }
        boolean matchesAudience = work.personalPlayer != null ? work.personalPlayer.equals(work.targetId)
            : (recovery && !work.explicitRuleRoute) || online.contains(UUID.fromString(work.targetId));
        return matchesAudience
            && number(connection, "SELECT 1 FROM qq_bindings WHERE app=? AND player=? AND openid=? AND enabled=1"
                + " AND available=1", app, work.targetId, work.target.openId) != 0;
    }

    private static List<Incident> loadIncidents(Connection connection, long deliveryId) throws SQLException {
        List<Incident> result = new ArrayList<>();
        // 待发期间可能已补齐部分工具，领取时以当前故障记录为准。
        try (PreparedStatement query = query(connection, "SELECT f.incident_id,coalesce(a.current_id,f.machine),"
            + "f.name,f.dimension,f.x,f.y,f.z,"
            + " f.kind,coalesce(i.gt_reason,f.detail),f.started,f.recovered,f.alert_rule_id,f.removed"
            + " FROM qq_delivery d JOIN qq_delivery_faults df ON df.delivery=d.id"
            + " JOIN qq_faults f ON f.app=d.app AND f.incident_id=df.incident_id"
            + " LEFT JOIN fault_incidents i ON i.id=f.incident_id AND f.kind='MAINTENANCE_FAILURE'"
            + " LEFT JOIN machine_identity a ON a.old_id=f.machine"
            + " WHERE d.id=? AND df.state NOT IN ('MUTED','PRIVATE_HANDLED')"
            // 普通拆机通知保留原有提示。身份核对静默归档的旧任务不再发送，包括已经进入重试的原生故障。
            + " AND (a.old_id IS NULL OR a.reason='REMOVED' OR (a.current_id IS NOT NULL AND f.removed=0"
            + " AND NOT EXISTS(SELECT 1 FROM machine_identity WHERE old_id=a.current_id))) ORDER BY f.incident_id", deliveryId);
            ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
                String reason = rows.getString(9);
                Long recovered = rows.getObject(11) == null ? null : rows.getLong(11);
                long ruleId = rows.getLong(12);
                FaultObservation.Kind kind = FaultObservation.Kind.valueOf(rows.getString(8));
                // 旧规则尚无规则编号，但其故障类别与原生故障隔离。
                if (rows.getBoolean(13) && (ruleId != 0 || kind.isCustomAlert())) continue;
                String detail = ruleId != 0 || MaintenanceDetail.isToolDetail(reason) ? reason : null;
                result.add(new Incident(
                    rows.getLong(1), UUID.fromString(rows.getString(2)), rows.getString(3), rows.getInt(4),
                    rows.getInt(5), rows.getInt(6), rows.getInt(7), kind,
                    detail == null ? null : cleanText(detail, 80), rows.getLong(10), recovered, ruleId,
                    rows.getBoolean(13)));
            }
        }
        return result;
    }

    private static boolean reserve(Connection connection, QqConfig config, Work work, Incident incident, long now)
        throws SQLException {
        // 以规则隔离自定义消息冷却，保留原生故障已有的机器和类别冷却。
        String cooldownKind = incident.ruleId == 0 ? incident.kind.name() : incident.kind.name() + '/' + incident.ruleId;
        return number(connection, "INSERT INTO qq_cooldowns(app,machine,kind,target_kind,openid,reservation)"
            + " SELECT ?1,?2,?3,?4,?5,?6 WHERE NOT EXISTS(SELECT 1 FROM machine_identity a"
            + " JOIN qq_cooldowns c ON c.machine=a.old_id WHERE a.current_id=?2 AND c.app=?1 AND c.kind=?3"
            + " AND c.target_kind=?4 AND c.openid=?5 AND (c.reservation IS NOT NULL OR c.committed_at>?7))"
            + " ON CONFLICT(app,machine,kind,target_kind,openid) DO UPDATE"
            + " SET reservation=excluded.reservation WHERE (qq_cooldowns.reservation IS NULL"
            + " OR qq_cooldowns.reservation=excluded.reservation) AND"
            + " (committed_at IS NULL OR committed_at<=?7) RETURNING reservation", config.appId, incident.machineId,
            cooldownKind, work.target.kind, work.target.openId, work.id, now - config.cooldownSeconds * 1000L) != 0;
    }

    private static void setIncidentState(Connection connection, long deliveryId, long incidentId, String state,
        boolean includedRecovery) throws SQLException {
        execute(connection, "UPDATE qq_delivery_faults SET state=?,included_recovery=?"
            + " WHERE delivery=? AND incident_id=?", state, includedRecovery, deliveryId, incidentId);
    }

    static long limitUntil(Connection connection, QqConfig config, Target target, long now) throws SQLException {
        long since = now - 60000;
        long botLast = number(connection, "SELECT attempted_at FROM qq_dispatch WHERE app=? AND attempted_at>?"
            + " ORDER BY attempted_at DESC LIMIT 1 OFFSET ?", config.appId, since, config.botMessagesPerMinute - 1);
        long targetLast = number(connection, "SELECT attempted_at FROM qq_dispatch WHERE app=? AND attempted_at>?"
            + " AND target_kind=? AND openid=? ORDER BY attempted_at DESC LIMIT 1 OFFSET ?", config.appId, since,
            target.kind, target.openId, config.targetMessagesPerMinute - 1);
        long newestLimit = Math.max(botLast, targetLast);
        return newestLimit == 0 ? now : newestLimit + 60000;
    }

    static long logDispatch(Connection connection, String app, Target target, long now) throws SQLException {
        return logDispatch(connection, app, target, now, null);
    }

    private static long logDispatch(Connection connection, String app, Target target, long now, Long reservation)
        throws SQLException {
        return number(connection, "INSERT INTO qq_dispatch(app,target_kind,openid,attempted_at,reservation)"
            + " VALUES(?,?,?,?,?) RETURNING rowid",
            app, target.kind, target.openId, now, reservation);
    }

    /** 撤销已确认未发送的互动回复或测试消息配额，仅处理指定记录。 */
    static void releaseUnsentDispatch(Connection connection, String app, long id) throws SQLException {
        execute(connection, "DELETE FROM qq_dispatch WHERE app=? AND rowid=? AND reservation IS NULL", app, id);
    }

    static Target testTarget(Connection connection, String app, String idOrAlias) throws SQLException {
        String group = string(connection, "SELECT openid FROM qq_groups WHERE app=? AND (id=? OR alias=?)"
            + " AND available=1 AND enabled=1", app, idOrAlias, idOrAlias);
        if (group != null) return new Target(Target.Kind.GROUP, group);
        String player = string(connection, "SELECT openid FROM qq_bindings WHERE app=? AND player=?"
            + " AND available=1 AND enabled=1", app, idOrAlias);
        return player == null ? null : new Target(Target.Kind.PRIVATE, player);
    }

    /** 查询故障的脱敏投递历史，独立于当前机器人是否启用。 */
    public static List<Delivery> deliveries(Connection connection, long incidentId) throws SQLException {
        List<Delivery> result = new ArrayList<>();
        try (PreparedStatement query = query(connection, "SELECT d.id,d.label,d.operation,d.state,d.platform_code,"
            + " d.trace_id,d.attempted_at,CASE WHEN min(df.state)=max(df.state) THEN min(df.state) END"
            + " FROM qq_delivery d JOIN qq_delivery_faults df ON d.id=df.delivery"
            + " WHERE df.incident_id IN (SELECT ? UNION SELECT incident_id FROM qq_faults WHERE projected_incident=?)"
            + " GROUP BY d.id ORDER BY d.id DESC LIMIT 200", incidentId, incidentId);
            ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
                String outcome = rows.getString(8);
                String platformCode = rows.getString(5);
                if ("PRIVATE_HANDLED".equals(outcome)) {
                    outcome = "CANCELLED";
                    platformCode = "fallback_not_needed";
                } else if (!"SUPPRESSED".equals(outcome) && !"MUTED".equals(outcome)) {
                    outcome = rows.getString(4);
                }
                result.add(new Delivery(
                    rows.getLong(1), rows.getString(2), rows.getString(3), outcome, platformCode,
                    rows.getString(6), rows.getObject(7) == null ? null : rows.getLong(7)));
            }
        }
        if (result.isEmpty()) {
            try (PreparedStatement query = query(connection, "SELECT b.id,b.phase FROM qq_faults f JOIN qq_batches b"
                + " ON b.id=f.batch WHERE f.incident_id=? OR f.projected_incident=? ORDER BY b.id DESC LIMIT 1",
                incidentId, incidentId);
                ResultSet row = query.executeQuery()) {
                if (row.next()) {
                    String phase = row.getString(2);
                    String status = "COLLECTING";
                    String code = null;
                    switch (phase) {
                        case "DONE": status = "NO_TARGETS"; code = "no_target_available"; break;
                        case "CANCELLED": status = phase; code = "qq_disabled"; break;
                        case "EXPIRED": status = phase; code = "queue_expired"; break;
                        default: break;
                    }
                    result.add(new Delivery(-row.getLong(1), "QQ", "FAULT", status, code, null, null));
                }
            }
        }
        return result;
    }

    static long pendingCount(Connection connection, String app) throws SQLException {
        return number(connection, "SELECT COUNT(*) FROM qq_delivery WHERE app=? AND state IN ('PENDING','SENDING')",
            app);
    }

    private static void setState(Connection connection, long id, String state, String code, String messageId,
        String traceId) throws SQLException {
        execute(connection, "UPDATE qq_delivery SET state=?,platform_code=?,message_id=?,trace_id=? WHERE id=?",
            state, code, messageId, traceId, id);
    }

    private static String content(String server, List<Incident> incidents, boolean recovery, boolean notice,
        boolean markdown) {
        boolean resolved = incidents.stream().allMatch(i -> i.recovered != null);
        boolean energyOnly = incidents.stream().allMatch(i ->
            i.kind == FaultObservation.Kind.ELECTRIC_POWER_LOSS || i.kind == FaultObservation.Kind.STEAM_SUPPLY_LOSS);
        String title;
        if (notice) title = "🔔 机器通知";
        else if (recovery) title = energyOnly ? "🟢 供能已恢复" : "🟢 故障已恢复";
        else title = resolved ? "🟡 短时故障已恢复" : "🔴 机器故障";

        int count = incidents.size();
        StringBuilder text = new StringBuilder(markdown ? "## " : "").append(title);
        if (count > 1) text.append("（").append(count).append(" 条）");
        else if (!notice && !recovery && !resolved) text.append(" · ").append(faultKindLabel(incidents.get(0).kind));
        text.append('\n').append(field(cleanText(server, 40), 40, markdown)).append(" · 北京时间");
        int shown = Math.min(MAX_MESSAGE_ITEMS, count);
        String footer = count > shown ? "\n\n另有 " + (count - shown) + " 条，请查看监控网页" : "";
        int budget = (MESSAGE_BUDGET - text.length() - footer.length()) / shown;
        for (int index = 0; index < shown; index++) {
            Incident incident = incidents.get(index);
            String location = locationAndTime(incident, recovery, notice, count == 1);
            String kind = count > 1 || notice || recovery || resolved ? " · " + faultKindLabel(incident.kind) : "";
            String bold = markdown ? "**" : "";
            String prefix = "\n\n" + bold + (count > 1 ? (index + 1) + ". " : "");
            int available = budget - prefix.length() - kind.length() - bold.length() - location.length();
            boolean detail = !recovery && incident.detail != null && !incident.detail.isEmpty();
            String label = incident.ruleId != 0 ? "\n规则：" : "\n详情：";
            if (detail) available -= label.length();
            int nameLimit = detail ? Math.max(available / 2, available - incident.detail.length()) : available;
            String name = field(incident.name, nameLimit, markdown);
            text.append(prefix).append(name).append(kind).append(bold);
            if (detail) text.append(label).append(field(incident.detail, available - name.length(), markdown));
            text.append(location);
        }
        return text.append(footer).toString();
    }

    private static String locationAndTime(Incident incident, boolean recovery, boolean notice, boolean single) {
        StringBuilder text = new StringBuilder("\n📍 ");
        if (incident.dimension == 0) text.append("主世界 · ");
        else if (incident.dimension == -1) text.append("下界 · ");
        else if (incident.dimension == 1) text.append("末地 · ");
        text.append("维度 ").append(incident.dimension).append("｜").append(incident.x).append(", ")
            .append(incident.y).append(", ").append(incident.z);
        if (!recovery) {
            text.append(notice ? "\n🕒 触发 " : "\n🕒 发生 ").append(WHEN.format(Instant.ofEpochMilli(incident.started)));
        }
        if (incident.recovered != null) {
            text.append("\n🟢 已恢复 ").append(WHEN.format(Instant.ofEpochMilli(incident.recovered)))
                .append(" · 持续 ").append(duration(incident.recovered - incident.started));
        }
        if (incident.removed) {
            text.append("\n机器已移除");
        } else if (incident.kind != FaultObservation.Kind.MACHINE_REMOVED || incident.recovered != null) {
            if (incident.kind == FaultObservation.Kind.CHUNK_UNLOADED && incident.recovered == null) {
                text.append("\n区块加载后可传送");
            } else if (single) {
                text.append("\n复制到游戏聊天栏传送");
            }
            text.append("\n/gtmon tp ").append(incident.machineId);
        }
        return text.toString();
    }

    private static String field(String value, int limit, boolean markdown) {
        String text = value.replace('\u2028', ' ').replace('\u2029', ' ').trim();
        // 独立指令行只允许由机器 UUID 生成，动态文本不能伪装成游戏命令。
        if (text.startsWith("/")) text = "／" + text.substring(1);
        if (markdown) {
            // 用全角标点隔离外部文本，避免构造链接、强调、提及或额外段落。
            String syntax = "\\`*_~[]()<>#!|";
            StringBuilder safe = new StringBuilder(text.length());
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                safe.append(syntax.indexOf(c) >= 0 ? (char) (c + 0xfee0) : c);
            }
            text = safe.toString();
        }
        if (text.length() <= limit) return text;
        if (limit <= 1) return "…";
        int end = limit - 1;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end) + "…";
    }

    private static String duration(long millis) {
        if (millis < 1000) return "不足 1 秒";
        long seconds = millis / 1000;
        StringBuilder text = new StringBuilder();
        if (seconds >= 3600) text.append(seconds / 3600).append(" 小时 ");
        if (seconds >= 60) text.append(seconds / 60 % 60).append(" 分 ");
        return text.append(seconds % 60).append(" 秒").toString();
    }

    /** 返回故障类别的中文显示名称，供 QQ 通知与游戏内通知共用。 */
    public static String faultKindLabel(FaultObservation.Kind kind) {
        switch (kind) {
            case ELECTRIC_POWER_LOSS:
                return "电力不足";
            case STEAM_SUPPLY_LOSS:
                return "蒸汽不足";
            case STRUCTURE_INCOMPLETE:
                return "结构不完整";
            case MAINTENANCE_FAILURE:
                return "维护故障";
            case OUTPUT_FAILURE:
                return "输出故障";
            case OVERHEAT:
                return "过热";
            case COMPUTATION_LOSS:
                return "算力不足";
            case CONSUMABLE_MISSING:
                return "耗材缺失";
            case STOPPED_RUNNING:
                return "停止运行";
            case CHUNK_UNLOADED:
                return "区块卸载";
            case PROLONGED_IDLE:
                return "长时间待机";
            case LOW_ENERGY_DRAW:
                return "耗能过低";
            case MACHINE_REMOVED:
                return "机器已移除";
            default:
                return "故障";
        }
    }

    private static String cleanText(String text, int limit) {
        String cleaned = text.replaceAll("[\\p{Cc}\\p{Cf}]", " ").trim();
        int points = cleaned.codePointCount(0, cleaned.length());
        return points <= limit ? cleaned : cleaned.substring(0, cleaned.offsetByCodePoints(0, limit)) + "…";
    }

    private static String digest(String code) {
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                .digest(code.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException ex) {
            throw new AssertionError(ex);
        }
    }

    private static String mask(String text) {
        return text.length() < 8 ? "****" : "…" + text.substring(text.length() - 4);
    }

    private static int execute(Connection connection, String sql, Object... values) throws SQLException {
        try (PreparedStatement query = query(connection, sql, values)) {
            return query.executeUpdate();
        }
    }

    private static long number(Connection connection, String sql, Object... values) throws SQLException {
        try (PreparedStatement query = query(connection, sql, values); ResultSet row = query.executeQuery()) {
            return row.next() ? row.getLong(1) : 0;
        }
    }

    private static String string(Connection connection, String sql, Object... values) throws SQLException {
        try (PreparedStatement query = query(connection, sql, values); ResultSet row = query.executeQuery()) {
            return row.next() ? row.getString(1) : null;
        }
    }

    private static PreparedStatement query(Connection connection, String sql, Object... values) throws SQLException {
        PreparedStatement query = connection.prepareStatement(sql);
        try {
            for (int i = 0; i < values.length; i++) {
                Object value = values[i];
                if (value instanceof Enum<?> || value instanceof UUID) value = value.toString();
                query.setObject(i + 1, value);
            }
            return query;
        } catch (SQLException | RuntimeException ex) {
            try {
                query.close();
            } catch (SQLException cleanup) {
                ex.addSuppressed(cleanup);
            }
            throw ex;
        }
    }

    static final class Work {

        final long id;
        final Target target;
        final String targetId;
        final String operation;
        final int attempts;
        final long expires;
        final String personalPlayer;
        final boolean notice;
        final boolean explicitRuleRoute;
        final boolean plainFallback;
        String content;

        boolean markdown() {
            return target.kind == Target.Kind.GROUP && !plainFallback;
        }

        Work(long id, Target target, String targetId, String operation, int attempts, long expires, String personalPlayer,
            boolean notice, boolean explicitRuleRoute, boolean plainFallback) {
            this.id = id;
            this.target = target;
            this.targetId = targetId;
            this.operation = operation;
            this.attempts = attempts;
            this.expires = expires;
            this.personalPlayer = personalPlayer;
            this.notice = notice;
            this.explicitRuleRoute = explicitRuleRoute;
            this.plainFallback = plainFallback;
        }
    }

    private static final class Incident {

        final long id;
        final UUID machineId;
        final String name;
        final int dimension;
        final int x;
        final int y;
        final int z;
        final FaultObservation.Kind kind;
        final String detail;
        final long started;
        final Long recovered;
        final long ruleId;
        final boolean removed;

        Incident(long id, UUID machineId, String name, int dimension, int x, int y, int z, FaultObservation.Kind kind,
            String detail, long started, Long recovered, long ruleId, boolean removed) {
            this.id = id;
            this.machineId = machineId;
            this.name = name;
            this.dimension = dimension;
            this.x = x;
            this.y = y;
            this.z = z;
            this.kind = kind;
            this.detail = detail;
            this.started = started;
            this.recovered = recovered;
            this.ruleId = ruleId;
            this.removed = removed;
        }
    }

    private static final class PendingRecovery {

        final long sourceDelivery;
        final long batch;
        final String targetKind;
        final String targetId;
        final String openId;
        final String label;
        final long incidentId;
        final long recovered;
        final String route;
        final String personalPlayer;

        PendingRecovery(long sourceDelivery, long batch, String targetKind, String targetId, String openId,
            String label, long incidentId, long recovered, String route, String personalPlayer) {
            this.sourceDelivery = sourceDelivery;
            this.batch = batch;
            this.targetKind = targetKind;
            this.targetId = targetId;
            this.openId = openId;
            this.label = label;
            this.incidentId = incidentId;
            this.recovered = recovered;
            this.route = route;
            this.personalPlayer = personalPlayer;
        }
    }
}
