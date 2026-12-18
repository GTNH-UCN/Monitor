package dev.ruikoto.gtnhplatform.mod;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTBase.NBTPrimitive;
import net.minecraft.nbt.NBTTagByte;
import net.minecraft.nbt.NBTTagByteArray;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagDouble;
import net.minecraft.nbt.NBTTagFloat;
import net.minecraft.nbt.NBTTagInt;
import net.minecraft.nbt.NBTTagIntArray;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagLong;
import net.minecraft.nbt.NBTTagShort;
import net.minecraft.nbt.NBTTagString;

import appeng.util.item.AESharedNBT;
import cpw.mods.fml.relauncher.ReflectionHelper;

/** 按精确类型读取 AE 已共享的 NBT。整个过程只产生有界摘要。 */
final class AeTagDigest {

    private static final int BYTE_LIMIT = 16 * 1024;
    private static final int NODE_LIMIT = 128;
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private final Field listField = ReflectionHelper.findField(NBTTagList.class, "tagList", "field_74747_a");
    private final MessageDigest hash;

    AeTagDigest() {
        try {
            hash = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("本机不支持 SHA-256", failure);
        }
    }

    String of(AESharedNBT root, long deadline) throws ReflectiveOperationException, IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            write(root, output, deadline, 0, new int[] { NODE_LIMIT });
        }
        byte[] digest = hash.digest(bytes.toByteArray());
        char[] result = new char[digest.length * 2];
        for (int i = 0; i < digest.length; i++) {
            result[2 * i] = HEX[digest[i] >>> 4 & 15];
            result[2 * i + 1] = HEX[digest[i] & 15];
        }
        return new String(result);
    }

    private void write(NBTBase tag, DataOutputStream output, long deadline, int depth, int[] remaining)
        throws ReflectiveOperationException, IOException {
        if (depth > 16 || --remaining[0] < 0 || System.nanoTime() >= deadline) throw new IOException("AE NBT 扫描超限");
        Class<?> type = tag.getClass();
        if (type == AESharedNBT.class || type == NBTTagCompound.class) {
            output.writeByte(10);
            NBTTagCompound map = (NBTTagCompound) tag;
            Set<String> fields = map.func_150296_c();
            if (fields.size() > remaining[0]) throw new IOException("AE NBT 键数超限");
            List<String> keys = new ArrayList<>(fields);
            Collections.sort(keys);
            output.writeInt(keys.size());
            for (String key : keys) {
                text(output, key);
                write(map.getTag(key), output, deadline, depth + 1, remaining);
            }
        } else if (type == NBTTagList.class) {
            output.writeByte(9);
            NBTTagList list = (NBTTagList) tag;
            List<?> records = (List<?>) listField.get(list);
            if (records.size() > remaining[0]) throw new IOException("AE NBT 列表超限");
            output.writeByte(list.func_150303_d());
            output.writeInt(records.size());
            for (Object entry : records) write((NBTBase) entry, output, deadline, depth + 1, remaining);
        } else if (type == NBTTagByteArray.class) {
            output.writeByte(7);
            byte[] array = ((NBTTagByteArray) tag).func_150292_c();
            if (array.length > BYTE_LIMIT) throw new IOException("AE NBT 数组超限");
            output.writeInt(array.length);
            output.write(array);
        } else if (type == NBTTagIntArray.class) {
            output.writeByte(11);
            int[] array = ((NBTTagIntArray) tag).func_150302_c();
            if (array.length > BYTE_LIMIT / 4) throw new IOException("AE NBT 数组超限");
            output.writeInt(array.length);
            for (int entry : array) output.writeInt(entry);
        } else if (type == NBTTagString.class) {
            output.writeByte(8);
            text(output, ((NBTTagString) tag).func_150285_a_());
        } else if (type == NBTTagByte.class || type == NBTTagShort.class || type == NBTTagInt.class || type == NBTTagLong.class) {
            output.writeByte(tag.getId());
            output.writeLong(((NBTPrimitive) tag).func_150291_c());
        } else if (type == NBTTagFloat.class) {
            output.writeByte(5);
            output.writeInt(Float.floatToRawIntBits(((NBTPrimitive) tag).func_150288_h()));
        } else if (type == NBTTagDouble.class) {
            output.writeByte(6);
            output.writeLong(Double.doubleToRawLongBits(((NBTPrimitive) tag).func_150286_g()));
        } else {
            throw new IOException("AE NBT 类型不在已核验范围");
        }
        if (output.size() > BYTE_LIMIT) throw new IOException("AE NBT 编码超限");
    }

    private static void text(DataOutputStream output, String value) throws IOException {
        if (value.length() > 1024) throw new IOException("AE NBT 字符串超限");
        output.writeUTF(value);
    }
}
