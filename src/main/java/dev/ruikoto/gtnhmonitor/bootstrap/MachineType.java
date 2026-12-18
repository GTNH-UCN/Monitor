package dev.ruikoto.gtnhmonitor.bootstrap;

import java.util.regex.Pattern;

import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.EnergyKind;

/** 从注册表生成的能耗分类，保留精确型号的翻译键，供原有显示与规则使用。 */
final class MachineType {

    private static final String PREFIX = "gt.blockmachines.";
    private static final Pattern TIER = Pattern.compile("\\.tier\\.[0-9]+$");

    final String localNameKey;
    final String key;
    final String name;
    final String modelName;
    private final String adapter;

    MachineType(int metaId, String localNameKey, String adapter) {
        this(metaId, localNameKey, adapter, null);
    }

    MachineType(int metaId, String localNameKey, String adapter, String modelName) {
        this.localNameKey = localNameKey;
        this.modelName = modelName;
        this.adapter = adapter;
        String family = family(localNameKey, adapter);
        name = label(family);
        key = name == null ? "meta:" + metaId : family;
    }

    /** GT5u 单方块按正值耗电，多方块负值耗电、正值发电；蒸汽采集已换算为 mB/t。 */
    String consumption(MachineSnapshot machine) {
        if (machine.availability != MachineSnapshot.Availability.LOADED
            || machine.activity != MachineSnapshot.Activity.RUNNING || machine.energyPerTick == null) return null;
        long value = machine.energyPerTick;
        if (machine.energyKind == EnergyKind.STEAM) return value >= 0 ? Long.toString(value) : null;
        if (machine.energyKind != EnergyKind.EU) return null;
        return electricConsumption(value);
    }

    String electricConsumption(long value) {
        if ("basic".equals(adapter)) return Long.toString(Math.max(0L, value));
        if (!"multiblock".equals(adapter)) return null;
        // 直接去符号保留 Long.MIN_VALUE 的完整幅值。
        return value < 0 ? Long.toString(value).substring(1) : "0";
    }

    private static String family(String raw, String adapter) {
        if (raw == null || !raw.startsWith(PREFIX) || !raw.endsWith(".name")) return "";
        String id = raw.substring(PREFIX.length(), raw.length() - ".name".length());
        if ("basic".equals(adapter)) {
            // 部分 GT++、BW 和蒸汽系列把等级放在中间或直接接在注册名末尾。
            if (id.matches("pollutioncleaner\\.(0[2-9]|10)\\.tier\\.single")) return "pollutioncleaner";
            if (id.matches("basicmachine\\.seismicprospector\\.0[4-7]")) return "basicmachine.seismicprospector";
            if (id.matches("bw\\.biolab(hv|ev|iv|luv|zpm|uv|uhv|uev|uiv|umv)")) return "bw.biolab";
            if (id.startsWith("bronzemachine.") || id.startsWith("hpmachine.")) {
                return "steam" + id.substring(id.indexOf('.'));
            }
            String family = TIER.matcher(id).replaceFirst("");
            if (family.equals("rockbreaker")) return "basicmachine.rockbreaker";
            if (family.equals("advancedmachine.dehydrator")) return "machine.dehydrator";
            return family;
        }
        // 只合并已确认的控制器系列，避免误将同工艺的大机器和小机器归为一类。
        if ("multiblock".equals(adapter)) {
            if (id.matches("fusioncomputer\\.tier\\.(0[6-9]|10)")) return "fusioncomputer";
            if (id.matches("largefusioncomputer[1-5]")) return "largefusioncomputer";
            if (id.matches("he_(pump|turbine)_(lv|mv|hv|ev|iv|luv|zpm|uv)")) return id.substring(0, id.lastIndexOf('_'));
            if (id.matches("multimachine\\.(oil|ore)drill[1-4]|voidminer[1-3]|projectmodule(assembler|miner|pump)t[1-3]"
                + "|namespaceapiaryt[1-4]|multimachine\\.fuelcellmk[12]")) return id.substring(0, id.length() - 1);
            if (id.matches("multimachine\\.airfilter\\.0[1-3]")) return "multimachine.airfilter";
        }
        return "";
    }

