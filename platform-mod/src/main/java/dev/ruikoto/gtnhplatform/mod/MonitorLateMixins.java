package dev.ruikoto.gtnhplatform.mod;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import com.gtnewhorizon.gtnhmixins.ILateMixinLoader;
import com.gtnewhorizon.gtnhmixins.LateMixin;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.ModContainer;
import cpw.mods.fml.relauncher.FMLLaunchHandler;

/** GT 类已进入类加载器后注册只读身份与运行观察注入。 */
@LateMixin
public final class MonitorLateMixins implements ILateMixinLoader {

    @Override
    public String getMixinConfig() {
        return "mixins.gtnhplatformmonitor.gt.json";
    }

    @Override
    public List<String> getMixins(Set<String> loadedMods) {
        if (!FMLLaunchHandler.side().isServer() || !loadedMods.contains("gregtech")) return Collections.emptyList();
        List<String> selected = new ArrayList<>(Arrays.asList("ExistingMachineIdMixin", "BasicMachineDrainMixin",
            "BasicMachineRecipeMixin", "MultiBlockRecipeMixin", "ProcessingRecipeMixin"));
        if (loadedMods.contains("appliedenergistics2") && System.getenv("GTNH_PLATFORM_AE_READ_CONFIG") != null
            && "true".equals(System.getenv("GTNH_PLATFORM_OBSERVATION")) && supportedAe()) {
            selected.add("AeGridRevisionMixin");
            selected.add("AeMonitorReadStateMixin");
        }
        return selected;
    }

    static boolean supportedAe() {
        ModContainer ae = Loader.instance().getIndexedModList().get("appliedenergistics2");
        return ae != null && ForgeAeSnapshot.SUPPORTED_AE.equals(ae.getVersion());
    }
}
