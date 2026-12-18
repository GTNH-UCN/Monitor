package dev.ruikoto.gtnhplatform.mod;

/** 当前游戏线程可以读取一次已成功刷新且仍干净的库存缓存。 */
public interface AeMonitorReadState {

    /** 仅当此线程已经成功刷新库存，且缓存没有失效或锁定时返回真。 */
    boolean gtnhplatform$isReadable();
}
