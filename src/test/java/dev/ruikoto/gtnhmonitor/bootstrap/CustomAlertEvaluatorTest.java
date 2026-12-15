package dev.ruikoto.gtnhmonitor.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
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
    void indexesOverlappingMachineAndModelRulesInOrderAndRetriesOnlyOncePerPass() throws Exception {
        UUID id = UUID.randomUUID();
        MachineSnapshot machine = snap(id, UUID.randomUUID(), 1140, Availability.LOADED, Activity.IDLE, null, 1_000);
        Map<UUID, MachineSnapshot> live = Collections.singletonMap(id, machine);
        List<MonitorHistory.AlertRule> rules = new ArrayList<>();
        UUID actor = UUID.randomUUID();
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("indexed-alerts.db"), 1_000)) {
            db.recordSnapshot(machine);
            rules.add(db.execute(c -> MonitorHistory.createAlertRule(c, "交叉目标", "MODEL",
                Arrays.asList(new MonitorHistory.AlertRuleTarget("meta:1140", null),
                    new MonitorHistory.AlertRuleTarget("class:GtMachine", null)),
                "PROLONGED_IDLE", 0, null, true, true, actor, 1_000)));
            rules.add(db.execute(c -> MonitorHistory.createAlertRule(c, "单机", "MACHINE", id.toString(), null,
                "PROLONGED_IDLE", 0, null, true, true, actor, 1_000)));
            rules.add(db.execute(c -> MonitorHistory.createAlertRule(c, "仅匹配类", "MODEL", "class:GtMachine", null,
                "PROLONGED_IDLE", 0, null, true, true, actor, 1_000)));
        }
        CustomAlertEvaluator evaluator = new CustomAlertEvaluator();
        List<String> attempts = new ArrayList<>();
        CustomAlertEvaluator.RuleTransitionHandler rejected = (m, ruleId, rule, event) -> {
            attempts.add(rule.name);
            return false;
        };
        evaluator.evaluate(rules, live, 1_000, rejected, ignored -> {});
        assertEquals(Arrays.asList("交叉目标", "单机", "仅匹配类"), attempts);
        Collections.reverse(rules);
        attempts.clear();
        evaluator.evaluate(rules, live, 2_000, rejected, ignored -> {});
        assertEquals(Arrays.asList("仅匹配类", "单机", "交叉目标"), attempts);
    }

    @Test
    void stoppedRunningRuleDebouncesShortGapsFiresAfterGraceAndRecovers() throws Exception {
        UUID world = UUID.randomUUID();
        UUID pump = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        MonitorHistory.AlertRule rule;
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("alerts.db"), 1_000)) {
            db.recordSnapshot(snap(pump, world, 1140, Availability.LOADED, Activity.IDLE, 16L, 1_000));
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
    void remembersRunningSamplePersistedBetweenAlertPasses() throws Exception {
        UUID world = UUID.randomUUID();
        UUID machine = UUID.randomUUID();
        MachineSnapshot running = snap(machine, world, 1140, Availability.LOADED, Activity.RUNNING, 16L, 2_000);
        MachineSnapshot idle = snap(machine, world, 1140, Availability.LOADED, Activity.IDLE, null, 2_250);
        MonitorHistory.AlertRule rule;
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("between-alert-passes.db"), 1_000)) {
            rule = db.execute(c -> MonitorHistory.createAlertRule(c, "短配方完成", "MODEL", "meta:1140", null,
                "STOPPED_RUNNING", 1, null, true, true, UUID.randomUUID(), 1_000));
            db.recordSnapshot(running);
            db.recordSnapshot(idle);
            MonitorHistory.History saved = db.read(c -> MonitorHistory.history(c, machine, 1_000, 3_000, 10, null, null));
            assertEquals("IDLE", saved.events.get(0).activity);
            assertEquals("RUNNING", saved.events.get(1).activity);
        }
        CustomAlertEvaluator evaluator = new CustomAlertEvaluator();
        evaluator.observe(running);
        evaluator.observe(idle);
        Map<UUID, MachineSnapshot> latest = Collections.singletonMap(machine, idle);
        List<FaultObservation> events = new ArrayList<>();
        evaluator.evaluate(Collections.singletonList(rule), latest, 3_000, (m, r, e) -> events.add(e));
        assertTrue(events.isEmpty());
        evaluator.evaluate(Collections.singletonList(rule), latest, 4_000, (m, r, e) -> events.add(e));
        assertEquals(1, events.size());
        assertEquals(Kind.STOPPED_RUNNING, events.get(0).kind);
        assertEquals(Change.STARTED, events.get(0).change);
    }

    @Test
    void chunkUnloadUsesEarlierLoadedSampleButNotLaterReload() throws Exception {
        UUID world = UUID.randomUUID();
        UUID machine = UUID.randomUUID();
        MonitorHistory.AlertRule rule;
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("between-chunk-alert-passes.db"), 1_000)) {
            rule = db.execute(c -> MonitorHistory.createAlertRule(c, "区块卸载", "MODEL", "meta:1140", null,
                "CHUNK_UNLOADED", 0, null, true, true, UUID.randomUUID(), 1_000));
        }
        CustomAlertEvaluator evaluator = new CustomAlertEvaluator();
        MachineSnapshot unloaded = snap(machine, world, 1140, Availability.UNLOADED, Activity.IDLE, null, 3_000);
        evaluator.observe(snap(machine, world, 1140, Availability.LOADED, Activity.IDLE, null, 5_000));
        List<FaultObservation> events = new ArrayList<>();
        evaluator.evaluate(Collections.singletonList(rule), Collections.singletonMap(machine, unloaded), 5_000,
            (m, r, e) -> events.add(e));
        assertTrue(events.isEmpty());

        MachineSnapshot nextUnload = snap(machine, world, 1140, Availability.UNLOADED, Activity.IDLE, null, 6_000);
        evaluator.evaluate(Collections.singletonList(rule), Collections.singletonMap(machine, nextUnload), 7_000,
            (m, r, e) -> events.add(e));
        assertEquals(1, events.size());
        assertEquals(Kind.CHUNK_UNLOADED, events.get(0).kind);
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

        // 移除规则时静默关闭对应告警（使用 REMOVED，不向 QQ 误发“已恢复”通知）
        evaluator.evaluate(Collections.emptyList(), live, 15_000, (m, r, e) -> events.add(e));
        assertEquals(2, events.size());
        assertEquals(Change.REMOVED, events.get(1).change);
        assertEquals(m1, events.get(1).machineId);
    }

    @Test
    void lowEnergyDrawUsesMagnitudeForNegativeMultiblockPowerAndRestoresOpenAlerts() throws Exception {
        UUID world = UUID.randomUUID();
        UUID ebf = UUID.randomUUID();
        UUID orphan = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        MonitorHistory.AlertRule lowPower;
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("low-energy.db"), 1_000)) {
            db.recordSnapshot(snap(ebf, world, 1000, Availability.LOADED, Activity.RUNNING, -1920L, 1_000));
            lowPower = db.execute(c -> MonitorHistory.createAlertRule(c, "高炉掉并行", "MACHINE", ebf.toString(), "电高炉",
                "LOW_ENERGY_DRAW", 10, 1000L, true, true, actor, 1_000));
        }

        CustomAlertEvaluator evaluator = new CustomAlertEvaluator();
        List<FaultObservation> events = new ArrayList<>();
        Map<UUID, MachineSnapshot> live = new LinkedHashMap<>();

        // GT5u 耗电多方块正常运行为负值 -1920 EU/t，按幅值 1920 >= 1000 不应误报
        live.put(ebf, snap(ebf, world, 1000, Availability.LOADED, Activity.RUNNING, -1920L, 1_000));
        evaluator.evaluate(Collections.singletonList(lowPower), live, 1_000, (m, r, e) -> events.add(e));
        evaluator.evaluate(Collections.singletonList(lowPower), live, 20_000, (m, r, e) -> events.add(e));
        assertTrue(events.isEmpty());

        // 掉并行至 -480 EU/t（幅值 480 < 1000）持续 10 秒 -> 触发 LOW_ENERGY_DRAW
        live.put(ebf, snap(ebf, world, 1000, Availability.LOADED, Activity.RUNNING, -480L, 21_000));
        evaluator.evaluate(Collections.singletonList(lowPower), live, 21_000, (m, r, e) -> events.add(e));
        evaluator.evaluate(Collections.singletonList(lowPower), live, 31_000, (m, r, e) -> events.add(e));
        assertEquals(1, events.size());
        assertEquals(Kind.LOW_ENERGY_DRAW, events.get(0).kind);
        assertEquals(Change.STARTED, events.get(0).change);

        // 模拟服务端重启：恢复绑定后，功率回到 -1920 EU/t 应正常发出 RECOVERED，孤儿告警静默 REMOVED
        CustomAlertEvaluator restarted = new CustomAlertEvaluator();
        List<FaultObservation> restoredEvents = new ArrayList<>();
        Map<UUID, java.util.Set<Kind>> openFaults = new LinkedHashMap<>();
        openFaults.put(ebf, Collections.singleton(Kind.LOW_ENERGY_DRAW));
        openFaults.put(orphan, Collections.singleton(Kind.STOPPED_RUNNING));
        restarted.restoreState(openFaults, Collections.singletonList(lowPower), live, 40_000,
            (m, r, e) -> restoredEvents.add(e));
        assertEquals(1, restoredEvents.size());
        assertEquals(orphan, restoredEvents.get(0).machineId);
        assertEquals(Change.REMOVED, restoredEvents.get(0).change);

        live.put(ebf, snap(ebf, world, 1000, Availability.LOADED, Activity.RUNNING, -1920L, 45_000));
        restarted.evaluate(Collections.singletonList(lowPower), live, 45_000, (m, r, e) -> restoredEvents.add(e));
        assertEquals(2, restoredEvents.size());
        assertEquals(ebf, restoredEvents.get(1).machineId);
        assertEquals(Change.RECOVERED, restoredEvents.get(1).change);
    }

    @Test
    void multiModelRuleMatchesMultipleTiersIndependentlyAndSilentlyClosesRemovedTarget() throws Exception {
        UUID world = UUID.randomUUID();
        UUID lvPump = UUID.randomUUID();
        UUID mvPump = UUID.randomUUID();
        UUID hvPump = UUID.randomUUID();
        UUID unrelated = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        MonitorHistory.AlertRule multiModelRule;
        MonitorHistory.AlertRule narrowedRule;
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("multi-model.db"), 1_000)) {
            multiModelRule = db.execute(c -> MonitorHistory.createAlertRule(c, "各阶段电动泵停机", "MODEL",
                Arrays.asList(
                    new MonitorHistory.AlertRuleTarget("meta:1140", "LV 电动泵"),
                    new MonitorHistory.AlertRuleTarget("meta:1141", "MV 电动泵"),
                    new MonitorHistory.AlertRuleTarget("meta:1142", "HV 电动泵")),
                "STOPPED_RUNNING", 10, null, true, true, actor, 1_000));
            assertEquals(3, multiModelRule.targets.size());
            assertEquals("meta:1140", multiModelRule.targetKey);
            narrowedRule = db.execute(c -> MonitorHistory.updateAlertRule(c, multiModelRule.id, "仅保留 LV/MV", "MODEL",
                Arrays.asList(
                    new MonitorHistory.AlertRuleTarget("meta:1140", "LV 电动泵"),
                    new MonitorHistory.AlertRuleTarget("meta:1141", "MV 电动泵")),
                "STOPPED_RUNNING", 10, null, true, true, actor, 2_000));
            assertEquals(2, narrowedRule.targets.size());
        }

        CustomAlertEvaluator evaluator = new CustomAlertEvaluator();
        List<FaultObservation> events = new ArrayList<>();
        Map<UUID, MachineSnapshot> live = new LinkedHashMap<>();
        live.put(lvPump, snap(lvPump, world, 1140, Availability.LOADED, Activity.RUNNING, 32L, 1_000));
        live.put(mvPump, snap(mvPump, world, 1141, Availability.LOADED, Activity.RUNNING, 128L, 1_000));
        live.put(hvPump, snap(hvPump, world, 1142, Availability.LOADED, Activity.RUNNING, 512L, 1_000));
        live.put(unrelated, snap(unrelated, world, 9999, Availability.LOADED, Activity.RUNNING, 32L, 1_000));
        evaluator.evaluate(Collections.singletonList(multiModelRule), live, 1_000, (m, r, e) -> events.add(e));

        // LV 与 HV 停机、MV 继续运行、无关型号停机
        live.put(lvPump, snap(lvPump, world, 1140, Availability.LOADED, Activity.IDLE, 0L, 2_000));
        live.put(hvPump, snap(hvPump, world, 1142, Availability.LOADED, Activity.IDLE, 0L, 2_000));
        live.put(unrelated, snap(unrelated, world, 9999, Availability.LOADED, Activity.IDLE, 0L, 2_000));
        evaluator.evaluate(Collections.singletonList(multiModelRule), live, 2_000, (m, r, e) -> events.add(e));
        evaluator.evaluate(Collections.singletonList(multiModelRule), live, 12_000, (m, r, e) -> events.add(e));
        assertEquals(2, events.size());
        assertTrue(events.stream().anyMatch(e -> e.machineId.equals(lvPump) && e.change == Change.STARTED));
        assertTrue(events.stream().anyMatch(e -> e.machineId.equals(hvPump) && e.change == Change.STARTED));

        // 从规则中移除 HV 型号后，HV 告警静默收敛为 REMOVED，LV 保持激活
        evaluator.evaluate(Collections.singletonList(narrowedRule), live, 15_000, (m, r, e) -> events.add(e));
        assertEquals(3, events.size());
        assertEquals(hvPump, events.get(2).machineId);
        assertEquals(Change.REMOVED, events.get(2).change);

        // LV 恢复运行后正常发出 RECOVERED
        live.put(lvPump, snap(lvPump, world, 1140, Availability.LOADED, Activity.RUNNING, 32L, 16_000));
        evaluator.evaluate(Collections.singletonList(narrowedRule), live, 16_000, (m, r, e) -> events.add(e));
        assertEquals(4, events.size());
        assertEquals(lvPump, events.get(3).machineId);
        assertEquals(Change.RECOVERED, events.get(3).change);
    }

    @Test
    void removalRuleUsesConfirmedTombstoneEvenWhenLoadedSnapshotWasNotEvaluated() throws Exception {
        UUID world = UUID.randomUUID();
        UUID machine = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        MonitorHistory.AlertRule rule;
        MonitorHistory.AlertRule laterRule;
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("removal-alerts.db"), 1_000)) {
            rule = db.execute(c -> MonitorHistory.createAlertRule(c, "原有拆除规则", "MODEL", "meta:1140", null,
                "MACHINE_REMOVED", 0, null, true, true, actor, 1_000));
            laterRule = db.execute(c -> MonitorHistory.createAlertRule(c, "拆除后创建的规则", "MODEL", "meta:1140", null,
                "MACHINE_REMOVED", 0, null, true, true, actor, 3_000));
        }
        CustomAlertEvaluator evaluator = new CustomAlertEvaluator();
        MachineSnapshot removed = snap(machine, world, 1140, Availability.REMOVED, Activity.NOT_APPLICABLE, null, 2_000);
        List<Long> triggeredRules = new ArrayList<>();
        evaluator.evaluate(Arrays.asList(rule, laterRule), Collections.singletonMap(machine, removed), 4_000,
            (snapshot, matchedRule, event) -> {
                assertEquals(Change.STARTED, event.change);
                assertEquals(Kind.MACHINE_REMOVED, event.kind);
                triggeredRules.add(matchedRule.id);
            });
        assertEquals(Collections.singletonList(rule.id), triggeredRules);
    }

    @Test
    void editedRemovalRuleStillRetriesAnAlreadyObservedRemovalAfterRestart() throws Exception {
        UUID machine = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        MachineSnapshot removed = snap(machine, UUID.randomUUID(), 1140, Availability.REMOVED,
            Activity.NOT_APPLICABLE, null, 2_000);
        Map<UUID, MachineSnapshot> live = Collections.singletonMap(machine, removed);
        List<MonitorHistory.AlertRuleTarget> originalTargets = Arrays.asList(
            new MonitorHistory.AlertRuleTarget("meta:1140", "研磨机"), new MonitorHistory.AlertRuleTarget("meta:1141", null));
        List<MonitorHistory.AlertRuleTarget> editedTargets = Arrays.asList(originalTargets.get(1),
            new MonitorHistory.AlertRuleTarget("meta:1140", "更正的型号名称"));
        MonitorHistory.AlertDelivery initial = new MonitorHistory.AlertDelivery(
            false, true, "SELF", "PRIVATE_ONLY", "NOTICE", true);
        MonitorHistory.AlertDelivery edited = new MonitorHistory.AlertDelivery(true, false, "ALL", "GROUP_ONLY", "NOTICE", true);
        List<String> attempts = new ArrayList<>();
        CustomAlertEvaluator.RuleTransitionHandler unavailable = (snapshot, id, rule, observation) -> {
            attempts.add(rule.name);
            return false;
        };
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("renamed-removal.db"), 1_000)) {
            MonitorHistory.AlertRule created = db.execute(sql -> MonitorHistory.createAlertRule(sql, "拆除提醒", "MODEL",
                originalTargets, "MACHINE_REMOVED", 0, null, true, initial, actor, 1_100));
            CustomAlertEvaluator evaluator = new CustomAlertEvaluator();
            evaluator.evaluate(Collections.singletonList(created), live, 2_000, unavailable, id -> {});
            MonitorHistory.AlertRule afterEdit = db.execute(sql -> MonitorHistory.updateAlertRule(sql, created.id,
                "更正的提醒名称", "MODEL", editedTargets, "MACHINE_REMOVED", 0, null, true, edited, actor, 2_500));
            assertEquals(2_500L, afterEdit.updatedAt);
            assertEquals(created.triggerAt, afterEdit.triggerAt);
            new CustomAlertEvaluator().evaluate(Collections.singletonList(afterEdit), live, 3_000, unavailable, id -> {});
            assertEquals(Arrays.asList("拆除提醒", "更正的提醒名称"), attempts);
        }
    }

    @Test
    void quickStopRuleKeepsRunningEvidenceOnRenameAndRearmsOnReenable() throws Exception {
        UUID world = UUID.randomUUID();
        UUID machine = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        MonitorHistory.AlertRuleTarget target = new MonitorHistory.AlertRuleTarget(machine.toString(), null);
        List<MonitorHistory.AlertRuleTarget> targets = Collections.singletonList(target);
        MonitorHistory.AlertDelivery delivery = new MonitorHistory.AlertDelivery(
            false, true, "SELF", "PRIVATE_ONLY", "NOTICE", true);
        try (MonitorDatabase db = MonitorDatabase.open(base.resolve("renamed-quick-stop.db"), 1_000)) {
            MachineSnapshot stopped = snap(machine, world, 1140, Availability.LOADED, Activity.IDLE, null, 1_000);
            db.recordSnapshot(stopped);
            MonitorHistory.AlertRule created = db.execute(sql -> MonitorHistory.createQuickAlertRule(sql, "停止提醒", target,
                "STOPPED_RUNNING", null, false, false, actor, 1_100));
            CustomAlertEvaluator evaluator = new CustomAlertEvaluator();
            evaluator.observe(snap(machine, world, 1140, Availability.LOADED, Activity.RUNNING, 30L, 2_000));
            stopped = snap(machine, world, 1140, Availability.LOADED, Activity.IDLE, null, 3_000);
            Map<UUID, MachineSnapshot> live = Collections.singletonMap(machine, stopped);
            MonitorHistory.AlertRule renamed = db.execute(sql -> MonitorHistory.updateAlertRule(sql, created.id,
                "更正的停止提醒", "MACHINE", targets, "STOPPED_RUNNING", 15, null, true, delivery, actor, 3_500));
            List<Long> attempts = new ArrayList<>();
            CustomAlertEvaluator.RuleTransitionHandler unavailable = (snapshot, id, rule, event) -> {
                attempts.add(event.observedAt);
                return false;
            };
            CustomAlertEvaluator.QuickArmer armer = id -> db.execute(sql -> MonitorHistory.armQuickAlertRule(sql, id));
            evaluator.evaluate(Collections.singletonList(renamed), live, 4_000, unavailable, armer);
            evaluator.evaluate(Collections.singletonList(renamed), live, 19_000, unavailable, armer);
            assertEquals(Collections.singletonList(19_000L), attempts);

            db.execute(sql -> MonitorHistory.updateAlertRule(sql, created.id, renamed.name, "MACHINE", targets,
                "STOPPED_RUNNING", 15, null, false, delivery, actor, 20_000));
            MonitorHistory.AlertRule reenabled = db.execute(sql -> MonitorHistory.updateAlertRule(sql, created.id,
                renamed.name, "MACHINE", targets, "STOPPED_RUNNING", 15, null, true, delivery, actor, 21_000));
            assertFalse(reenabled.armedAtCreation);
            evaluator.evaluate(Collections.singletonList(reenabled), live, 40_000, unavailable, armer);
            assertEquals(Collections.singletonList(19_000L), attempts);
            evaluator.observe(snap(machine, world, 1140, Availability.LOADED, Activity.RUNNING, 30L, 41_000));
            stopped = snap(machine, world, 1140, Availability.LOADED, Activity.IDLE, null, 42_000);
            live = Collections.singletonMap(machine, stopped);
            evaluator.evaluate(Collections.singletonList(reenabled), live, 42_000, unavailable, armer);
            evaluator.evaluate(Collections.singletonList(reenabled), live, 57_000, unavailable, armer);
            assertEquals(Arrays.asList(19_000L, 57_000L), attempts);
        }
    }

    private static MachineSnapshot snap(UUID id, UUID world, int metaId, Availability avail, Activity act, Long eut, long at) {
        return new MachineSnapshot(id, world, 0, 10, 64, 10, metaId, "TestMachine", "GtMachine", avail, act, true, true,
            MachineSnapshot.EnergyKind.EU, at, at, at, 0, 100, eut, null);
    }
}
