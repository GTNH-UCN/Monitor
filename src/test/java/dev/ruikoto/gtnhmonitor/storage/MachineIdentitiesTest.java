package dev.ruikoto.gtnhmonitor.storage;

import static dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Availability.LOADED;
import static dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Availability.REMOVED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.JDBC;

import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Availability;
import dev.ruikoto.gtnhmonitor.qq.QqStore;

class MachineIdentitiesTest {

    private final UUID world = UUID.randomUUID();

    private Connection database() throws SQLException {
        Connection connection = new JDBC().connect("jdbc:sqlite::memory:", new Properties());
        try (Statement sql = connection.createStatement()) {
            sql.execute("PRAGMA foreign_keys=ON");
            StorageSchema.migrate(connection);
            sql.execute("INSERT INTO server_runs(id,started_at) VALUES(11,100),(12,200),(13,300)");
        }
        return connection;
    }

    private MachineSnapshot machine(int x, int meta, long sequence, Availability state) {
        return new MachineSnapshot(UUID.randomUUID(), world, 0, x, 64, -100, meta, "机器", "GT", state,
            MachineSnapshot.Activity.IDLE, true, null, MachineSnapshot.EnergyKind.EU, sequence, sequence, sequence,
            0, 0, null, null);
    }

    private static int count(Statement sql, String text) throws SQLException {
        try (ResultSet row = sql.executeQuery(text)) {
            assertTrue(row.next());
            return row.getInt(1);
        }
    }

    @Test
    void maintenanceExpiresTombstonesWithoutRestart(@TempDir Path directory) throws Exception {
        MachineSnapshot removed = machine(5, 22, 50, REMOVED);
        try (MonitorDatabase db = MonitorDatabase.open(directory.resolve("test.db"), 1)) {
            db.recordSnapshot(removed);
            db.maintenance(2 * SnapshotHistory.DAY, 7, 30, 512L << 20);
            assertTrue(db.read(sql -> MachineIdentities.aliases(sql, world)).containsKey(removed.machineId));
            assertFalse(db.read(sql -> MachineIdentities.liveAliases(sql, world)).containsKey(removed.machineId));
            db.maintenance(31 * SnapshotHistory.DAY, 7, 30, 512L << 20);
            assertTrue(db.read(sql -> MachineIdentities.aliases(sql, world)).isEmpty());
        }
    }

    @Test
    void oldRemovalEvidenceStillBlocksInheritanceAfterAllOriginalRowsExpire(@TempDir Path dir) throws Exception {
        Path path = dir.resolve("monitor.db");
        Path evidence = dir.resolve("monitor.db.removals-v10.json");
        UUID server = UUID.randomUUID();
        try (Connection db = database(); Statement sql = db.createStatement()) {
            sql.execute("DROP TRIGGER machine_identity_removed");
            sql.execute("DROP TABLE machine_identity");
            sql.execute("PRAGMA user_version=9");
            sql.execute("INSERT INTO monitor_identity VALUES(1,'" + server + "')");
            List<MachineSnapshot> old = new ArrayList<>();
            List<MachineSnapshot> latest = new ArrayList<>();
            List<Object> rows = new ArrayList<>();
            for (int i = 0; i < 321; i++) {
                old.add(machine(i, 22, 1000 + i, LOADED));
                if (i < 297) latest.add(machine(i, i < 292 ? 22 : 23, i + 1, LOADED));
                if (i >= 287 && i < 292 || i >= 297) {
                    rows.add(Arrays.asList(UUID.randomUUID(), world, 0, i, 64, -100, 22, 12, 100 + i, 250, 200));
                }
            }
            for (int i = 321; i < 368; i++) latest.add(machine(i, 22, i + 1, LOADED));
            // 早于现存两条快照的拆除标记不能阻断之后的合法换号。
            rows.add(Arrays.asList(UUID.randomUUID(), world, 0, 0, 64, -100, 22, 11, 1, 150, 100));
            SnapshotHistory history = new SnapshotHistory(db);
            history.record(old, 11, 100, true);
            history.record(latest, 13, 100, true);
            rows.add(0, rows.size());
            rows.add(0, server);
            String json = SnapshotHistory.GSON.toJson(rows);
            Files.write(evidence, json.replace(server.toString(), UUID.randomUUID().toString()).getBytes(StandardCharsets.UTF_8));
            assertThrows(SQLException.class, () -> StorageSchema.migrate(db, path));
            assertEquals(9, count(sql, "PRAGMA user_version"));
            Files.write(evidence, json.replace(",250,200]", ",250,201]").getBytes(StandardCharsets.UTF_8));
            assertThrows(SQLException.class, () -> StorageSchema.migrate(db, path));
            assertEquals(0, count(sql, "SELECT count(*) FROM sqlite_schema WHERE name='machine_identity'"));
            Files.write(evidence, json.getBytes(StandardCharsets.UTF_8));
            StorageSchema.migrate(db, path);
            assertEquals(287, count(sql, "SELECT count(*) FROM machine_identity WHERE current_id IS NOT NULL"));
            assertEquals(34, count(sql, "SELECT count(*) FROM machine_identity WHERE current_id IS NULL"));
            assertEquals(344, MonitorHistory.lastMachines(db, world).size());
            assertEquals(0, MachineIdentities.reconcile(db, System.currentTimeMillis()));
            assertEquals(0, count(sql, "SELECT count(*) FROM pragma_foreign_key_check"));
        }
    }

