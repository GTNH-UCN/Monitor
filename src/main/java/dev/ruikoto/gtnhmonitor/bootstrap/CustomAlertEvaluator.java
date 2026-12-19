package dev.ruikoto.gtnhmonitor.bootstrap;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
import dev.ruikoto.gtnhmonitor.storage.MonitorHistory.AlertRuleTarget;

/** 在存储单写线程评估共享自定义报警规则，维护每台机器的运行基线与防抖计时。 */
final class CustomAlertEvaluator {

    @FunctionalInterface
    interface TransitionHandler {
        void accept(MachineSnapshot snapshot, AlertRule rule, FaultObservation observation) throws Exception;
    }

    @FunctionalInterface
    interface RuleTransitionHandler {
        boolean accept(MachineSnapshot snapshot, long ruleId, AlertRule rule, FaultObservation observation) throws Exception;
    }

    @FunctionalInterface
    interface QuickArmer {
        void arm(long ruleId) throws Exception;
    }

    @FunctionalInterface
    interface LegacyRuleLinker {
        void link(UUID machineId, AlertRule rule, Kind kind) throws Exception;
    }

    private final Map<UUID, MachineTrack> tracks = new HashMap<>();
    private final Map<BindingKey, RuleBinding> bindings = new HashMap<>();
    private final ConcurrentHashMap<UUID, SampleBaseline> pendingBaselines = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> deferred = new ConcurrentHashMap<>();
    private RuleIndex index = new RuleIndex(Collections.emptyList());

    /** 游戏线程只汇总已采集的正向证据，规则绑定与防抖状态仍由存储线程独占。 */
    void observe(MachineSnapshot snapshot) {
        if (snapshot.availability == Availability.REMOVED) {
            discardBaseline(snapshot.machineId);
        } else if (snapshot.availability == Availability.LOADED) {
            boolean running = snapshot.activity == Activity.RUNNING;
            pendingBaselines.compute(snapshot.machineId, (id, previous) ->
                previous == null || (running && snapshot.sequence > previous.sequence)
                    ? new SampleBaseline(snapshot.sequence, running, snapshot.observedAt) : previous);
        }
    }

    /** 实时索引淘汰机器后，不再保留该机器尚未评估的观察。 */
    void discardBaseline(UUID machineId) {
        pendingBaselines.remove(machineId);
    }

    /** 写线程在实时索引解锁后只需遍历一次绑定表，不触碰可能已重新采集的基线。 */
    void forgetMachines(Set<UUID> machineIds) {
        for (UUID id : machineIds) tracks.remove(id);
        bindings.keySet().removeIf(key -> machineIds.contains(key.machineId));
    }

    /** 身份事务提交前，暂不把消失的旧 UUID 当作撤销告警，也不让新 UUID 重复触发。 */
    void defer(UUID machine) {
        deferred.merge(machine, 1, Integer::sum);
    }

    void resume(UUID machine) {
        deferred.computeIfPresent(machine, (id, count) -> count == 1 ? null : count - 1);
    }

    boolean isDeferred(UUID machine) {
        return deferred.containsKey(machine);
    }

    /** 按已提交的映射迁移运行证据与规则计时。独立归档只丢弃本机状态，旧投递由同一数据库事务撤销。 */
    void reconcileIdentities(Map<UUID, UUID> changes) {
        if (changes.isEmpty()) return;
        changes.forEach((old, current) -> {
            MachineTrack previous = tracks.remove(old);
            SampleBaseline baseline = pendingBaselines.remove(old);
            if (current == null || previous == null && baseline == null) return;
            MachineTrack track = tracks.computeIfAbsent(current, ignored -> new MachineTrack());
            if (previous != null) {
                track.wasObserved |= previous.wasObserved;
                track.wasRunning |= previous.wasRunning;
                track.lastRunningAt = Math.max(track.lastRunningAt, previous.lastRunningAt);
            }
            if (baseline != null) {
                track.wasObserved = true;
                track.wasRunning |= baseline.running;
                if (baseline.running) track.lastRunningAt = Math.max(track.lastRunningAt, baseline.observedAt);
            }
        });
        Map<BindingKey, RuleBinding> moved = new HashMap<>();
        bindings.entrySet().removeIf(entry -> {
            BindingKey key = entry.getKey();
            if (!changes.containsKey(key.machineId)) return false;
            UUID current = changes.get(key.machineId);
            if (current != null) {
                moved.merge(new BindingKey(key.ruleId, current), entry.getValue(), CustomAlertEvaluator::preferActive);
            }
            return true;
        });
        moved.forEach((key, binding) -> bindings.merge(key, binding, CustomAlertEvaluator::preferActive));
    }

