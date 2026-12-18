package dev.ruikoto.gtnhplatform.game;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.ruikoto.gtnhplatform.game.GameProtocol.Event;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Fault;

/** 仅在游戏线程保存已排队的单方块供能故障，用相同故障 ID 表示恢复。 */
public final class BasicDrainFaults {

    private final Map<UUID, String> active = new HashMap<>();

    /** 无状态变化时返回空，成功扣能只恢复已经观察到的故障。 */
    public String transition(UUID machine, boolean steam, boolean success) {
        String previous = active.get(machine);
        if (success) {
            return previous;
        }
        if (previous != null) {
            return null;
        }
        return steam ? "steam_supply_loss" : "electric_power_loss";
    }

    /** 事件进入当前批次后才更新；整个批次拒绝时按相反顺序撤回变化。 */
    public void apply(UUID machine, String faultId, boolean recovered) {
        if (recovered) {
            active.remove(machine);
        } else {
            active.put(machine, faultId);
        }
    }

    /** 发送队列拒绝整批时，按观察发生的反向顺序撤回故障变化。 */
    public void rollback(List<Event> events) {
        for (int i = events.size() - 1; i >= 0; i--) {
            if (events.get(i) instanceof Fault) {
                Fault fault = (Fault) events.get(i);
                apply(fault.machineId, fault.faultId, "triggered".equals(fault.phase));
            }
        }
    }
}
