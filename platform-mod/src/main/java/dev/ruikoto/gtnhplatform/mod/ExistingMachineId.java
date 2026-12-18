package dev.ruikoto.gtnhplatform.mod;

import java.util.UUID;

/** 既有存档标识的只读访问接口。缺失时返回 null。 */
public interface ExistingMachineId {
    UUID gtnhplatform$existingMachineId();
}