    private static RuleBinding preferActive(RuleBinding current, RuleBinding previous) {
        // 目标已有持久化事件时，数据库的 UPDATE OR IGNORE 同样保留该事件。
        if (current.active || previous.active) return current.active ? current : previous;
        if (previous.conditionSince != null
            && (current.conditionSince == null || previous.conditionSince < current.conditionSince)) return previous;
        return current;
    }

    /** 启动恢复：重建重启前未结自定义告警的绑定，并对已无匹配规则的孤儿告警执行静默关闭。 */
    void restoreState(Map<UUID, Set<Kind>> openFaults, List<AlertRule> rules, Map<UUID, MachineSnapshot> live,
        long now, TransitionHandler handler) throws Exception {
        restoreState(openFaults, rules, live, now, handler, (machine, rule, kind) -> {});
    }

    void restoreState(Map<UUID, Set<Kind>> openFaults, List<AlertRule> rules, Map<UUID, MachineSnapshot> live,
        long now, TransitionHandler orphan, LegacyRuleLinker matchedRule) throws Exception {
        // 写连接重开时，只重建持久化的活动事件。未触发规则仍沿用内存里的宽限计时。
        bindings.values().removeIf(binding -> binding.active);
        for (MachineSnapshot snapshot : live.values()) {
            MachineTrack track = tracks.computeIfAbsent(snapshot.machineId, ignored -> new MachineTrack());
            if (snapshot.availability == Availability.LOADED) {
                track.wasObserved = true;
            }
            if (snapshot.activity == Activity.RUNNING && snapshot.availability != Availability.REMOVED) {
                track.wasRunning = true;
                track.lastRunningAt = Math.max(track.lastRunningAt, snapshot.observedAt);
            }
        }
        index = new RuleIndex(rules);
        BitSet matching = new BitSet();
        for (Map.Entry<UUID, Set<Kind>> entry : openFaults.entrySet()) {
            UUID machineId = entry.getKey();
            MachineSnapshot snapshot = live.get(machineId);
            if (snapshot != null) index.match(snapshot, matching);
            for (Kind kind : entry.getValue()) {
                if (!kind.isCustomAlert()) continue;
                boolean matched = false;
                if (snapshot != null) {
                    for (int i = matching.nextSetBit(0); i >= 0; i = matching.nextSetBit(i + 1)) {
                        AlertRule rule = index.ordered.get(i);
                        if (kindOf(rule.ruleType) == kind && "FAULT".equals(rule.category)) {
                            BindingKey key = new BindingKey(rule.id, machineId);
                            RuleBinding binding = bindings.computeIfAbsent(key, ignored -> new RuleBinding(rule, kind));
                            binding.lastRule = rule;
                            binding.active = true;
                            matchedRule.link(machineId, rule, kind);
                            matched = true;
                        }
                    }
                }
                if (!matched) {
                    long tick = snapshot == null ? 0L : snapshot.gameTick;
                    orphan.accept(snapshot, null, new FaultObservation(
                        machineId, 1, tick, now, Change.REMOVED, kind, null, false));
                }
            }
        }
    }

