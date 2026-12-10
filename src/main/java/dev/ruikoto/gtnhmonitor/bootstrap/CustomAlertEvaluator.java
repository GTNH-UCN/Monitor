package dev.ruikoto.gtnhmonitor.bootstrap;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import dev.ruikoto.gtnhmonitor.model.FaultObservation;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Change;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Activity;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Availability;
import dev.ruikoto.gtnhmonitor.storage.MonitorHistory.AlertRule;

/** 在存储单写线程评估共享自定义报警规则，维护每台机器的运行基线与防抖计时。 */
final class CustomAlertEvaluator {

    @FunctionalInterface
    interface TransitionHandler {
        void accept(MachineSnapshot snapshot, AlertRule rule, FaultObservation observation) throws Exception;
    }

    private final Map<UUID, MachineTrack> tracks = new HashMap<>();
    private final Map<BindingKey, RuleBinding> bindings = new HashMap<>();
    private final ConcurrentHashMap<UUID, SampleBaseline> pendingBaselines = new ConcurrentHashMap<>();

    /** 游戏线程只汇总已采集的正向证据，规则绑定与防抖状态仍由存储线程独占。 */
    void observe(MachineSnapshot snapshot) {
        if (snapshot.availability == Availability.REMOVED) {
            discardBaseline(snapshot.machineId);
        } else if (snapshot.availability == Availability.LOADED) {
            boolean running = snapshot.activity == Activity.RUNNING;
            pendingBaselines.compute(snapshot.machineId, (id, previous) ->
                previous == null || (running && !previous.running) ? new SampleBaseline(snapshot.sequence, running) : previous);
        }
    }

    /** 实时索引淘汰机器后，不再保留该机器尚未评估的观察。 */
    void discardBaseline(UUID machineId) {
        pendingBaselines.remove(machineId);
    }

    void forgetMachine(UUID machineId) {
        discardBaseline(machineId);
        tracks.remove(machineId);
        bindings.keySet().removeIf(key -> key.machineId.equals(machineId));
    }

    /** 启动恢复：重建重启前未结自定义告警的绑定，并对已无匹配规则的孤儿告警执行静默关闭。 */
    void restoreState(Map<UUID, Set<Kind>> openFaults, List<AlertRule> rules, Map<UUID, MachineSnapshot> live,
        long now, TransitionHandler handler) throws Exception {
        for (MachineSnapshot snapshot : live.values()) {
            MachineTrack track = tracks.computeIfAbsent(snapshot.machineId, ignored -> new MachineTrack());
            if (snapshot.availability == Availability.LOADED) {
                track.wasObserved = true;
            }
            if (snapshot.activity == Activity.RUNNING && snapshot.availability != Availability.REMOVED) {
                track.wasRunning = true;
            }
        }
        List<AlertRule> enabled = sortedEnabledRules(rules);
        for (Map.Entry<UUID, Set<Kind>> entry : openFaults.entrySet()) {
            UUID machineId = entry.getKey();
            MachineSnapshot snapshot = live.get(machineId);
            for (Kind kind : entry.getValue()) {
                if (!kind.isCustomAlert()) continue;
                boolean matched = false;
                if (snapshot != null) {
                    for (AlertRule rule : enabled) {
                        if (kindOf(rule.ruleType) == kind && matches(rule, snapshot)) {
                            BindingKey key = new BindingKey(rule.id, machineId);
                            RuleBinding binding = bindings.computeIfAbsent(key, ignored -> new RuleBinding(rule, kind));
                            binding.lastRule = rule;
                            binding.active = true;
                            matched = true;
                        }
                    }
                }
                if (!matched) {
                    long tick = snapshot == null ? 0L : snapshot.gameTick;
                    handler.accept(snapshot, null, new FaultObservation(
                        machineId, 1, tick, now, Change.REMOVED, kind, null, false));
                }
            }
        }
    }

