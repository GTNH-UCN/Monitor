package dev.ruikoto.gtnhmonitor.storage;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

final class StorageSchema {

    static final int VERSION = 7;

    private StorageSchema() {}

    static void migrate(Connection connection) throws SQLException {
        try (Statement sql = connection.createStatement()) {
            int version;
            try (ResultSet row = sql.executeQuery("PRAGMA user_version")) {
                if (!row.next()) throw new SQLException("无法读取监控数据库版本");
                version = row.getInt(1);
            }
            if (version == VERSION) return;
            if (version < 0 || version > VERSION) {
                throw new SQLException("不支持的监控数据库版本 " + version + "，当前版本为 " + VERSION);
            }
            if (version == 0) {
                try (ResultSet row = sql.executeQuery(
                    "SELECT 1 FROM sqlite_schema WHERE name NOT LIKE 'sqlite_%' LIMIT 1")) {
                    if (row.next()) throw new SQLException("该数据库含有未知结构，拒绝对其初始化");
                }
            }
            MonitorDatabase.transaction(connection, () -> {
                if (version == 0) versionOne(sql);
                if (version < 2) versionTwo(sql);
                if (version < 3) versionThree(sql);
                if (version < 4) versionFour(sql);
                if (version < 5) versionFive(sql);
                if (version < 6) versionSix(sql);
                if (version < 7) versionSeven(sql);
                sql.execute("PRAGMA user_version=" + VERSION);
            });
        }
    }

    private static void versionSeven(Statement sql) throws SQLException {
        sql.execute("ALTER TABLE alert_rules ADD COLUMN trigger_at INTEGER NOT NULL DEFAULT 0");
        sql.execute("UPDATE alert_rules SET trigger_at=updated_at");
    }

    private static void versionSix(Statement sql) throws SQLException {
        sql.execute("ALTER TABLE alert_rules ADD COLUMN notify_game INTEGER NOT NULL DEFAULT 1");
        sql.execute("UPDATE alert_rules SET notify_game=notify_qq");
        sql.execute("ALTER TABLE alert_rules ADD COLUMN recipient_scope TEXT NOT NULL DEFAULT 'ALL'"
            + " CHECK(recipient_scope IN ('SELF','ALL'))");
        sql.execute("ALTER TABLE alert_rules ADD COLUMN qq_mode TEXT NOT NULL DEFAULT 'INHERIT'"
            + " CHECK(qq_mode IN ('INHERIT','PREFER_PRIVATE','PRIVATE_ONLY','GROUP_ONLY'))");
        sql.execute("ALTER TABLE alert_rules ADD COLUMN category TEXT NOT NULL DEFAULT 'FAULT'"
            + " CHECK(category IN ('NOTICE','FAULT'))");
        sql.execute("ALTER TABLE alert_rules ADD COLUMN one_shot INTEGER NOT NULL DEFAULT 0");
        sql.execute("ALTER TABLE alert_rules ADD COLUMN quick INTEGER NOT NULL DEFAULT 0");
        sql.execute("ALTER TABLE alert_rules ADD COLUMN armed_at_creation INTEGER NOT NULL DEFAULT 0");
    }

    private static void versionFive(Statement sql) throws SQLException {
        sql.execute("CREATE TABLE alert_rule_targets ("
            + "rule_id INTEGER NOT NULL REFERENCES alert_rules(id) ON DELETE CASCADE,"
            + " target_key TEXT NOT NULL, target_label TEXT, PRIMARY KEY(rule_id, target_key))");
        sql.execute("CREATE INDEX alert_rule_targets_key ON alert_rule_targets(target_key)");
        sql.execute("INSERT OR IGNORE INTO alert_rule_targets(rule_id, target_key, target_label)"
            + " SELECT id, target_key, target_label FROM alert_rules");
    }

    private static void versionFour(Statement sql) throws SQLException {
        sql.execute("ALTER TABLE machines ADD COLUMN removed_at INTEGER");
        sql.execute("UPDATE machines SET removed_at=observed_at WHERE availability='REMOVED' AND removed_at IS NULL");
        sql.execute("CREATE INDEX machines_removed ON machines(availability,removed_at) WHERE availability='REMOVED'");
        sql.execute("CREATE TABLE global_hidden_models (model_key TEXT PRIMARY KEY, display_name TEXT,"
            + " created_by TEXT NOT NULL, created_at INTEGER NOT NULL)");
        sql.execute("CREATE TABLE user_hidden_machines (id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " account_id TEXT NOT NULL REFERENCES web_accounts(id) ON DELETE CASCADE,"
            + " scope TEXT NOT NULL CHECK(scope IN ('MACHINE','MODEL')), target_key TEXT NOT NULL,"
            + " label TEXT, created_at INTEGER NOT NULL, UNIQUE(account_id, scope, target_key))");
        sql.execute("CREATE TABLE alert_rules (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL,"
            + " scope TEXT NOT NULL CHECK(scope IN ('MACHINE','MODEL')), target_key TEXT NOT NULL,"
            + " target_label TEXT, rule_type TEXT NOT NULL, grace_seconds INTEGER NOT NULL DEFAULT 15,"
            + " threshold INTEGER, enabled INTEGER NOT NULL DEFAULT 1, notify_qq INTEGER NOT NULL DEFAULT 1,"
            + " created_by TEXT NOT NULL, updated_by TEXT NOT NULL, updated_at INTEGER NOT NULL)");
        sql.execute("CREATE INDEX alert_rules_scope ON alert_rules(enabled, scope, target_key)");
    }