    /** 重建已登记事件，不重发仍在持续的通知。规则已删除时在下一轮收敛对应事件。 */
    void restoreActive(List<RuleAlertEvents.Event> events, Map<Long, AlertRule> rules) {
        for (RuleAlertEvents.Event event : events) {
            if (event.detached) continue;
            AlertRule rule = rules.get(event.ruleId);
            RuleBinding binding = new RuleBinding(rule, event.kind, event.threshold, event.incident != null);
            binding.active = true;
            bindings.put(new BindingKey(event.ruleId, event.machine), binding);
        }
    }

    void evaluate(List<AlertRule> rules, Map<UUID, MachineSnapshot> live, long now, TransitionHandler handler)
        throws Exception {
        evaluate(rules, live, now, (machine, id, rule, event) -> {
            handler.accept(machine, rule, event);
            return true;
        }, id -> {});
    }

    void evaluate(List<AlertRule> rules, Map<UUID, MachineSnapshot> live, long now, RuleTransitionHandler handler,
        QuickArmer armer) throws Exception {
        if (!index.source.equals(rules)) index = new RuleIndex(rules);

        // 先处理已停用、已删除或目标不再匹配的旧绑定，采用 REMOVED 静默收敛（不向 QQ 误发“已恢复”通知）。
        List<BindingKey> staleKeys = new ArrayList<>();
        for (Map.Entry<BindingKey, RuleBinding> entry : bindings.entrySet()) {
            BindingKey key = entry.getKey();
            AlertRule rule = index.enabled.get(key.ruleId);
            MachineSnapshot machine = live.get(key.machineId);
            if (isDeferred(key.machineId)) continue;
            RuleBinding binding = entry.getValue();
            if (!appliesTo(rule, machine, binding.kind, binding.threshold, binding.fault)
                || (binding.active && rule.oneShot)) {
                staleKeys.add(key);
            }
        }
        for (BindingKey stale : staleKeys) {
            if (isDeferred(stale.machineId)) continue;
            RuleBinding existing = bindings.get(stale);
            if (existing != null && existing.active) {
                MachineSnapshot snapshot = live.get(stale.machineId);
                long tick = snapshot == null ? 0L : snapshot.gameTick;
                handler.accept(snapshot, stale.ruleId, existing.lastRule, new FaultObservation(
                    stale.machineId, 1, tick, now, Change.REMOVED, existing.kind, null, false));
            }
            bindings.remove(stale);
        }

        // 清理已彻底不在 live 中的轨迹
        Set<UUID> liveIds = live.keySet();
        for (Iterator<UUID> it = tracks.keySet().iterator(); it.hasNext();) {
            UUID id = it.next();
            if (!liveIds.contains(id) && !isDeferred(id)) it.remove();
        }

        // 评估所有当前机器快照（非 MACHINE_REMOVED 规则先于 MACHINE_REMOVED 执行，避免移除收敛误伤新告警）
        Iterable<MachineSnapshot> machines = live.values();
        if (index.hasOneShot) {
            List<MachineSnapshot> ordered = new ArrayList<>(live.values());
            ordered.sort(Comparator.comparing(machine -> machine.machineId));
            machines = ordered;
        }
        Set<Long> consumed = new HashSet<>();
        BitSet matching = new BitSet();
        for (MachineSnapshot machine : machines) {
            if (isDeferred(machine.machineId)) continue;
            MachineTrack track = tracks.computeIfAbsent(machine.machineId, ignored -> new MachineTrack());
            SampleBaseline baseline = pendingBaselines.get(machine.machineId);
            // 并发发布的新观察不能作为较早快照的停机证据。
            if (baseline != null && baseline.sequence <= machine.sequence
                && pendingBaselines.remove(machine.machineId, baseline)) {
                track.wasObserved = true;
                track.wasRunning |= baseline.running;
                if (baseline.running) track.lastRunningAt = Math.max(track.lastRunningAt, baseline.observedAt);
            }
            if (machine.availability == Availability.LOADED) {
                track.wasObserved = true;
                if (machine.activity == Activity.RUNNING) {
                    track.wasRunning = true;
                    track.lastRunningAt = Math.max(track.lastRunningAt, machine.observedAt);
                }
            }
            index.match(machine, matching);
            for (int i = matching.nextSetBit(0); i >= 0; i = matching.nextSetBit(i + 1)) {
                AlertRule rule = index.ordered.get(i);
                if (rule.oneShot && consumed.contains(rule.id)) continue;
                if (evaluateBinding(machine, track, rule, now, handler, armer)) consumed.add(rule.id);
            }
            if (machine.availability == Availability.REMOVED) {
                track.wasRunning = false;
            }
        }
        if (!consumed.isEmpty()) bindings.keySet().removeIf(key -> consumed.contains(key.ruleId));
    }

