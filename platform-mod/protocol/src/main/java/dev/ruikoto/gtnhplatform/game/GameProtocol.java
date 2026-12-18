package dev.ruikoto.gtnhplatform.game;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.annotations.SerializedName;

/** 游戏线程创建不可变观察。JSON 和压缩只在通信线程处理。 */
public final class GameProtocol {

    private static final Gson JSON = new GsonBuilder().serializeNulls().create();

    private GameProtocol() {}

    public static final class Source {
        public final String serverId;
        public final UUID worldId;
        public final UUID bootId;
        public final String gameBuildId;

        public Source(String serverId, UUID worldId, UUID bootId, String gameBuildId) {
            this.serverId = identifier(serverId);
            this.worldId = Objects.requireNonNull(worldId);
            this.bootId = Objects.requireNonNull(bootId);
            this.gameBuildId = identifier(gameBuildId);
        }

        private JsonObject envelope(long time) {
            JsonObject object = new JsonObject();
            object.addProperty("protocolVersion", 1);
            object.addProperty("serverId", serverId);
            object.addProperty("worldId", worldId.toString());
            object.addProperty("bootId", bootId.toString());
            object.addProperty("gameBuildId", gameBuildId);
            object.addProperty("sourceTime", time);
            return object;
        }
    }

    public enum Availability {
        @SerializedName("loaded") LOADED,
        @SerializedName("unloaded") UNLOADED,
        @SerializedName("removed") REMOVED,
        @SerializedName("unknown") UNKNOWN
    }

    public enum Activity {
        @SerializedName("running") RUNNING,
        @SerializedName("idle") IDLE,
        @SerializedName("blocked") BLOCKED,
        @SerializedName("faulted") FAULTED,
        @SerializedName("not_applicable") NOT_APPLICABLE,
        @SerializedName("unknown") UNKNOWN
    }

    public enum EnergyKind {
        @SerializedName("consumer") CONSUMER,
        @SerializedName("producer") PRODUCER,
        @SerializedName("steam") STEAM,
        @SerializedName("other") OTHER,
        @SerializedName("unknown") UNKNOWN
    }

    public abstract static class Event {
        public final String type;
        public final UUID machineId;
        public final String sequence;
        public final String gameTick;
        public final long observedAt;

        private Event(String type, UUID machineId, long sequence, long gameTick, long observedAt) {
            if (sequence <= 0 || gameTick < 0 || observedAt < 0) {
                throw new IllegalArgumentException("非法事件序号、tick 或观测时刻");
            }
            this.type = type;
            this.machineId = Objects.requireNonNull(machineId);
            this.sequence = Long.toString(sequence);
            this.gameTick = Long.toString(gameTick);
            this.observedAt = observedAt;
        }
    }

    public static final class Snapshot extends Event {
        public final Availability availability;
        public final Activity activity;
        public final EnergyKind energyKind;
        public final String energyPerTick;
        public final Integer voltageTier;
        public final int progress;
        public final int maxProgress;
        public final Boolean formed;
        public final Boolean enabled;

        public Snapshot(UUID machine, long sequence, long tick, long time, Availability availability, Activity activity,
            EnergyKind energyKind, Long energyPerTick, Integer voltageTier, int progress, int maxProgress, Boolean formed,
            Boolean enabled) {
            super("snapshot", machine, sequence, tick, time);
            if ((energyPerTick != null && energyPerTick < 0) || (voltageTier != null && (voltageTier < 0 || voltageTier > 31))
                || progress < 0 || maxProgress < 0) {
                throw new IllegalArgumentException("非法功率、电压或进度");
            }
            this.availability = Objects.requireNonNull(availability);
            this.activity = Objects.requireNonNull(activity);
            this.energyKind = Objects.requireNonNull(energyKind);
            this.energyPerTick = energyPerTick == null ? null : energyPerTick.toString();
            this.voltageTier = voltageTier;
            this.progress = progress;
            this.maxProgress = maxProgress;
            this.formed = formed;
            this.enabled = enabled;
        }
    }

    public static final class Recipe extends Event {
        public final String templateId;
        public final int parallel;
        public final boolean boundary;