    private static void versionThree(Statement sql) throws SQLException {
        sql.execute("CREATE TABLE web_accounts (id TEXT PRIMARY KEY, username TEXT NOT NULL COLLATE NOCASE UNIQUE,"
            + " password TEXT NOT NULL, player_id TEXT UNIQUE, player_name TEXT)");
        sql.execute("CREATE TABLE web_sessions (id TEXT PRIMARY KEY, digest TEXT NOT NULL UNIQUE,"
            + " account_id TEXT NOT NULL REFERENCES web_accounts(id), created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL)");
        sql.execute("CREATE INDEX web_sessions_account ON web_sessions(account_id)");
        sql.execute("CREATE TABLE web_admins (player_id TEXT PRIMARY KEY)");
        sql.execute("CREATE TABLE web_auth_migration (id INTEGER PRIMARY KEY CHECK(id=1))");
        sql.execute("ALTER TABLE audit_events ADD COLUMN actor_name TEXT");
        sql.execute("ALTER TABLE audit_events ADD COLUMN scope TEXT NOT NULL DEFAULT 'admin'");
        sql.execute("ALTER TABLE audit_events ADD COLUMN result TEXT NOT NULL DEFAULT 'done'");
        sql.execute("CREATE INDEX audit_scope_time ON audit_events(scope,occurred_at DESC,id DESC)");
    }

    private static void versionOne(Statement sql) throws SQLException {
        sql.execute("CREATE TABLE server_runs (id INTEGER PRIMARY KEY, started_at INTEGER NOT NULL,"
            + " stopped_at INTEGER)");
        sql.execute("CREATE TABLE fault_observation_order (machine_id TEXT PRIMARY KEY,"
            + " run_id INTEGER NOT NULL REFERENCES server_runs(id), sequence INTEGER NOT NULL)");
        sql.execute("CREATE TABLE fault_incidents (id INTEGER PRIMARY KEY, machine_id TEXT NOT NULL,"
            + " kind TEXT NOT NULL, gt_reason TEXT NOT NULL, started_at INTEGER NOT NULL,"
            + " started_run_id INTEGER NOT NULL REFERENCES server_runs(id), started_tick INTEGER NOT NULL,"
            + " ended_at INTEGER, end_change TEXT)");
        sql.execute("CREATE UNIQUE INDEX one_active_fault ON fault_incidents(machine_id, kind)"
            + " WHERE ended_at IS NULL");
        sql.execute("CREATE INDEX fault_history ON fault_incidents(machine_id, started_at DESC, id DESC)");
    }

