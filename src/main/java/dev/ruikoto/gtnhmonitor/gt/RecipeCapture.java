package dev.ruikoto.gtnhmonitor.gt;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntUnaryOperator;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraftforge.fluids.FluidStack;

import com.google.gson.Gson;

import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot;
import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot.Resource;
import gregtech.api.util.GTRecipe;
import gregtech.api.interfaces.metatileentity.IMetaTileEntity;
import gregtech.api.metatileentity.implementations.MTEBasicMachine;
import gregtech.api.metatileentity.implementations.MTEMultiBlockBase;

/** 在游戏线程将已提交的 GT 配方转换为配方与物品标识。 */
final class RecipeCapture {

    private static final Gson JSON = new Gson();
    private static final int CACHE_LIMIT = 2048;
    private final Map<GTRecipe, RecipeSnapshot> templates = new IdentityHashMap<>();
    private final GTRecipe[] insertionOrder = new GTRecipe[CACHE_LIMIT];
    private int nextSlot;

    RecipeSnapshot copy(GTRecipe recipe) {
        RecipeSnapshot existing = templates.get(recipe);
        if (existing != null) return existing;
        Resources inputs = new Resources(Collections.emptyList());
        Resources outputs = new Resources(Collections.emptyList());
        addItems(inputs, recipe.mInputs, null);
        addFluids(inputs, recipe.mFluidInputs, null);
        addItems(outputs, recipe.mOutputs, recipe::getOutputChance);
        addFluids(outputs, recipe.mFluidOutputs, recipe::getFluidOutputChance);
        RecipeSnapshot content = new RecipeSnapshot("", inputs.freeze(), outputs.freeze(), recipe.mDuration, recipe.mEUt);
        String id = hex(digest().digest(JSON.toJson(content).getBytes(StandardCharsets.UTF_8)));
        RecipeSnapshot snapshot = new RecipeSnapshot(id, content.inputs, content.outputs, recipe.mDuration, recipe.mEUt);
        // 只逐出最早进入的一个模板，避免缓存满时全服配方同时重新序列化。
        if (insertionOrder[nextSlot] != null) templates.remove(insertionOrder[nextSlot]);
        insertionOrder[nextSlot] = recipe;
        nextSlot = (nextSlot + 1) % CACHE_LIMIT;
        templates.put(recipe, snapshot);
        return snapshot;
    }

    static List<Resource> copyPendingOutputs(IMetaTileEntity machine, List<Resource> previous) {
        Resources outputs = new Resources(previous);
        if (machine instanceof MTEMultiBlockBase) {
            MTEMultiBlockBase controller = (MTEMultiBlockBase) machine;
            addItems(outputs, controller.mOutputItems, null);
            addFluids(outputs, controller.mOutputFluids, null);
        } else if (machine instanceof MTEBasicMachine) {
            MTEBasicMachine single = (MTEBasicMachine) machine;
            addItems(outputs, single.mOutputItems, null);
            addFluid(outputs, single.mOutputFluid, null, 0);
        }
        return outputs.freeze();
    }

    private static void addItems(Resources destination, ItemStack[] stacks, IntUnaryOperator chance) {
        if (stacks == null) return;
        for (int index = 0; index < stacks.length; index++) {
            ItemStack stack = stacks[index];
            if (stack == null || stack.getItem() == null) continue;
            String id = Item.itemRegistry.getNameForObject(stack.getItem());
            if (id == null) continue;
            destination.add("item", id, stack.getItemDamage(), nbtId(stack.getTagCompound()), stack.getDisplayName(),
                Integer.toString(stack.stackSize), "item", chance == null ? null : chance.applyAsInt(index));
        }
    }

    private static void addFluids(Resources destination, FluidStack[] stacks, IntUnaryOperator chance) {
        if (stacks == null) return;
        for (int index = 0; index < stacks.length; index++) {
            addFluid(destination, stacks[index], chance, index);
        }
    }

    private static void addFluid(Resources destination, FluidStack stack, IntUnaryOperator chance, int index) {
        if (stack == null || stack.getFluid() == null) return;
        destination.add("fluid", stack.getFluid().getName(), 0, nbtId(stack.tag), stack.getLocalizedName(),
            Integer.toString(stack.amount), "mB", chance == null ? null : chance.applyAsInt(index));
    }

    /** 仅复用逐项一致的实际输出，数量、顺序、显示名、NBT 或概率变化都会更新。 */
    static final class Resources {
        private final List<Resource> previous;
        private List<Resource> changed;
        private int count;

        Resources(List<Resource> previous) {
            this.previous = previous;
        }

        void add(String kind, String id, int metadata, String nbt, String name, String amount, String unit,
            Integer chance) {
            Resource old = count < previous.size() ? previous.get(count) : null;
            if (old != null && kind.equals(old.kind) && Objects.equals(id, old.registryId) && metadata == old.metadata
                && Objects.equals(nbt, old.nbt) && Objects.equals(name, old.name) && amount.equals(old.amount)
                && unit.equals(old.unit) && Objects.equals(chance, old.chance)) {
                if (changed != null) changed.add(old);
            } else {
                if (changed == null) {
                    changed = new ArrayList<>(Math.max(count + 1, previous.size()));
                    for (int i = 0; i < count; i++) changed.add(previous.get(i));
                }
                changed.add(new Resource(kind, id, metadata, nbt, name, amount, unit, chance));
            }
            count++;
        }

        List<Resource> freeze() {
            if (changed != null) return RecipeSnapshot.immutableResources(changed);
            return count == previous.size() ? previous : RecipeSnapshot.immutableResources(previous.subList(0, count));
        }
    }

    static String nbtId(NBTTagCompound tag) {
        if (tag == null) return null;
        MessageDigest hash = digest();
        try (DataOutputStream stream = new DataOutputStream(new DigestOutputStream(new OutputStream() {

            @Override
            public void write(int ignored) {}

            @Override
            public void write(byte[] bytes, int offset, int length) {}
        }, hash))) {
            writeTag(stream, tag, false);
        } catch (IOException ex) {
            throw new IllegalStateException("无法转换配方 NBT 标识", ex);
        }
        return hex(hash.digest());
    }

    private static void writeTag(DataOutputStream stream, NBTBase value, boolean copied) throws IOException {
        stream.writeByte(value.getId());
        if (value instanceof NBTTagCompound) {
            NBTTagCompound compound = (NBTTagCompound) value;
            List<String> keys = new ArrayList<>(compound.func_150296_c());
            Collections.sort(keys);
            stream.writeInt(keys.size());
            for (String key : keys) {
                stream.writeUTF(key);
                writeTag(stream, compound.getTag(key), copied);
            }
        } else if (value instanceof NBTTagList) {
            // 只有列表需要破坏性地倒序读取；外层列表的深拷贝已包含整个子树。
            NBTTagList list = (NBTTagList) (copied ? value : value.copy());
            stream.writeInt(list.func_150303_d());
            stream.writeInt(list.tagCount());
            for (int i = list.tagCount() - 1; i >= 0; i--) writeTag(stream, list.removeTag(i), true);
        } else {
            NBTTagCompound leaf = new NBTTagCompound();
            leaf.setTag("v", value);
            CompressedStreamTools.write(leaf, stream);
        }
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Java 未提供 SHA-256", ex);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(Character.forDigit((value >>> 4) & 15, 16));
            result.append(Character.forDigit(value & 15, 16));
        }
        return result.toString();
    }
}
