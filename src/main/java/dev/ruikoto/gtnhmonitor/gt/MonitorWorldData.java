package dev.ruikoto.gtnhmonitor.gt;

import java.util.UUID;

import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.WorldSavedData;
import net.minecraft.world.WorldServer;

/** 存在主世界中的监控标识，所有维度使用同一个 worldId。 */
public final class MonitorWorldData extends WorldSavedData {

    private static final String NAME = "gtnhmonitor_world";
    private UUID id;

    public MonitorWorldData(String name) {
        super(name);
    }

    static UUID getOrCreate(WorldServer overworld) {
        MonitorWorldData data = (MonitorWorldData) overworld.loadItemData(MonitorWorldData.class, NAME);
        if (data == null) {
            data = new MonitorWorldData(NAME);
            overworld.setItemData(NAME, data);
        }
        if (data.id == null) {
            data.id = UUID.randomUUID();
            data.markDirty();
        }
        return data.id;
    }

    @Override
    public void readFromNBT(NBTTagCompound tag) {
        if (tag.hasKey("most", 4) && tag.hasKey("least", 4)) {
            id = new UUID(tag.getLong("most"), tag.getLong("least"));
        }
    }

    @Override
    public void writeToNBT(NBTTagCompound tag) {
        if (id != null) {
            tag.setLong("most", id.getMostSignificantBits());
            tag.setLong("least", id.getLeastSignificantBits());
        }
    }
}
