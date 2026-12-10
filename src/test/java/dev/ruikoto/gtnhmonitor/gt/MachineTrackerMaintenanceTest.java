package dev.ruikoto.gtnhmonitor.gt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class MachineTrackerMaintenanceTest {

    @Test
    void formatsMissingMaintenanceToolsInClearChineseOrder() {
        assertEquals("缺 1 项：扳手",
            MaintenanceDetail.format(false, true, true, true, true, true));
        assertEquals("缺 2 项：扳手、焊锡",
            MaintenanceDetail.format(false, true, true, true, false, true));
        assertEquals("缺 6 项：扳手、螺丝刀、软锤、锤子、焊锡、撬棍",
            MaintenanceDetail.format(false, false, false, false, false, false));
        assertEquals("需维护（状态异常）",
            MaintenanceDetail.format(true, true, true, true, true, true));
        assertTrue(MaintenanceDetail.isToolDetail("缺 1 项：扳手"));
        assertTrue(MaintenanceDetail.isToolDetail("需维护（状态异常）"));
        assertFalse(MaintenanceDetail.isToolDetail("no_repair"));
        assertFalse(MaintenanceDetail.isToolDetail(null));
    }
}
