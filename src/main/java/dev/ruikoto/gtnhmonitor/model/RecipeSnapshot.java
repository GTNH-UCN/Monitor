package dev.ruikoto.gtnhmonitor.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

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
        this.inputs = Collections.unmodifiableList(new ArrayList<>(inputs));
        this.outputs = Collections.unmodifiableList(new ArrayList<>(outputs));
        this.durationTicks = durationTicks;
        this.energyPerTick = energyPerTick;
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
