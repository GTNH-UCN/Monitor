package dev.ruikoto.gtnhmonitor.gt;

import java.util.function.BiConsumer;

import gregtech.api.metatileentity.implementations.MTEMultiBlockBase;
import gregtech.api.util.shutdown.ShutDownReason;

/** 游戏线程上的多方块停机观察入口。观察器只能在回调期间读取游戏对象。 */
public final class GregTechObservations {

    private static BiConsumer<MTEMultiBlockBase, ShutDownReason> shutdownObserver;

    private GregTechObservations() {}

    /** 在游戏线程设置监听器。停服时传入 null 停止观察。 */
    public static void observeShutdowns(BiConsumer<MTEMultiBlockBase, ShutDownReason> observer) {
        shutdownObserver = observer;
    }

    /** 仅在 GregTech 完成原有停机逻辑后，在游戏线程调用。 */
    public static void onShutdown(MTEMultiBlockBase machine, ShutDownReason reason) {
        if (shutdownObserver != null) {
            shutdownObserver.accept(machine, reason);
        }
    }
}
