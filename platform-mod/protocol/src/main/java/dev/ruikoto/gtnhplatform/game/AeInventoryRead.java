package dev.ruikoto.gtnhplatform.game;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import dev.ruikoto.gtnhplatform.game.GameProtocol.Source;

/** 核对已给出的可信库存证据，不获取网络权限或读取游戏状态。 */
public final class AeInventoryRead {

    private static final long MAX_AGE_MILLIS = 15_000;
    private static final UUID EMPTY_UUID = new UUID(0, 0);
    private static final Pattern TAG_DIGEST = Pattern.compile("[0-9a-f]{64}");
    private final boolean enabled;

    public AeInventoryRead() {
        this(false);
    }

    public AeInventoryRead(boolean enabled) {
        this.enabled = enabled;
    }

    /** 读许可、当前网络和快照须属于同一登记接入点与实例代次。 */
    public static final class Network {

        public final Source source;
        public final UUID registeredId;
        public final String accessPoint;
        public final UUID gridId;
        public final long generation;

        public Network(Source source, UUID registeredId, String accessPoint, UUID gridId, long generation) {
            this.source = Objects.requireNonNull(source);
            requireId(source.worldId);
            requireId(source.bootId);
            this.registeredId = requireId(registeredId);
            this.gridId = requireId(gridId);
            this.accessPoint = requireText(accessPoint);
            if (generation <= 0) throw new IllegalArgumentException("网络代次必须为正数");
            this.generation = generation;
        }

        boolean matches(Network other) {
            return registeredId.equals(other.registeredId) && accessPoint.equals(other.accessPoint)
                && gridId.equals(other.gridId) && generation == other.generation
                && source.serverId.equals(other.source.serverId) && source.worldId.equals(other.source.worldId)
                && source.bootId.equals(other.source.bootId) && source.gameBuildId.equals(other.source.gameBuildId);
        }
    }

    /** 由调用方在游戏读策略和平台授权都通过后提供。失效时应撤回此许可。 */
    public static final class Grant {

        public final Network network;
        public final UUID player;
        public final long issuedAt;
        public final long expiresAt;

        public Grant(Network network, UUID player, long issuedAt, long expiresAt) {
            this.network = Objects.requireNonNull(network);
            this.player = requireId(player);
            if (issuedAt < 0 || expiresAt <= issuedAt) throw new IllegalArgumentException("读许可有效期无效");
            this.issuedAt = issuedAt;
            this.expiresAt = expiresAt;
        }
    }

    public enum Unit { ITEM, MILLIBUCKET }

    /** 样板详情相对于一次已观察的 AE 输出索引的完整程度。 */
    public enum PatternDetailsStatus {
        COMPLETE("complete"), PARTIAL("partial"), UNAVAILABLE("unavailable");

        final String wire;

        PatternDetailsStatus(String wire) {
            this.wire = wire;
        }
    }

    /** 样板预存数组中的非空槽，slot 保留原始下标。 */
    public static final class PatternSlot {
        public final int slot;
        public final Entry material;

        public PatternSlot(int slot, Entry material) {
            if (slot < 0 || slot > 255 || material.quantity <= 0) throw new IllegalArgumentException("样板槽位或数量无效");
            this.slot = slot;
            this.material = material;
        }
    }

    /** 从原样板数组分离的一份替代方案，包含任意副产物。 */
    public static final class PatternOption {
        public static final int MAX_SLOTS = 16;
        public final boolean crafting;
        public final boolean substitutions;
        public final List<PatternSlot> inputs;
        public final List<PatternSlot> outputs;

        public PatternOption(boolean crafting, boolean substitutions, List<PatternSlot> inputs, List<PatternSlot> outputs) {
            this.crafting = crafting;
            this.substitutions = substitutions;
            this.inputs = copySlots(inputs);
            this.outputs = copySlots(outputs);
            if (this.inputs.isEmpty() || this.outputs.isEmpty()) throw new IllegalArgumentException("样板必须有输入和输出");
        }

        private static List<PatternSlot> copySlots(List<PatternSlot> slots) {
            if (slots.size() > MAX_SLOTS) throw new IllegalArgumentException("样板槽位超限");
            int previous = -1;
            for (PatternSlot slot : slots) {
                if (slot.slot <= previous) throw new IllegalArgumentException("样板槽位顺序无效");
                previous = slot.slot;
            }
            return Collections.unmodifiableList(new ArrayList<>(slots));
        }
    }

