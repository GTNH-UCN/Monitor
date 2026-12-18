package dev.ruikoto.gtnhplatform.mod;

import java.util.function.BooleanSupplier;

import gregtech.api.logic.ProcessingLogic;
import gregtech.api.metatileentity.implementations.MTEMultiBlockBase;
import gregtech.api.util.GTRecipe;
import gregtech.api.util.ParallelHelper;
import gregtech.common.tileentities.machines.multi.MTEDistillationTower;
import gregtech.common.tileentities.machines.multi.MTEVacuumFreezer;

/** 将 GT 多方块的候选仅关联到同线程上当前这次控制器检查。 */
public final class MultiBlockRecipeObservation {

    private static final ThreadLocal<Attempt> ATTEMPT = new ThreadLocal<>();

    private MultiBlockRecipeObservation() {}

    /** 原检查恰好调用一次，只有它确认成功才发送配方提交或缺口。 */
    public static boolean observe(MTEMultiBlockBase machine, ProcessingLogic logic, BooleanSupplier original) {
        Class<?> controller = machine.getClass();
        // 这两种原版控制器直接采用 ProcessingLogic 的物料结果。
        boolean supported = (controller == MTEVacuumFreezer.class || controller == MTEDistillationTower.class)
            && logic != null && logic.getClass() == ProcessingLogic.class && !machine.isBatchModeEnabled();
        Attempt previous = ATTEMPT.get();
        Attempt current = new Attempt(supported ? logic : null);
        ATTEMPT.set(current);
        boolean success;
        try {
            success = original.getAsBoolean();
        } finally {
            if (previous == null) ATTEMPT.remove();
            else ATTEMPT.set(previous);
        }
        if (success) {
            boolean confirmed = current.recipe != null && !current.ambiguous
                && machine.mOutputItems == logic.getOutputItems() && machine.mOutputFluids == logic.getOutputFluids();
            GameMonitorMod.observeMultiRecipe(machine, confirmed ? current.recipe : null, confirmed ? current.parallels : 0);
        }
        return success;
    }

    /** 在普通逻辑成功应用配方时读取已经算出的并行数。 */
    public static void applied(ProcessingLogic logic, GTRecipe recipe, ParallelHelper helper) {
        Attempt current = ATTEMPT.get();
        if (current == null || current.logic != logic) return;
        if (current.recipe != null || helper.getClass() != ParallelHelper.class || helper.getDurationMultiplierDouble() != 1) {
            current.ambiguous = true;
            return;
        }
        int parallels = logic.getCurrentParallels();
        if (parallels <= 0 || parallels != helper.getCurrentParallel()) {
            current.ambiguous = true;
            return;
        }
        current.recipe = recipe;
        current.parallels = parallels;
    }

    private static final class Attempt {
        final ProcessingLogic logic;
        GTRecipe recipe;
        int parallels;
        boolean ambiguous;

        Attempt(ProcessingLogic logic) {
            this.logic = logic;
        }
    }
}