    void evaluate(List<AlertRule> rules, Map<UUID, MachineSnapshot> live, long now, TransitionHandler handler)
        throws Exception {
        List<AlertRule> orderedEnabled = sortedEnabledRules(rules);
        Map<Long, AlertRule> enabledRules = new HashMap<>();
        for (AlertRule rule : orderedEnabled) {
            enabledRules.put(rule.id, rule);
        }

        // 先处理已停用、已删除或目标不再匹配的旧绑定，采用 REMOVED 静默收敛（不向 QQ 误发“已恢复”通知）。
        List<BindingKey> staleKeys = new ArrayList<>();
        for (Map.Entry<BindingKey, RuleBinding> entry : bindings.entrySet()) {
            BindingKey key = entry.getKey();
            AlertRule rule = enabledRules.get(key.ruleId);
            MachineSnapshot machine = live.get(key.machineId);
            if (rule == null || machine == null || !matches(rule, machine) || !rule.ruleType.equals(entry.getValue().ruleType)) {
                staleKeys.add(key);
            }
        }
        for (BindingKey stale : staleKeys) {
            RuleBinding existing = bindings.get(stale);
            if (existing != null && existing.active && !hasOtherActiveKind(stale.machineId, existing.kind, stale.ruleId)) {
                MachineSnapshot snapshot = live.get(stale.machineId);
                long tick = snapshot == null ? 0L : snapshot.gameTick;
                handler.accept(snapshot, existing.lastRule, new FaultObservation(
                    stale.machineId, 1, tick, now, Change.REMOVED, existing.kind, null, false));
            }
            bindings.remove(stale);
        }

        // 清理已彻底不在 live 中的轨迹
        Set<UUID> liveIds = live.keySet();
        for (Iterator<UUID> it = tracks.keySet().iterator(); it.hasNext();) {
            if (!liveIds.contains(it.next())) it.remove();
        }

        // 评估所有当前机器快照（非 MACHINE_REMOVED 规则先于 MACHINE_REMOVED 执行，避免移除收敛误伤新告警）
        for (MachineSnapshot machine : live.values()) {
            MachineTrack track = tracks.computeIfAbsent(machine.machineId, ignored -> new MachineTrack());
            SampleBaseline baseline = pendingBaselines.get(machine.machineId);
            // 并发发布的新观察不能作为较早快照的停机证据。
            if (baseline != null && baseline.sequence <= machine.sequence
                && pendingBaselines.remove(machine.machineId, baseline)) {
                track.wasObserved = true;
                track.wasRunning |= baseline.running;
            }
            if (machine.availability == Availability.LOADED) {
                track.wasObserved = true;
                if (machine.activity == Activity.RUNNING) track.wasRunning = true;
            }
            for (AlertRule rule : orderedEnabled) {
                if (!matches(rule, machine)) continue;
                evaluateBinding(machine, track, rule, now, handler);
            }
            if (machine.availability == Availability.REMOVED) {
                track.wasRunning = false;
            }
        }
    }

    private static List<AlertRule> sortedEnabledRules(List<AlertRule> rules) {
        List<AlertRule> others = new ArrayList<>();
        List<AlertRule> removals = new ArrayList<>();
        for (AlertRule rule : rules) {
            if (!rule.enabled) continue;
            if ("MACHINE_REMOVED".equals(rule.ruleType)) removals.add(rule);
            else others.add(rule);
        }
        others.addAll(removals);
        return others;
    }

    private void evaluateBinding(MachineSnapshot machine, MachineTrack track, AlertRule rule, long now,
        TransitionHandler handler) throws Exception {
        Kind kind = kindOf(rule.ruleType);
        BindingKey key = new BindingKey(rule.id, machine.machineId);
        RuleBinding binding = bindings.computeIfAbsent(key, ignored -> new RuleBinding(rule, kind));
        binding.lastRule = rule;

        boolean condition = conditionHolds(rule, machine, track);
        boolean recovered = recoveryHolds(rule, machine);

        if (condition) {
            if (!binding.active) {
                if (binding.conditionSince == null) binding.conditionSince = now;
                if (now - binding.conditionSince >= rule.graceSeconds * 1000L) {
                    // 先持久化成功再翻转内存状态，避免数据库异常导致状态失步。
                    handler.accept(machine, rule, new FaultObservation(
                        machine.machineId, 1, machine.gameTick, now, Change.STARTED, kind,
                        "规则：" + rule.name, false));
                    binding.active = true;
                }
            }
        } else if (recovered) {
            binding.conditionSince = null;
            if (binding.active) {
                if (!hasOtherActiveKind(machine.machineId, kind, rule.id)) {
                    Change change = machine.availability == Availability.REMOVED && !"MACHINE_REMOVED".equals(rule.ruleType)
                        ? Change.REMOVED : Change.RECOVERED;
                    handler.accept(machine, rule, new FaultObservation(
                        machine.machineId, 1, machine.gameTick, now, change, kind, null, false));
                }
                binding.active = false;
            }
        } else {
            // 过渡或区块卸载态（如 STOPPED_RUNNING 遇到 UNLOADED）不累积停机计时，也不误消已激活告警。
            binding.conditionSince = null;
        }
    }

    private boolean hasOtherActiveKind(UUID machineId, Kind kind, long excludeRuleId) {
        for (Map.Entry<BindingKey, RuleBinding> entry : bindings.entrySet()) {
            if (entry.getKey().ruleId != excludeRuleId
                && entry.getKey().machineId.equals(machineId)
                && entry.getValue().active
                && entry.getValue().kind == kind) {
                return true;
            }
        }
        return false;
    }

