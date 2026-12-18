package dev.ruikoto.gtnhplatform.game;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/** 可跨线程发送的配方模板，只保存已核实的槽位。 */
public final class RecipeTemplate {

    /** 单次提交携带的模板受此上限约束，保持批次可发送。 */
    public static final int MAX_SLOTS = 32;
    private static final Pattern REGISTRY_NAME = Pattern.compile("[A-Za-z0-9_./:-]{1,192}");
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    public final String templateId;
    private final List<Slot> inputs;
    private final List<Slot> outputs;

    public RecipeTemplate(List<Slot> inputs, List<Slot> outputs) {
        if (inputs.size() + outputs.size() > MAX_SLOTS || outputs.isEmpty()) {
            throw new IllegalArgumentException("配方模板超出槽位限制或缺少产物");
        }
        this.inputs = Collections.unmodifiableList(new ArrayList<>(inputs));
        this.outputs = Collections.unmodifiableList(new ArrayList<>(outputs));
        StringBuilder content = new StringBuilder("gt-template-v1|");
        append(content, this.inputs, true);
        append(content, this.outputs, false);
        templateId = fingerprint(content.toString());
    }

    private static void append(StringBuilder content, List<Slot> slots, boolean ingredient) {
        content.append(slots.size()).append('|');
        for (Slot slot : slots) {
            content.append(slot.kind).append('|').append(slot.registryId).append('|').append(slot.meta).append('|')
                .append(slot.amount).append('|').append(ingredient && slot.consumed).append('|').append(slot.chance).append('|');
        }
    }

    private static String fingerprint(String content) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte value : bytes) {
                hex.append(HEX[(value & 0xff) >>> 4]).append(HEX[value & 0x0f]);
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("无法计算配方模板标识", ex);
        }
    }

    JsonObject toJson() {
        JsonObject object = new JsonObject();
        object.addProperty("templateId", templateId);
        object.add("inputs", encodeSlots(inputs, true));
        object.add("outputs", encodeSlots(outputs, false));
        return object;
    }

    private static JsonArray encodeSlots(List<Slot> slots, boolean ingredient) {
        JsonArray rows = new JsonArray();
        for (Slot slot : slots) {
            JsonObject row = new JsonObject();
            row.addProperty("kind", slot.kind);
            row.addProperty("registryId", slot.registryId);
            row.addProperty("meta", slot.meta);
            row.addProperty("amount", Integer.toString(slot.amount));
            row.addProperty("unit", slot.meta == null ? "mB" : "item");
            row.addProperty("chancePer10000", slot.chance);
            if (ingredient) row.addProperty("consumed", slot.consumed);
            rows.add(row);
        }
        return rows;
    }

    /** 物品使用确切的 metadata，流体没有 metadata。 */
    public static final class Slot {
        private final String kind;
        private final String registryId;
        private final Integer meta;
        private final int amount;
        private final boolean consumed;
        private final int chance;

        private Slot(String kind, String registryId, Integer meta, int amount, boolean consumed, int chance) {
            if (registryId == null || !REGISTRY_NAME.matcher(registryId).matches() || amount <= 0
                || chance < 0 || chance > 10000) {
                throw new IllegalArgumentException("配方槽位的注册身份、数量或概率无效");
            }
            this.kind = kind;
            this.registryId = registryId;
            this.meta = meta;
            this.amount = amount;
            this.consumed = consumed;
            this.chance = chance;
        }

        public static Slot item(String registryId, int meta, int amount, boolean consumed, int chance) {
            if (meta == 32767) throw new IllegalArgumentException("物品槽位使用通配元数据");
            return new Slot("item", registryId, meta, amount, consumed, chance);
        }

        public static Slot fluid(String registryId, int amount, int chance) {
            return new Slot("fluid", registryId, null, amount, true, chance);
        }
    }
}
