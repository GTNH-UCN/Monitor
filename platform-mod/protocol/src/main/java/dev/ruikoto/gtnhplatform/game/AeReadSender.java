package dev.ruikoto.gtnhplatform.game;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonPrimitive;

import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Entry;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.PatternOption;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.PatternSlot;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Snapshot;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Unit;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Source;

/** 使用现有游戏 mTLS 客户端。只读库存队列与监控和模拟订单独立。 */
public final class AeReadSender implements AutoCloseable {

    private static final int CONFIG_LIMIT = 128 * 1024;
    private final Thread gameThread = Thread.currentThread();
    private final Thread worker;
    private final Source source;
    private final Path config;
    private final CaptureSender.Transport transport;
    private final BooleanSupplier connected;
    private final Consumer<String> diagnostic;
    private final ArrayBlockingQueue<Report> queue = new ArrayBlockingQueue<>(AeReadEnrollment.MAX_ENROLLMENTS);
    private volatile List<AeReadEnrollment> enrolled = Collections.emptyList();
    private volatile boolean running = true;
    private boolean configWarning;
    private boolean transportWarning;
    private long sequence;

    public AeReadSender(Source source, Path config, CaptureSender.Transport transport, BooleanSupplier connected,
        Consumer<String> diagnostic) {
        if (!config.isAbsolute() || !config.getFileName().toString().endsWith(".json")) {
            throw new IllegalArgumentException("AE 读配置须为本机 JSON 文件的绝对路径");
        }
        this.source = source;
        this.config = config;
        this.transport = transport;
        this.connected = connected;
        this.diagnostic = diagnostic;
        worker = new Thread(this::run, "gtnh-platform-ae-read-uplink");
        worker.setDaemon(true);
        worker.start();
    }

    /** 只在当前启动的游戏通道就绪时提供已解析的正向许可。 */
    public List<AeReadEnrollment> enrollments() {
        return running && connected.getAsBoolean() ? enrolled : Collections.emptyList();
    }

    /** 只从游戏线程传递分离的完整证据。空样本表示当前不可用。 */
    public boolean offer(AeReadEnrollment enrollment, List<UUID> readers, Snapshot snapshot, long observedAt) {
        if (Thread.currentThread() != gameThread) throw new IllegalStateException("AE 库存只能从游戏线程上报");
        if (!running || enrollment.discoverIdentity || !connected.getAsBoolean() || readers.size() > AeReadEnrollment.MAX_READERS
            || !enrollment.readers.containsAll(readers) || readers.size() != new HashSet<>(readers).size()
            || snapshot != null && (!snapshot.complete || !enrollment.network.matches(snapshot.network)
                || snapshot.observedAt != observedAt || snapshot.entries.size() > AeReadEnrollment.MAX_ITEMS)) return false;
        return queue.offer(new Report(enrollment, new ArrayList<>(readers), snapshot, observedAt));
    }

    private void run() {
        long reloadAt = System.nanoTime();
        try {
            while (running) {
                long now = System.nanoTime();
                if (now - reloadAt >= 0) {
                    refresh();
                    reloadAt = now + TimeUnit.SECONDS.toNanos(1);
                }
                Report report = queue.poll(100, TimeUnit.MILLISECONDS);
                if (report != null && running && connected.getAsBoolean()) send(report);
            }
        } catch (InterruptedException shutdown) {
            Thread.currentThread().interrupt();
        }
    }

