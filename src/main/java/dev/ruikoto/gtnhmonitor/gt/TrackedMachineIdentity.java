package dev.ruikoto.gtnhmonitor.gt;

import java.util.UUID;

/** GregTech 世界 TileEntity 持有的监控 UUID。 */
public interface TrackedMachineIdentity {

    UUID gtnhmonitor$getId();

    void gtnhmonitor$setId(UUID id);
}