    static boolean matches(AlertRule rule, MachineSnapshot machine) {
        if ("MACHINE".equals(rule.scope)) {
            return rule.hasTargetKey(machine.machineId.toString());
        }
        return rule.hasTargetKey("meta:" + machine.metaId)
            || (machine.machineClass != null && rule.hasTargetKey("class:" + machine.machineClass));
    }

    private static boolean conditionHolds(AlertRule rule, MachineSnapshot machine, MachineTrack track) {
        switch (rule.ruleType) {
            case "STOPPED_RUNNING":
                return track.wasRunning && machine.availability == Availability.LOADED
                    && machine.activity != Activity.RUNNING;
            case "CHUNK_UNLOADED":
                return track.wasObserved && machine.availability == Availability.UNLOADED;
            case "PROLONGED_IDLE":
                return machine.availability == Availability.LOADED
                    && (machine.activity == Activity.IDLE || machine.activity == Activity.BLOCKED);
            case "LOW_ENERGY_DRAW":
                return machine.availability == Availability.LOADED && machine.activity == Activity.RUNNING
                    && machine.energyPerTick != null && rule.threshold != null
                    && energyMagnitude(machine.energyPerTick) < rule.threshold;
            case "MACHINE_REMOVED":
                // 拆除快照已经证明机器曾被采集，启用或编辑规则前的拆除不应重发告警。
                return machine.availability == Availability.REMOVED && machine.removedAt != null
                    && machine.removedAt >= rule.updatedAt;
            default:
                return false;
        }
    }

    private static boolean recoveryHolds(AlertRule rule, MachineSnapshot machine) {
        switch (rule.ruleType) {
            case "STOPPED_RUNNING":
                return (machine.availability == Availability.LOADED && machine.activity == Activity.RUNNING)
                    || machine.availability == Availability.REMOVED;
            case "CHUNK_UNLOADED":
                return machine.availability == Availability.LOADED || machine.availability == Availability.REMOVED;
            case "PROLONGED_IDLE":
                return (machine.availability == Availability.LOADED && machine.activity == Activity.RUNNING)
                    || machine.availability == Availability.REMOVED;
            case "LOW_ENERGY_DRAW":
                return (machine.availability == Availability.LOADED && machine.activity == Activity.RUNNING
                    && machine.energyPerTick != null && rule.threshold != null
                    && energyMagnitude(machine.energyPerTick) >= rule.threshold)
                    || machine.availability == Availability.REMOVED;
            case "MACHINE_REMOVED":
                return machine.availability == Availability.LOADED;
            default:
                return false;
        }
    }

    /** GT5u 耗电多方块运行期 mEUt/lEUt 为负值，统一按绝对功率幅值与正整数阈值比较。 */
    private static long energyMagnitude(long value) {
        return value == Long.MIN_VALUE ? Long.MAX_VALUE : Math.abs(value);
    }

    static Kind kindOf(String ruleType) {
        switch (ruleType) {
            case "STOPPED_RUNNING": return Kind.STOPPED_RUNNING;
            case "CHUNK_UNLOADED": return Kind.CHUNK_UNLOADED;
            case "PROLONGED_IDLE": return Kind.PROLONGED_IDLE;
            case "LOW_ENERGY_DRAW": return Kind.LOW_ENERGY_DRAW;
            case "MACHINE_REMOVED": return Kind.MACHINE_REMOVED;
            default: return Kind.OTHER;
        }
    }

    private static final class MachineTrack {
        boolean wasRunning;
        boolean wasObserved;
    }

    private static final class SampleBaseline {
        final long sequence;
        final boolean running;

        SampleBaseline(long sequence, boolean running) {
            this.sequence = sequence;
            this.running = running;
        }
    }

    private static final class RuleBinding {
        final String ruleType;
        final Kind kind;
        AlertRule lastRule;
        Long conditionSince;
        boolean active;

        RuleBinding(AlertRule rule, Kind kind) {
            this.ruleType = rule.ruleType;
            this.kind = kind;
            this.lastRule = rule;
        }
    }

    private static final class BindingKey {
        final long ruleId;
        final UUID machineId;

        BindingKey(long ruleId, UUID machineId) {
            this.ruleId = ruleId;
            this.machineId = machineId;
        }

        @Override
        public boolean equals(Object obj) {
            if (!(obj instanceof BindingKey)) return false;
            BindingKey other = (BindingKey) obj;
            return ruleId == other.ruleId && machineId.equals(other.machineId);
        }

        @Override
        public int hashCode() {
            return Long.hashCode(ruleId) * 31 + machineId.hashCode();
        }
    }
}
