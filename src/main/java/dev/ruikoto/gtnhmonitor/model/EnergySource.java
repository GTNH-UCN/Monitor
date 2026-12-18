package dev.ruikoto.gtnhmonitor.model;

/** 存储线程只读的 GT 耗电分类与当前运行周期的游戏时钟。 */
public interface EnergySource {

    String typeKey(int metaId);

    /** GT 的原始带符号读数转换为非负 EU/t，无法判定时返回 null。 */
    String consumption(int metaId, long energyPerTick);

    /** 返回指定 10 秒边界前已完成的 tick 序号，超出时钟窗口时返回 -1。 */
    long boundaryTick(long boundaryMs);
}