    @Test
    void purgeKeepsPositionAndRunOrderUntilReconciliation() throws Exception {
        try (Connection db = database(); Statement sql = db.createStatement()) {
            MachineSnapshot stale = machine(7, 22, 40, LOADED);
            MachineSnapshot removed = machine(7, 22, 41, REMOVED);
            MachineSnapshot latest = machine(7, 22, 42, LOADED);
            new SnapshotHistory(db).record(Arrays.asList(stale, removed, latest), 11, 100, false);
            sql.execute("DELETE FROM machines WHERE availability='REMOVED'");
            assertEquals(1, MachineIdentities.reconcilePosition(db, latest, 100, 5_000));
            assertEquals(1, count(sql, "SELECT count(*) FROM machine_identity WHERE reason='DISMANTLED'"));
            assertEquals(0, count(sql, "SELECT count(*) FROM machine_identity WHERE current_id IS NOT NULL"));
        }
    }

    @Test
    void retentionArchivesRemovedCanonicalMachineWithoutBreakingLinkedHistory(@TempDir Path directory) throws Exception {
        MachineSnapshot a = machine(-3, 30, 10, LOADED);
        MachineSnapshot b = machine(-3, 30, 20, LOADED);
        long now = SnapshotHistory.DAY + 31;
        try (MonitorDatabase db = MonitorDatabase.open(directory.resolve("test.db"), 1)) {
            db.recordSnapshots(Arrays.asList(a, b), 5000);
            db.execute(sql -> MachineIdentities.reconcilePosition(sql, b, 21, 5_000));
            db.recordSnapshot(b.withAvailability(REMOVED, 30, 30, 30));
            db.maintenance(now, 7, 30, 512L << 20);
            db.execute(sql -> {
                Map<UUID, UUID> identities = MachineIdentities.aliases(sql, world);
                assertEquals(b.machineId, identities.get(a.machineId));
                assertTrue(identities.containsKey(b.machineId));
                assertNull(identities.get(b.machineId));
                assertTrue(MonitorHistory.lastMachines(sql, world, 0).isEmpty());
                try (Statement query = sql.createStatement()) {
                    assertEquals(3, count(query, "SELECT count(*) FROM machine_state_events"));
                    assertEquals(0, count(query, "SELECT count(*) FROM pragma_foreign_key_check"));
                }
                return null;
            });
        }
    }