    private void refresh() {
        try {
            if (!Files.isRegularFile(config, LinkOption.NOFOLLOW_LINKS)) throw new IOException("AE 配置不存在");
            try (InputStream stream = Files.newInputStream(config, LinkOption.NOFOLLOW_LINKS)) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int length;
                while ((length = stream.read(buffer)) != -1) {
                    if (output.size() + length > CONFIG_LIMIT) throw new IOException("AE 配置超限");
                    output.write(buffer, 0, length);
                }
                enrolled = AeReadEnrollment.parse(output.toByteArray(), source);
            }
            configWarning = false;
        } catch (IOException | IllegalArgumentException | IllegalStateException | JsonParseException failure) {
            enrolled = Collections.emptyList();
            if (!configWarning) diagnostic.accept("AE 读配置缺失、无效或等待本次启动的明确登记");
            configWarning = true;
        }
    }

    private void send(Report report) {
        if (enrolled.stream().noneMatch(report.enrollment::samePolicy)) return;
        long now = System.currentTimeMillis();
        if (report.observedAt > now || now - report.observedAt >= AeReadEnrollment.FRESH_MILLIS) return;
        long next = ++sequence;
        boolean ready = report.snapshot != null && report.enrollment.expiresAt > now && !report.readers.isEmpty();
        byte[] body = encodeBounded(report.enrollment, next, report.observedAt, ready ? report.readers : Collections.emptyList(),
            ready ? report.snapshot : null);
        try {
            if (transport.post(WireClient.Route.AE_READ_SNAPSHOT, body, false).status != 204) {
                throw new IOException("AE 读投影未接纳");
            }
            transportWarning = false;
        } catch (IOException failure) {
            if (!transportWarning) diagnostic.accept("AE 库存本次未上报，等待新观察");
            transportWarning = true;
        }
    }

    static byte[] encodeBounded(AeReadEnrollment enrollment, long sequence, long observedAt, List<UUID> readers, Snapshot snapshot) {
        byte[] body = encode(enrollment, sequence, observedAt, readers, snapshot, true);
        if (body.length <= AeReadEnrollment.MAX_BODY_BYTES) return body;
        byte[] inventory = encode(enrollment, sequence, observedAt, readers, snapshot, false);
        return inventory.length <= AeReadEnrollment.MAX_BODY_BYTES ? inventory
            : encode(enrollment, sequence, observedAt, Collections.emptyList(), null, false);
    }

    private static byte[] encode(AeReadEnrollment enrollment, long sequence, long observedAt, List<UUID> readers, Snapshot snapshot,
        boolean includePatterns) {
        JsonObject body = new JsonObject();
        Source source = enrollment.network.source;
        body.addProperty("protocolVersion", 1);
        body.addProperty("serverId", source.serverId);
        body.addProperty("worldId", source.worldId.toString());
        body.addProperty("bootId", source.bootId.toString());
        body.addProperty("gameBuildId", source.gameBuildId);
        body.addProperty("networkId", enrollment.network.registeredId.toString());
        body.addProperty("generation", Long.toString(enrollment.network.generation));
        body.addProperty("gridId", enrollment.network.gridId.toString());
        body.addProperty("accessPoint", enrollment.network.accessPoint);
        body.addProperty("policyRevision", enrollment.policyRevision);
        body.addProperty("sequence", Long.toString(sequence));
        body.addProperty("observedAt", observedAt);
        body.addProperty("status", snapshot == null ? "unavailable" : "ready");
        JsonArray owners = new JsonArray();
        JsonArray items = new JsonArray();
        if (snapshot != null) {
            for (UUID reader : readers) owners.add(new JsonPrimitive(reader.toString()));
            for (Entry entry : snapshot.entries) {
                JsonObject slot = material(entry);
                slot.addProperty("craftable", entry.craftable);
                if (includePatterns && entry.craftable) {
                    slot.addProperty("patternDetailsStatus", entry.patternDetailsStatus.wire);
                    JsonArray options = new JsonArray();
                    for (PatternOption option : entry.patterns) {
                        JsonObject pattern = new JsonObject();
                        pattern.addProperty("crafting", option.crafting);
                        pattern.addProperty("substitutions", option.substitutions);
                        pattern.add("inputs", patternSlots(option.inputs));
                        pattern.add("outputs", patternSlots(option.outputs));
                        options.add(pattern);
                    }
                    slot.add("patterns", options);
                }
                items.add(slot);
            }
        }
        body.add("readers", owners);
        body.add("items", items);
        return GameProtocol.encode(body);
    }

    private static JsonObject material(Entry entry) {
        JsonObject value = new JsonObject();
        value.addProperty("registryId", entry.registryId);
        if (entry.metadata == null) value.add("metadata", JsonNull.INSTANCE);
        else value.addProperty("metadata", entry.metadata);
        if (entry.nbtSha256 == null) value.add("nbtHash", JsonNull.INSTANCE);
        else value.addProperty("nbtHash", entry.nbtSha256);
        value.addProperty("unit", entry.unit == Unit.ITEM ? "item" : "mB");
        value.addProperty("quantity", Long.toString(entry.quantity));
        return value;
    }

    private static JsonArray patternSlots(List<PatternSlot> slots) {
        JsonArray result = new JsonArray();
        for (PatternSlot slot : slots) {
            JsonObject value = material(slot.material);
            value.addProperty("slot", slot.slot);
            result.add(value);
        }
        return result;
    }

    @Override
    public void close() {
        running = false;
        worker.interrupt();
    }

    private static final class Report {

        final AeReadEnrollment enrollment;
        final List<UUID> readers;
        final Snapshot snapshot;
        final long observedAt;

        Report(AeReadEnrollment enrollment, List<UUID> readers, Snapshot snapshot, long observedAt) {
            this.enrollment = enrollment;
            this.readers = readers;
            this.snapshot = snapshot;
            this.observedAt = observedAt;
        }
    }
}
