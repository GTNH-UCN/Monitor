package dev.ruikoto.gtnhmonitor.gt;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import gregtech.api.interfaces.metatileentity.IMetaTileEntity;
import gregtech.api.interfaces.tileentity.IGregTechTileEntity;
import gregtech.api.logic.ProcessingLogic;
import gregtech.api.metatileentity.BaseMetaTileEntity;
import gregtech.api.metatileentity.implementations.MTEBasicMachine;
import gregtech.api.metatileentity.implementations.MTEMultiBlockBase;
import gregtech.api.util.GTRecipe;
import gregtech.api.util.shutdown.ShutDownReason;

/** GT 注入回调集中在游戏线程上读取，由 MachineTracker 拥有生命周期。 */
public final class GregTechObservations {

    private static final Logger LOG = LogManager.getLogger("GTNH Monitor");
    private static volatile MachineTracker observer;
    private static Candidate candidate;
    private static long lastErrorAt;

    private GregTechObservations() {}

    static void install(MachineTracker tracker) {
        observer = tracker;
        candidate = null;
        lastErrorAt = 0;
    }

    public static void onValidate(BaseMetaTileEntity tile) {
        dispatch(tracker -> tracker.validate(tile));
    }

    public static void onInvalidate(BaseMetaTileEntity tile) {
        dispatch(tracker -> tracker.invalidate(tile));
    }

    public static void onBasicEnergy(MTEBasicMachine machine, boolean success) {
        // 运行中的每台单方块每 tick 都会经过此处，直接调用，避免为每次成功扣能创建捕获对象。
        MachineTracker tracker = observer;
        if (tracker == null || !tracker.onServerThread()) return;
        long start = System.nanoTime();
        try {
            tracker.basicEnergy(machine, success);
        } catch (RuntimeException ex) {
            report(ex);
        } finally {
            tracker.recordHookTime(System.nanoTime() - start);
        }
    }

    public static void onSteamUsage(MTEMultiBlockBase machine, int amount) {
        dispatch(tracker -> tracker.steamUsage(machine, amount));
    }

    public static void onMultiProgress(IGregTechTileEntity tile) {
        dispatch(tracker -> tracker.multiProgress(tile));
    }

    public static void onShutdown(MTEMultiBlockBase machine, ShutDownReason reason) {
        dispatch(tracker -> tracker.shutdown(machine, reason));
    }

    public static void onRecipeCommitted(IMetaTileEntity machine, GTRecipe recipe) {
        dispatch(tracker -> tracker.committed(machine.getBaseMetaTileEntity(), recipe, 1));
    }

    public static boolean observeMultiCommit(MTEMultiBlockBase machine, ProcessingLogic logic,
        BooleanSupplier original) {
        MachineTracker tracker = observer;
        if (tracker == null || !tracker.onServerThread()) return original.getAsBoolean();
        Candidate previous = candidate;
        Candidate current = new Candidate(logic);
        candidate = current;
        boolean committed;
        try {
            committed = original.getAsBoolean();
        } finally {
            candidate = previous;
        }
        if (committed) {
            dispatch(currentTracker -> currentTracker.committed(machine.getBaseMetaTileEntity(), current.recipe,
                current.parallel));
        }
        return committed;
    }

    public static void onMultiCandidate(ProcessingLogic logic, GTRecipe recipe) {
        MachineTracker tracker = observer;
        if (tracker != null && tracker.onServerThread() && candidate != null && candidate.logic == logic) {
            candidate.recipe = recipe;
            candidate.parallel = logic.getCurrentParallels();
        }
    }

    private static void dispatch(Consumer<MachineTracker> action) {
        MachineTracker tracker = observer;
        if (tracker == null || !tracker.onServerThread()) return;
        long start = System.nanoTime();
        try {
            action.accept(tracker);
        } catch (RuntimeException ex) {
            report(ex);
        } finally {
            tracker.recordHookTime(System.nanoTime() - start);
        }
    }

    static void report(RuntimeException error) {
        long now = System.currentTimeMillis();
        if (now - lastErrorAt >= 30_000 || now < lastErrorAt) {
            lastErrorAt = now;
            LOG.error("机器监控观察失败，本次采集已跳过", error);
        }
    }

    private static final class Candidate {

        final ProcessingLogic logic;
        GTRecipe recipe;
        int parallel;

        Candidate(ProcessingLogic logic) {
            this.logic = logic;
        }
    }
}
