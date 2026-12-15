package dev.ruikoto.gtnhmonitor.model;

import java.util.AbstractList;
import java.util.Collections;
import java.util.List;
import java.util.RandomAccess;

/** 与本次实际加工关联的基础配方。数量字符串保留整数精度，概率以万分比表示。 */
public final class RecipeSnapshot {

    public final String recipeId;
    public final List<Resource> inputs;
    public final List<Resource> outputs;
    public final int durationTicks;
    public final int energyPerTick;

    public RecipeSnapshot(String recipeId, List<Resource> inputs, List<Resource> outputs, int durationTicks,
        int energyPerTick) {
        this.recipeId = recipeId;
        this.inputs = immutableResources(inputs);
        this.outputs = immutableResources(outputs);
        this.durationTicks = durationTicks;
        this.energyPerTick = energyPerTick;
    }

    /** 只复用本模块已冻结的资源列表，外部传入的可变列表和只读视图仍需复制。 */
    public static List<Resource> immutableResources(List<Resource> source) {
        if (source.isEmpty()) return Collections.emptyList();
        return source instanceof FrozenResources ? source : new FrozenResources(source);
    }

    private static final class FrozenResources extends AbstractList<Resource> implements RandomAccess {
        private final Resource[] entries;

        FrozenResources(List<Resource> source) {
            entries = source.toArray(new Resource[source.size()]);
        }

        @Override
        public Resource get(int index) { return entries[index]; }

        @Override
        public int size() { return entries.length; }
    }

    public static final class Resource {

        public final String kind;
        public final String registryId;
        public final int metadata;
        public final String nbt;
        public final String name;
        public final String amount;
        public final String unit;
        public final Integer chance;

        public Resource(String kind, String registryId, int metadata, String nbt, String name, String amount,
            String unit, Integer chance) {
            this.kind = kind;
            this.registryId = registryId;
            this.metadata = metadata;
            this.nbt = nbt;
            this.name = name;
            this.amount = amount;
            this.unit = unit;
            this.chance = chance;
        }
    }
}