    @Test
    void upgradesProductionDistributionWithoutRewritingHistoryOrResurrectingDismantledMachines() throws Exception {
        try (Connection db = database(); Statement sql = db.createStatement()) {
            sql.execute("DROP TABLE machine_identity");
            sql.execute("DROP TRIGGER machine_identity_removed");
            sql.execute("DROP INDEX machines_position");
            sql.execute("PRAGMA user_version=9");
            SnapshotHistory history = new SnapshotHistory(db);
            List<MachineSnapshot> stale = new ArrayList<>();
            List<MachineSnapshot> removed = new ArrayList<>();
            List<MachineSnapshot> current = new ArrayList<>();
            for (int x = 0; x < 321; x++) {
                stale.add(machine(x, 22, 1000 + x, LOADED));
                if (x >= 287 && x < 292 || x >= 297) removed.add(machine(x, 22, 2000 + x, REMOVED));
                if (x < 297) current.add(machine(x, x < 292 ? 22 : 23, x + 1, LOADED));
            }
            for (int x = 321; x < 368; x++) current.add(machine(x, 22, x + 1, LOADED));
            for (int x = 368; x < 407; x++) removed.add(machine(x, 22, x, REMOVED));
            history.record(stale, 11, 100, true);
            history.record(removed, 12, 100, true);
            history.record(current, 13, 100, true);
            StorageSchema.migrate(db);
            assertEquals(StorageSchema.VERSION, count(sql, "PRAGMA user_version"));
            Map<UUID, UUID> aliases = MachineIdentities.aliases(db, world);
            assertEquals(321, aliases.size());
            for (int x = 0; x < 321; x++) {
                assertTrue(aliases.containsKey(stale.get(x).machineId));
                assertEquals(x < 287 ? current.get(x).machineId : null, aliases.get(stale.get(x).machineId));
            }
            assertEquals(344, MonitorHistory.lastMachines(db, world).size());
            assertEquals(733, count(sql, "SELECT count(*) FROM machine_state_events"));
            assertEquals(733, count(sql, "SELECT count(*) FROM machines"));
            assertEquals(0, MachineIdentities.reconcile(db, 5000));
            assertEquals(0, count(sql, "SELECT count(*) FROM pragma_foreign_key_check"));
        }
    }

    @Test
    void archivePrunesMachineTargetsAndRebuildsSummaryWithoutChangingOtherRules() throws Exception {
        try (Connection db = database(); Statement sql = db.createStatement()) {
            MachineSnapshot old = machine(1, 22, 1, LOADED);
            MachineSnapshot keep = machine(2, 22, 2, LOADED);
            MachineSnapshot replaced = machine(3, 22, 3, LOADED);
            MachineSnapshot newer = machine(3, 23, 4, LOADED);
            new SnapshotHistory(db).record(Arrays.asList(old, keep, replaced, newer), 11, 100, true);
            String a = old.machineId.toString();
            String b = keep.machineId.toString();
            String c = replaced.machineId.toString();
            String insert = "INSERT INTO alert_rules(id,name,scope,target_key,rule_type,created_by,updated_by,updated_at)";
            sql.execute(insert + " VALUES(1,'multi','MACHINE','" + a + "','STOPPED_RUNNING','a','a',10),"
                + "(2,'single','MACHINE','" + a + "','STOPPED_RUNNING','a','a',10),"
                + "(3,'legacy','MACHINE','" + a + "','STOPPED_RUNNING','a','a',10),"
                + "(4,'model','MODEL','" + a + "','STOPPED_RUNNING','a','a',10)");
            sql.execute("INSERT INTO alert_rule_targets VALUES(1,'" + a + "','旧'),(1,'" + b + "','保留'),"
                + "(1,'" + c + "','换型'),(2,'" + a + "','旧'),(4,'" + a + "','型号')");
            sql.execute("CREATE TRIGGER reject_archive BEFORE DELETE ON alert_rules BEGIN SELECT raise(ABORT,'test'); END");
            assertThrows(SQLException.class, () -> MachineIdentities.archive(db, old, 11, 10));
            assertEquals(0, count(sql, "SELECT count(*) FROM machine_identity"));
            assertEquals(5, count(sql, "SELECT count(*) FROM alert_rule_targets"));
            sql.execute("DROP TRIGGER reject_archive");
            assertTrue(MachineIdentities.archive(db, old, 11, 10));
            assertEquals(2, count(sql, "SELECT count(*) FROM alert_rules"));
            assertEquals(1, count(sql, "SELECT count(*) FROM alert_rules WHERE id=1 AND target_key='" + b
                + "' AND target_label='保留 等 2 项' AND trigger_at=0"));
            assertEquals(1, MachineIdentities.reconcilePosition(db, newer, 11, 5_000));
            assertEquals(1, count(sql, "SELECT count(*) FROM alert_rules WHERE id=1 AND target_label='保留'"));
            // 已经升级的数据库可能仍留有归档前的规则；启动核对必须在没有新冲突时也能修复。
            sql.execute(insert + " VALUES(5,'stale','MACHINE','" + a + "','STOPPED_RUNNING','a','a',10)");
            sql.execute("INSERT INTO alert_rule_targets VALUES(5,'" + a + "','旧')");
            assertEquals(0, MachineIdentities.reconcile(db, 12));
            assertEquals(2, count(sql, "SELECT count(*) FROM alert_rules"));
            assertEquals(2, count(sql, "SELECT count(*) FROM alert_rule_targets WHERE rule_id IN (1,4)"));
            assertEquals(4, count(sql, "SELECT count(*) FROM machine_state_events"));
            assertEquals(0, count(sql, "SELECT count(*) FROM pragma_foreign_key_check"));
        }
    }

