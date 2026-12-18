package dev.ruikoto.gtnhplatform.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import appeng.api.storage.data.IAEStack;
import appeng.api.storage.data.IItemList;
import appeng.me.cache.NetworkMonitor;
import dev.ruikoto.gtnhplatform.mod.AeMonitorReadState;

@Mixin(value = NetworkMonitor.class, remap = false)
public abstract class AeMonitorReadStateMixin<T extends IAEStack<T>> implements AeMonitorReadState {

    @Shadow private boolean hasChanged;
    @Shadow private volatile boolean locked;
    @Unique private volatile Thread gtnhplatform$refreshedOn;

    @WrapMethod(method = "getStorageList()Lappeng/api/storage/data/IItemList;", require = 1, allow = 1)
    private IItemList<T> gtnhplatform$watchRefresh(Operation<IItemList<T>> original) {
        if (!hasChanged) return original.call();
        gtnhplatform$refreshedOn = null;
        boolean unlocked = !locked;
        IItemList<T> result = original.call();
        if (unlocked && !hasChanged && !locked) gtnhplatform$refreshedOn = Thread.currentThread();
        return result;
    }

    @Override
    public boolean gtnhplatform$isReadable() {
        return gtnhplatform$refreshedOn == Thread.currentThread() && !hasChanged && !locked;
    }
}
