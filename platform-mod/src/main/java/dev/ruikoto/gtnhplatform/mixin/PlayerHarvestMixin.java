package dev.ruikoto.gtnhplatform.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;

import dev.ruikoto.gtnhplatform.mod.GameMonitorMod;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.management.ItemInWorldManager;
import net.minecraft.world.World;
import net.minecraftforge.common.util.FakePlayer;

@Mixin(ItemInWorldManager.class)
public abstract class PlayerHarvestMixin {

    @Shadow private World theWorld;
    @Shadow private EntityPlayerMP thisPlayerMP;

    @Inject(method = "tryHarvestBlock", at = @At("HEAD"), require = 1)
    private void gtnhplatform$beforeHarvest(int x, int y, int z, CallbackInfoReturnable<Boolean> callback,
        @Share("gtnhplatform$harvest") LocalRef<Runnable> evidence) {
        if (thisPlayerMP != null && !(thisPlayerMP instanceof FakePlayer)) {
            evidence.set(GameMonitorMod.capturePlayerHarvest(theWorld, x, y, z));
        }
    }

    @Inject(method = "tryHarvestBlock", at = @At("RETURN"), require = 1)
    private void gtnhplatform$afterHarvest(int x, int y, int z, CallbackInfoReturnable<Boolean> callback,
        @Share("gtnhplatform$harvest") LocalRef<Runnable> evidence) {
        Runnable confirmation = evidence.get();
        if (callback.getReturnValueZ() && confirmation != null) confirmation.run();
    }
}