    /** 规则或其顺序改变时重建。每次只合并本机匹配的目标，同一型号与类命中同一规则时只触发一次。 */
    private static final class RuleIndex {
        final List<AlertRule> source;
        final List<AlertRule> ordered = new ArrayList<>();
        final Map<Long, AlertRule> enabled = new HashMap<>();
        final Map<String, List<Integer>> machines = new HashMap<>();
        final Map<String, List<Integer>> models = new HashMap<>();
        boolean hasOneShot;

        RuleIndex(List<AlertRule> rules) {
            source = new ArrayList<>(rules);
            for (AlertRule rule : source) {
                if (rule.enabled) ordered.add(rule);
            }
            // 稳定排序，拆除事件在其他规则之后处理。
            ordered.sort(Comparator.comparing(rule -> "MACHINE_REMOVED".equals(rule.ruleType)));
            for (int i = 0; i < ordered.size(); i++) {
                AlertRule rule = ordered.get(i);
                enabled.put(rule.id, rule);
                hasOneShot |= rule.oneShot;
                Map<String, List<Integer>> targets = "MACHINE".equals(rule.scope) ? machines : models;
                for (AlertRuleTarget target : rule.targets) {
                    targets.computeIfAbsent(target.targetKey, ignored -> new ArrayList<>()).add(i);
                }
            }
        }

        void match(MachineSnapshot machine, BitSet result) {
            result.clear();
            if (!machines.isEmpty()) add(result, machines.get(machine.machineId.toString()));
            if (models.isEmpty()) return;
            add(result, models.get("meta:" + machine.metaId));
            if (machine.machineClass != null) add(result, models.get("class:" + machine.machineClass));
        }

        private static void add(BitSet result, List<Integer> indices) {
            if (indices != null) {
                for (int i = 0; i < indices.size(); i++) result.set(indices.get(i));
            }
        }
    }

