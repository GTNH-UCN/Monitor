package dev.ruikoto.gtnhmonitor.model;

import java.util.UUID;

/** 只包含已成功提交的加工周期，跨线程共享不可变配方，时间为 UTC 毫秒。 */
public final class RecipeCommit {

    public final UUID machineId;
    public final UUID worldId;
    public final long sequence;
    public final long gameTick;
    public final long startedAt;
    public final RecipeSnapshot recipe;
    /** 未能读取并行数时为零。 */
    public final int parallel;
    /** 同一机器两次提交间经过停机、缺口或重新加载时改变。 */
    public final long boundary;

    public RecipeCommit(UUID machineId, UUID worldId, long sequence, long gameTick, long startedAt,
        RecipeSnapshot recipe, int parallel) {
        this(machineId, worldId, sequence, gameTick, startedAt, recipe, parallel, 0);
    }

    public RecipeCommit(UUID machineId, UUID worldId, long sequence, long gameTick, long startedAt,
        RecipeSnapshot recipe, int parallel, long boundary) {
        this.boundary = boundary;
        this.machineId = machineId;
        this.worldId = worldId;
        this.sequence = sequence;
        this.gameTick = gameTick;
        this.startedAt = startedAt;
        this.recipe = recipe;
        this.parallel = parallel;
    }
}