    // 统一中文名称与语言包、当前电压和用户重命名无关。未核实的注册键保留型号边界。
    private static String label(String family) {
        switch (family) {
            case "basicmachine.alloysmelter": return "合金炉";
            case "basicmachine.assembler": return "组装机";
            case "basicmachine.bender": return "卷板机";
            case "basicmachine.canner": return "装罐机";
            case "basicmachine.compressor": return "压缩机";
            case "basicmachine.cutter": return "板材切割机";
            case "basicmachine.e_furnace": return "电炉";
            case "basicmachine.extractor": return "提取机";
            case "basicmachine.extruder": return "压模机";
            case "basicmachine.lathe": return "车床";
            case "basicmachine.macerator": return "研磨机";
            case "basicmachine.microwave": return "微波炉";
            case "basicmachine.printer": return "打印机";
            case "basicmachine.recycler": return "回收机";
            case "basicmachine.scanner": return "扫描仪";
            case "basicmachine.wiremill": return "线材轧机";
            case "basicmachine.centrifuge": return "离心机";
            case "basicmachine.electrolyzer": return "电解机";
            case "basicmachine.thermalcentrifuge": return "热力离心机";
            case "basicmachine.orewasher": return "洗矿厂";
            case "basicmachine.boxinator": return "打包机";
            case "basicmachine.unboxinator": return "解包机";
            case "basicmachine.chemicalreactor": return "化学反应釜";
            case "basicmachine.fluidcanner": return "流体灌装机";
            case "basicmachine.rockbreaker": return "碎石机";
            case "basicmachine.massfab": return "质量发生器";
            case "basicmachine.amplifab": return "UU增幅液生产器";
            case "basicmachine.replicator": return "复制机";
            case "basicmachine.brewery": return "酿造室";
            case "basicmachine.fermenter": return "发酵槽";
            case "basicmachine.fluidextractor": return "流体提取机";
            case "basicmachine.fluidsolidifier": return "流体固化器";
            case "basicmachine.distillery": return "蒸馏室";
            case "basicmachine.chemicalbath": return "化学浸洗机";
            case "basicmachine.polarizer": return "两极磁化机";
            case "basicmachine.electromagneticseparator": return "电磁离析机";
            case "basicmachine.autoclave": return "高压釜";
            case "basicmachine.mixer": return "搅拌机";
            case "basicmachine.laserengraver": return "精密激光蚀刻机";
            case "basicmachine.press": return "冲压机床";
            case "basicmachine.hammer": return "锻造锤";
            case "basicmachine.fluidheater": return "流体加热器";
            case "basicmachine.sifter": return "筛选机";
            case "basicmachine.arcfurnace": return "电弧炉";
            case "basicmachine.plasmaarcfurnace": return "等离子电弧炉";
            case "basicmachine.e_oven": return "电烤炉";
            case "basicmachine.miner": return "采矿机";
            case "basicmachine.pump": return "泵";
            case "basicmachine.seismicprospector": return "地震勘探仪";
            case "basicmachine.circuitassembler": return "电路组装机";
            case "basicmachine.industrialapiary": return "工业蜂箱";
            case "basicmachine.betterjukebox": return "电动唱片机";
            case "basicmachine.seedgenerator": return "种子生成器";
            case "basicmachine.cropbreeder": return "作物培育机";
            case "basicmachine.cropgeneextractor": return "作物基因提取器";
            case "basicmachine.cropsynthesizer": return "作物合成器";
            case "steam.furnace": return "蒸汽熔炉";
            case "steam.macerator": return "蒸汽研磨机";
            case "steam.extractor": return "蒸汽提取机";
            case "steam.hammer": return "蒸汽锻造锤";
            case "steam.compressor": return "蒸汽压缩机";
            case "steam.alloysmelter": return "蒸汽合金炉";
            case "pollutioncleaner": return "污染清洗机";
            case "machine.dehydrator": return "脱水机";
            case "fix.name.remover": return "去命名器";
            case "bw.biolab": return "生物实验室";
            case "creative_debug_scanner": return "创造Debug扫描仪";
            case "gt.icecreammachine": return "冰淇淋机";
            case "simplewasher.01": return "简易洗矿池";
            case "rpu": return "反应堆处理单元";
            case "coldtrap": return "冷阱";
            case "chisel": return "自动雕刻机";
            case "framer": return "抽屉成型机";
            case "fusioncomputer": return "聚变控制电脑";
            case "largefusioncomputer": return "紧凑型聚变控制电脑";
            case "he_pump": return "水力泵";
            case "he_turbine": return "水力涡轮机";
            case "multimachine.oildrill": return "流体钻机";
            case "multimachine.oredrill": return "矿石钻机";
            case "multimachine.airfilter": return "电动空气过滤器";
            case "multimachine.fuelcellmk": return "固体氧化物燃料电池";
            case "voidminer": return "虚空采矿机";
            case "projectmoduleassemblert": return "太空组装模块";
            case "projectmoduleminert": return "太空采矿模块";
            case "projectmodulepumpt": return "太空泵模块";
            case "namespaceapiaryt": return "太空蜂箱模块";
            default: return null;
        }
    }
}