        public Recipe(UUID machine, long sequence, long tick, long time, String templateId, int parallel, boolean boundary) {
            super("recipe", machine, sequence, tick, time);
            if (parallel < 0) {
                throw new IllegalArgumentException("非法并行数");
            }
            this.templateId = identifier(templateId);
            this.parallel = parallel;
            this.boundary = boundary;
        }
    }

    public static final class Fault extends Event {
        public final String faultId;
        public final String phase;
        public final String reason;

        public Fault(UUID machine, long sequence, long tick, long time, String faultId, boolean recovered, String reason) {
            super("fault", machine, sequence, tick, time);
            this.faultId = identifier(faultId);
            this.phase = recovered ? "recovered" : "triggered";
            this.reason = Objects.requireNonNull(reason);
        }
    }

    public static final class Coverage {
        public final UUID machineId;
        public final String tickFrom;
        public final String tickTo;

        public Coverage(UUID machineId, long from, long to) {
            requireRange(from, to);
            this.machineId = Objects.requireNonNull(machineId);
            this.tickFrom = Long.toString(from);
            this.tickTo = Long.toString(to);
        }
    }

    public static final class Gap {
        public final String tickFrom;
        public final String tickTo;
        public final String reason;

        public Gap(long from, long to, String reason) {
            requireRange(from, to);
            this.tickFrom = Long.toString(from);
            this.tickTo = Long.toString(to);
            this.reason = identifier(reason);
        }
    }

    public static final class DirectoryEntry {
        public final UUID machineId;
        public final int dimension;
        public final int x;
        public final int y;
        public final int z;
        public final String modelId;
        public final String displayName;
        public final String identity;

        public DirectoryEntry(UUID machineId, int dimension, int x, int y, int z, String modelId, String displayName,
            boolean conflict) {
            this.machineId = Objects.requireNonNull(machineId);
            this.dimension = dimension;
            this.x = x;
            this.y = y;
            this.z = z;
            this.modelId = identifier(modelId);
            this.displayName = Objects.requireNonNull(displayName);
            this.identity = conflict ? "conflict" : "existing";
        }
    }

    /** 一次 tick 的不可变副本。时间窗可含当前读数覆盖的较早样本。 */
    public static final class Frame {
        public final long fromTick;
        public final long toTick;
        public final long sourceTime;
        public final List<Coverage> coverage;
        public final List<Event> events;
        public final List<Gap> gaps;
        public final List<DirectoryEntry> directory;
        public final List<RecipeTemplate> templates;

        public Frame(long fromTick, long toTick, long sourceTime, List<Coverage> coverage, List<Event> events,
            List<Gap> gaps, List<DirectoryEntry> directory) {
            this(fromTick, toTick, sourceTime, coverage, events, gaps, directory, Collections.emptyList());
        }

        /** 配方事件与其模板由观察线程一并交给发送队列。 */
        public Frame(long fromTick, long toTick, long sourceTime, List<Coverage> coverage, List<Event> events,
            List<Gap> gaps, List<DirectoryEntry> directory, List<RecipeTemplate> templates) {
            requireRange(fromTick, toTick);
            this.fromTick = fromTick;
            this.toTick = toTick;
            this.sourceTime = sourceTime;
            this.coverage = copy(coverage, 2048);
            this.events = copy(events, 4096);
            this.gaps = copy(gaps, 1024);
            this.directory = copy(directory, 2048);
            this.templates = copy(templates, 512);
        }
    }

    public static byte[] hello(Source source, long gameTick, long time, boolean first, UUID predecessor, String startProof,
        boolean bindings) {
        JsonObject object = source.envelope(time);
        object.addProperty("gameTick", Long.toString(gameTick));
        JsonArray capabilities = new JsonArray();
        capabilities.add(JSON.toJsonTree("monitor.observe"));
        if (bindings) {
            capabilities.add(JSON.toJsonTree("minecraft.bind"));
        }
        object.add("capabilities", capabilities);
        object.addProperty("purpose", first ? "start" : "observe");
        object.add("predecessorBootId", JSON.toJsonTree(first ? predecessor : null));
        if (first && startProof != null) {
            object.addProperty("startProof", startProof);
        }
        return encode(object);
    }

