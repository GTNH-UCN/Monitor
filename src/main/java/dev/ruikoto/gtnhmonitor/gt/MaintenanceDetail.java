package dev.ruikoto.gtnhmonitor.gt;

import java.util.ArrayList;
import java.util.List;

/** 多方块 6 项维护位的工具明细格式化与识别工具（无 Minecraft / GT 类依赖，便于单元测试与复用）。 */
public final class MaintenanceDetail {

    private static final String MISSING_PREFIX = "缺 ";
    private static final String FALLBACK_DETAIL = "需维护（状态异常）";

    private MaintenanceDetail() {}

    /** 按 GT5u 6 项维护位格式化当前缺失的工具清单。 */
    public static String format(boolean wrench, boolean screwdriver, boolean softMallet,
        boolean hardHammer, boolean solderingTool, boolean crowbar) {
        List<String> missing = new ArrayList<>(6);
        if (!wrench) missing.add("扳手");
        if (!screwdriver) missing.add("螺丝刀");
        if (!softMallet) missing.add("软锤");
        if (!hardHammer) missing.add("锤子");
        if (!solderingTool) missing.add("焊锡");
        if (!crowbar) missing.add("撬棍");
        if (missing.isEmpty()) return FALLBACK_DETAIL;
        return MISSING_PREFIX + missing.size() + " 项：" + String.join("、", missing);
    }

    /** 判断故障原因文本是否属于本模块生成的中文维护工具明细。 */
    public static boolean isToolDetail(String reason) {
        return reason != null && (reason.startsWith(MISSING_PREFIX) || reason.startsWith("需维护"));
    }
}
