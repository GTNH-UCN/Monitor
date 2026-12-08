package dev.ruikoto.gtnhmonitor.gt;

/** 用实际控制器上的处理器区分通用配方与旧式加工路径。 */
public interface MultiBlockRecipeAccess {

    boolean gtnhmonitor$usesProcessingLogic();
}
