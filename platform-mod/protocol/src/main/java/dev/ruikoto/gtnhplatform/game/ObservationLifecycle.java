package dev.ruikoto.gtnhplatform.game;

/** 已观察到的方块加载边界与目录刷新周期。 */
public final class ObservationLifecycle {

    private static final long DIRECTORY_REFRESH_TICKS = 1_200;

    private ObservationLifecycle() {}

    public static final class Unload {
        public final long tick;
        public final long observedAt;

        public Unload(long tick, long observedAt) {
            this.tick = tick;
            this.observedAt = observedAt;
        }
    }

    /** 返回上次读数之后已实际观测到的最后一次区块或维度卸载。 */
    public static Unload pendingUnload(Unload oldChunk, Unload oldWorld, Unload chunk, Unload world) {
        Unload newerChunk = chunk == oldChunk ? null : chunk;
        Unload newerWorld = world == oldWorld ? null : world;
        if (newerChunk == null) return newerWorld;
        if (newerWorld == null) return newerChunk;
        return newerWorld.tick > newerChunk.tick ? newerWorld : newerChunk;
    }

    /** 首次、被队列拒绝或达到周期时随采样重发目录。 */
    public static boolean directoryDue(long lastQueued, long tick) {
        return lastQueued < 0 || tick - lastQueued >= DIRECTORY_REFRESH_TICKS;
    }
}
