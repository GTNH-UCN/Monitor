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

    RecipeSnapshot copy(GTRecipe recipe) {
        RecipeSnapshot existing = templates.get(recipe);
        if (existing != null) return existing;
        List<Resource> inputs = new ArrayList<>();
        List<Resource> outputs = new ArrayList<>();
        addItems(inputs, recipe.mInputs, null);
        addFluids(inputs, recipe.mFluidInputs, null);
        addItems(outputs, recipe.mOutputs, recipe::getOutputChance);
        addFluids(outputs, recipe.mFluidOutputs, recipe::getFluidOutputChance);
        RecipeSnapshot content = new RecipeSnapshot("", inputs, outputs, recipe.mDuration, recipe.mEUt);
        String id = hex(digest().digest(JSON.toJson(content).getBytes(StandardCharsets.UTF_8)));
        RecipeSnapshot snapshot = new RecipeSnapshot(id, inputs, outputs, recipe.mDuration, recipe.mEUt);
        if (templates.size() >= CACHE_LIMIT) templates.clear();
        templates.put(recipe, snapshot);
        return snapshot;
    }

    static List<Resource> copyPendingOutputs(IMetaTileEntity machine) {
        List<Resource> outputs = new ArrayList<>();
        if (machine instanceof MTEMultiBlockBase) {
            MTEMultiBlockBase controller = (MTEMultiBlockBase) machine;
            addItems(outputs, controller.mOutputItems, null);
            addFluids(outputs, controller.mOutputFluids, null);
        } else if (machine instanceof MTEBasicMachine) {
            MTEBasicMachine single = (MTEBasicMachine) machine;
            addItems(outputs, single.mOutputItems, null);
            if (single.mOutputFluid != null) addFluids(outputs, new FluidStack[] {single.mOutputFluid}, null);
        }
        return Collections.unmodifiableList(outputs);
    }

    private static void addItems(List<Resource> destination, ItemStack[] stacks, java.util.function.IntUnaryOperator chance)
    {
        if (stacks == null) return;
        for (int index = 0; index < stacks.length; index++) {
            ItemStack stack = stacks[index];
            if (stack == null || stack.getItem() == null) continue;
            String id = Item.itemRegistry.getNameForObject(stack.getItem());
            if (id == null) continue;
            destination.add(new Resource(
                "item", id, stack.getItemDamage(), nbtId(stack.getTagCompound()), stack.getDisplayName(),
                Integer.toString(stack.stackSize), "item", chance == null ? null : chance.applyAsInt(index)));
        }
    }

    private static void addFluids(List<Resource> destination, FluidStack[] stacks,
        java.util.function.IntUnaryOperator chance) {
        if (stacks == null) return;
        for (int index = 0; index < stacks.length; index++) {
            FluidStack stack = stacks[index];
            if (stack == null || stack.getFluid() == null) continue;
            destination.add(new Resource(
                "fluid", stack.getFluid().getName(), 0, nbtId(stack.tag), stack.getLocalizedName(),
                Integer.toString(stack.amount), "mB", chance == null ? null : chance.applyAsInt(index)));
        }
    }

    private static String nbtId(NBTTagCompound tag) {
        if (tag == null) return null;
        MessageDigest hash = digest();
        try (DataOutputStream stream = new DataOutputStream(new DigestOutputStream(new OutputStream() {

            @Override
            public void write(int ignored) {}

            @Override
            public void write(byte[] bytes, int offset, int length) {}
        }, hash))) {
            // 列表的通用元素访问只有 removeTag，在独立副本上倒序取元素以保留其顺序和类型。
            writeTag(stream, tag.copy());
        } catch (IOException ex) {
            throw new IllegalStateException("无法转换配方 NBT 标识", ex);
        }
        return hex(hash.digest());
    }

    private static void writeTag(DataOutputStream stream, NBTBase value) throws IOException {
        stream.writeByte(value.getId());
        if (value instanceof NBTTagCompound) {
            NBTTagCompound compound = (NBTTagCompound) value;
            List<String> keys = new ArrayList<>(compound.func_150296_c());
            Collections.sort(keys);
            stream.writeInt(keys.size());
            for (String key : keys) {
                stream.writeUTF(key);
                writeTag(stream, compound.getTag(key));
            }
        } else if (value instanceof NBTTagList) {
            NBTTagList list = (NBTTagList) value;
            stream.writeInt(list.func_150303_d());
            stream.writeInt(list.tagCount());
            for (int i = list.tagCount() - 1; i >= 0; i--) writeTag(stream, list.removeTag(i));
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
