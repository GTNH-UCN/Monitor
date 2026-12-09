package dev.ruikoto.gtnhmonitor.qq;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

import dev.ruikoto.gtnhmonitor.model.FaultObservation;

/** QQ 网关凭据和投递策略。不要把这个对象直接序列化到网页或日志。 */
public final class QqConfig {

    public enum Route {
        DISABLED,
        GROUP_ONLY,
        PRIVATE_ONLY,
        ONLINE_PRIVATE_FALLBACK_GROUP,
        PRIVATE_AND_GROUP
    }

    public final boolean enabled;
    public final String appId;
    final String clientSecret;
    public final String serverName;
    public final Route route;
    public final int cooldownSeconds;
    public final int aggregateWindowSeconds;
    public final boolean sendRecovery;
    public final int botMessagesPerMinute;
    public final int targetMessagesPerMinute;
    public final Set<FaultObservation.Kind> allowedFaultKinds;
    public final int queueMaxAgeMinutes;

    public QqConfig(boolean enabled, String appId, String clientSecret, String serverName, Route route,
        int cooldownSeconds, int aggregateWindowSeconds, boolean sendRecovery, int botMessagesPerMinute,
        int targetMessagesPerMinute, Set<FaultObservation.Kind> allowedFaultKinds, int queueMaxAgeMinutes) {
        if (enabled && (appId == null || !appId.matches("[0-9]{4,32}") || clientSecret == null
            || clientSecret.trim().isEmpty() || clientSecret.length() > 512)) {
            throw new IllegalArgumentException("启用 QQ 需要有效的 AppID 和客户端密钥");
        }
        this.enabled = enabled;
        this.appId = appId;
        this.clientSecret = clientSecret;
        if (serverName == null || serverName.trim().isEmpty() || serverName.length() > 80) {
            throw new IllegalArgumentException("QQ 通知服务器名必须包含 1 到 80 个字符");
        }
        this.serverName = serverName;
        this.route = Objects.requireNonNull(route);
        this.cooldownSeconds = range(cooldownSeconds, 1, 86400, "重复故障冷却");
        this.aggregateWindowSeconds = range(aggregateWindowSeconds, 0, 120, "故障合并窗口");
        this.sendRecovery = sendRecovery;
        this.botMessagesPerMinute = range(botMessagesPerMinute, 1, 30, "机器人每分钟投递数量");
        this.targetMessagesPerMinute = range(targetMessagesPerMinute, 1, 20, "目标每分钟投递数量");
        this.queueMaxAgeMinutes = range(queueMaxAgeMinutes, 1, 120, "投递排队时间");
        if (this.aggregateWindowSeconds >= this.queueMaxAgeMinutes * 60) {
            throw new IllegalArgumentException("故障合并窗口必须短于投递排队时间");
        }
        EnumSet<FaultObservation.Kind> kinds = EnumSet.noneOf(FaultObservation.Kind.class);
        kinds.addAll(allowedFaultKinds);
        this.allowedFaultKinds = Collections.unmodifiableSet(kinds);
    }

    public static QqConfig disabled() {
        return new QqConfig(
            false,
            null,
            null,
            "GTNH",
            Route.ONLINE_PRIVATE_FALLBACK_GROUP,
            600,
            10,
            true,
            20,
            10,
            EnumSet.of(FaultObservation.Kind.ELECTRIC_POWER_LOSS, FaultObservation.Kind.STEAM_SUPPLY_LOSS),
            30);
    }

    public boolean notificationsEnabled() {
        return enabled && route != Route.DISABLED;
    }

    boolean sameCredentials(QqConfig other) {
        return enabled == other.enabled && Objects.equals(appId, other.appId)
            && Objects.equals(clientSecret, other.clientSecret);
    }

    private static int range(int value, int minimum, int maximum, String label) {
        if (value < minimum || value > maximum) {
            throw new IllegalArgumentException(label + "超出允许范围");
        }
        return value;
    }
}
