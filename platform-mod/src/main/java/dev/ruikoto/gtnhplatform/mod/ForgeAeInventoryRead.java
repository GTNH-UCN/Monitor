package dev.ruikoto.gtnhplatform.mod;

import java.util.Optional;
import java.util.UUID;

import appeng.api.networking.IGrid;
import appeng.me.Grid;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Grant;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Network;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Snapshot;

/** AE2 ABI 入口，仅接受调用方已观察的网格。正式 Mod 当前未安装此入口。 */
public final class ForgeAeInventoryRead {

    private final Thread gameThread = Thread.currentThread();
    private final AeInventoryRead reader;

    public ForgeAeInventoryRead() {
        this(false);
    }

    /** 应在游戏线程创建。启用仍需要每次调用提供已授权的正向证据。 */
    public ForgeAeInventoryRead(boolean enabled) {
        reader = new AeInventoryRead(enabled);
    }

    /** 只核对 rv3-beta-1104-GTNH 原版 Grid 的既有 UUID。异型网格及未知观察返回空。 */
    public Optional<Snapshot> read(Network current, UUID onlinePlayer, Grant grant, Snapshot snapshot, long now,
        IGrid observedGrid) {
        if (Thread.currentThread() != gameThread) return Optional.empty();
        // 审阅版 Grid.getId() 只读实例字段。其他实现的 getter 行为没有此保证。
        return reader.read(current, onlinePlayer, grant, snapshot, now,
            () -> observedGrid != null && observedGrid.getClass() == Grid.class ? observedGrid.getId() : null);
    }
}