    @Test
    void rekeysSettingsAndFlattensChainsWithRollbackOnFailure() throws Exception {
        try (Connection db = database(); Statement sql = db.createStatement()) {
            MachineSnapshot a = machine(-1, 30, 10, LOADED);
            MachineSnapshot b = machine(-1, 30, 20, LOADED);
            MachineSnapshot c = machine(-1, 30, 30, LOADED);
            String old = a.machineId.toString();
            String current = b.machineId.toString();
            SnapshotHistory history = new SnapshotHistory(db);
            history.record(Arrays.asList(a, b), 11, 100, true);
            sql.execute("INSERT INTO machine_labels VALUES('" + old + "','旧名',null,'保留','actor',10),"
                + "('" + current + "','新名',null,null,'actor',20)");
            sql.execute("INSERT INTO favorites VALUES('actor','" + old + "'),('actor','" + current + "')");
            sql.execute("INSERT INTO web_accounts(id,username,password) VALUES('u','u','test')");
            sql.execute("INSERT INTO user_hidden_machines(account_id,scope,target_key,created_at)"
                + " VALUES('u','MACHINE','" + old + "',10),('u','MACHINE','" + current + "',20)");
            sql.execute("INSERT INTO silences(machine_id,until_at,actor,created_at) VALUES('" + old + "',500,'a',10)");
            sql.execute("INSERT INTO alert_rules(id,name,scope,target_key,rule_type,created_by,updated_by,updated_at)"
                + " VALUES(1,'test','MACHINE','" + old + "','STOPPED_RUNNING','a','a',10)");
            sql.execute("INSERT INTO alert_rule_targets VALUES(1,'" + old + "','old'),(1,'" + current + "','new')");
            sql.execute("CREATE TRIGGER fail_move BEFORE UPDATE ON alert_rules BEGIN SELECT raise(ABORT,'test'); END");
            assertThrows(SQLException.class, () -> MachineIdentities.reconcilePosition(db, b, 100, 5_000));
            assertEquals(2, count(sql, "SELECT count(*) FROM favorites"));
            assertEquals(0, count(sql, "SELECT count(*) FROM machine_identity"));
            sql.execute("DROP TRIGGER fail_move");
            assertEquals(1, MachineIdentities.reconcilePosition(db, b, 100, 5_000));
            history.record(Arrays.asList(c), 12, 100, true);
            assertEquals(1, MachineIdentities.reconcilePosition(db, c, 101, 5_000));
            assertEquals(c.machineId, MachineIdentities.aliases(db, world).get(a.machineId));
            assertEquals(c.machineId, MachineIdentities.aliases(db, world).get(b.machineId));
            assertEquals(1, count(sql, "SELECT count(*) FROM machine_labels WHERE machine_id='" + c.machineId
                + "' AND alias='新名' AND notes='保留'"));
            assertEquals(1, count(sql, "SELECT count(*) FROM favorites WHERE machine_id='" + c.machineId + "'"));
            assertEquals(1, count(sql, "SELECT count(*) FROM silences WHERE machine_id='" + c.machineId + "'"));
            assertEquals(1, count(sql, "SELECT count(*) FROM user_hidden_machines WHERE target_key='" + c.machineId + "'"));
            assertEquals(1, count(sql, "SELECT count(*) FROM alert_rule_targets"));
            assertEquals(1, count(sql, "SELECT count(*) FROM alert_rules a JOIN alert_rule_targets t"
                + " ON a.target_key=t.target_key WHERE a.target_key='" + c.machineId + "' AND a.target_label='new'"));
        }
    }

