package dev.ruikoto.gtnhmonitor.bootstrap;

import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.IntFunction;

import dev.ruikoto.gtnhmonitor.model.EnergySource;

/** 按游戏线程的真实 tick 切分采样区间。同一边界对所有机器使用同一个 tick。 */
final class EnergyMeter implements EnergySource {

    private static final long STEP = 10_000;
    private final IntFunction<MachineType> types;
    // 观测间隔上限为 60 秒，保留额外的窗口供写入队列追赶。只有跨桶时发布新值。
    private final AtomicReferenceArray<Boundary> boundaries = new AtomicReferenceArray<>(16);
    private long previous = -1;

    EnergyMeter(IntFunction<MachineType> types) {
        this.types = types;
    }

    void observe(long tick, long now) {
        long current = now / STEP;
        if (current == previous) return;
        if (current < previous) {
            for (int i = 0; i < boundaries.length(); i++) boundaries.set(i, null);
        } else if (previous >= 0) {
            for (long i = Math.max(previous + 1, current - boundaries.length() + 1); i <= current; i++) {
                boundaries.set((int) (i % boundaries.length()), new Boundary(i * STEP, tick - 1));
            }
        }
        previous = current;
    }

    @Override
    public long boundaryTick(long boundaryMs) {
        Boundary boundary = boundaries.get((int) (boundaryMs / STEP % boundaries.length()));
        return boundary != null && boundary.time == boundaryMs ? boundary.tick : -1;
    }

    @Override
    public String typeKey(int metaId) {
        MachineType type = types.apply(metaId);
        return type == null ? "meta:" + metaId : type.key;
    }

    @Override
    public String consumption(int metaId, long energyPerTick) {
        MachineType type = types.apply(metaId);
        return type == null ? null : type.electricConsumption(energyPerTick);
    }

    private static final class Boundary {
        final long time, tick;

        Boundary(long time, long tick) {
            this.time = time;
            this.tick = tick;
        }
    }
}
