package dev.ruikoto.gtnhmonitor.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Locale;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Activity;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Availability;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.EnergyKind;

class MachineTypeTest {

    private static MachineType basic(int id, String key) {
        return new MachineType(id, "gt.blockmachines." + key + ".name", "basic");
    }

    private static MachineType multi(String key) {
        return new MachineType(1200, "gt.blockmachines." + key + ".name", "multiblock");
    }

    @Test
    void mergesAllFourteenCircuitAssemblerTiersOnly() {
        int[] ids = {1180, 1181, 1182, 1183, 1184, 1185, 1186, 1187, 12090, 12091, 12092, 12093, 12094, 12096};
        for (int i = 0; i < ids.length; i++) {
            String key = String.format(Locale.ROOT, "basicmachine.circuitassembler.tier.%02d", i + 1);
            MachineType type = basic(ids[i], key);
            assertEquals("basicmachine.circuitassembler", type.key);
            assertEquals("电路组装机", type.name);
            assertEquals("gt.blockmachines." + key + ".name", type.localNameKey);
            assertNotEquals(type.key, basic(211, "basicmachine.assembler.tier.01").key);
            assertNotEquals(type.key, multi("circuitassemblyline").key);
        }
    }

    @Test
    void handlesKnownNonstandardFamiliesWithoutBlindlyRemovingDigits() {
        assertEquals(basic(1, "bronzemachine.hammer").key, basic(2, "hpmachine.hammer").key);
        assertEquals(basic(441, "basicmachine.rockbreaker.tier.01").key, basic(12080, "rockbreaker.tier.06").key);
        assertEquals(basic(1, "pollutioncleaner.02.tier.single").key, basic(2, "pollutioncleaner.10.tier.single").key);
        assertEquals(basic(1, "basicmachine.seismicprospector.04").key, basic(2, "basicmachine.seismicprospector.07").key);
        assertEquals(basic(1, "bw.biolabhv").key, basic(2, "bw.biolabumv").key);
        assertEquals("fusioncomputer", multi("fusioncomputer.tier.10").key);
        assertNotEquals(multi("fusioncomputer.tier.06").key, multi("largefusioncomputer1").key);
        assertEquals("meta:9", basic(9, "unknown.02.tier.01").key);
        assertEquals("meta:10", new MachineType(10, null, null).key);
        assertNull(basic(9, "unknown.02.tier.01").name);
    }

    @Test
    void normalizesConsumedEnergyAndNeverMixesGenerationOrStaleReadings() {
        MachineType basic = basic(1180, "basicmachine.circuitassembler.tier.01");
        MachineType multi = multi("multimachine.assemblyline");
        assertEquals("30", basic.consumption(running(EnergyKind.EU, 30L)));
        assertEquals("0", basic.consumption(running(EnergyKind.EU, -30L)));
        assertEquals("128", multi.consumption(running(EnergyKind.EU, -128L)));
        assertEquals("0", multi.consumption(running(EnergyKind.EU, 128L)));
        assertEquals("9223372036854775808", multi.consumption(running(EnergyKind.EU, Long.MIN_VALUE)));
        assertEquals("160", multi.consumption(running(EnergyKind.STEAM, 160L)));
        assertNull(multi.consumption(running(EnergyKind.EU, null)));
        assertNull(multi.consumption(running(EnergyKind.EU, -128L).withAvailability(Availability.UNLOADED, 2, 2, 2)));
    }

    private static MachineSnapshot running(EnergyKind kind, Long value) {
        return new MachineSnapshot(UUID.randomUUID(), UUID.randomUUID(), 0, 0, 0, 0, 1, "机器", "示例",
            Availability.LOADED, Activity.RUNNING, true, true, kind, 1, 1, 1, 1, 2, value, null);
    }
}