    @Test
    void rekeyInOneRunUsesTheCurrentSamplingThresholdAndPriorAvailability() throws Exception {
        try (Connection db = database()) {
            SnapshotHistory history = new SnapshotHistory(db);
            for (int x = 0; x < 3; x++) {
                MachineSnapshot old = machine(x, 22, 100, x == 2 ? LOADED : Availability.UNLOADED);
                MachineSnapshot current = machine(x, 22, x == 0 ? 10100 : 10101, LOADED);
                history.record(Arrays.asList(old, current), 11, 10_000, true);
                assertEquals(1, MachineIdentities.reconcilePosition(db, current, 11000, 10_000));
                List<MonitorHistory.Gap> gaps = MonitorHistory.history(db, current.machineId, 1, 11000, 10, null, null).gaps;
                assertEquals(x == 0 ? 0 : 1, gaps.size());
                if (x != 0) assertEquals(x == 1 ? "chunk_unloaded" : "sampling_gap", gaps.get(0).reason);
            }
        }
    }

    @Test
    void restartGapsUseAdjacentLifetimesEvenAfterFlatteningIdentities() throws Exception {
        try (Connection db = database()) {
            MachineSnapshot a = machine(5, 22, 120, LOADED);
            MachineSnapshot b = machine(5, 22, 210, LOADED);
            MachineSnapshot c = machine(5, 22, 310, LOADED);
            SnapshotHistory history = new SnapshotHistory(db);
            history.record(Collections.singletonList(a), 11, 100, true);
            history.record(Arrays.asList(b, b.withAvailability(Availability.UNLOADED, 280, 280, 20)), 12, 100, true);
            history.record(Collections.singletonList(c), 13, 100, true);
            assertEquals(2, MachineIdentities.reconcile(db, 350));
            assertEquals(0, MachineIdentities.reconcile(db, 360));
            for (MachineSnapshot snapshot : Arrays.asList(a, b, c)) {
                List<MonitorHistory.Gap> gaps = MonitorHistory.history(db, snapshot.machineId, 100, 350, 10, null, null).gaps;
                assertEquals(2, gaps.size());
                assertEquals("server_restart", gaps.get(0).reason);
                assertEquals(120, gaps.get(0).from);
                assertEquals(210, gaps.get(0).to);
                assertEquals(280, gaps.get(1).from);
                assertEquals(310, gaps.get(1).to);
                assertTrue(RecipeQuery.query(db, world, snapshot.machineId, 350, 130, 200, 10, "", "", null,
                    13, Collections.emptyMap(), "runs", "", "", 30).get("hasCaptureGaps").getAsBoolean());
            }
        }
    }

    @Test
    void clockRollbackStillAllowsConfirmedUnloadInSameRunOnly() throws Exception {
        try (Connection db = database()) {
            MachineSnapshot first = machine(5, 22, 1000, LOADED);
            MachineSnapshot unloaded = first.withAvailability(Availability.UNLOADED, 900, 1001, 20);
            new SnapshotHistory(db).record(Arrays.asList(first, unloaded), 11, 100, true);
            assertFalse(MachineIdentities.archive(db, unloaded, 12, 1001));
            assertTrue(MachineIdentities.archive(db, unloaded, 11, 1001));
            MachineSnapshot rebuilt = machine(5, 22, 1002, LOADED);
            new SnapshotHistory(db).record(Collections.singletonList(rebuilt), 12, 100, true);
            assertEquals(0, MachineIdentities.reconcile(db, 1003));
            assertEquals(first.machineId, MonitorHistory.canonicalId(db, first.machineId));
        }
    }

