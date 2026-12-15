package dev.ruikoto.gtnhmonitor.gt;

import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;

/**
 * 每个世界独立的身份索引。后台线程从已核对的快照构造，发布后仅由游戏线程修改。
 * 尚未加载的原位置也保留 UUID 的所有权，避免先加载的复制品占用原机身份。
 */
public final class MachineIdentityIndex {

    // 精确保留已加载和未加载的机器。退役 UUID 不再逐个持有，固定 512 KiB 位图只会保守拒绝陌生标识。
    private static final int RETIRED_BITS = 1 << 22;
    private final Set<UUID> reserved = new HashSet<>();
    private final BitSet retired = new BitSet(RETIRED_BITS);
    private int retiredBits;
    private final Map<Integer, Map<Long, Map<Integer, MachineSnapshot>>> pending = new HashMap<>();
    private volatile long recovered;
    private volatile long conflicts;
    private volatile long awaiting;

    public MachineIdentityIndex(Collection<MachineSnapshot> restored, Collection<UUID> retiredIds) {
        for (UUID retiredId : retiredIds) retire(retiredId);
        UUID world = null;
        for (MachineSnapshot snapshot : restored) {
            if (world == null) world = snapshot.worldId;
            if (!world.equals(snapshot.worldId)) throw new IllegalArgumentException("机器身份索引不能跨世界");
            if (snapshot.availability == MachineSnapshot.Availability.REMOVED) retire(snapshot.machineId);
            else remember(snapshot);
        }
    }

    public long recoveredCount() { return recovered; }

    public long conflictCount() { return conflicts; }

    public long pendingCount() { return awaiting; }

    int reservedCount() { return reserved.size(); }

    void retire(UUID id) {
        reserved.remove(id);
        probeRetired(id, true);
    }

    // 双重散列。位图半满后拒绝没有位置证据的外来 UUID，已知原位置的匹配不经过这个判定。
    private boolean probeRetired(UUID id, boolean write) {
        if (retiredBits >= RETIRED_BITS / 2) return true;
        long a = id.getMostSignificantBits();
        long b = id.getLeastSignificantBits();
        int index = Long.hashCode(a ^ Long.rotateLeft(b, 13));
        int step = Long.hashCode(b ^ Long.rotateLeft(a, 17)) | 1;
        for (int i = 0; i < 4; i++, index += step) {
            int bit = index & (RETIRED_BITS - 1);
            if (retired.get(bit)) continue;
            if (!write) return false;
            retired.set(bit);
            retiredBits++;
        }
        return true;
    }

    private static long chunkKey(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }

    private static int offset(int x, int y, int z) {
        return (y << 8) | ((z & 15) << 4) | (x & 15);
    }

    /** 区块卸载不结束机器生命周期。 */
    void remember(MachineSnapshot snapshot) {
        Map<Integer, MachineSnapshot> chunk = pending.computeIfAbsent(snapshot.dimension, key -> new HashMap<>())
            .computeIfAbsent(chunkKey(snapshot.x >> 4, snapshot.z >> 4), key -> new HashMap<>());
        int offset = offset(snapshot.x, snapshot.y, snapshot.z);
        MachineSnapshot previous = chunk.get(offset);
        if (previous == null) awaiting++;
        else if (previous.observedAt > snapshot.observedAt) return;
        else if (!previous.machineId.equals(snapshot.machineId)) retire(previous.machineId);
        reserved.add(snapshot.machineId);
        chunk.put(offset, snapshot);
    }

    MachineSnapshot[] candidates(int dimension, int chunkX, int chunkZ) {
        Map<Long, Map<Integer, MachineSnapshot>> chunks = pending.get(dimension);
        if (chunks == null) return null;
        Map<Integer, MachineSnapshot> chunk = chunks.get(chunkKey(chunkX, chunkZ));
        return chunk == null ? null : chunk.values().toArray(new MachineSnapshot[0]);
    }

    MachineSnapshot pendingAt(int dimension, int x, int y, int z) {
        Map<Long, Map<Integer, MachineSnapshot>> chunks = pending.get(dimension);
        if (chunks == null) return null;
        Map<Integer, MachineSnapshot> chunk = chunks.get(chunkKey(x >> 4, z >> 4));
        return chunk == null ? null : chunk.get(offset(x, y, z));
    }

    void forget(MachineSnapshot snapshot) {
        if (take(snapshot)) retire(snapshot.machineId);
    }

    private boolean take(MachineSnapshot snapshot) {
        Map<Long, Map<Integer, MachineSnapshot>> chunks = pending.get(snapshot.dimension);
        if (chunks == null) return false;
        long key = chunkKey(snapshot.x >> 4, snapshot.z >> 4);
        Map<Integer, MachineSnapshot> chunk = chunks.get(key);
        if (chunk == null || !chunk.remove(offset(snapshot.x, snapshot.y, snapshot.z), snapshot)) return false;
        awaiting--;
        if (chunk.isEmpty()) chunks.remove(key);
        if (chunks.isEmpty()) pending.remove(snapshot.dimension);
        return true;
    }

    /** 冲突 UUID 不得复活已拆除的机器。身份改变时由后台持久化层关联可继承的历史。 */
    UUID claim(UUID stored, int dimension, int x, int y, int z, int metaId) {
        MachineSnapshot previous = pendingAt(dimension, x, y, z);
        if (previous != null) take(previous);
        boolean matches = previous != null && previous.metaId == metaId;
        if (stored != null) {
            if (matches && stored.equals(previous.machineId)) return stored;
            if (!probeRetired(stored, false) && reserved.add(stored)) {
                if (previous != null) retire(previous.machineId);
                return stored;
            }
            conflicts++;
        }
        if (matches) {
            recovered++;
            return previous.machineId;
        }
        if (previous != null) retire(previous.machineId);
        UUID fresh;
        do {
            fresh = UUID.randomUUID();
        } while (!reserved.add(fresh));
        return fresh;
    }
}
