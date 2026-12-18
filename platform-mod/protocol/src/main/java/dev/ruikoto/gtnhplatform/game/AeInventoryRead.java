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

    /** 物品保留原始 meta。流体用 mB 计数且无 meta。NBT 摘要由可信快照提供者取得。 */
    public static final class Entry {

        public final String registryId;
        public final Unit unit;
        public final Integer metadata;
        public final String nbtSha256;
        public final long quantity;
        public final boolean craftable;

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
        }
    }

    /** 由调用方从同一时点取得的分离数据，不持有游戏物料、网格或可变缓存引用。 */
    public static final class Snapshot {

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
            for (Entry entry : entries) copy.add(Objects.requireNonNull(entry));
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
