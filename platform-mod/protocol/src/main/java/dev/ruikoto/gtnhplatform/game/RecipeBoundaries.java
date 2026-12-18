package dev.ruikoto.gtnhplatform.game;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import dev.ruikoto.gtnhplatform.game.GameProtocol.Activity;
import dev.ruikoto.gtnhplatform.game.ObservationLifecycle.Unload;

/** 在游戏线程判断模板提交之间是否已观察到中断。 */
public final class RecipeBoundaries {

    private final Map<UUID, Run> runs = new HashMap<>();

    /** 返回本次提交是否开始新段。覆盖未落盘前仍由接收端核对完整区间。 */
    public boolean commit(UUID machine, String template, int parallels, long tick, long observedAt, long lastLoaded,
        Unload chunkEpoch, Unload worldEpoch) {
        Run prior = runs.get(machine);
        boolean continuous = prior != null && lastLoaded >= 0 && lastLoaded <= prior.coveredThrough
            && prior.chunkEpoch == chunkEpoch && prior.worldEpoch == worldEpoch
            && tick >= prior.commitTick && observedAt >= prior.observedAt && parallels > 0 && prior.parallels == parallels
            && prior.template.equals(template);
        runs.put(machine, new Run(template, parallels, tick, observedAt, chunkEpoch, worldEpoch));
        return !continuous;
    }

    /** 连续的运行观测延长覆盖。单方块刚提交时允许尚未激活的启动读数。 */
    public void sample(UUID machine, long tick, long intervalFrom, Activity activity, boolean startingBasic) {
        Run run = runs.get(machine);
        if (run == null) return;
        if ((activity != Activity.RUNNING && !(startingBasic && tick == run.commitTick))
            || (tick != run.commitTick && (intervalFrom < 0 || intervalFrom > run.coveredThrough))) {
            runs.remove(machine);
        } else {
            run.coveredThrough = tick;
        }
    }

    /** 已确认的故障或未知提交使该机器下一次提交另起一段。 */
    public void interrupt(UUID machine) {
        runs.remove(machine);
    }

    /** 延迟发出的卸载证据只切断早于它的加工段。 */
    public void unload(UUID machine, long tick) {
        Run run = runs.get(machine);
        if (run != null && run.commitTick < tick) runs.remove(machine);
    }

    /** 全局缺口或队列丢弃后不延续之前的加工段。 */
    public void interruptAll() {
        runs.clear();
    }

    private static final class Run {
        final String template;
        final int parallels;
        final long commitTick;
        final long observedAt;
        final Unload chunkEpoch;
        final Unload worldEpoch;
        long coveredThrough;

        Run(String template, int parallels, long tick, long observedAt, Unload chunkEpoch, Unload worldEpoch) {
            this.template = template;
            this.parallels = parallels;
            this.commitTick = tick;
            this.observedAt = observedAt;
            this.chunkEpoch = chunkEpoch;
            this.worldEpoch = worldEpoch;
            coveredThrough = tick;
        }
    }
}