    public static byte[] batch(Source source, long sequence, Frame frame) {
        JsonObject object = source.envelope(frame.sourceTime);
        object.addProperty("batchSeq", Long.toString(sequence));
        object.addProperty("tickFrom", Long.toString(frame.fromTick));
        object.addProperty("tickTo", Long.toString(frame.toTick));
        object.add("coverage", JSON.toJsonTree(frame.coverage));
        object.add("events", JSON.toJsonTree(frame.events));
        object.add("gaps", JSON.toJsonTree(frame.gaps));
        if (!frame.directory.isEmpty()) {
            object.add("directory", JSON.toJsonTree(frame.directory));
        }
        if (!frame.templates.isEmpty()) {
            JsonArray templates = new JsonArray();
            for (RecipeTemplate template : frame.templates) templates.add(template.toJson());
            object.add("templates", templates);
        }
        return encode(object);
    }

    public static boolean requireHello(byte[] body, UUID bootId) {
        JsonObject hello = parse(body);
        requireProtocol(hello, bootId);
        if (!"current".equals(stringProperty(hello, "status"))
            || !bootId.toString().equals(stringProperty(hello, "activeBootId"))) {
            throw new IllegalArgumentException("当前启动批次未获准采集");
        }
        String identityState = stringProperty(hello, "identityState");
        if (!"ready".equals(identityState) && !"unavailable".equals(identityState)) {
            throw new IllegalArgumentException("身份恢复状态无效");
        }
        return "ready".equals(identityState);
    }

    static byte[] identityRequest(Source source, long time, int limit, String cursor) {
        JsonObject request = source.envelope(time);
        request.addProperty("limit", limit);
        if (cursor != null) {
            request.addProperty("cursor", cursor);
        }
        return encode(request);
    }

    static byte[] bindingReport(Source source, long time, UUID request, UUID player, String challengeCode) {
        JsonObject report = source.envelope(time);
        report.addProperty("requestId", request.toString());
        report.addProperty("playerUuid", player.toString());
        report.addProperty("challengeCode", challengeCode);
        return encode(report);
    }

    public static void requireAck(byte[] body, UUID bootId, long sequence) {
        JsonObject ack = parse(body);
        requireProtocol(ack, bootId);
        String disposition = stringProperty(ack, "disposition");
        if (!Long.toString(sequence).equals(stringProperty(ack, "batchSeq"))
            || (!"accepted".equals(disposition) && !"duplicate".equals(disposition))) {
            throw new IllegalArgumentException("确认未对应已发送的批次");
        }
        JsonElement missing = ack.get("missing");
        if (missing == null || !missing.isJsonArray()) {
            throw new IllegalArgumentException("确认缺少缺序区间");
        }
        for (JsonElement item : missing.getAsJsonArray()) {
            JsonObject range = item.getAsJsonObject();
            long from = Long.parseLong(stringProperty(range, "from"));
            long to = Long.parseLong(stringProperty(range, "to"));
            if (from <= 0 || to <= from) {
                throw new IllegalArgumentException("非法缺序范围");
            }
        }
    }

    static JsonObject parse(byte[] data) {
        // Mod 共用 Minecraft 1.7.10 自带的 Gson，保留 2.2.x API。
        return new JsonParser().parse(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    static byte[] encode(JsonObject document) {
        return JSON.toJson(document).getBytes(StandardCharsets.UTF_8);
    }

    static void requireProtocol(JsonObject document, UUID bootId) {
        JsonElement version = document.get("protocolVersion");
        if (version == null || !version.isJsonPrimitive() || !version.getAsJsonPrimitive().isNumber()
            || !"1".equals(version.getAsString()) || !bootId.toString().equals(stringProperty(document, "bootId"))) {
            throw new IllegalArgumentException("协议版本或启动批次不符");
        }
    }

    static String stringProperty(JsonObject document, String key) {
        JsonElement value = document.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("协议字段类型错误");
        }
        return value.getAsString();
    }

    private static String identifier(String value) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,95}")) {
            throw new IllegalArgumentException("非法协议标识");
        }
        return value;
    }

    private static void requireRange(long from, long to) {
        if (from < 0 || to <= from) {
            throw new IllegalArgumentException("非法 tick 区间");
        }
    }

    private static <T> List<T> copy(List<T> list, int maximum) {
        if (list.size() > maximum) {
            throw new IllegalArgumentException("批次内记录数超限");
        }
        return Collections.unmodifiableList(new ArrayList<>(list));
    }
}