    @Test
    void archiveRejectsStaleObservationsAndRemovalTemporarilyReservesPurgedIds() throws Exception {
        try (Connection db = database(); Statement sql = db.createStatement()) {
            MachineSnapshot old = machine(3, 3, 10, LOADED);
            MachineSnapshot last = old.withAvailability(Availability.UNLOADED, 20, 20, 20);
            MachineSnapshot removed = machine(4, 4, 30, REMOVED);
            SnapshotHistory history = new SnapshotHistory(db);
            history.record(Arrays.asList(last, removed), 11, 100, false);
            assertFalse(MachineIdentities.archive(db, old, 11, 30));
            assertTrue(MachineIdentities.archive(db, last, 11, 30));
            assertFalse(MachineIdentities.archive(db, last, 11, 31));
            sql.execute("DELETE FROM machines WHERE availability='REMOVED'");
            Map<UUID, UUID> retired = MachineIdentities.aliases(db, world);
            assertEquals(2, retired.size());
            assertNull(retired.get(removed.machineId));
            assertTrue(MachineIdentities.aliases(db, UUID.randomUUID()).isEmpty());
            MachineIdentities.reconcile(db, 31L * SnapshotHistory.DAY);
            assertFalse(MachineIdentities.aliases(db, world).containsKey(removed.machineId));
            assertTrue(MachineIdentities.aliases(db, world).containsKey(last.machineId));
        }
    }

    @Test
    void movesOnlyOpenFaultsAndKeepsOneActiveEventPerRule() throws Exception {
        try (Connection db = database(); Statement sql = db.createStatement()) {
            QqStore.initialize(db);
            MachineSnapshot first = machine(1, 3, 1, LOADED);
            MachineSnapshot last = machine(1, 3, 2, LOADED);
            new SnapshotHistory(db).record(Arrays.asList(first, last), 11, 100, true);
            String a = first.machineId.toString();
            String b = last.machineId.toString();
            sql.execute("INSERT INTO fault_incidents(id,machine_id,kind,gt_reason,started_at,started_run_id,"
                + "started_tick,ended_at) VALUES(1,'" + a + "','OVERHEAT','a',1,11,1,2),"
                + "(2,'" + a + "','OVERHEAT','a',3,11,3,NULL),(3,'" + a + "','STOPPED_RUNNING','a',4,11,4,NULL),"
                + "(4,'" + b + "','STOPPED_RUNNING','a',5,11,5,NULL)");
            sql.execute("CREATE TABLE active_rule_alerts(event_id INTEGER PRIMARY KEY,rule_id INTEGER,machine_id TEXT,"
                + "kind TEXT,incident_id INTEGER,UNIQUE(rule_id,machine_id))");
            sql.execute("INSERT INTO active_rule_alerts VALUES(5,1,'" + a + "','STOPPED_RUNNING',3),"
                + "(6,1,'" + b + "','STOPPED_RUNNING',4),(7,2,'" + a + "','STOPPED_RUNNING',3)");
            sql.execute("CREATE TABLE chat_rule_outbox(event_id INTEGER PRIMARY KEY,machine_id TEXT)");
            sql.execute("INSERT INTO chat_rule_outbox VALUES(5,'" + a + "'),(7,'" + a + "')");
            assertEquals(1, MachineIdentities.reconcile(db, 100));
            assertEquals(2, count(sql, "SELECT count(*) FROM active_rule_alerts WHERE machine_id='" + b
                + "' AND incident_id=4"));
            assertEquals(1, count(sql, "SELECT count(*) FROM chat_rule_outbox WHERE machine_id='" + b + "'"));
            assertEquals(2, count(sql, "SELECT count(*) FROM fault_incidents WHERE ended_at IS NULL AND machine_id='" + b + "'"));
            assertEquals(2, count(sql, "SELECT count(*) FROM fault_incidents WHERE ended_at IS NOT NULL AND machine_id='" + a + "'"));
        }
    }
}