    private boolean evaluateBinding(MachineSnapshot machine, MachineTrack track, AlertRule rule, long now,
        RuleTransitionHandler handler, QuickArmer armer) throws Exception {
        Kind kind = kindOf(rule.ruleType);
        BindingKey key = new BindingKey(rule.id, machine.machineId);
        RuleBinding binding = bindings.computeIfAbsent(key, ignored -> new RuleBinding(rule, kind));
        if (binding.lastRule != null && binding.lastRule.triggerAt != rule.triggerAt) {
            binding.armed = rule.armedAtCreation;
            binding.conditionSince = null;
        }
        binding.lastRule = rule;

        if (rule.quick && kind == Kind.STOPPED_RUNNING && !binding.armed) {
            if (!rule.armedAtCreation && track.lastRunningAt < rule.triggerAt) return false;
            if (!rule.armedAtCreation) armer.arm(rule.id);
            binding.armed = true;
        }

        boolean condition = conditionHolds(rule, machine, track, binding.armed);
        boolean recovered = recoveryHolds(kind, rule.threshold, machine);

        if (condition) {
            if (!binding.active) {
                if (binding.conditionSince == null) binding.conditionSince = now;
                if (now - binding.conditionSince >= rule.graceSeconds * 1000L) {
                    // 先持久化成功再翻转内存状态，避免数据库异常导致状态失步。
                    binding.active = handler.accept(machine, rule.id, rule, new FaultObservation(
                        machine.machineId, 1, machine.gameTick, now, Change.STARTED, kind,
                        "规则：" + rule.name, false));
                    return rule.oneShot && binding.active;
                }
            }
        } else if (recovered) {
            binding.conditionSince = null;
            if (binding.active) {
                Change change = machine.availability == Availability.REMOVED && kind != Kind.MACHINE_REMOVED
                    ? Change.REMOVED : Change.RECOVERED;
                handler.accept(machine, rule.id, rule, new FaultObservation(
                    machine.machineId, 1, machine.gameTick, now, change, kind, null, false));
                binding.active = false;
            }
        } else {
            // 过渡或区块卸载态（如 STOPPED_RUNNING 遇到 UNLOADED）不累积停机计时，也不误消已激活告警。
            binding.conditionSince = null;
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

    /** 规则编辑和下一次评估共用旧事件是否仍适用的判定。 */
    static boolean appliesTo(AlertRule rule, MachineSnapshot machine, Kind kind, Long threshold, boolean fault) {
        return rule != null && rule.enabled && machine != null && matches(rule, machine)
            && kind == kindOf(rule.ruleType) && Objects.equals(threshold, rule.threshold) && fault == "FAULT".equals(rule.category);
    }

    private static boolean conditionHolds(AlertRule rule, MachineSnapshot machine, MachineTrack track, boolean armed) {
        switch (rule.ruleType) {
            case "STOPPED_RUNNING":
                return (armed || track.wasRunning) && machine.availability == Availability.LOADED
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
                // 拆除前必须已有相同的触发条件。更改通知名称或渠道不会丢掉等待投递的事件。
                return machine.availability == Availability.REMOVED && machine.removedAt != null
                    && machine.removedAt >= rule.triggerAt;
            default:
                return false;
        }
    }

    static boolean recoveryHolds(Kind kind, Long threshold, MachineSnapshot machine) {
        switch (kind) {
            case STOPPED_RUNNING:
                return (machine.availability == Availability.LOADED && machine.activity == Activity.RUNNING)
                    || machine.availability == Availability.REMOVED;
            case CHUNK_UNLOADED:
                return machine.availability == Availability.LOADED || machine.availability == Availability.REMOVED;
            case PROLONGED_IDLE:
                return (machine.availability == Availability.LOADED && machine.activity == Activity.RUNNING)
                    || machine.availability == Availability.REMOVED;
            case LOW_ENERGY_DRAW:
                return (machine.availability == Availability.LOADED && machine.activity == Activity.RUNNING
                    && machine.energyPerTick != null && threshold != null
                    && energyMagnitude(machine.energyPerTick) >= threshold)
                    || machine.availability == Availability.REMOVED;
            case MACHINE_REMOVED:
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
        long lastRunningAt = Long.MIN_VALUE;
    }

    private static final class SampleBaseline {
        final long sequence;
        final boolean running;
        final long observedAt;

        SampleBaseline(long sequence, boolean running, long observedAt) {
            this.sequence = sequence;
            this.running = running;
            this.observedAt = observedAt;
        }
    }

    private static final class RuleBinding {
        final Kind kind;
        final Long threshold;
        final boolean fault;
        AlertRule lastRule;
        Long conditionSince;
        boolean active;
        boolean armed;

        RuleBinding(AlertRule rule, Kind kind) {
            this(rule, kind, rule.threshold, "FAULT".equals(rule.category));
        }

        RuleBinding(AlertRule rule, Kind kind, Long threshold, boolean fault) {
            this.kind = kind;
            this.threshold = threshold;
            this.fault = fault;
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
