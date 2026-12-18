package dev.ruikoto.gtnhplatform.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import appeng.me.Grid;
import appeng.me.GridNode;
import dev.ruikoto.gtnhplatform.mod.AeGridRevision;

@Mixin(value = Grid.class, remap = false)
public abstract class AeGridRevisionMixin implements AeGridRevision {

    @Unique private long gtnhplatform$revision;

    @Inject(method = {"add(Lappeng/me/GridNode;)V", "remove(Lappeng/me/GridNode;)V"}, at = @At("HEAD"), require = 2, allow = 2)
    private void gtnhplatform$memberChanged(GridNode node, CallbackInfo callback) {
        gtnhplatform$revision++;
    }

    @Override
    public long gtnhplatform$topologyRevision() {
        return gtnhplatform$revision;
    }
}
