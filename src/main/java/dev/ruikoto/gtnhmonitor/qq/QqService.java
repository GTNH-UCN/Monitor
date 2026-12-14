package dev.ruikoto.gtnhmonitor.qq;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonObject;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import dev.ruikoto.gtnhmonitor.qq.QqTransport.SendResult;
import dev.ruikoto.gtnhmonitor.qq.QqTransport.Target;
import dev.ruikoto.gtnhmonitor.storage.ActivityLog;

/** 管理 QQ 网关、玩家绑定及故障投递。在独立后台线程推进网络操作。 */
public final class QqService implements AutoCloseable {

    private static final Logger LOG = LogManager.getLogger("GTNH Monitor QQ");
    private static final Pattern COMMAND = Pattern.compile("^/(绑定群|绑定)\\s+([A-Za-z0-9_-]{24})$");
    private static final Pattern GROUP_MENTION = Pattern.compile("<@[A-Za-z0-9_-]{4,256}>");
    /** 真实服务端控制台签发群登记码时使用的保留标识。 */
    public static final UUID CONSOLE_OWNER = new UUID(0, 0);

    /** 从 QQ 线程调度到监控数据库的单写线程。回调中不得等待 QQ 线程。 */
    public interface Storage {

        <T> T execute(QqStore.Transaction<T> transaction) throws Exception;
    }

    public static final class Health {

        public final boolean enabled;
        public final boolean gatewayReady;
        public final String route;
        public final boolean notificationsEnabled;
        public final long queued;
        public final long droppedFaults;
        public final long unknownDeliveries;
        public final String state;

        private Health(boolean enabled, boolean gatewayReady, String route, boolean notificationsEnabled, long queued,
            long droppedFaults, long unknownDeliveries, String state) {
            this.enabled = enabled;
            this.gatewayReady = gatewayReady;
            this.route = route;
            this.notificationsEnabled = notificationsEnabled;
            this.queued = queued;
            this.droppedFaults = droppedFaults;
            this.unknownDeliveries = unknownDeliveries;
            this.state = state;
        }
    }

    public static final class TestResult {

        public final String state;
        public final String platformCode;
        public final String traceId;

        private TestResult(SendResult result) {
            this.state = result.state.name();
            this.platformCode = result.platformCode;
            this.traceId = result.traceId;
        }
    }

    private final Storage storage;
    private final Supplier<Set<UUID>> onlinePlayers;
    private final QqStore.MuteCheck mute;
    private final Predicate<UUID> groupCodeIssuer;
    private final LongSupplier time;
    private final Function<QqConfig, QqTransport> transports;
    private final ScheduledThreadPoolExecutor worker;
    private final ArrayBlockingQueue<Command<?>> commands = new ArrayBlockingQueue<>(64);
    private final ArrayDeque<Reply> replies = new ArrayDeque<>();
    private final CompletableFuture<Void> stopped = new CompletableFuture<>();
    private final AtomicLong droppedFaults = new AtomicLong();
    private final Object configurationLock = new Object();
    private volatile QqConfig config = QqConfig.disabled();
    private volatile QqConfig desiredConfig = config;
    private volatile long configurationVersion;
    private boolean cancelNotifications;
    private volatile boolean faultSendingEnabled;
    private volatile Health health = new Health(false, false, "disabled", false, 0, 0, 0, "QQ 已停用");
    private volatile boolean closing;
    private QqTransport transport;
    private QqGateway gateway;
    private QqStore.Work resultWork;
    private SendResult sendResult;
    private long nextStatus;
    private long pending;
    private long unknown;
    private boolean claimInterrupted;

    public QqService(Storage storage, Supplier<Set<UUID>> onlinePlayers, QqStore.MuteCheck mute,
        Predicate<UUID> groupCodeIssuer) {
        this(storage, onlinePlayers, mute, groupCodeIssuer, System::currentTimeMillis, QqApiClient::new);
    }