    private static void versionTwo(Statement sql) throws SQLException {
        sql.execute("CREATE TABLE monitor_identity (id INTEGER PRIMARY KEY CHECK(id=1), server_id TEXT NOT NULL)");
        sql.execute("CREATE TABLE machines (machine_id TEXT PRIMARY KEY, world_id TEXT NOT NULL,"
            + " dimension INTEGER NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,"
            + " meta_id INTEGER NOT NULL, name TEXT NOT NULL, machine_class TEXT NOT NULL,"
            + " first_seen INTEGER NOT NULL, observed_at INTEGER NOT NULL, run_id INTEGER NOT NULL"
            + " REFERENCES server_runs(id), sequence INTEGER NOT NULL, availability TEXT NOT NULL,"
            + " activity TEXT NOT NULL, enabled INTEGER, formed INTEGER, energy_kind TEXT NOT NULL,"
            + " energy_per_tick INTEGER, recipe_id TEXT, tracking INTEGER NOT NULL, snapshot_json TEXT NOT NULL,"
            + " group_id INTEGER, group_name TEXT)");
        sql.execute("CREATE TABLE public_groups (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL"
            + " COLLATE NOCASE UNIQUE, created_at INTEGER NOT NULL)");
        sql.execute("CREATE TABLE machine_labels (machine_id TEXT PRIMARY KEY REFERENCES machines(machine_id),"
            + " alias TEXT, group_id INTEGER REFERENCES public_groups(id) ON DELETE SET NULL, notes TEXT,"
            + " updated_by TEXT NOT NULL, updated_at INTEGER NOT NULL)");
        sql.execute("CREATE TABLE favorites (player_id TEXT NOT NULL, machine_id TEXT NOT NULL"
            + " REFERENCES machines(machine_id), PRIMARY KEY(player_id,machine_id))");
        sql.execute("CREATE TABLE recipe_snapshots (id TEXT PRIMARY KEY, recipe_json TEXT NOT NULL)");
        sql.execute("CREATE TABLE machine_state_events (id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " machine_id TEXT NOT NULL REFERENCES machines(machine_id), observed_at INTEGER NOT NULL,"
            + " run_id INTEGER NOT NULL REFERENCES server_runs(id), sequence INTEGER NOT NULL, game_tick INTEGER NOT NULL,"
            + " availability TEXT NOT NULL, activity TEXT NOT NULL, enabled INTEGER, formed INTEGER,"
            + " energy_kind TEXT NOT NULL, recipe_id TEXT REFERENCES recipe_snapshots(id), group_id INTEGER,"
            + " group_name TEXT)");
        sql.execute("CREATE INDEX machine_state_time ON machine_state_events(machine_id,observed_at DESC,id DESC)");
        sql.execute("CREATE INDEX state_expiration ON machine_state_events(observed_at)");
        sql.execute("CREATE INDEX state_recipe ON machine_state_events(recipe_id) WHERE recipe_id IS NOT NULL");
        sql.execute("CREATE INDEX machine_current_recipe ON machines(recipe_id) WHERE recipe_id IS NOT NULL");
        sql.execute("CREATE TABLE metric_buckets (machine_id TEXT NOT NULL REFERENCES machines(machine_id),"
            + " started_at INTEGER NOT NULL, bucket_ms INTEGER NOT NULL, observed_ms INTEGER NOT NULL,"
            + " running_ms INTEGER NOT NULL, unknown_ms INTEGER NOT NULL, unloaded_ms INTEGER NOT NULL,"
            + " energy_observed_ms INTEGER NOT NULL, energy_weighted REAL NOT NULL,"
            + " PRIMARY KEY(machine_id,bucket_ms,started_at))");
        sql.execute("CREATE INDEX metric_expiration ON metric_buckets(bucket_ms,started_at)");
        sql.execute("CREATE INDEX metric_time ON metric_buckets(machine_id,started_at)");
        sql.execute("CREATE INDEX metric_time_expiration ON metric_buckets(started_at)");
        sql.execute("CREATE TABLE daily_rollups (machine_id TEXT NOT NULL, started_at INTEGER NOT NULL,"
            + " observed_ms INTEGER NOT NULL DEFAULT 0, running_ms INTEGER NOT NULL DEFAULT 0,"
            + " unknown_ms INTEGER NOT NULL DEFAULT 0, unloaded_ms INTEGER NOT NULL DEFAULT 0,"
            + " fault_count INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(machine_id,started_at))");
        sql.execute("CREATE INDEX daily_expiration ON daily_rollups(started_at)");
        sql.execute("CREATE TABLE data_gaps (id INTEGER PRIMARY KEY, machine_id TEXT, from_at INTEGER NOT NULL,"
            + " to_at INTEGER NOT NULL CHECK(to_at>=from_at), reason TEXT NOT NULL)");
        sql.execute("CREATE INDEX gap_time ON data_gaps(machine_id,to_at,from_at)");
        sql.execute("CREATE TABLE silences (id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " machine_id TEXT REFERENCES machines(machine_id), kind TEXT, until_at INTEGER NOT NULL,"
            + " actor TEXT NOT NULL, created_at INTEGER NOT NULL)");
        sql.execute("CREATE INDEX silence_match ON silences(until_at,machine_id,kind)");
        sql.execute("CREATE TABLE audit_events (id INTEGER PRIMARY KEY, actor TEXT NOT NULL,"
            + " occurred_at INTEGER NOT NULL, action TEXT NOT NULL, target TEXT NOT NULL)");
        sql.execute("CREATE INDEX audit_expiration ON audit_events(occurred_at)");
        sql.execute("ALTER TABLE fault_incidents ADD COLUMN acknowledged_by TEXT");
        sql.execute("ALTER TABLE fault_incidents ADD COLUMN acknowledged_at INTEGER");
        sql.execute("ALTER TABLE fault_incidents ADD COLUMN group_id INTEGER");
        sql.execute("ALTER TABLE fault_incidents ADD COLUMN group_name TEXT");
        sql.execute("ALTER TABLE fault_incidents ADD COLUMN baseline INTEGER NOT NULL DEFAULT 0");
        sql.execute("ALTER TABLE fault_incidents ADD COLUMN location TEXT");
        sql.execute("CREATE TABLE fault_ids (id INTEGER PRIMARY KEY CHECK(id=1), last_id INTEGER NOT NULL)");
        sql.execute("INSERT INTO fault_ids(id,last_id) SELECT 1,coalesce(max(id),0) FROM fault_incidents");
        sql.execute("CREATE INDEX faults_all_time ON fault_incidents(started_at DESC,id DESC)");
        sql.execute("CREATE INDEX faults_open_time ON fault_incidents(started_at DESC,id DESC) WHERE ended_at IS NULL");
        sql.execute("CREATE INDEX fault_expiration ON fault_incidents(ended_at) WHERE ended_at IS NOT NULL");
        sql.execute("INSERT INTO daily_rollups(machine_id,started_at,fault_count)"
            + " SELECT machine_id, started_at-started_at%86400000, count(*) FROM fault_incidents"
            + " GROUP BY machine_id,started_at-started_at%86400000");
    }
}
