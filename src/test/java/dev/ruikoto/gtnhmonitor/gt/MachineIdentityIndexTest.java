package dev.ruikoto.gtnhmonitor.gt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Activity;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Availability;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.EnergyKind;
import dev.ruikoto.gtnhmonitor.storage.MonitorDatabase;
import dev.ruikoto.gtnhmonitor.storage.MonitorHistory;

class MachineIdentityIndexTest {

    private final UUID world = UUID.randomUUID();
    private final MachineSnapshot grinder = machine(world, 0, -951, 31041);

    private static MachineSnapshot machine(UUID world, int dimension, int x, int meta) {
        return new MachineSnapshot(UUID.randomUUID(), world, dimension, x, 64, -1037, meta, "Machine", "Test",
            Availability.UNKNOWN, Activity.IDLE, true, true, EnergyKind.STEAM, 100, 1, 1, 0, 0, null, null);
    }

    private static MachineIdentityIndex index(MachineSnapshot... snapshots) {
        return new MachineIdentityIndex(Arrays.asList(snapshots), Collections.emptySet());
    }

    @Test
    void missingNbtRestoresOnlyMatchingLocationAndExactModel() {
        MachineSnapshot other = machine(world, -1, -951, 31041);
        MachineSnapshot upgraded = machine(world, 0, -952, 591);
        MachineIdentityIndex index = index(grinder, other, upgraded);
        assertEquals(grinder.machineId, index.claim(null, 0, -951, 64, -1037, 31041));
        assertEquals(other.machineId, index.claim(null, -1, -951, 64, -1037, 31041));
        assertNotEquals(upgraded.machineId, index.claim(upgraded.machineId, 0, -952, 64, -1037, 592));
        assertEquals(2, index.recoveredCount());
        assertEquals(0, index.pendingCount());
        assertThrows(IllegalArgumentException.class, () -> index(grinder, machine(UUID.randomUUID(), 0, -951, 31041)));
    }

    @Test
    void startupReservesEvenTheOldestOfMoreThanOneHundredThousandMachines(@TempDir Path dir) throws Exception {
        try (MonitorDatabase db = MonitorDatabase.open(dir.resolve("monitor.db"), 1)) {
            db.recordSnapshot(grinder);
            MachineIdentityIndex index = db.execute(sql -> {
                try (Statement q = sql.createStatement()) {
                    // 仅第一条完整快照供看板使用。较早机器的身份须完全来自关系字段。
                    q.execute("WITH RECURSIVE ids(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM ids WHERE i<100000)"
                        + " INSERT INTO machines(machine_id,world_id,dimension,x,y,z,meta_id,name,machine_class,"
                        + "first_seen,observed_at,run_id,sequence,availability,activity,energy_kind,tracking,snapshot_json)"
                        + " SELECT printf('00000000-0000-0000-0000-%012d',i),world_id,0,i,64,0,301,'M','GT',"
                        + "1,2,run_id,i,'UNLOADED','IDLE','EU',1,'{}' FROM ids CROSS JOIN machines WHERE x=-951");
                }
                return new MachineIdentityIndex(MonitorHistory.startupMachines(sql, world, 0, 1), Collections.emptySet());
            });
            assertEquals(100_001L, index.pendingCount());
            UUID original = UUID.fromString("00000000-0000-0000-0000-000000100000");
            assertNotEquals(original, index.claim(original, 0, -1, 64, 0, 301));
            assertEquals(original, index.claim(null, 0, 100_000, 64, 0, 301));
            assertEquals(grinder.machineId, index.claim(null, 0, -951, 64, -1037, 31041));
        }
    }

    @Test
    void copiedNbtCannotClaimOriginalEvenWhenCopyLoadsFirst() {
        MachineIdentityIndex index = index(grinder);
        UUID copy = index.claim(grinder.machineId, 0, -935, 64, -1037, 31041);
        assertNotEquals(grinder.machineId, copy);
        assertEquals(grinder.machineId, index.claim(grinder.machineId, 0, -951, 64, -1037, 31041));
        assertNotEquals(copy, index.claim(copy, 0, -934, 64, -1037, 31041));
        assertEquals(2, index.conflictCount());
        assertEquals(0, index.recoveredCount());
    }

    @Test
    void removedArchivedOrSupersededIdentitiesCannotBeReused() {
        UUID retired = UUID.randomUUID();
        MachineSnapshot removed = grinder.withAvailability(Availability.REMOVED, 101, 2, 2);
        MachineIdentityIndex index = new MachineIdentityIndex(Collections.singleton(removed), Collections.singleton(retired));
        assertEquals(0, index.pendingCount());
        assertNotEquals(grinder.machineId, index.claim(grinder.machineId, 0, -951, 64, -1037, 31041));
        assertNotEquals(retired, index.claim(retired, 0, -955, 64, -1037, 31041));

        index = index(grinder);
        UUID replacement = UUID.randomUUID();
        assertEquals(replacement, index.claim(replacement, 0, -951, 64, -1037, 31041));
        assertNotEquals(grinder.machineId, index.claim(grinder.machineId, 0, -952, 64, -1037, 31041));
        assertEquals(0, index.pendingCount());
    }

    @Test
    void unloadAndPartialScansDoNotConsumeOtherChunksOrLaterObservations() {
        MachineSnapshot adjacent = machine(world, 0, -935, 31041);
        MachineIdentityIndex index = index(grinder, adjacent);
        MachineSnapshot[] first = index.candidates(0, -60, -65);
        assertEquals(1, first.length);
        assertSame(grinder, first[0]);
        assertEquals(2, index.pendingCount());
        assertEquals(grinder.machineId, index.claim(null, 0, -951, 64, -1037, 31041));
        assertNull(index.candidates(0, -60, -65));
        MachineSnapshot unloaded = grinder.withAvailability(Availability.UNLOADED, 110, 3, 3);
        index.remember(unloaded);
        index.forget(first[0]);
        assertEquals(2, index.pendingCount());
        assertSame(unloaded, index.pendingAt(0, -951, 64, -1037));
        assertEquals(grinder.machineId, index.claim(grinder.machineId, 0, -951, 64, -1037, 31041));
        assertSame(adjacent, index.candidates(0, -59, -65)[0]);
        index.forget(adjacent);
        assertEquals(0, index.pendingCount());
        assertNotEquals(adjacent.machineId, index.claim(null, 0, -935, 64, -1037, 31041));
    }

    @Test
    void repeatedRemovalRetainsOnlyActiveAndUnloadedReservations() {
        MachineIdentityIndex index = index(grinder);
        UUID active = index.claim(null, 0, 8, 64, 3, 3);
        UUID removed = null;
        for (int i = 0; i < 50_000; i++) {
            removed = index.claim(null, 0, 0, 64, 3, 3);
            index.retire(removed);
        }
        assertEquals(2, index.reservedCount());
        assertNotEquals(removed, index.claim(removed, 0, 0, 64, 3, 3));
        assertNotEquals(active, index.claim(active, 0, 1, 64, 3, 3));
        assertNotEquals(grinder.machineId, index.claim(grinder.machineId, 0, 2, 64, 3, 3));
        assertEquals(grinder.machineId, index.claim(grinder.machineId, 0, -951, 64, -1037, 31041));
        assertEquals(5, index.reservedCount());
    }
}
