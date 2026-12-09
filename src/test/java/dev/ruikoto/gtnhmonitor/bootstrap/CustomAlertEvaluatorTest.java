package dev.ruikoto.gtnhmonitor.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.ruikoto.gtnhmonitor.model.FaultObservation;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Change;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Activity;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Availability;
import dev.ruikoto.gtnhmonitor.storage.MonitorDatabase;
import dev.ruikoto.gtnhmonitor.storage.MonitorHistory;

class CustomAlertEvaluatorTest {

    @TempDir
    Path base;

    @Test
    void stoppedRunningRuleDebouncesShortGapsFiresAfterGraceAndRecovers() throws Exception {
        UUID world = UUID.randomUUID();
        UUID pump = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        MonitorHistory.AlertRule rule;
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("alerts.db"), 1_000)) {
            rule = db.execute(c -> MonitorHistory.createAlertRule(c, "油泵停机", "MACHINE", pump.toString(), "油泵",
                "STOPPED_RUNNING", 15, null, true, true, actor, 1_000));
        }

        CustomAlertEvaluator evaluator = new CustomAlertEvaluator();
        List<FaultObservation> events = new ArrayList<>();
        Map<UUID, MachineSnapshot> live = new LinkedHashMap<>();

        // 从未运行过的待机机器不触发 STOPPED_RUNNING
        live.put(pump, snap(pump, world, 1140, Availability.LOADED, Activity.IDLE, 16L, 1_000));
        evaluator.evaluate(Collections.singletonList(rule), live, 20_000, (m, r, e) -> events.add(e));
        assertTrue(events.isEmpty());

        // 正常进入运行
        live.put(pump, snap(pump, world, 1140, Availability.LOADED, Activity.RUNNING, 16L, 21_000));
        evaluator.evaluate(Collections.singletonList(rule), live, 21_000, (m, r, e) -> events.add(e));
        assertTrue(events.isEmpty());

        // 短暂配方切换停顿 5 秒，随后恢复运行 -> 不误报
        live.put(pump, snap(pump, world, 1140, Availability.LOADED, Activity.IDLE, 0L, 22_000));
        evaluator.evaluate(Collections.singletonList(rule), live, 22_000, (m, r, e) -> events.add(e));
        evaluator.evaluate(Collections.singletonList(rule), live, 27_000, (m, r, e) -> events.add(e));
        live.put(pump, snap(pump, world, 1140, Availability.LOADED, Activity.RUNNING, 16L, 28_000));
        evaluator.evaluate(Collections.singletonList(rule), live, 28_000, (m, r, e) -> events.add(e));
        assertTrue(events.isEmpty());

        // 真正停止运行满 15 秒 -> 触发 STARTED
        live.put(pump, snap(pump, world, 1140, Availability.LOADED, Activity.IDLE, 0L, 30_000));
        evaluator.evaluate(Collections.singletonList(rule), live, 30_000, (m, r, e) -> events.add(e));
        evaluator.evaluate(Collections.singletonList(rule), live, 44_999, (m, r, e) -> events.add(e));
        assertTrue(events.isEmpty());
        evaluator.evaluate(Collections.singletonList(rule), live, 45_000, (m, r, e) -> events.add(e));
        assertEquals(1, events.size());
        assertEquals(Change.STARTED, events.get(0).change);
        assertEquals(Kind.STOPPED_RUNNING, events.get(0).kind);

        // 恢复运行 -> 自动 RECOVERED
        live.put(pump, snap(pump, world, 1140, Availability.LOADED, Activity.RUNNING, 16L, 50_000));
        evaluator.evaluate(Collections.singletonList(rule), live, 50_000, (m, r, e) -> events.add(e));
        assertEquals(2, events.size());
        assertEquals(Change.RECOVERED, events.get(1).change);
    }

    @Test
    void modelScopeMatchesMultipleInstancesAndDisablingRuleClosesAlert() throws Exception {
        UUID world = UUID.randomUUID();
        UUID m1 = UUID.randomUUID();
        UUID m2 = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        MonitorHistory.AlertRule modelRule;
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("model-alerts.db"), 1_000)) {
            modelRule = db.execute(c -> MonitorHistory.createAlertRule(c, "采矿机卸载", "MODEL", "meta:1150", "采矿机",
                "CHUNK_UNLOADED", 10, null, true, true, actor, 1_000));
        }

        CustomAlertEvaluator evaluator = new CustomAlertEvaluator();
        List<FaultObservation> events = new ArrayList<>();
        Map<UUID, MachineSnapshot> live = new LinkedHashMap<>();
        live.put(m1, snap(m1, world, 1150, Availability.LOADED, Activity.RUNNING, 32L, 1_000));
        live.put(m2, snap(m2, world, 1150, Availability.LOADED, Activity.RUNNING, 32L, 1_000));
        evaluator.evaluate(Collections.singletonList(modelRule), live, 1_000, (m, r, e) -> events.add(e));

        live.put(m1, snap(m1, world, 1150, Availability.UNLOADED, Activity.RUNNING, 32L, 2_000));
        evaluator.evaluate(Collections.singletonList(modelRule), live, 2_000, (m, r, e) -> events.add(e));
        evaluator.evaluate(Collections.singletonList(modelRule), live, 12_000, (m, r, e) -> events.add(e));
        assertEquals(1, events.size());
        assertEquals(m1, events.get(0).machineId);
        assertEquals(Kind.CHUNK_UNLOADED, events.get(0).kind);

        // 移除规则时自动关闭对应告警
        evaluator.evaluate(Collections.emptyList(), live, 15_000, (m, r, e) -> events.add(e));
        assertEquals(2, events.size());
        assertEquals(Change.RECOVERED, events.get(1).change);
        assertEquals(m1, events.get(1).machineId);
    }

    private static MachineSnapshot snap(UUID id, UUID world, int metaId, Availability avail, Activity act, Long eut, long at) {
        return new MachineSnapshot(id, world, 0, 10, 64, 10, metaId, "TestMachine", "GtMachine", avail, act, true, true,
            MachineSnapshot.EnergyKind.EU, at, at, at, 0, 100, eut, null);
    }
}