    QqService(Storage storage, Supplier<Set<UUID>> onlinePlayers, QqStore.MuteCheck mute,
        Predicate<UUID> groupCodeIssuer, LongSupplier time, Function<QqConfig, QqTransport> transports) {
        this.storage = Objects.requireNonNull(storage);
        this.onlinePlayers = Objects.requireNonNull(onlinePlayers);
        this.mute = Objects.requireNonNull(mute);
        this.groupCodeIssuer = Objects.requireNonNull(groupCodeIssuer);
        this.time = Objects.requireNonNull(time);
        this.transports = Objects.requireNonNull(transports);
        worker = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "GTNH Monitor QQ");
            thread.setDaemon(true);
            return thread;
        });
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(true);
        worker.scheduleWithFixedDelay(this::tick, 0, 250, TimeUnit.MILLISECONDS);
    }

    /** 应用已接受的配置。返回 false 表示它已被更新的配置取代。 */
    public CompletableFuture<Boolean> configure(QqConfig candidate) {
        Objects.requireNonNull(candidate);
        long version;
        boolean cancel;
        synchronized (configurationLock) {
            if (candidate != desiredConfig) return CompletableFuture.completedFuture(false);
            version = configurationVersion;
            cancel = cancelNotifications;
        }
        return submit(() -> {
            if (version != configurationVersion) return false;
            QqConfig previous = config;
            boolean credentialsChanged = !previous.sameCredentials(candidate);
            if (resultWork != null) flushResult(time.getAsLong());
            boolean updated = storage.execute(connection -> {
                if (version != configurationVersion) return false;
                return QqStore.inTransaction(connection, tx -> {
                    QqStore.initialize(tx);
                    if (claimInterrupted && previous.appId != null) {
                        QqStore.releaseUnsentClaim(tx, previous.appId, time.getAsLong());
                    }
                    if (previous.appId == null) {
                        QqStore.cancelPendingOtherAccounts(tx, cancel ? null : candidate.appId);
                    } else if (cancel || !Objects.equals(previous.appId, candidate.appId)) {
                        QqStore.recoverInterrupted(tx, previous.appId);
                        QqStore.cancelPending(tx, previous.appId);
                    }
                    if (candidate.appId != null) {
                        QqStore.recoverInterrupted(tx, candidate.appId);
                        if (cancel && previous.appId != null && !previous.appId.equals(candidate.appId)) {
                            QqStore.cancelPending(tx, candidate.appId);
                        }
                    }
                    return true;
                });
            });
            if (!updated) return false;
            claimInterrupted = false;
            if (version != configurationVersion) return false;
            boolean replaceGateway = credentialsChanged
                || (candidate.enabled && (gateway == null || gateway.failedPermanently()));
            QqTransport nextTransport = replaceGateway && candidate.enabled ? transports.apply(candidate) : null;
            QqGateway oldGateway = null;
            synchronized (configurationLock) {
                // 单写线程可在数据库操作和网关构造期间接受新配置，发布时必须重新检查。
                if (version != configurationVersion || closing) return false;
                if (replaceGateway) {
                    oldGateway = gateway;
                    transport = nextTransport;
                    gateway = nextTransport == null ? null : new QqGateway(nextTransport,
                        new AccountPersistence(candidate.appId));
                    replies.clear();
                }
                config = candidate;
                faultSendingEnabled = candidate.notificationsEnabled();
                cancelNotifications = false;
            }
            if (oldGateway != null) oldGateway.close();
            pending = 0;
            nextStatus = 0;
            publish(null);
            return true;
        });
    }

    /** 在候选配置仍等待后台应用时，禁止旧凭据或已停用的策略继续新投递。 */
    public void fenceConfiguration(QqConfig candidate) {
        Objects.requireNonNull(candidate);
        synchronized (configurationLock) {
            if (candidate == desiredConfig) return;
            if (!candidate.notificationsEnabled()) cancelNotifications = true;
            if (!candidate.notificationsEnabled() || !config.sameCredentials(candidate)) faultSendingEnabled = false;
            desiredConfig = candidate;
            configurationVersion++;
        }
    }

    /** 使用现有故障写入事务同步登记通知。此方法不会等待网络或 QQ 线程。 */
    public void recordFault(Connection connection, QqFault fault) throws SQLException {
        QqConfig current;
        boolean allowSending;
        synchronized (configurationLock) {
            current = config;
            allowSending = faultSendingEnabled;
        }
        if (!QqStore.recordFault(connection, current, fault, time.getAsLong(), allowSending)) {
            droppedFaults.incrementAndGet();
        }
    }

    /**
     * 在调用者的写事务内登记自定义规则的 QQ 事件，保留同一事件的原始投递目标以便发送恢复通知。
     *
     * @param connection 监控数据库的单写连接
     * @param event 使用全局事件编号的规则触发或恢复
     * @param ruleId 对应规则的编号，用于隔离投递冷却
     * @param personalPlayer 个人规则创建者绑定的 Minecraft UUID，全员规则传 null
     * @param qqMode 规则的 QQ 发送方式，旧规则可用 INHERIT 沿用服务器设置
     * @param notice 是否为中性通知
     * @param oneShot 是否要求存在可接收目标才接受发送任务，且不跟踪恢复
     * @return 触发已进入待发送队列或恢复已处理时返回 true
     * @throws SQLException 读取目标、写入投递或处理恢复失败
     */
    public boolean recordCustomAlert(Connection connection, QqFault event, long ruleId, UUID personalPlayer,
        String qqMode, boolean notice, boolean oneShot) throws SQLException {
        QqConfig current;
        boolean allowSending;
        synchronized (configurationLock) {
            current = config;
            allowSending = faultSendingEnabled;
        }
        Set<UUID> online = oneShot && allowSending ? onlinePlayers.get() : Collections.emptySet();
        boolean accepted = QqStore.recordCustomAlert(connection, current, event, time.getAsLong(), allowSending,
            ruleId, personalPlayer, qqMode, notice, oneShot, online);
        if (!accepted && allowSending && !oneShot) droppedFaults.incrementAndGet();
        return accepted;
    }

    /**
     * 将独立的自定义 QQ 事件关联到网页故障，在故障详情中查看投递结果。
     *
     * @param connection 当前故障写入事务的连接
     * @param eventId 规则触发的事件编号
     * @param incidentId 网页故障编号，同机同类规则可以共用
     * @throws SQLException 关联写入失败
     */
    public void associateCustomFault(Connection connection, long eventId, long incidentId) throws SQLException {
        QqStore.associateCustomFault(connection, eventId, incidentId);
    }

    /** 使被拆除机器的历史故障结束，不生成恢复通知。 */
    public void removeFault(Connection connection, long incidentId) throws SQLException {
        QqStore.removeFault(connection, incidentId);
    }

    /** 撤销单条规则事件的发送和恢复，不影响关联同一网页故障的其他规则。 */
    public void removeAlertEvent(Connection connection, long eventId) throws SQLException {
        QqStore.removeAlertEvent(connection, eventId);
    }

    /** 撤销指定规则尚未发送的通知，保留已完成的投递历史。 */
    public void removeRuleDeliveries(Connection connection, long ruleId) throws SQLException {
        QqStore.removeRuleDeliveries(connection, ruleId);
    }

    public Health health() {
        return health;
    }

    /** 存储维护保留此账号的恢复关联，直至后台应用新的账号。 */
    public String appliedAccount() { return config.appId; }

    /** 返回绑定状态，不暴露完整 OpenID。 */
    public CompletableFuture<QqStore.Binding> binding(UUID player) {
        return submit(() -> storage.execute(c -> QqStore.binding(c, config.appId, player)));
    }

    /** 查询当前机器人账号的脱敏绑定名单，由调用方校验管理权限。 */
    public CompletableFuture<List<QqStore.Binding>> bindings() {
        return submit(() -> storage.execute(c -> QqStore.bindings(c, config.appId)));
    }

    public CompletableFuture<String> bindingCode(UUID player) {
        return bindingCode(player, () -> true);
    }

    public CompletableFuture<String> bindingCode(UUID player, BooleanSupplier session) {
        return submit(() -> write(c -> {
            requireSession(session);
            long now = time.getAsLong();
            String code = QqStore.newCode(c, enabledAccount(), player, false, now);
            ActivityLog.record(c, player, null, now, "personal", "qq_binding_code", "QQ 私聊", "done");
            return code;
        }));
    }

    public CompletableFuture<QqStore.Binding> preferences(UUID player, boolean enabled) {
        return preferences(player, enabled, () -> true);
    }

    public CompletableFuture<QqStore.Binding> preferences(UUID player, boolean enabled, BooleanSupplier session) {
        return submit(() -> write(c -> {
            requireSession(session);
            String app = configuredAccount();
            QqStore.Binding previous = QqStore.binding(c, app, player);
            if (!previous.bound || previous.enabled == enabled) return previous;
            QqStore.Binding updated = QqStore.preferences(c, app, player, enabled);
            ActivityLog.record(c, player, null, time.getAsLong(), "personal",
                enabled ? "qq_notifications_enabled" : "qq_notifications_disabled", "QQ 私聊", "done");
            return updated;
        }));
    }

    public CompletableFuture<Boolean> unbind(UUID player) {
        return unbind(player, () -> true);
    }

    public CompletableFuture<Boolean> unbind(UUID player, BooleanSupplier session) {
        return submit(() -> write(c -> {
            requireSession(session);
            boolean removed = QqStore.unbind(c, configuredAccount(), player);
            if (removed) ActivityLog.record(c, player, null, time.getAsLong(), "personal", "qq_unbound",
                "QQ 私聊", "done");
            return removed;
        }));
    }

    /** 在同一事务内撤销绑定并记录管理审计。 */
    public CompletableFuture<Boolean> adminUnbind(UUID player, BooleanSupplier authorized,
        QqStore.Transaction<Void> audit) {
        return submit(() -> write(c -> {
            requireAdmin(authorized);
            boolean removed = QqStore.unbind(c, configuredAccount(), player);
            if (removed) audit.run(c);
            return removed;
        }));
    }

    /** 管理员可使用自己的 UUID 生成绑定码，真实控制台可使用独立的固定 UUID。 */
    public CompletableFuture<String> groupCode(UUID administrator) {
        return groupCode(administrator, null);
    }

    /** 生成可预设目标群别名的登记码。 */
    public CompletableFuture<String> groupCode(UUID administrator, String alias) {
        return groupCode(administrator, alias, () -> true);
    }

    public CompletableFuture<String> groupCode(UUID administrator, String alias, BooleanSupplier authorized) {
        boolean console = CONSOLE_OWNER.equals(administrator);
        return groupCode(administrator, alias, authorized, console ? null : administrator, console ? "服务器控制台" : null);
    }

    /** 群码归属仍按游戏 UUID 验证，日志可使用发起操作的网站账号。 */
    public CompletableFuture<String> groupCode(UUID administrator, String alias, BooleanSupplier authorized,
        UUID actor, String actorName) {
        String name = alias == null || alias.trim().isEmpty() ? null : alias.trim();
        return submit(() -> write(c -> {
            requireAdmin(() -> authorized.getAsBoolean() && groupCodeIssuer.test(administrator));
            long now = time.getAsLong();
            String code = QqStore.newCode(c, enabledAccount(), administrator, true, name, now);
            ActivityLog.record(c, actor, actorName, now, "admin", "qq_group_code", name == null ? "QQ 群" : name,
                "done");
            return code;
        }));
    }

    public CompletableFuture<List<QqStore.Group>> groups() {
        return submit(() -> storage.execute(c -> QqStore.groups(c, config.appId)));
    }

    public CompletableFuture<Boolean> groupEnabled(String id, boolean enabled) {
        return groupEnabled(id, enabled, () -> true);
    }

    public CompletableFuture<Boolean> groupEnabled(String id, boolean enabled, BooleanSupplier authorized) {
        return groupEnabled(id, enabled, authorized, null, "服务器控制台");
    }

    public CompletableFuture<Boolean> groupEnabled(String id, boolean enabled, BooleanSupplier authorized, UUID actor,
        String actorName) {
        return submit(() -> write(c -> {
            requireAdmin(authorized);
            String app = configuredAccount();
            QqStore.Group group = QqStore.group(c, app, id);
            if (group == null) return false;
            if (group.enabled == enabled) return true;
            boolean changed = QqStore.groupEnabled(c, app, id, enabled);
            if (changed) ActivityLog.record(c, actor, actorName, time.getAsLong(), "admin",
                enabled ? "qq_group_enabled" : "qq_group_disabled", group.alias, "done");
            return changed;
        }));
    }

    public CompletableFuture<Boolean> removeGroup(String id) {
        return removeGroup(id, () -> true);
    }

    public CompletableFuture<Boolean> removeGroup(String id, BooleanSupplier authorized) {
        return removeGroup(id, authorized, null, "服务器控制台");
    }

    public CompletableFuture<Boolean> removeGroup(String id, BooleanSupplier authorized, UUID actor, String actorName) {
        return submit(() -> write(c -> {
            requireAdmin(authorized);
            String app = configuredAccount();
            QqStore.Group group = QqStore.group(c, app, id);
            if (group == null || !QqStore.removeGroup(c, app, id)) return false;
            ActivityLog.record(c, actor, actorName, time.getAsLong(), "admin", "qq_group_removed", group.alias, "done");
            return true;
        }));
    }

    /** 显式向已登记且启用的目标测试主动发送。由调用者检查管理员身份。 */
    public CompletableFuture<TestResult> test(String aliasOrId) {
        return test(aliasOrId, () -> true);
    }

    public CompletableFuture<TestResult> test(String aliasOrId, BooleanSupplier authorized) {
        return test(aliasOrId, authorized, null, "服务器控制台");
    }

    public CompletableFuture<TestResult> test(String aliasOrId, BooleanSupplier authorized, UUID actor, String actorName) {
        return submit(() -> {
            requireAdmin(authorized);
            String app = enabledAccount();
            TestDispatch dispatch = write(connection -> {
                requireAdmin(authorized);
                enabledAccount();
                Target found = QqStore.testTarget(connection, app, aliasOrId);
                if (found == null) throw new IllegalArgumentException("找不到可用的 QQ 通知目标");
                long claimAt = time.getAsLong();
                if (QqStore.limitUntil(connection, config, found, claimAt) > claimAt) {
                    throw new IllegalStateException("QQ 发送限流中，请稍后再试");
                }
                long dispatchId = QqStore.logDispatch(connection, app, found, claimAt);
                String label = (found.kind == Target.Kind.GROUP ? "QQ 群 " : "QQ 私聊 ") + aliasOrId;
                long auditId = ActivityLog.record(connection, actor, actorName, claimAt, "admin", "qq_test", label,
                    "pending");
                return new TestDispatch(found, auditId, dispatchId);
            });
            try {
                requireAdmin(authorized);
                enabledAccount();
            } catch (RuntimeException ex) {
                finishTest(app, dispatch, "failed", false);
                throw ex;
            }
            TestResult result;
            try {
                result = new TestResult(transport.send(dispatch.target, "【GTNH Monitor】主动通知测试", null, time.getAsLong()));
            } catch (RuntimeException ex) {
                finishTest(app, dispatch, SendResult.State.DELIVERY_UNKNOWN.name(), true);
                throw ex;
            }
            finishTest(app, dispatch, result.state, true);
            return result;
        });
    }

    private void finishTest(String app, TestDispatch dispatch, String result, boolean transportStarted) {
        try {
            write(c -> {
                if (!transportStarted) QqStore.releaseUnsentDispatch(c, app, dispatch.dispatchId);
                ActivityLog.finish(c, dispatch.auditId, result);
                return null;
            });
        } catch (Exception ex) {
            LOG.warn("QQ 测试投递结果未能写入，记录 {}", dispatch.auditId, ex);
        }
    }

    private static final class TestDispatch {

        final Target target;
        final long auditId;
        final long dispatchId;

        TestDispatch(Target target, long auditId, long dispatchId) {
            this.target = target;
            this.auditId = auditId;
            this.dispatchId = dispatchId;
        }
    }

    private static void requireAdmin(BooleanSupplier authorized) {
        if (!authorized.getAsBoolean()) throw new SecurityException("需要独立的监控管理员权限");
    }

    private static void requireSession(BooleanSupplier session) {
        if (!session.getAsBoolean()) throw new StaleSession();
    }

    public static final class StaleSession extends SecurityException {

        private StaleSession() { super("会话已失效，请重新登录"); }
    }

    private String configuredAccount() {
        if (!accountAvailable()) throw new IllegalStateException("QQ 账号正在切换或关闭");
        if (config.appId == null) throw new IllegalStateException("QQ 账号尚未配置");
        return config.appId;
    }

    private String enabledAccount() {
        if (!config.enabled) throw new IllegalStateException("QQ 模块尚未启用");
        return configuredAccount();
    }

    private boolean accountAvailable() {
        return !closing && config.sameCredentials(desiredConfig);
    }

    private void tick() {
        if (closing) return;
        for (int i = 0; i < 8; i++) {
            Command<?> command = commands.poll();
            if (command == null) break;
            command.run();
        }
        if (!config.enabled || !accountAvailable() || transport == null || gateway == null) return;
        long now = time.getAsLong();
        gateway.step(now);
        try {
            if (resultWork != null) flushResult(now);
            boolean replied = sendReply();
            if (!replied && faultSendingEnabled && !closing) dispatchFault();
            if (now >= nextStatus) {
                pending = storage.execute(c -> QqStore.pendingCount(c, config.appId));
                nextStatus = now + 2000;
            }
            publish(null);
        } catch (Exception ex) {
            publish("QQ 存储或发送任务异常，等待重试");
        }
    }

    private boolean sendReply() throws Exception {
        if (!accountAvailable()) return false;
        String app = config.appId;
        for (Iterator<Reply> iterator = replies.iterator(); iterator.hasNext();) {
            Reply reply = iterator.next();
            long now = time.getAsLong();
            if (reply.expires <= now) {
                iterator.remove();
                continue;
            }
            if (reply.nextAt > now) continue;
            ReplyDispatch dispatch = write(c -> {
                if (!accountAvailable()) return null;
                long claimAt = time.getAsLong();
                if (claimAt >= reply.expires) return new ReplyDispatch(reply.expires, 0);
                long allowedAt = QqStore.limitUntil(c, config, reply.target, claimAt);
                long id = allowedAt <= claimAt ? QqStore.logDispatch(c, app, reply.target, claimAt) : 0;
                return new ReplyDispatch(allowedAt, id);
            });
            if (dispatch == null) return false;
            if (dispatch.id == 0) {
                if (dispatch.readyAt >= reply.expires) iterator.remove();
                else reply.nextAt = dispatch.readyAt;
                continue;
            }
            long sendAt = time.getAsLong();
            boolean canSend = accountAvailable();
            if (!canSend || sendAt >= reply.expires) {
                write(c -> {
                    QqStore.releaseUnsentDispatch(c, app, dispatch.id);
                    return null;
                });
                if (!canSend) return false;
                iterator.remove();
                continue;
            }
            iterator.remove();
            SendResult result = transport.send(reply.target, reply.content, reply.messageId, sendAt);
            if (result.state == SendResult.State.RETRY && ++reply.attempts < 4) {
                // 仅在平台明确未送达时，用原消息 ID 在回复有效期内退避重试。
                long completedAt = time.getAsLong();
                long delay = Math.max(result.retryAfterMillis, 1_000L << reply.attempts);
                if (delay < reply.expires - completedAt) {
                    reply.nextAt = completedAt + delay;
                    replies.addLast(reply);
                }
            }
            return true;
        }
        return false;
    }

    private void dispatchFault() throws Exception {
        Set<UUID> snapshot = Collections.unmodifiableSet(new HashSet<>(onlinePlayers.get()));
        boolean recoverClaim = claimInterrupted;
        QqStore.Work work;
        try {
            work = write(c -> {
                long now = time.getAsLong();
                if (recoverClaim) QqStore.releaseUnsentClaim(c, config.appId, now);
                if (!faultSendingEnabled || closing) return null;
                QqStore.prepare(c, config, snapshot, now);
                return QqStore.claim(c, config, snapshot, mute, now);
            });
        } catch (Exception ex) {
            // 写线程可能已经提交领取。还没有 Work，就绝不会发出这次网络请求。
            claimInterrupted = true;
            throw ex;
        }
        claimInterrupted = false;
        if (work == null) return;
        resultWork = work;
        long now = time.getAsLong();
        if (now < work.expires && !closing && faultSendingEnabled) {
            // 开始发送后如果调用失败则按送达未知记录。未调用发送时保留 null，归还领取占用的配额。
            sendResult = new SendResult(SendResult.State.DELIVERY_UNKNOWN, null, "client_error", null, 0);
            sendResult = transport.send(work.target, work.content, null, now, work.markdown());
        }
        flushResult(time.getAsLong());
    }

    private void flushResult(long now) throws Exception {
        QqStore.Work work = resultWork;
        SendResult result = sendResult;
        String app = config.appId;
        write(c -> {
            if (result == null) QqStore.releaseUnsentClaim(c, app, now);
            else QqStore.finish(c, app, work, result, now);
            return null;
        });
        if (result != null && result.state == SendResult.State.DELIVERY_UNKNOWN) unknown++;
        resultWork = null;
        sendResult = null;
    }

    private void publish(String error) {
        String state = error == null
            ? gateway == null ? config.enabled ? "等待 QQ 网关连接" : "QQ 已停用" : gateway.status()
            : error;
        health = new Health(config.enabled, gateway != null && gateway.ready(),
            config.route.name().toLowerCase(java.util.Locale.ROOT), config.notificationsEnabled(),
            pending, droppedFaults.get(), unknown, state);
    }

    private <T> T write(QqStore.Transaction<T> task) throws Exception {
        return storage.execute(connection -> QqStore.inTransaction(connection, task));
    }

    private <T> CompletableFuture<T> submit(Callable<T> body) {
        Command<T> command = new Command<>(body);
        synchronized (commands) {
            if (closing || !commands.offer(command)) {
                command.result.completeExceptionally(new IllegalStateException("QQ 后台繁忙或正在关闭"));
            }
        }
        return command.result;
    }

    private void closeGateway() {
        if (gateway != null) gateway.close();
        gateway = null;
        transport = null;
    }

    @Override
    public void close() {
        stop();
    }

    /** 停止领取新投递，已经发出的请求仍可在存储写线程关闭前登记结果。 */
    public CompletableFuture<Void> stop() {
        synchronized (commands) {
            if (closing) return stopped;
            closing = true;
            Command<?> command;
            while ((command = commands.poll()) != null) {
                command.result.completeExceptionally(new IllegalStateException("QQ 后台正在关闭"));
            }
        }
        // 存储线程也可以发起关闭。不能在这里等待正在使用存储线程的 QQ 操作。
        worker.execute(() -> {
            try {
                try {
                    if (resultWork != null) {
                        flushResult(time.getAsLong());
                    } else if (claimInterrupted) {
                        write(c -> {
                            QqStore.releaseUnsentClaim(c, config.appId, time.getAsLong());
                            return null;
                        });
                        claimInterrupted = false;
                    }
                } finally {
                    closeGateway();
                }
                stopped.complete(null);
            } catch (Exception ex) {
                stopped.completeExceptionally(ex);
            }
        });
        worker.shutdown();
        return stopped;
    }

    private final class AccountPersistence implements QqGateway.Persistence {

        private final String app;

        AccountPersistence(String app) {
            this.app = app;
        }

        @Override
        public QqGateway.Session load() throws Exception {
            return storage.execute(c -> QqStore.loadSession(c, app));
        }

        @Override
        public void save(QqGateway.Session session) throws Exception {
            write(c -> {
                QqStore.saveSession(c, app, session);
                return null;
            });
        }

        @Override
        public void dispatch(QqGateway.Session session, String type, JsonObject data) throws Exception {
            long now = time.getAsLong();
            Reply reply = write(c -> {
                // 账号切换期间交由网关重连，避免消费尚未持久化的事件序号。
                configuredAccount();
                Reply response = processEvent(c, app, type, data, now);
                QqStore.saveSession(c, app, session);
                return response;
            });
            if (reply != null && replies.size() < 128) replies.addLast(reply);
        }
    }

    private Reply processEvent(Connection c, String app, String event, JsonObject data, long now)
        throws SQLException {
        switch (event) {
            case "C2C_MESSAGE_CREATE":
            case "GROUP_AT_MESSAGE_CREATE":
            case "GROUP_MESSAGE_CREATE":
                return processCommand(c, app, event, data, now);
            case "FRIEND_ADD":
            case "C2C_MSG_RECEIVE":
                updateAvailability(c, app, Target.Kind.PRIVATE, data, true);
                break;
            case "FRIEND_DEL":
            case "C2C_MSG_REJECT":
                updateAvailability(c, app, Target.Kind.PRIVATE, data, false);
                break;
            case "GROUP_ADD_ROBOT":
            case "GROUP_MSG_RECEIVE":
                updateAvailability(c, app, Target.Kind.GROUP, data, true);
                break;
            case "GROUP_DEL_ROBOT":
            case "GROUP_MSG_REJECT":
                updateAvailability(c, app, Target.Kind.GROUP, data, false);
                break;
            default:
                break;
        }
        return null;
    }

    private static void updateAvailability(Connection c, String app, Target.Kind kind, JsonObject data,
        boolean available) throws SQLException {
        String openId = QqApiClient.string(data, kind == Target.Kind.GROUP ? "group_openid" : "user_openid");
        if (openId == null) openId = QqApiClient.string(data, "openid");
        Target target = validTarget(kind, openId);
        if (target != null) QqStore.setAvailability(c, app, target, available);
    }

    private Reply processCommand(Connection c, String app, String event, JsonObject data, long now)
        throws SQLException {
        String content = QqApiClient.string(data, "content");
        String messageId = QqApiClient.string(data, "id");
        // 消息 ID 由平台生成，作为 JSON 和 SQL 参数原样传递。QQ 的真实 ID 可含非 Base64 标点。
        if (content == null || content.length() > 256 || messageId == null || messageId.length() > 512
            || messageId.chars().anyMatch(Character::isISOControl)) {
            return null;
        }
        boolean group = !"C2C_MESSAGE_CREATE".equals(event);
        boolean allGroupMessages = "GROUP_MESSAGE_CREATE".equals(event);
        String command = content.trim();
        if (allGroupMessages) {
            // 群全量事件保留结构化 @ 前缀。只接受带该前缀的群登记命令。
            Matcher mention = GROUP_MENTION.matcher(command);
            if (!mention.lookingAt()) return null;
            command = command.substring(mention.end()).trim();
        }
        Matcher matcher = COMMAND.matcher(command);
        if (!matcher.matches()) return null;
        boolean groupCommand = "绑定群".equals(matcher.group(1));
        if (allGroupMessages && !groupCommand) return null;
        JsonObject author = QqApiClient.object(data, "author");
        if (author.has("bot") && author.get("bot").isJsonPrimitive() && author.get("bot").getAsBoolean()) return null;
        String openId = group ? QqApiClient.string(data, "group_openid") : QqApiClient.string(author, "user_openid");
        Target target = validTarget(group ? Target.Kind.GROUP : Target.Kind.PRIVATE, openId);
        if (target == null || !QqStore.newEvent(c, app, messageId, target, now)) return null;

        String result;
        if (group != groupCommand) {
            result = group ? "请在 QQ 私聊中提交个人绑定码" : "请在目标群中 @ 机器人提交群登记码";
        } else {
            String role = QqApiClient.string(author, "member_role");
            if (group && !("admin".equals(role) || "owner".equals(role))) {
                result = "只有群主或群管理员可以使用群登记码";
            } else {
                result = QqStore.consume(c, app, group, matcher.group(2), openId, now, groupCodeIssuer);
            }
        }
        QqStore.eventResult(c, app, messageId, result);
        return new Reply(target, messageId, result, now + 120000);
    }

    private static Target validTarget(Target.Kind kind, String id) {
        if (id == null || !id.matches("[0-9A-Za-z_-]{1,256}")) return null;
        return new Target(kind, id);
    }

    private static final class Reply {

        final Target target;
        final String messageId;
        final String content;
        final long expires;
        long nextAt;
        int attempts;

        Reply(Target target, String messageId, String content, long expires) {
            this.target = target;
            this.messageId = messageId;
            this.content = content;
            this.expires = expires;
        }
    }

    private static final class ReplyDispatch {

        final long readyAt;
        final long id;

        ReplyDispatch(long readyAt, long id) {
            this.readyAt = readyAt;
            this.id = id;
        }
    }

    private static final class Command<T> {

        private final Callable<T> body;
        private final CompletableFuture<T> result = new CompletableFuture<>();

        Command(Callable<T> body) {
            this.body = body;
        }

        void run() {
            try {
                result.complete(body.call());
            } catch (Exception ex) {
                result.completeExceptionally(ex);
            }
        }
    }
}
