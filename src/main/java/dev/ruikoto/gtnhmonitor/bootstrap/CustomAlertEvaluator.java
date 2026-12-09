package dev.ruikoto.gtnhmonitor.bootstrap;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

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

    void forgetMachine(UUID machineId) {
        tracks.remove(machineId);
        bindings.keySet().removeIf(key -> key.machineId.equals(machineId));
    }

    void evaluate(List<AlertRule> rules, Map<UUID, MachineSnapshot> live, long now, TransitionHandler handler)
        throws Exception {
        Map<Long, AlertRule> enabledRules = new HashMap<>();
        for (AlertRule rule : rules) {
            if (rule.enabled) enabledRules.put(rule.id, rule);
        }

        // 先处理已停用、已删除或目标不再匹配的旧绑定，自动收敛告警。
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
            RuleBinding removed = bindings.remove(stale);
            if (removed != null && removed.active && !hasOtherActiveKind(stale.machineId, removed.kind)) {
                MachineSnapshot snapshot = live.get(stale.machineId);
                if (snapshot != null) {
                    handler.accept(snapshot, removed.lastRule, new FaultObservation(
                        stale.machineId, 1, snapshot.gameTick, now, Change.RECOVERED, removed.kind, null, false));
                }
            }
        }

        // 清理已彻底不在 live 中的轨迹
        Set<UUID> liveIds = live.keySet();
        for (Iterator<UUID> it = tracks.keySet().iterator(); it.hasNext();) {
            if (!liveIds.contains(it.next())) it.remove();
        }

        // 评估所有当前机器快照
        for (MachineSnapshot machine : live.values()) {
            MachineTrack track = tracks.computeIfAbsent(machine.machineId, ignored -> new MachineTrack());
            if (machine.availability == Availability.LOADED) {
                track.wasObserved = true;
                if (machine.activity == Activity.RUNNING) track.wasRunning = true;
            }
            for (AlertRule rule : enabledRules.values()) {
                if (!matches(rule, machine)) continue;
                evaluateBinding(machine, track, rule, now, handler);
            }
            if (machine.availability == Availability.REMOVED) {
                track.wasRunning = false;
            }
        }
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
                    binding.active = true;
                    handler.accept(machine, rule, new FaultObservation(
                        machine.machineId, 1, machine.gameTick, now, Change.STARTED, kind,
                        "规则：" + rule.name, false));
                }
            }
        } else if (recovered) {
            binding.conditionSince = null;
            if (binding.active) {
                binding.active = false;
                if (!hasOtherActiveKind(machine.machineId, kind)) {
                    Change change = machine.availability == Availability.REMOVED && !"MACHINE_REMOVED".equals(rule.ruleType)
                        ? Change.REMOVED : Change.RECOVERED;
                    handler.accept(machine, rule, new FaultObservation(
                        machine.machineId, 1, machine.gameTick, now, change, kind, null, false));
                }
            }
        } else {
            // 过渡或区块卸载态（如 STOPPED_RUNNING 遇到 UNLOADED）不累积停机计时，也不误消已激活告警。
            binding.conditionSince = null;
        }
    }

    private boolean hasOtherActiveKind(UUID machineId, Kind kind) {
        for (Map.Entry<BindingKey, RuleBinding> entry : bindings.entrySet()) {
            if (entry.getKey().machineId.equals(machineId) && entry.getValue().active && entry.getValue().kind == kind) {
                return true;
            }
        }
        return false;
    }

    static boolean matches(AlertRule rule, MachineSnapshot machine) {
        if ("MACHINE".equals(rule.scope)) {
            return rule.targetKey.equals(machine.machineId.toString());
        }
        return rule.targetKey.equals("meta:" + machine.metaId)
            || (machine.machineClass != null && rule.targetKey.equals("class:" + machine.machineClass));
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
                    && machine.energyPerTick < rule.threshold;
            case "MACHINE_REMOVED":
                return track.wasObserved && machine.availability == Availability.REMOVED;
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
                    && machine.energyPerTick >= rule.threshold)
                    || machine.availability == Availability.REMOVED;
            case "MACHINE_REMOVED":
                return machine.availability == Availability.LOADED;
            default:
                return false;
        }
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