    /** 物品保留原始 meta。流体用 mB 计数且无 meta。NBT 摘要由可信快照提供者取得。 */
    public static final class Entry {

        public static final int MAX_PATTERNS = 2;
        public final String registryId;
        public final Unit unit;
        public final Integer metadata;
        public final String nbtSha256;
        public final long quantity;
        public final boolean craftable;
        public final PatternDetailsStatus patternDetailsStatus;
        public final List<PatternOption> patterns;

        public Entry(String registryId, Unit unit, Integer metadata, String nbtSha256, long quantity) {
            this(registryId, unit, metadata, nbtSha256, quantity, false);
        }

        public Entry(String registryId, Unit unit, Integer metadata, String nbtSha256, long quantity, boolean craftable) {
            this.registryId = requireText(registryId);
            this.unit = Objects.requireNonNull(unit);
            if ((unit == Unit.ITEM) != (metadata != null) || quantity < 0
                || nbtSha256 != null && !TAG_DIGEST.matcher(nbtSha256).matches()) {
                throw new IllegalArgumentException("库存单位、meta、精确摘要或数量无效");
            }
            this.metadata = metadata;
            this.nbtSha256 = nbtSha256;
            this.quantity = quantity;
            this.craftable = craftable;
            this.patternDetailsStatus = PatternDetailsStatus.UNAVAILABLE;
            this.patterns = Collections.emptyList();
        }

        private Entry(Entry stock, PatternDetailsStatus status, List<PatternOption> patterns) {
            if (!stock.craftable || status == PatternDetailsStatus.UNAVAILABLE || patterns.isEmpty() || patterns.size() > MAX_PATTERNS) {
                throw new IllegalArgumentException("样板详情状态或数量无效");
            }
            this.registryId = stock.registryId;
            this.unit = stock.unit;
            this.metadata = stock.metadata;
            this.nbtSha256 = stock.nbtSha256;
            this.quantity = stock.quantity;
            this.craftable = true;
            this.patternDetailsStatus = Objects.requireNonNull(status);
            this.patterns = Collections.unmodifiableList(new ArrayList<>(patterns));
        }

        /** 返回同一库存条目附上有界的样板观察，原条目仍可独立发送。 */
        public Entry withPatterns(PatternDetailsStatus status, List<PatternOption> patterns) {
            return new Entry(this, status, patterns);
        }
    }

    /** 由调用方从同一时点取得的分离数据，不持有游戏物料、网格或可变缓存引用。 */
    public static final class Snapshot {

        public static final int MAX_PATTERNS = 32;
        public final Network network;
        public final long observedAt;
        public final boolean complete;
        public final List<Entry> entries;

        public Snapshot(Network network, long observedAt, boolean complete, List<Entry> entries) {
            this.network = Objects.requireNonNull(network);
            if (observedAt < 0) throw new IllegalArgumentException("库存观测时刻无效");
            this.observedAt = observedAt;
            this.complete = complete;
            List<Entry> copy = new ArrayList<>(entries.size());
            int patterns = 0;
            for (Entry entry : entries) {
                patterns += entry.patterns.size();
                if (patterns > MAX_PATTERNS) throw new IllegalArgumentException("快照样板数超限");
                copy.add(entry);
            }
            this.entries = Collections.unmodifiableList(copy);
        }
    }

    /** 玩家须为本次请求在游戏线程确认在线的本人。仅在证据齐备时读取既有网格的实例标识。 */
    public Optional<Snapshot> read(Network current, UUID onlinePlayer, Grant grant, Snapshot snapshot, long now,
        Supplier<UUID> observedGridId) {
        if (!enabled || current == null || grant == null || snapshot == null || now < grant.issuedAt
            || now >= grant.expiresAt || !grant.player.equals(onlinePlayer) || !current.matches(grant.network)
            || !current.matches(snapshot.network) || !snapshot.complete || snapshot.observedAt > now
            || now - snapshot.observedAt >= MAX_AGE_MILLIS || observedGridId == null) {
            return Optional.empty();
        }
        return current.gridId.equals(observedGridId.get()) ? Optional.of(snapshot) : Optional.empty();
    }

    private static UUID requireId(UUID value) {
        if (value == null || EMPTY_UUID.equals(value)) throw new IllegalArgumentException("无效的身份标识");
        return value;
    }

    private static String requireText(String value) {
        if (value == null || value.trim().isEmpty() || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("空白或包含控制字符的登记标识");
        }
        return value;
    }
}
