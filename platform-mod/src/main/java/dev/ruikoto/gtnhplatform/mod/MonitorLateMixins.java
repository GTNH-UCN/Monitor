package dev.ruikoto.gtnhplatform.mod;

import java.util.Collections;
import java.util.List;
import java.util.Set;

import com.gtnewhorizon.gtnhmixins.ILateMixinLoader;
import com.gtnewhorizon.gtnhmixins.LateMixin;

import cpw.mods.fml.relauncher.FMLLaunchHandler;

/** GT 类已进入类加载器后注册只读身份注入。 */
@LateMixin
public final class MonitorLateMixins implements ILateMixinLoader {

    @Override
    public String getMixinConfig() {
        return "mixins.gtnhplatformmonitor.gt.json";
    }

    @Override
    public List<String> getMixins(Set<String> loadedMods) {
        return FMLLaunchHandler.side().isServer() && loadedMods.contains("gregtech")
            ? Collections.singletonList("ExistingMachineIdMixin") : Collections.emptyList();
    }
}
