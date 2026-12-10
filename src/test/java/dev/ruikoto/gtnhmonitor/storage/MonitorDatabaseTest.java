package dev.ruikoto.gtnhmonitor.storage;

import static dev.ruikoto.gtnhmonitor.model.FaultObservation.Change.RECOVERED;
import static dev.ruikoto.gtnhmonitor.model.FaultObservation.Change.REMOVED;
import static dev.ruikoto.gtnhmonitor.model.FaultObservation.Change.STARTED;
import static dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind.ELECTRIC_POWER_LOSS;
import static dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind.STRUCTURE_INCOMPLETE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.EnumSet;
import java.util.Properties;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.JDBC;

import dev.ruikoto.gtnhmonitor.model.FaultObservation;

class MonitorDatabaseTest {

    @TempDir
    Path base;

    @Test
    void preservesOpenFaultThroughRestartAndRejectsOldObservations() throws Exception {
        Path file = base.resolve("monitor.db");
        UUID machine = UUID.randomUUID();
        long originalIncident;
        try (MonitorDatabase db = MonitorDatabase.open(file, 1000)) {
            db.record(new FaultObservation(machine, 3, 50, 1100, STARTED, ELECTRIC_POWER_LOSS, "power_loss"));
            db.record(new FaultObservation(machine, 2, 49, 1000, RECOVERED, ELECTRIC_POWER_LOSS, null));
            db.record(new FaultObservation(machine, 4, 51, 1200, STARTED, ELECTRIC_POWER_LOSS, "power_loss"));
            List<MonitorDatabase.Incident> faults = db.recentFaults(machine, 10);
            assertEquals(1, faults.size());
            assertNull(faults.get(0).endedAt);
            originalIncident = faults.get(0).id;
        }
        try (MonitorDatabase db = MonitorDatabase.open(file, 2000)) {
            assertEquals(originalIncident, db.recentFaults(machine, 10).get(0).id);
            db.record(new FaultObservation(machine, 1, 1, 2100, RECOVERED, ELECTRIC_POWER_LOSS, null));
            db.record(new FaultObservation(machine, 1, 1, 2100, STARTED, ELECTRIC_POWER_LOSS, "power_loss"));
            db.record(new FaultObservation(machine, 2, 2, 2200, STARTED, ELECTRIC_POWER_LOSS, "power_loss"));
            db.record(new FaultObservation(machine, 3, 3, 2300, STARTED, STRUCTURE_INCOMPLETE, "structure_incomplete"));
            db.record(new FaultObservation(machine, 4, 4, 2400, REMOVED, null, null));
            List<MonitorDatabase.Incident> faults = db.recentFaults(machine, 10);
            assertEquals(3, faults.size());
            assertEquals(REMOVED, faults.get(0).endChange);
            assertEquals(REMOVED, faults.get(1).endChange);
            assertEquals(RECOVERED, faults.get(2).endChange);
            assertTrue(db.recentFaults(UUID.randomUUID(), 10).isEmpty());
        }
    }

    @Test
    void rejectsUnknownSchemaWithoutOpeningRun() throws Exception {
        Path file = base.resolve("future.db");
        try (Connection c = new JDBC().connect("jdbc:sqlite:" + file, new Properties());
            Statement sql = c.createStatement()) {
            sql.execute("PRAGMA user_version=99");
        }
        SQLException error = assertThrows(SQLException.class, () -> MonitorDatabase.open(file, 0));
        assertTrue(error.getMessage().contains("99"));
    }

    @Test
    void startupProgressClosesEveryPersistedKindWithItsOwnCallback() throws Exception {
        Path file = base.resolve("monitor.db");
        UUID machine = UUID.randomUUID();
        try (MonitorDatabase db = MonitorDatabase.open(file, 1000)) {
            db.record(new FaultObservation(machine, 1, 50, 1100, STARTED, ELECTRIC_POWER_LOSS, "power_loss"));
            db.record(new FaultObservation(machine, 2, 51, 1200, STARTED, STRUCTURE_INCOMPLETE, "structure_incomplete"));
        }
        try (MonitorDatabase db = MonitorDatabase.open(file, 2000)) {
            EnumSet<FaultObservation.Kind> closed = EnumSet.noneOf(FaultObservation.Kind.class);
            db.record(new FaultObservation(machine, 1, 1, 2100, RECOVERED, null, null), (c, id, event) -> {
                assertTrue(id > 0);
                closed.add(event.kind);
            });
            assertEquals(EnumSet.of(ELECTRIC_POWER_LOSS, STRUCTURE_INCOMPLETE), closed);
            assertTrue(db.recentFaults(machine, 10).stream().allMatch(row -> row.endChange == RECOVERED));
        }
    }

    @Test
    void maintenanceToolDetailUpdatesInPlaceWithoutDuplicatingOpenIncident() throws Exception {
        Path file = base.resolve("maint.db");
        UUID machine = UUID.randomUUID();
        try (MonitorDatabase db = MonitorDatabase.open(file, 1000)) {
            int[] callbackCalls = {0};
            db.record(new FaultObservation(machine, 1, 10, 1100, STARTED,
                FaultObservation.Kind.MAINTENANCE_FAILURE, "缺 1 项：扳手"), (c, id, e) -> callbackCalls[0]++);
            db.record(new FaultObservation(machine, 2, 20, 1200, STARTED,
                FaultObservation.Kind.MAINTENANCE_FAILURE, "缺 2 项：扳手、焊锡", true), (c, id, e) -> callbackCalls[0]++);
            assertEquals(1, callbackCalls[0]);
            java.util.List<MonitorDatabase.Incident> list = db.recentFaults(machine, 10);
            assertEquals(1, list.size());
            assertEquals("缺 2 项：扳手、焊锡", list.get(0).gtReason);
            db.record(new FaultObservation(machine, 3, 30, 1300, RECOVERED,
                FaultObservation.Kind.MAINTENANCE_FAILURE, null));
            assertEquals(RECOVERED, db.recentFaults(machine, 10).get(0).endChange);
        }
    }

    @Test
    void sqliteAutoRollbackOnFullKeepsTheNextTransactionAtomic() throws Exception {
        try (Connection c = new JDBC().connect("jdbc:sqlite::memory:", new Properties());
            Statement sql = c.createStatement()) {
            sql.execute("CREATE TABLE writes(value BLOB)");
            sql.execute("PRAGMA max_page_count=2");
            SQLException full = assertThrows(SQLException.class, () -> MonitorDatabase.transaction(c, () -> {
                sql.executeUpdate("INSERT INTO writes VALUES (1)");
                sql.executeUpdate("INSERT INTO writes VALUES (zeroblob(32768))");
            }));
            assertTrue(full.getMessage().contains("SQLITE_FULL"));
            assertTrue(c.getAutoCommit());
            assertThrows(SQLException.class, () -> MonitorDatabase.transaction(c, () -> {
                sql.executeUpdate("INSERT INTO writes VALUES (2)");
                throw new SQLException("模拟 outbox 失败");
            }));
            MonitorDatabase.transaction(c, () -> sql.executeUpdate("INSERT INTO writes VALUES (3)"));
            try (ResultSet rows = sql.executeQuery("SELECT sum(value),count(*) FROM writes")) {
                assertTrue(rows.next());
                assertEquals(3, rows.getInt(1));
                assertEquals(1, rows.getInt(2));
            }
        }
    }
}
