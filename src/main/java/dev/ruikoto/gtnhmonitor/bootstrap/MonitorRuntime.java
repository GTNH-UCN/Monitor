package dev.ruikoto.gtnhmonitor.bootstrap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import dev.ruikoto.gtnhmonitor.auth.DashboardAuth;
import dev.ruikoto.gtnhmonitor.assets.DisplayAssets;
import dev.ruikoto.gtnhmonitor.config.MonitorConfig;
import dev.ruikoto.gtnhmonitor.gt.MachineIdentityIndex;
import dev.ruikoto.gtnhmonitor.gt.MachineTracker;
import dev.ruikoto.gtnhmonitor.gt.MaintenanceDetail;
import dev.ruikoto.gtnhmonitor.model.FaultObservation;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Change;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.RecipeCommit;
import dev.ruikoto.gtnhmonitor.qq.QqFault;
import dev.ruikoto.gtnhmonitor.qq.QqConfig;
import dev.ruikoto.gtnhmonitor.qq.QqService;
import dev.ruikoto.gtnhmonitor.qq.QqStore;
import dev.ruikoto.gtnhmonitor.storage.ActivityLog;
import dev.ruikoto.gtnhmonitor.storage.MachineIdentities;
import dev.ruikoto.gtnhmonitor.storage.MonitorDatabase;
import dev.ruikoto.gtnhmonitor.storage.MonitorHistory;
import dev.ruikoto.gtnhmonitor.storage.MonitorHistory.AlertRule;
import dev.ruikoto.gtnhmonitor.storage.RecipeHistory;
import dev.ruikoto.gtnhmonitor.storage.StorageMaintenance;
import dev.ruikoto.gtnhmonitor.web.MonitorHttpServer;

/** 游戏线程发布快照和故障，数据库及模块切换在后台串行处理。 */
final class MonitorRuntime implements AutoCloseable {

    private static final Logger LOG = LogManager.getLogger("GTNH Monitor");
    private static final int MAX_LIVE = 32_768;
    private static final int WRITE_BATCH = 512;
    private static final long BACKUP_RETRY_MS = TimeUnit.MINUTES.toMillis(10);
    private final Path configFile;
    private final Path serverDir;
    private final ThreadPoolExecutor writer;
    private final ScheduledExecutorService clock;
    private final ExecutorService backupWorker =
        Executors.newSingleThreadExecutor(job -> daemon(job, "GTNH Monitor Backup"));
    private volatile CompletableFuture<Path> lastBackup = CompletableFuture.completedFuture(null);
    // 仅写线程管理当前复制任务与收尾动作。唤醒被拒绝时，队列中的下一项也能完成审计。
    private CompletableFuture<Path> backupCopy;
    private Runnable finishBackup;
    private boolean flushQueued;
    private volatile int recipeBatchSize;
    private final AtomicBoolean tickQueued = new AtomicBoolean();
    private final Object liveLock = new Object();
    private final ConcurrentHashMap<UUID, MachineSnapshot> live = new ConcurrentHashMap<>();
    // 位置索引只随身份变更维护，正常采样无额外查询。以下三个集合由 liveLock 保护。
    private final Map<Position, UUID> occupants = new HashMap<>();
    private final Map<UUID, UUID> replacements = new LinkedHashMap<>();
    // 空位也在 dirty 中按发现顺序占位。只有本轮尚未落库的快照才需要在归档前写入。
    private enum Archive { ONLY, AFTER_WRITE }
    private final Map<UUID, Archive> missing = new HashMap<>();
    private volatile MachineIdentityIndex identityIndex;
    private volatile Map<UUID, UUID> aliases = Collections.emptyMap();
    private final Set<UUID> inactiveMachines = new LinkedHashSet<>();
    // liveLock 仅保护内存操作。替换已有快照不改变排队位置，避免连续更新插队。
    private final Map<UUID, MachineSnapshot> dirty = new LinkedHashMap<>();
    // 与 dirty 一起在 liveLock 内移交。仅被覆盖的机器丢失了状态变化，不能中断其他机器的累计。
    private final Map<UUID, Long> coalescedFrom = new HashMap<>();
    private final Object faultStateLock = new Object();
    private volatile ConcurrentHashMap<UUID, Set<Kind>> openFaults = new ConcurrentHashMap<>();
    private volatile boolean faultsRestored;
    private final ArrayBlockingQueue<FaultWrite> faults = new ArrayBlockingQueue<>(4096);
    private final Set<MonitorHttpServer> retiredHttp = ConcurrentHashMap.newKeySet();
    private final ArrayBlockingQueue<RecipeCommit> recipeQueue = new ArrayBlockingQueue<>(8192);
    private final List<RecipeCommit> recipeBatch = new ArrayList<>(WRITE_BATCH);
    private final AtomicLong recipeGapStart = new AtomicLong();
    private long checkRecipeSpaceAt;
    private volatile boolean lowRecipeSpace;
    private final AtomicLong droppedRecipes = new AtomicLong();
    private final AtomicLong droppedFaults = new AtomicLong();
    private final AtomicLong droppedMachines = new AtomicLong();
    private final AtomicLong gapStart = new AtomicLong();
    private final RuntimeDashboard dashboard = new RuntimeDashboard(this);
    private final InGameAlerts inGameAlerts = new InGameAlerts();
    private volatile MachineTeleport teleports;
    private final QqService qq;
    private volatile MonitorDatabase database;
    private volatile MonitorConfig activeConfig;
    private final DashboardAuth auth;
    private volatile DisplayAssets assets;
    private volatile Set<UUID> online = Collections.emptySet();
    private volatile Set<UUID> publicChatOnline = Collections.emptySet();
    private volatile Map<UUID, PlayerLocation> onlineLocations = Collections.emptyMap();
    private volatile List<Map<String, Object>> coverage = Collections.emptyList();
    private volatile Map<Integer, MachineType> machineTypes = Collections.emptyMap();
    private final EnergyMeter energyMeter = new EnergyMeter(this::machineType);
    private volatile Map<UUID, MonitorHistory.Labels> labels = Collections.emptyMap();
    private volatile List<MonitorHistory.AlertRule> alertRules = Collections.emptyList();
    private final CustomAlertEvaluator alertEvaluator = new CustomAlertEvaluator();
    private volatile long nextAlertEvalAt;
    private MonitorHttpServer web;
    private FaultWrite retryFault;
    private long maintenanceAt;
    private long backupAt;
    private long retryStorageAt;
    private long lastStorageError;
    private volatile long configRevision;
    private final AtomicLong generation = new AtomicLong();
    private final AtomicLong faultRevision = new AtomicLong();

    private volatile String statusMessage = "正在加载监控配置";
    private volatile String storageError;
    private volatile UUID worldId;
    private volatile MachineTracker.SampleStats samplingStats;
    private QqConfig qqApplied;
    private QqConfig qqAttempt;
    private CompletableFuture<Boolean> qqConfiguration;
    private long qqRetryAt;
    private volatile String qqConfigState = "等待配置";
    private volatile StorageMaintenance.Result storageUsage;
    private volatile Long backupBytes;

    MonitorRuntime(Path configFile, Path serverDir) {
        this.configFile = configFile;
        this.serverDir = serverDir;
        writer = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(64),
            job -> daemon(job, "GTNH Monitor Storage")) {
            @Override
            protected void afterExecute(Runnable task, Throwable error) {
                finishBackupIfReady();
            }

            @Override
            protected void terminated() {
                closeServices();
            }
        };
        auth = new DashboardAuth(new DashboardAuth.Storage() {
            @Override
            public <T> T read(MonitorDatabase.SqlQuery<T> job) throws IOException {
                try {
                    return MonitorRuntime.this.read(job);
                } catch (RuntimeException | IOException ex) {
                    throw ex;
                } catch (Exception ex) {
                    throw new IOException("读取网站账号失败", ex);
                }
            }

            @Override
            public <T> T write(MonitorDatabase.SqlQuery<T> job) throws IOException {
                try {
                    return await(MonitorRuntime.this.write(job));
                } catch (RuntimeException | IOException ex) {
                    throw ex;
                } catch (Exception ex) {
                    throw new IOException("保存网站账号失败", ex);
                }
            }
        });
        clock = Executors.newSingleThreadScheduledExecutor(job -> daemon(job, "GTNH Monitor Scheduler"));
        qq = new QqService(new QqService.Storage() {
            @Override
            public <T> T execute(QqStore.Transaction<T> task) throws Exception {
                return await(write(task::run));
            }
        }, () -> online, MonitorHistory::isSilenced, this::canRedeemGroupCode);
    }

    private boolean canRedeemGroupCode(UUID owner) {
        DashboardAuth current = auth;
        return QqService.CONSOLE_OWNER.equals(owner) || (current != null && current.isAdmin(owner));
    }

    void start() {
        reload().whenComplete((result, error) -> {
            if (error != null) {
                statusMessage = "配置初始化失败，请查看服务端日志";
                LOG.error(statusMessage, error);
            }
        });
        clock.scheduleWithFixedDelay(this::enqueueTick, 200, 200, TimeUnit.MILLISECONDS);
    }

    private static Thread daemon(Runnable job, String name) {
        Thread thread = new Thread(job, name);
        thread.setDaemon(true);
        return thread;
    }

    void publish(MachineSnapshot snapshot) {
        synchronized (liveLock) {
            if (aliases.containsKey(snapshot.machineId) || missing.containsKey(snapshot.machineId)) return;
            if ((dirty.size() >= MAX_LIVE && !dirty.containsKey(snapshot.machineId))
                || (live.size() >= MAX_LIVE && !live.containsKey(snapshot.machineId) && !evictInactiveMachine())) {
                droppedMachines.incrementAndGet();
                markGap(snapshot.observedAt);
                return;
            }
            MachineSnapshot last = live.get(snapshot.machineId);
            if (last == null || last.availability != snapshot.availability || last.x != snapshot.x
                || last.y != snapshot.y || last.z != snapshot.z || last.dimension != snapshot.dimension
                || !last.worldId.equals(snapshot.worldId)) {
                if (last != null) occupants.remove(new Position(last), last.machineId);
                if (snapshot.availability == MachineSnapshot.Availability.REMOVED) {
                    if (last == null) occupants.remove(new Position(snapshot), snapshot.machineId);
                } else {
                    UUID prior = occupants.put(new Position(snapshot), snapshot.machineId);
                    if (prior != null && !prior.equals(snapshot.machineId)) {
                        // 写线程提交前若再次卸载、换号，下一次注册仍能找到尚未恢复的原生故障。
                        MachineSnapshot previous = live.get(prior);
                        if (previous != null && previous.metaId == snapshot.metaId) {
                            Set<Kind> inherited = openNativeKinds(prior);
                            if (!inherited.isEmpty()) openFaults.putIfAbsent(snapshot.machineId, inherited);
                        }
                        deferReplacement(snapshot.machineId, prior);
                        hideSuperseded(prior);
                    }
                }
            }
            alertEvaluator.observe(snapshot);
            MachineSnapshot previous = live.put(snapshot.machineId, snapshot);
            if (previous == null || previous.availability != snapshot.availability
                || previous.metaId != snapshot.metaId || !Objects.equals(previous.name, snapshot.name)) {
                invalidateFaultPages();
            }
            if (snapshot.availability == MachineSnapshot.Availability.LOADED) inactiveMachines.remove(snapshot.machineId);
            else inactiveMachines.add(snapshot.machineId);
            MachineSnapshot pending = dirty.put(snapshot.machineId, snapshot);
            if (pending != null && changesHistory(pending, snapshot)) {
                coalescedFrom.merge(snapshot.machineId, pending.observedAt, Math::min);
            }
            generation.incrementAndGet();
        }
    }

    private void deferReplacement(UUID current, UUID previous) {
        if (replacements.putIfAbsent(current, previous) == null) {
            alertEvaluator.defer(previous);
            alertEvaluator.defer(current);
        }
    }

    private void hideSuperseded(UUID id) {
        live.remove(id);
        inactiveMachines.remove(id);
        invalidateFaultPages();
        generation.incrementAndGet();
    }

    void archiveMissing(MachineSnapshot snapshot) {
        synchronized (liveLock) {
            MachineSnapshot current = live.get(snapshot.machineId);
            if (current != null && (current != snapshot || (current.availability != MachineSnapshot.Availability.UNKNOWN
                && current.availability != MachineSnapshot.Availability.UNLOADED))) return;
            if (missing.containsKey(snapshot.machineId) || aliases.containsKey(snapshot.machineId)) return;
            MachineSnapshot pending = dirty.putIfAbsent(snapshot.machineId, snapshot);
            missing.put(snapshot.machineId, pending == null ? Archive.ONLY : Archive.AFTER_WRITE);
            alertEvaluator.defer(snapshot.machineId);
            occupants.remove(new Position(snapshot), snapshot.machineId);
            hideSuperseded(snapshot.machineId);
        }
    }

    MachineIdentityIndex identityIndex() { return identityIndex; }

    UUID currentId(UUID id) {
        UUID target = aliases.get(id);
        return target == null ? id : target;
    }

    List<UUID> priorIds(UUID id) {
        List<UUID> prior = new ArrayList<>();
        aliases.forEach((old, target) -> {
            if (id.equals(target)) prior.add(old);
        });
        return prior;
    }

    Map<String, Long> identityStats() {
        MachineIdentityIndex index = identityIndex;
        Map<UUID, UUID> identities = aliases;
        long linked = identities.values().stream().filter(Objects::nonNull).count();
        Map<String, Long> result = new LinkedHashMap<>();
        result.put("linked", linked);
        result.put("archived", identities.size() - linked);
        result.put("recovered", index == null ? 0L : index.recoveredCount());
        result.put("conflicts", index == null ? 0L : index.conflictCount());
        synchronized (liveLock) {
            result.put("pending", (index == null ? 0L : index.pendingCount()) + replacements.size() + missing.size());
        }
        return result;
    }

    private static final class Position {
        final UUID world;
        final int dimension, x, y, z;

        Position(MachineSnapshot snapshot) {
            world = snapshot.worldId;
            dimension = snapshot.dimension;
            x = snapshot.x;
            y = snapshot.y;
            z = snapshot.z;
        }

        @Override
        public int hashCode() {
            return (((world.hashCode() * 31 + dimension) * 31 + x) * 31 + y) * 31 + z;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Position)) return false;
            Position p = (Position) other;
            return x == p.x && y == p.y && z == p.z && dimension == p.dimension && world.equals(p.world);
        }
    }

    private boolean evictInactiveMachine() {
        var candidates = inactiveMachines.iterator();
        if (!candidates.hasNext()) return false;
        UUID evicted = candidates.next();
        // 淘汰只释放实时快照。未加载机器的位置仍用于识别换号，直到拆除或归档。
        live.remove(evicted);
        invalidateFaultPages();
        alertEvaluator.discardBaseline(evicted);
        candidates.remove();
        return true;
    }

    private static boolean changesHistory(MachineSnapshot first, MachineSnapshot second) {
        return first.activity != second.activity || first.availability != second.availability
            || !java.util.Objects.equals(first.enabled, second.enabled)
            || !java.util.Objects.equals(first.formed, second.formed)
            || first.energyKind != second.energyKind
            || first.energyKind == MachineSnapshot.EnergyKind.EU
                && first.activity == MachineSnapshot.Activity.RUNNING
                && (!Objects.equals(first.voltageTier, second.voltageTier)
                    || !Objects.equals(first.energyPerTick, second.energyPerTick))
            || !java.util.Objects.equals(first.recipe == null ? null : first.recipe.recipeId,
                second.recipe == null ? null : second.recipe.recipeId);
    }

    /** 启动事件未能安全重放时，保留最早的缺口，避免网页误报完整采集。 */
    void startupGap(long observedAt, boolean recipe) {
        markGap(observedAt);
        if (recipe) recipeGap(observedAt);
        else droppedFaults.incrementAndGet();
    }

    /** 常规配方转换失败或入队丢失只影响加工明细，不能截断正常的状态观测。 */
    void recipeGap(long observedAt) {
        droppedRecipes.incrementAndGet();
        recipeGapStart.accumulateAndGet(Math.max(1L, observedAt),
            (old, value) -> old == 0 ? value : Math.min(old, value));
    }

    boolean recipeCommitted(RecipeCommit event) {
        if (recipeQueue.offer(event)) return true;
        recipeGap(event.startedAt);
        return false;
    }

    long faultRevision() { return faultRevision.get(); }

    void invalidateFaultPages() { faultRevision.incrementAndGet(); }

    CompletableFuture<Path> lastBackup() { return lastBackup; }

    int pendingMachines() {
        synchronized (liveLock) {
            return dirty.size();
        }
    }

    int pendingRecipes() { return recipeQueue.size() + recipeBatchSize; }

    boolean lowRecipeSpace() { return lowRecipeSpace; }
    long droppedRecipes() { return droppedRecipes.get(); }
    long databaseRunId() throws IOException { return requireDatabase().runId(); }

    void fault(MachineSnapshot snapshot, FaultObservation observation) {
        // 同一游戏线程先发事件再发布替代快照。换号后才到达的旧实体回调已经失效。
        synchronized (liveLock) {
            if (missing.containsKey(observation.machineId) || (!replacements.isEmpty()
                && replacements.containsValue(observation.machineId))) return;
        }
        synchronized (faultStateLock) {
            if (aliases.containsKey(observation.machineId)) return;
            foldFault(openFaults, observation);
            generation.incrementAndGet();
            if (!faults.offer(new FaultWrite(snapshot, observation))) {
                droppedFaults.incrementAndGet();
                markGap(observation.observedAt);
            }
        }
    }

    private static void foldFault(Map<UUID, Set<Kind>> states, FaultObservation observation) {
        states.compute(observation.machineId, (id, old) -> {
            if (observation.kind == null) {
                if (old == null) return null;
                EnumSet<Kind> remaining = EnumSet.noneOf(Kind.class);
                for (Kind kind : old) {
                    if (kind.isCustomAlert() || (observation.preserveMaintenance && kind == Kind.MAINTENANCE_FAILURE)) {
                        remaining.add(kind);
                    }
                }
                return remaining.isEmpty() ? null : Collections.unmodifiableSet(remaining);
            }
            EnumSet<Kind> next = EnumSet.noneOf(Kind.class);
            if (old != null) next.addAll(old);
            if (observation.change == FaultObservation.Change.STARTED) next.add(observation.kind);
            else next.remove(observation.kind);
            return next.isEmpty() ? null : Collections.unmodifiableSet(next);
        });
    }

    private void restoreFaults(Map<UUID, Set<Kind>> saved) {
        ConcurrentHashMap<UUID, Set<Kind>> combined = new ConcurrentHashMap<>(saved);
        synchronized (faultStateLock) {
            // 写线程尚未开始消费队列。用启动期间的观察覆盖磁盘旧状态，再一次性公布。
            if (retryFault != null && !aliases.containsKey(retryFault.event.machineId)) foldFault(combined, retryFault.event);
            for (FaultWrite pending : faults) {
                if (!aliases.containsKey(pending.event.machineId)) foldFault(combined, pending.event);
            }
            openFaults = combined;
            faultsRestored = true;
        }
    }

    Set<Kind> openKinds(UUID id) {
        return openFaults.getOrDefault(id, Collections.emptySet());
    }

    /** 仅返回 GT 原生停机故障，避免自定义报警类别进入 MachineTracker.tracked.active 造成状态污染。 */
    Set<Kind> openNativeKinds(UUID id) {
        Set<Kind> all = openFaults.get(id);
        if (all == null || all.isEmpty()) return Collections.emptySet();
        EnumSet<Kind> nativeOnly = EnumSet.noneOf(Kind.class);
        for (Kind kind : all) {
            if (!kind.isCustomAlert()) nativeOnly.add(kind);
        }
        return nativeOnly.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(nativeOnly);
    }

    boolean faultsRestored() { return faultsRestored; }

    Map<UUID, MachineSnapshot> live() { return live; }
    InGameAlerts inGameAlerts() { return inGameAlerts; }
    MachineTeleport teleports() { return teleports; }
    void setTeleports(MachineTeleport teleports) { this.teleports = teleports; }
    Map<UUID, MonitorHistory.Labels> labels() { return labels; }
    List<MonitorHistory.AlertRule> alertRules() { return alertRules; }
    List<Map<String, Object>> coverage() { return coverage; }
    String status() {
        String message = statusMessage;
        return activeConfig == null ? message : message + (storageReady() ? "，数据库就绪" : "，数据库未就绪");
    }
    String storageError() { return storageError; }
    RecipeHistory.Stats recipeStats() {
        MonitorDatabase current = database;
        return current == null ? null : current.recipeStats();
    }
    Long backupBytes() { return backupBytes; }
    StorageMaintenance.Result storageUsage() { return storageUsage; }
    MachineTracker.SampleStats samplingStats() { return samplingStats; }
    String qqConfigState() { return qqConfigState; }
    long droppedFaults() { return droppedFaults.get(); }
    long droppedMachines() { return droppedMachines.get(); }
    long configRevision() { return configRevision; }
    long generation() { return generation.get(); }
    boolean storageReady() { return database != null && storageError == null; }
    DashboardAuth auth() { return auth; }
    DisplayAssets assets() { return assets; }
    QqService qq() { return qq; }
    MonitorConfig config() { return activeConfig; }
    void setOnline(Set<UUID> ids) { setOnline(ids, ids); }

    void setOnline(Set<UUID> verified, Set<UUID> gameChat) {
        online = Collections.unmodifiableSet(verified);
        publicChatOnline = Collections.unmodifiableSet(gameChat);
    }
    void setOnlineLocations(Map<UUID, PlayerLocation> locations) {
        onlineLocations = locations == null || locations.isEmpty()
            ? Collections.emptyMap() : Collections.unmodifiableMap(new HashMap<>(locations));
    }
    PlayerLocation playerLocation(UUID playerId) { return playerId == null ? null : onlineLocations.get(playerId); }
    MachineType machineType(int metaId) { return machineTypes.get(metaId); }
    String machineLocalNameKey(int metaId) {
        MachineType type = machineType(metaId);
        return type == null ? null : type.localNameKey;
    }

    void setCoverage(List<Map<String, Object>> value) {
        Map<Integer, MachineType> types = new HashMap<>();
        for (Map<String, Object> entry : value) {
            int id = (Integer) entry.get("metaId");
            types.put(id, new MachineType(id, (String) entry.get("localNameKey"), (String) entry.get("adapter"),
                (String) entry.get("name")));
        }
        machineTypes = Collections.unmodifiableMap(types);
        coverage = value;
    }
    void setWorldId(UUID id) { worldId = id; }
    void observeTick(long tick) { energyMeter.observe(tick, System.currentTimeMillis()); }
    UUID worldId() { return worldId; }
    void setSamplingStats(MachineTracker.SampleStats value) { samplingStats = value; }

    private void markGap(long time) {
        gapStart.accumulateAndGet(Math.max(1L, time), (old, current) -> old == 0 ? current : Math.min(old, current));
    }

    CompletableFuture<String> reload() {
        return submit(() -> apply(MonitorConfig.load(configFile, serverDir), false));
    }

    CompletableFuture<String> reload(UUID actor, BooleanSupplier authorized) {
        return adminOperation(actor, "reload_config", "MOD 配置", authorized,
            () -> apply(MonitorConfig.load(configFile, serverDir), false));
    }

    CompletableFuture<String> patch(JsonObject value, UUID actor, BooleanSupplier authorized) {
        return adminOperation(actor, "patch_config", "MOD 配置", authorized,
            () -> apply(requireConfig().withPatch(configFile, serverDir, value), true));
    }

    CompletableFuture<String> setting(String key, JsonElement value, UUID actor, BooleanSupplier authorized) {
        return adminOperation(actor, "set_config", key, authorized,
            () -> apply(requireConfig().withSetting(configFile, serverDir, key, value), true));
    }

    CompletableFuture<Path> backup(UUID actor, BooleanSupplier authorized) {
        return submit(() -> {
            checkPermission(authorized);
            return startBackup(requireDatabase(), requireConfig(), System.currentTimeMillis(), true, actor);
        }).thenCompose(task -> task);
    }

    CompletableFuture<String> restartWeb(UUID actor, BooleanSupplier authorized) {
        return adminOperation(actor, "restart_web", "网页服务", authorized, () -> {
            MonitorConfig config = requireConfig();
            if (web != null) web.close();
            web = null;
            try {
                if (config.webEnabled) {
                    web = MonitorHttpServer.start(config.webBindAddress, config.webPort, auth, dashboard);
                }
            } catch (IOException ex) {
                statusMessage = listenerStatus("HTTP 启动失败：" + ex.getMessage());
                throw ex;
            }
            statusMessage = listenerStatus(null);
            return status();
        });
    }

    private <T> CompletableFuture<T> adminOperation(UUID actor, String action, String target,
        BooleanSupplier authorized, Callable<T> job) {
        return submit(() -> {
            checkPermission(authorized);
            MonitorDatabase db = database;
            if (db == null && actor == null) {
                // 存储恢复前保留控制台恢复配置的能力，记录在服务器运维日志里。
                LOG.info("控制台操作 {} 已发起，监控数据库暂不可用", action);
                try {
                    T result = job.call();
                    LOG.info("控制台操作 {} 已完成", action);
                    return result;
                } catch (Exception ex) {
                    LOG.warn("控制台操作 {} 失败", action);
                    throw ex;
                }
            }
            MonitorDatabase current = requireDatabase();
            long id = current.execute(sql -> ActivityLog.record(sql, actor, null, System.currentTimeMillis(),
                "admin", action, target, "pending"));
            T result;
            try {
                result = job.call();
            } catch (Exception ex) {
                try {
                    current.execute(sql -> {
                        ActivityLog.finish(sql, id, "failed");
                        return null;
                    });
                } catch (Exception auditFailure) {
                    ex.addSuppressed(auditFailure);
                }
                throw ex;
            }
            try {
                current.execute(sql -> {
                    ActivityLog.finish(sql, id, "done");
                    return null;
                });
            } catch (Exception ex) {
                LOG.warn("控制台或网页操作已完成，日志结果未能写入，记录 {}", id, ex);
            }
            return result;
        });
    }

    private static void checkPermission(BooleanSupplier authorized) {
        if (!authorized.getAsBoolean()) throw new SecurityException("需要独立的监控管理员权限");
    }

    private MonitorConfig requireConfig() throws IOException {
        MonitorConfig current = activeConfig;
        if (current == null) throw new IOException("监控配置尚未加载");
        return current;
    }

    private MonitorDatabase requireDatabase() throws IOException {
        MonitorDatabase current = database;
        if (current == null) throw new IOException("监控数据库尚未就绪");
        return current;
    }

    <T> T read(MonitorDatabase.SqlQuery<T> job) throws Exception {
        return requireDatabase().read(job);
    }

    <T> CompletableFuture<T> write(MonitorDatabase.SqlQuery<T> job) {
        return submit(() -> requireDatabase().execute(job));
    }

    <T> CompletableFuture<T> submit(Callable<T> job) {
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            writer.execute(() -> {
                if (future.isCancelled()) return;
                try {
                    future.complete(job.call());
                } catch (Exception ex) {
                    future.completeExceptionally(ex);
                }
            });
        } catch (RejectedExecutionException ex) {
            future.completeExceptionally(new IOException("监控后台繁忙或正在停止"));
        }
        return future;
    }

    static <T> T await(CompletableFuture<T> task) throws Exception {
        try {
            return task.get(8, TimeUnit.SECONDS);
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof Exception) throw (Exception) ex.getCause();
            throw ex;
        } catch (TimeoutException ex) {
            task.cancel(false);
            throw new IOException("监控后台未及时返回，请查询实际执行结果", ex);
        } catch (InterruptedException ex) {
            task.cancel(false);
            Thread.currentThread().interrupt();
            throw new IOException("监控请求已中断", ex);
        }
    }

    private String apply(MonitorConfig candidate, boolean save) throws IOException {
        MonitorConfig before = activeConfig;
        if (before != null && !candidate.databasePath.equals(before.databasePath)) {
            throw new IOException("修改数据目录需要离线迁移");
        }
        DisplayAssets candidateAssets;
        try {
            candidateAssets = DisplayAssets.load(candidate.assets);
        } catch (IOException | java.sql.SQLException ex) {
            if (before != null) throw new IOException("显示资源加载失败，保留当前资源包", ex);
            candidateAssets = null;
            LOG.warn("显示资源加载失败，将使用服务端名称和占位图", ex);
        }
        String webError = null;
        MonitorHttpServer replacement = null;
        try {
            if (candidate.webEnabled && (web == null || candidate.webPort != before.webPort
                || !candidate.webBindAddress.equals(before.webBindAddress))) {
                replacement = MonitorHttpServer.start(candidate.webBindAddress, candidate.webPort, auth, dashboard);
            }
        } catch (IOException ex) {
            if (before != null) {
                closeAssets(candidateAssets);
                throw ex;
            }
            webError = "HTTP 启动失败：" + ex.getMessage();
            LOG.error(webError, ex);
        }
        try {
            if (save) candidate.save(configFile);
        } catch (IOException ex) {
            if (replacement != null) replacement.close();
            closeAssets(candidateAssets);
            throw ex;
        }
        DisplayAssets oldAssets = assets;
        assets = candidateAssets;
        invalidateFaultPages();
        closeAssets(oldAssets);
        qq.fenceConfiguration(candidate.qq);
        qqApplied = null;
        if (database != null && before != null && (before.historyDays != candidate.historyDays
            || before.dailyDays != candidate.dailyDays || before.databaseMiB != candidate.databaseMiB
            || before.recipeRetentionDays != candidate.recipeRetentionDays
            || before.recipeBudgetMiB != candidate.recipeBudgetMiB)) {
            database.cancelMaintenance();
            maintenanceAt = 0;
        }
        activeConfig = candidate;
        configRevision++;
        qqConfigState = "等待应用";
        if (replacement != null || !candidate.webEnabled) {
            if (web != null) retire(web);
            web = replacement;
        }
        openStorage(candidate, System.currentTimeMillis());
        if (before != null && before.backupIntervalHours != candidate.backupIntervalHours && database != null) {
            try {
                backupAt = nextBackup(database, candidate, System.currentTimeMillis());
            } catch (IOException ex) {
                reportStorage(ex);
            }
        }
        reconcileQq(candidate, System.currentTimeMillis());
        statusMessage = listenerStatus(webError);
        String result = status();
        LOG.info("配置已应用，{}", result);
        return result;
    }

    private String listenerStatus(String webError) {
        return (web == null ? "HTTP 未监听" : "HTTP 监听 " + web.address())
            + (webError == null ? "" : "（" + webError + "）");
    }

    private void reconcileQq(MonitorConfig candidate, long now) {
        if (qqConfiguration != null) {
            if (!qqConfiguration.isDone()) return;
            try {
                if (qqConfiguration.join() && qqAttempt == candidate.qq) {
                    qqApplied = qqAttempt;
                    qqConfigState = "已应用";
                }
                qqRetryAt = 0;
            } catch (CompletionException ex) {
                qqRetryAt = now + 5_000;
                qqConfigState = "配置尚未应用，等待重试";
                LOG.warn("QQ 配置尚未应用：{}", ex.getCause() == null ? ex.getMessage() : ex.getCause().getMessage());
            } finally {
                qqConfiguration = null;
            }
        }
        if (database == null || qqApplied == candidate.qq || (qqAttempt == candidate.qq && now < qqRetryAt)) return;
        qqAttempt = candidate.qq;
        qqConfiguration = qq.configure(qqAttempt);
        qqConfigState = "正在应用";
    }

    private void openStorage(MonitorConfig candidate, long now) {
        if (database != null) return;
        retryStorageAt = now + 30_000;
        MonitorDatabase opened = null;
        try {
            opened = MonitorDatabase.open(candidate.databasePath, now);
            opened.setEnergySource(energyMeter);
            UUID activeWorld = worldId;
            MachineIdentityIndex prepared = opened.execute(connection -> {
                QqStore.initialize(connection);
                InGameAlerts.initialize(connection);
                RuleAlertEvents.initialize(connection);
                MachineIdentities.reconcile(connection, now);
                reloadIdentities(connection);
                List<MachineSnapshot> restored = MonitorHistory.startupMachines(connection, activeWorld,
                    now - TimeUnit.HOURS.toMillis(24), MAX_LIVE);
                for (int i = 0; i < restored.size(); i++) {
                    MachineSnapshot snapshot = restored.get(i);
                    synchronized (liveLock) {
                        if (live.containsKey(snapshot.machineId) || missing.containsKey(snapshot.machineId)) continue;
                        if (snapshot.availability != MachineSnapshot.Availability.REMOVED) {
                            UUID current = occupants.putIfAbsent(new Position(snapshot), snapshot.machineId);
                            if (current != null && !current.equals(snapshot.machineId)) {
                                deferReplacement(current, snapshot.machineId);
                                continue;
                            }
                        }
                        // 超出看板上限的记录只含身份字段。重开数据库时即使旧机已被隐藏，也不能公开这些占位快照。
                        if (i >= MAX_LIVE || live.size() >= MAX_LIVE) continue;
                        live.put(snapshot.machineId, snapshot);
                        inactiveMachines.add(snapshot.machineId);
                    }
                }
                generation.incrementAndGet();
                auth.initialize(connection, candidate.databasePath.resolveSibling("auth.json"));
                if (activeWorld == null || identityIndex != null) return identityIndex;
                Set<UUID> retired = new LinkedHashSet<>();
                try (var query = connection.prepareStatement(
                    "SELECT machine_id FROM machines WHERE world_id<>? OR availability='REMOVED'"
                        + " UNION ALL SELECT old_id FROM machine_identity")) {
                    query.setString(1, activeWorld.toString());
                    try (var rows = query.executeQuery()) {
                        while (rows.next()) retired.add(UUID.fromString(rows.getString(1)));
                    }
                }
                return new MachineIdentityIndex(restored, retired);
            });
            restoreRuleAlerts(opened, activeWorld, now);
            identityIndex = prepared;
            LOG.info("机器身份恢复完成 {}", identityStats());
            database = opened;
            invalidateFaultPages();
            maintenanceAt = now + 60_000;
            storageError = null;
            updateBackupUsage(opened, candidate.databasePath.resolveSibling("backups"));
            try {
                backupAt = nextBackup(opened, candidate, now);
            } catch (IOException ex) {
                backupAt = now + BACKUP_RETRY_MS;
                LOG.warn("无法检查已有监控备份，稍后重试。", ex);
            }
        } catch (Exception | LinkageError ex) {
            auth.unavailable();
            if (opened != null) {
                try {
                    opened.close();
                } catch (Exception cleanup) {
                    ex.addSuppressed(cleanup);
                }
            }
            reportStorage(ex);
        }
    }

    void refreshLabels() throws Exception {
        labels = requireDatabase().execute(MonitorHistory::labels);
        generation.incrementAndGet();
    }

    /** 快捷创建在单写事务中使用实时机器；机器的第一条快照可能仍在等常规批次。 */
    void ensureRuleMachine(MachineSnapshot machine) throws Exception {
        requireDatabase().ensureRuleMachine(machine);
    }

    /** 在单写线程原子保存规则和撤销旧投递，SQLite 提交后才更新缓存与游戏队列。 */
    <T> T writeAlertRules(MonitorDatabase.SqlQuery<T> action) throws Exception {
        List<AlertRule> current = new ArrayList<>();
        Set<Long> canceledGame = new LinkedHashSet<>();
        Set<Long> canceledGameRules = new LinkedHashSet<>();
        T result = requireDatabase().execute(sql -> MonitorDatabase.transact(sql, () -> {
            T written = action.run(sql);
            current.addAll(MonitorHistory.alertRules(sql));
            Map<Long, AlertRule> byId = rulesById(current);
            // 规则条件可能已恢复，待发的开始、通知或恢复仍须遵从最新收件范围。
            for (AlertRule previous : alertRules) {
                if (!previous.enabled) continue;
                AlertRule rule = byId.get(previous.id);
                boolean sameScope = rule != null && rule.enabled && previous.recipientScope.equals(rule.recipientScope)
                    && Objects.equals(ruleRecipient(previous), ruleRecipient(rule));
                if (previous.notifyQq && (!sameScope || !rule.notifyQq || !previous.qqMode.equals(rule.qqMode))) {
                    qq.removeRuleDeliveries(sql, previous.id);
                }
                if (previous.notifyGame && (!sameScope || !rule.notifyGame)) {
                    InGameAlerts.cancelRuleDeliveries(sql, previous.id);
                    canceledGameRules.add(previous.id);
                }
            }
            Set<Long> legacyQq = RuleAlertEvents.legacyDeliveryIncidents(sql, worldId);
            Set<Long> legacyGame = new LinkedHashSet<>(legacyQq);
            for (RuleAlertEvents.Event event : RuleAlertEvents.inWorld(sql, worldId, false)) {
                if (event.detached) continue;
                AlertRule rule = byId.get(event.ruleId);
                MachineSnapshot target = live.get(event.machine);
                if (target == null && alertEvaluator.isDeferred(event.machine)) {
                    target = MonitorHistory.pendingIdentity(sql, worldId, event.machine);
                }
                boolean applies = CustomAlertEvaluator.appliesTo(rule, target, event.kind,
                    event.threshold, event.incident != null) && !rule.oneShot;
                if (applies && "ALL".equals(rule.recipientScope)) {
                    if (rule.notifyQq && "INHERIT".equals(rule.qqMode)) legacyQq.remove(event.incident);
                    if (rule.notifyGame) legacyGame.remove(event.incident);
                }
                if (event.legacyDelivery()) continue;
                boolean sameRule = applies && sameRecipient(event, rule);
                boolean cancelQq = event.qqStarted && (!sameRule || !rule.notifyQq || !event.qqMode.equals(rule.qqMode));
                boolean cancelGame = event.chatStarted && (!sameRule || !rule.notifyGame);
                if (cancelQq) qq.removeAlertEvent(sql, event.id);
                if (cancelGame) {
                    InGameAlerts.cancelRule(sql, event.id);
                    InGameAlerts.removeIncident(sql, event.id);
                    canceledGame.add(event.id);
                }
                if (cancelQq || cancelGame) RuleAlertEvents.disableDeliveries(sql, event, cancelQq, cancelGame);
            }
            for (long incident : legacyQq) qq.removeAlertEvent(sql, incident);
            for (long incident : legacyGame) {
                InGameAlerts.removeIncident(sql, incident);
                InGameAlerts.cancelRule(sql, incident);
                canceledGame.add(incident);
            }
            return written;
        }));
        alertRules = current;
        inGameAlerts.discardPendingRuleAlerts(canceledGame);
        inGameAlerts.discardPendingRuleDeliveries(canceledGameRules);
        nextAlertEvalAt = 0;
        return result;
    }

    private static Map<Long, AlertRule> rulesById(List<AlertRule> rules) {
        Map<Long, AlertRule> indexed = new HashMap<>();
        for (AlertRule rule : rules) indexed.put(rule.id, rule);
        return indexed;
    }

    private void restoreRuleAlerts(MonitorDatabase db, UUID world, long now) throws Exception {
        db.execute(sql -> MonitorDatabase.transact(sql, () -> {
            List<RuleAlertEvents.Event> stored = RuleAlertEvents.inWorld(sql, world, false);
            Map<UUID, Set<Kind>> legacy = MonitorHistory.activeKinds(sql, world);
            for (RuleAlertEvents.Event event : stored) {
                if (event.incident != null) foldFault(legacy, new FaultObservation(event.machine, 1, 0, now,
                    Change.REMOVED, event.kind, null));
            }
            alertEvaluator.restoreState(legacy, alertRules, live, now, (machine, rule, observation) -> {
                db.recordCustomAlert(observation, (connection, incident, event) -> {
                    qq.removeFault(connection, incident);
                    InGameAlerts.removeIncident(connection, incident);
                });
            }, (machineId, rule, kind) -> {
                long incident = RuleAlertEvents.openIncident(sql, machineId, kind);
                long id = MonitorDatabase.nextAlertEventId(sql);
                MonitorDatabase.reserveAlertEventId(sql, id);
                RuleAlertEvents.add(sql, id, rule, machineId, kind, incident, false, false, false);
            });
            alertEvaluator.restoreActive(stored, rulesById(alertRules));
            return null;
        }));
        restoreFaults(db.execute(sql -> MonitorHistory.activeKinds(sql, world)));
    }

    private void evictPurgedMachines(MonitorDatabase currentDb, List<UUID> purged) {
        Set<UUID> evicted = new LinkedHashSet<>();
        synchronized (liveLock) {
            for (UUID id : purged) {
                MachineSnapshot current = live.get(id);
                if (current == null || current.availability == MachineSnapshot.Availability.REMOVED) {
                    live.remove(id);
                    inactiveMachines.remove(id);
                    dirty.remove(id);
                    coalescedFrom.remove(id);
                    alertEvaluator.discardBaseline(id);
                    evicted.add(id);
                }
            }
            generation.incrementAndGet();
        }
        if (!evicted.isEmpty()) {
            alertEvaluator.forgetMachines(evicted);
            synchronized (faultStateLock) {
                for (UUID id : evicted) openFaults.remove(id);
            }
        }
        try {
            currentDb.execute(sql -> {
                reloadIdentities(sql);
                return null;
            });
        } catch (Exception ex) {
            LOG.warn("清理已移除机器后刷新标签与规则缓存失败", ex);
        }
    }

    static String formatMachineName(String alias, String original) {
        String cleanAlias = alias == null ? "" : alias.trim();
        String cleanOriginal = original == null ? "" : original.trim();
        if (cleanAlias.isEmpty()) return cleanOriginal;
        if (cleanOriginal.isEmpty() || cleanOriginal.equals(cleanAlias)
            || cleanAlias.endsWith("(" + cleanOriginal + ")")
            || cleanAlias.endsWith("（" + cleanOriginal + "）")) {
            return cleanAlias;
        }
        return cleanAlias + " (" + cleanOriginal + ")";
    }

    String resolveMachineName(MachineSnapshot machine) {
        MonitorHistory.Labels label = labels.get(machine.machineId);
        String original = null;
        DisplayAssets catalog = assets;
        if (catalog != null) {
            try {
                String localized = catalog.machine(machine.metaId, machineLocalNameKey(machine.metaId)).name;
                if (localized != null && !localized.trim().isEmpty()) original = localized.trim();
            } catch (IOException ex) {
                LOG.warn("查询机器中文名失败，回退至服务端名称", ex);
            }
        }
        if (original == null && machine.name != null && !machine.name.trim().isEmpty()) {
            original = machine.name.trim();
        }
        String formatted = formatMachineName(label != null ? label.alias : null, original);
        if (!formatted.isEmpty()) return formatted;
        return "meta:" + machine.metaId;
    }

    private void enqueueTick() {
        if (!tickQueued.compareAndSet(false, true)) return;
        try {
            writer.execute(() -> {
                try {
                    tickStorage(System.currentTimeMillis());
                } finally {
                    tickQueued.set(false);
                }
            });
        } catch (RejectedExecutionException ex) {
            tickQueued.set(false);
        }
    }

    /** 存储线程按指定时间推进本轮写入和维护。 */
    void tickStorage(long now) {
        MonitorConfig config = activeConfig;
        if (config == null) return;
        try {
            if (database != null && database.isClosed()) {
                database.close();
                database = null;
                auth.unavailable();
                retryStorageAt = now;
            }
            if (database == null) {
                if (now < retryStorageAt) return;
                openStorage(config, now);
            }
            MonitorDatabase current = database;
            if (current == null) return;
            reconcileQq(config, now);
            flush(current, config, now);
            current.execute(sql -> {
                inGameAlerts.persistDeliveredStarts(sql);
                return null;
            });
            if (now >= nextAlertEvalAt) {
                nextAlertEvalAt = now + 1000L;
                evaluateCustomAlerts(current, now);
            }
            current.execute(sql -> {
                inGameAlerts.transferRuleAlerts(sql, online, publicChatOnline, now);
                return null;
            });
            storageError = null;
            if (now >= maintenanceAt) {
                // 热修改保留策略与维护恰好同一轮时，禁止按旧的短保留期回收。
                RecipeHistory.configure(current, config.recipeBudgetMiB * 1024L * 1024L, config.recipeRetentionDays);
                maintenanceAt = now + TimeUnit.MINUTES.toMillis(10);
                current.execute(connection -> MonitorDatabase.transact(connection, () -> {
                    QqStore.maintain(connection, qq.appliedAccount(), config.qq.appId, now);
                    InGameAlerts.maintain(connection);
                    return null;
                }));
                storageUsage = current.maintenance(now, config.historyDays, config.dailyDays,
                    config.databaseMiB * 1024L * 1024L, (connection, id) -> {
                        qq.removeFault(connection, id);
                        InGameAlerts.removeIncident(connection, id);
                    }, purged -> evictPurgedMachines(current, purged));
                invalidateFaultPages();
                updateBackupUsage(current, config.databasePath.resolveSibling("backups"));
            } else if (current.maintenancePending()) {
                storageUsage = current.continueMaintenance(now, (connection, id) -> {
                    qq.removeFault(connection, id);
                    InGameAlerts.removeIncident(connection, id);
                }, purged -> evictPurgedMachines(current, purged));
                invalidateFaultPages();
            }
            if (now >= backupAt && backupCopy == null && !backupWorker.isShutdown()) {
                startBackup(current, config, now, false, null);
            }
            // 明细写入放在最后，失败重试不能阻止告警求值、常规历史维护和备份。
            flushRecipes(current, config, now);
            continueFlush(current, 7);
        } catch (Exception ex) {
            // 清理可能已提交，但后续统计失败。不可沿用清理前的后页。
            invalidateFaultPages();
            reportStorage(ex);
        }
    }

    private boolean needsFlush() {
        return pendingMachines() >= WRITE_BATCH || faults.size() >= WRITE_BATCH
            || !lowRecipeSpace && recipeQueue.size() >= WRITE_BATCH;
    }

    /** 每次只在写队列末尾追加一批，管理写与故障处理仍有机会先执行。失败后等下次正常调度。 */
    private void continueFlush(MonitorDatabase current, int remaining) {
        if (remaining <= 0 || flushQueued || clock.isShutdown() || !needsFlush()) return;
        flushQueued = true;
        try {
            writer.execute(() -> {
                flushQueued = false;
                if (database != current || storageError != null || clock.isShutdown() || !needsFlush()) return;
                try {
                    long now = System.currentTimeMillis();
                    flush(current, activeConfig, now);
                    flushRecipes(current, activeConfig, now);
                    continueFlush(current, remaining - 1);
                } catch (Exception ex) {
                    reportStorage(ex);
                }
            });
        } catch (RejectedExecutionException ex) {
            flushQueued = false;
            LOG.debug("写队列繁忙，下个调度周期继续清空积压", ex);
        }
    }

    /** SQLite 备份自行打开只读连接。启动、调度和审计收尾仍归单写线程。 */
    private CompletableFuture<Path> startBackup(MonitorDatabase db, MonitorConfig cfg, long now, boolean manual,
        UUID actor) throws Exception {
        if (backupCopy != null || backupWorker.isShutdown()) throw new IOException("备份正在执行或已停止");
        Path directory = cfg.databasePath.resolveSibling("backups");
        long audit = manual ? db.execute(sql -> ActivityLog.record(sql, actor, null, now, "admin",
            "backup_storage", "监控数据库", "pending")) : 0;
        CompletableFuture<Path> job = new CompletableFuture<>();
        backupCopy = job;
        CompletableFuture<Path> result = new CompletableFuture<>();
        lastBackup = result;
        finishBackup = () -> job.whenComplete((file, error) -> {
            if (error == null) {
                backupAt = now + TimeUnit.HOURS.toMillis(activeConfig.backupIntervalHours);
            } else if (!manual) {
                backupAt = now + BACKUP_RETRY_MS;
                reportStorage(error);
            }
            updateBackupUsage(db, directory);
            if (manual) {
                try {
                    requireDatabase().execute(sql -> {
                        ActivityLog.finish(sql, audit, error == null ? "done" : "failed");
                        return null;
                    });
                } catch (Exception ex) {
                    LOG.warn("备份结果写入操作日志失败，记录 {}", audit, ex);
                }
            }
            if (error == null) result.complete(file);
            else result.completeExceptionally(error);
        });
        try {
            backupWorker.execute(() -> {
                try {
                    job.complete(db.backup(directory, now, cfg.backupsToKeep));
                } catch (Exception ex) {
                    job.completeExceptionally(ex);
                }
                try {
                    writer.execute(this::finishBackupIfReady);
                } catch (RejectedExecutionException ex) {
                    LOG.debug("备份收尾由已排队的写任务或停服流程接管", ex);
                }
            });
        } catch (RejectedExecutionException ex) {
            job.completeExceptionally(new IOException("备份服务已停止", ex));
            finishBackupIfReady();
        }
        return result;
    }

    private void finishBackupIfReady() {
        if (backupCopy == null || !backupCopy.isDone()) return;
        Runnable finish = finishBackup;
        backupCopy = null;
        finishBackup = null;
        finish.run();
    }

    private void updateBackupUsage(MonitorDatabase db, Path directory) {
        try {
            backupBytes = db.backupBytes(directory);
        } catch (IOException ex) {
            backupBytes = null;
            LOG.warn("无法统计监控备份占用", ex);
        }
    }

    private static long nextBackup(MonitorDatabase db, MonitorConfig cfg, long now) throws IOException {
        Long last = db.lastBackupAt(cfg.databasePath.resolveSibling("backups"));
        long earliest = now + TimeUnit.MINUTES.toMillis(1);
        if (last == null) return earliest;
        return Math.max(earliest, Math.min(last, now) + TimeUnit.HOURS.toMillis(cfg.backupIntervalHours));
    }

    private void retire(MonitorHttpServer old) {
        retiredHttp.add(old);
        try {
            // 网页发起改端口时，先让发起修改的请求收到保存结果。
            clock.schedule(() -> {
                if (retiredHttp.remove(old)) old.close();
            }, 1, TimeUnit.SECONDS);
        } catch (RejectedExecutionException ex) {
            if (retiredHttp.remove(old)) old.close();
        }
    }

    private static final class IdentityCache {
        final Map<UUID, UUID> aliases;
        final Map<UUID, MonitorHistory.Labels> labels;
        final List<AlertRule> rules;

        IdentityCache(java.sql.Connection sql, UUID world) throws java.sql.SQLException {
            aliases = world == null ? Collections.emptyMap() : MachineIdentities.liveAliases(sql, world);
            labels = MonitorHistory.labels(sql);
            rules = MonitorHistory.alertRules(sql);
        }
    }

    private void reloadIdentities(java.sql.Connection connection) throws java.sql.SQLException {
        applyIdentities(new IdentityCache(connection, worldId));
    }

    private void applyIdentities(IdentityCache cache) {
        aliases = cache.aliases;
        labels = cache.labels;
        alertRules = cache.rules;
    }

    /** 在同一事务读取转移后的设置和故障。只有提交成功才能改动内存中的绑定和待发通知。 */
    private void reconcileBatch(MonitorDatabase db, List<MachineSnapshot> batch, Map<UUID, UUID> changed,
        Map<UUID, Archive> empty, Map<UUID, Long> gaps, MonitorConfig cfg, long gapThreshold, long now) throws Exception {
        Map<UUID, UUID> changes = new HashMap<>();
        Map<UUID, Set<Kind>> active = new HashMap<>();
        Set<UUID> rejected = new LinkedHashSet<>();
        List<MachineSnapshot> retained = new ArrayList<>();
        // 游戏线程先发布旧机事件再换号。旧事件与身份转移一同提交，失败时保留原队列和投递顺序。
        Set<UUID> retiring = new LinkedHashSet<>(changed.values());
        retiring.addAll(empty.keySet());
        Map<UUID, List<FaultWrite>> queued = new HashMap<>();
        List<FaultWrite> pendingWrites = new ArrayList<>();
        if (retryFault != null) pendingWrites.add(retryFault);
        pendingWrites.addAll(faults);
        for (FaultWrite write : pendingWrites) {
            UUID id = write.event.machineId;
            if (retiring.contains(id)) queued.computeIfAbsent(id, key -> new ArrayList<>()).add(write);
        }
        List<InGameAlerts.Alert> chat = new ArrayList<>();
        IdentityCache cache = db.execute(sql -> MonitorDatabase.transact(sql, () -> {
            recordCoalescedGaps(db, batch, gaps);
            // 按首次发布顺序处理连续换号 A→B→C，B 的恢复必须在 A 的故障转入之后生效。
            int start = 0;
            for (int i = 0; i < batch.size(); i++) {
                MachineSnapshot snapshot = batch.get(i);
                UUID prior = changed.get(snapshot.machineId);
                Archive archive = empty.get(snapshot.machineId);
                if (prior == null && archive == null) continue;
                // 原位置确认空置后，先归档再处理后续机器。不能把上次运行的 UNKNOWN 当成本轮采样。
                db.recordSnapshots(batch.subList(start, archive == Archive.ONLY ? i : i + 1), gapThreshold);
                start = i + 1;
                if (prior != null) {
                    for (FaultWrite write : queued.getOrDefault(prior, Collections.emptyList())) {
                        recordFault(db, cfg, now, gapThreshold, write, chat);
                    }
                    MachineIdentities.reconcilePosition(sql, snapshot, now, gapThreshold);
                }
                if (archive != null) {
                    for (FaultWrite write : queued.getOrDefault(snapshot.machineId, Collections.emptyList())) {
                        recordFault(db, cfg, now, gapThreshold, write, chat);
                    }
                    if (!MachineIdentities.archive(sql, snapshot, db.runId(), now)) rejected.add(snapshot.machineId);
                }
            }
            db.recordSnapshots(batch.subList(start, batch.size()), gapThreshold);
            IdentityCache refreshed = new IdentityCache(sql, worldId);
            refreshed.aliases.forEach((old, current) -> {
                // 同批换号后又确认空位时，历史仍归属于最终 UUID，但通知和活动状态必须撤销。
                if (!aliases.containsKey(old)) {
                    changes.put(old, current != null && refreshed.aliases.containsKey(current) ? null : current);
                }
            });
            if (!changes.isEmpty()) active.putAll(MonitorHistory.activeKinds(sql, worldId));
            // 扫描证据过期时保留最新持久快照，不能把未确认的归档当作成功。
            rejected.removeAll(refreshed.aliases.keySet());
            if (!rejected.isEmpty()) {
                for (MachineSnapshot snapshot : MonitorHistory.lastMachines(sql, worldId, now - TimeUnit.HOURS.toMillis(24))) {
                    if (rejected.contains(snapshot.machineId)) retained.add(snapshot);
                }
            }
            return refreshed;
        }));
        if (!queued.isEmpty()) {
            if (retryFault != null && queued.containsKey(retryFault.event.machineId)) retryFault = null;
            Set<FaultWrite> committed = new LinkedHashSet<>();
            queued.values().forEach(committed::addAll);
            faults.removeIf(committed::contains);
        }
        applyIdentities(cache);
        alertEvaluator.reconcileIdentities(changes);
        inGameAlerts.reconcileIdentities(changes, chat);
        if (!changes.isEmpty()) {
            Set<UUID> targets = new LinkedHashSet<>(changes.values());
            targets.remove(null);
            synchronized (faultStateLock) {
                // 读端不持锁。先在局部副本合入恢复事件，避免把已恢复的故障短暂暴露给采样线程。
                if (retryFault != null && targets.contains(retryFault.event.machineId)) foldFault(active, retryFault.event);
                for (FaultWrite pending : faults) {
                    if (targets.contains(pending.event.machineId)) foldFault(active, pending.event);
                }
                for (UUID old : changes.keySet()) openFaults.remove(old);
                for (UUID id : targets) {
                    if (active.containsKey(id)) openFaults.put(id, active.get(id));
                    else openFaults.remove(id);
                }
            }
        }
        synchronized (liveLock) {
            for (UUID id : empty.keySet()) {
                missing.remove(id);
                alertEvaluator.resume(id);
            }
            for (UUID current : changed.keySet()) {
                UUID prior = replacements.remove(current);
                alertEvaluator.resume(prior);
                alertEvaluator.resume(current);
            }
            for (MachineSnapshot snapshot : retained) {
                if (live.containsKey(snapshot.machineId)) continue;
                if (snapshot.availability != MachineSnapshot.Availability.REMOVED
                    && occupants.putIfAbsent(new Position(snapshot), snapshot.machineId) != null) continue;
                live.put(snapshot.machineId, snapshot);
                inactiveMachines.add(snapshot.machineId);
            }
        }
        invalidateFaultPages();
        generation.incrementAndGet();
    }

    private static void recordCoalescedGaps(MonitorDatabase db, List<MachineSnapshot> batch, Map<UUID, Long> gaps)
        throws java.sql.SQLException {
        if (gaps.isEmpty()) return;
        for (MachineSnapshot snapshot : batch) {
            Long from = gaps.get(snapshot.machineId);
            if (from != null) {
                db.recordGap(snapshot.machineId, from, Math.max(from + 1, snapshot.observedAt), "observation_queue");
            }
        }
    }

    private void flush(MonitorDatabase db, MonitorConfig cfg, long now) throws Exception {
        Map<UUID, UUID> changed = new LinkedHashMap<>();
        Map<UUID, Archive> empty = new HashMap<>();
        Map<UUID, Long> gaps = new HashMap<>();
        List<MachineSnapshot> batch = new ArrayList<>(WRITE_BATCH);
        synchronized (liveLock) {
            var pending = dirty.values().iterator();
            while (pending.hasNext() && batch.size() < WRITE_BATCH) {
                MachineSnapshot snapshot = pending.next();
                batch.add(snapshot);
                Long from = coalescedFrom.remove(snapshot.machineId);
                if (from != null) gaps.put(snapshot.machineId, from);
                UUID prior = replacements.get(snapshot.machineId);
                if (prior != null) changed.put(snapshot.machineId, prior);
                Archive archive = missing.get(snapshot.machineId);
                if (archive != null) empty.put(snapshot.machineId, archive);
                pending.remove();
            }
        }
        long gap = gapStart.getAndSet(0);
        if (gap != 0) {
            try {
                db.recordGap(null, gap, Math.max(gap + 1, now), "observation_queue");
            } catch (java.sql.SQLException ex) {
                markGap(gap);
                restoreBatch(batch, gaps);
                throw ex;
            }
        }
        long gapThreshold = Math.min(60_000, Math.max(5_000, cfg.samplingIntervalMs * 3L));
        try {
            if (!changed.isEmpty() || !empty.isEmpty()) {
                reconcileBatch(db, batch, changed, empty, gaps, cfg, gapThreshold, now);
            } else if (gaps.isEmpty()) {
                db.recordSnapshots(batch, gapThreshold);
            } else {
                db.execute(sql -> MonitorDatabase.transact(sql, () -> {
                    recordCoalescedGaps(db, batch, gaps);
                    db.recordSnapshots(batch, gapThreshold);
                    return null;
                }));
            }
        } catch (Exception ex) {
            restoreBatch(batch, gaps);
            throw ex;
        }
        for (int index = 0; index < WRITE_BATCH; index++) {
            FaultWrite pending = retryFault == null ? faults.poll() : retryFault;
            if (pending == null) break;
            retryFault = pending;
            // 新身份可能排在下一批快照中，不能提前消费它的恢复事件。
            synchronized (liveLock) {
                if (coalescedFrom.containsKey(pending.event.machineId)
                    || replacements.containsKey(pending.event.machineId)
                    || (!missing.isEmpty() && dirty.containsKey(pending.event.machineId))) break;
            }
            List<InGameAlerts.Alert> pendingChat = new ArrayList<>();
            recordFault(db, cfg, now, gapThreshold, pending, pendingChat);
            invalidateFaultPages();
            inGameAlerts.enqueueAll(pendingChat);
            retryFault = null;
        }
    }

    private void recordFault(MonitorDatabase db, MonitorConfig cfg, long now, long gapThreshold, FaultWrite pending,
        List<InGameAlerts.Alert> pendingChat) throws java.sql.SQLException {
        if (pending.snapshot != null) db.recordSnapshots(Collections.singletonList(pending.snapshot), gapThreshold);
        db.record(pending.event, (connection, incident, event) -> {
            MachineSnapshot machine = pending.snapshot;
            if (event.change == FaultObservation.Change.REMOVED) {
                qq.removeFault(connection, incident);
                InGameAlerts.removeIncident(connection, incident);
                return;
            }
            if (event.baseline || machine == null) return;
            String detail = event.kind == Kind.MAINTENANCE_FAILURE && MaintenanceDetail.isToolDetail(event.gtReason)
                ? event.gtReason : null;
            String machineName = resolveMachineName(machine);
            qq.recordFault(connection, new QqFault(incident, event.machineId,
                machineName, machine.dimension,
                machine.x, machine.y, machine.z, event.kind, event.change, event.observedAt, false, detail));
            InGameAlerts.recordNative(connection, cfg, incident, machine, machineName, event, detail, now,
                pendingChat);
        });
    }

    private void restoreBatch(List<MachineSnapshot> batch, Map<UUID, Long> gaps) {
        synchronized (liveLock) {
            gaps.forEach((id, from) -> coalescedFrom.merge(id, from, Math::min));
            // 重试仍须先写前一批，避免后续换号越过尚未提交的前驱。
            Map<UUID, MachineSnapshot> later = new LinkedHashMap<>(dirty);
            dirty.clear();
            for (MachineSnapshot snapshot : batch) {
                MachineSnapshot newer = later.remove(snapshot.machineId);
                // 取出本批后游戏线程才确认空位，回滚时仍须先补写本批快照。
                if (newer != null) missing.replace(snapshot.machineId, Archive.ONLY, Archive.AFTER_WRITE);
                if (newer != null && changesHistory(snapshot, newer)) {
                    coalescedFrom.merge(snapshot.machineId, snapshot.observedAt, Math::min);
                }
                dirty.put(snapshot.machineId, newer == null ? snapshot : newer);
            }
            dirty.putAll(later);
        }
    }

    private void flushRecipes(MonitorDatabase db, MonitorConfig cfg, long now) throws Exception {
        // 空间不足时优先保留常规状态和告警。积压仍受原队列上限约束，恢复后先登记缺口。
        if (now >= checkRecipeSpaceAt || checkRecipeSpaceAt - now > 5000) {
            long free = Files.getFileStore(cfg.databasePath).getUsableSpace();
            boolean low = free < (64L << 20);
            if (low && !lowRecipeSpace) LOG.warn("监控磁盘可用空间不足 64 MiB，暂停配方明细写入");
            if (!low && lowRecipeSpace) LOG.info("监控磁盘空间已恢复，继续写入配方明细");
            lowRecipeSpace = low;
            checkRecipeSpaceAt = now + 5000;
        }
        if (lowRecipeSpace) return;
        long missing = recipeGapStart.getAndSet(0);
        if (missing != 0) {
            try {
                db.execute(sql -> {
                    RecipeHistory.gap(sql, missing, Math.max(missing + 1, now), "recipe_queue");
                    return null;
                });
            } catch (Exception ex) {
                recipeGapStart.accumulateAndGet(missing, (old, value) -> old == 0 ? value : Math.min(old, value));
                throw ex;
            }
        }
        // 写入事务失败时保留该批，下次先重试同一批次，再按提交顺序继续。
        if (recipeBatch.isEmpty()) recipeBatchSize = recipeQueue.drainTo(recipeBatch, WRITE_BATCH);
        RecipeHistory.record(db, recipeBatch, now, cfg.recipeBudgetMiB * 1024L * 1024L, cfg.recipeRetentionDays);
        recipeBatch.clear();
        recipeBatchSize = 0;
    }

    private void evaluateCustomAlerts(MonitorDatabase db, long now) throws Exception {
        List<AlertRule> rules = alertRules;
        if (rules.isEmpty() && live.isEmpty()) return;
        alertEvaluator.evaluate(rules, live, now, (machine, ruleId, rule, event) -> {
            if (event.change == Change.STARTED) return beginRuleAlert(db, machine, rule, event);
            endRuleAlert(db, machine, ruleId, rule, event);
            return true;
        }, id -> db.execute(sql -> {
            MonitorHistory.armQuickAlertRule(sql, id);
            return null;
        }));
        for (RuleAlertEvents.Event stored : db.execute(sql -> RuleAlertEvents.inWorld(sql, worldId, true))) {
            MachineSnapshot machine = live.get(stored.machine);
            if (machine != null && CustomAlertEvaluator.recoveryHolds(stored.kind, stored.threshold, machine)) {
                Change change = machine.availability == MachineSnapshot.Availability.REMOVED
                    ? Change.REMOVED : Change.RECOVERED;
                closeRuleEvent(db, machine, null, new FaultObservation(stored.machine, 1, machine.gameTick, now,
                    change, stored.kind, null), stored);
            }
        }
    }

    private boolean beginRuleAlert(MonitorDatabase db, MachineSnapshot machine, AlertRule rule, FaultObservation event)
        throws Exception {
        boolean notice = "NOTICE".equals(rule.category);
        boolean accepted = db.execute(sql -> MonitorDatabase.transact(sql, () -> {
            boolean muted = MonitorHistory.isSilenced(sql, event.machineId, event.kind, event.observedAt);
            if (muted && rule.oneShot) return false;
            long id = MonitorDatabase.nextAlertEventId(sql);
            UUID recipient = ruleRecipient(rule);
            boolean reachableScope = "ALL".equals(rule.recipientScope) || recipient != null;
            String name = resolveMachineName(machine);
            boolean queuedQq = !muted && reachableScope && rule.notifyQq && qq.recordCustomAlert(sql,
                ruleQqMessage(id, machine, name, rule.name, event), rule.id, recipient, rule.qqMode, notice, rule.oneShot);
            boolean queuedChat = !muted && reachableScope && rule.notifyGame && InGameAlerts.queueRule(sql,
                ruleChatMessage(id, rule.id, machine, name, rule.name, event, recipient, notice), rule.oneShot,
                recipient == null ? publicChatOnline : online, event.observedAt);
            if (rule.oneShot && !queuedQq && !queuedChat) return false;
            db.ensureRuleMachine(machine);
            MonitorDatabase.reserveAlertEventId(sql, id);
            Long incident = null;
            if (!notice) {
                FaultObservation display = "SELF".equals(rule.recipientScope)
                    ? new FaultObservation(event.machineId, event.sequence, event.gameTick, event.observedAt,
                        Change.STARTED, event.kind, "个人通知规则") : event;
                db.recordCustomAlert(display, (connection, faultId, observation) -> {});
                incident = RuleAlertEvents.openIncident(sql, event.machineId, event.kind);
                if (queuedQq) qq.associateCustomFault(sql, id, incident);
            }
            if (!rule.oneShot || !notice) {
                RuleAlertEvents.add(sql, id, rule, event.machineId, event.kind, incident, rule.oneShot, queuedQq, queuedChat);
            }
            if (rule.oneShot && !MonitorHistory.consumeAlertRule(sql, rule, event.observedAt)) {
                throw new java.sql.SQLException("一次性通知规则已经变更");
            }
            return true;
        }));
        if (!accepted) return false;
        if (rule.oneShot) {
            List<AlertRule> remaining = new ArrayList<>(alertRules);
            remaining.removeIf(candidate -> candidate.id == rule.id);
            alertRules = remaining;
        }
        if (!notice) publishRuleFault(event);
        else generation.incrementAndGet();
        return true;
    }

    private void endRuleAlert(MonitorDatabase db, MachineSnapshot machine, long ruleId, AlertRule rule,
        FaultObservation event) throws Exception {
        RuleAlertEvents.Event stored = db.execute(sql -> RuleAlertEvents.find(sql, ruleId, event.machineId));
        if (stored != null && !stored.detached) closeRuleEvent(db, machine, rule, event, stored);
    }

    private void closeRuleEvent(MonitorDatabase db, MachineSnapshot machine, AlertRule rule, FaultObservation event,
        RuleAlertEvents.Event stored) throws Exception {
        Set<Long> canceledGame = new LinkedHashSet<>();
        boolean closed = db.execute(sql -> MonitorDatabase.transact(sql, () -> {
            if (!stored.detached && !stored.legacyDelivery()) {
                boolean recovered = event.change == Change.RECOVERED && machine != null && rule != null && rule.enabled;
                boolean sameScope = recovered && sameRecipient(stored, rule);
                if (stored.qqStarted) {
                    if (sameScope && rule.notifyQq && stored.qqMode.equals(rule.qqMode)) {
                        qq.recordCustomAlert(sql, ruleQqMessage(stored.id, machine, resolveMachineName(machine),
                            null, event), stored.ruleId, stored.player, stored.qqMode, stored.incident == null, false);
                    } else {
                        qq.removeAlertEvent(sql, stored.id);
                    }
                }
                if (stored.chatStarted) {
                    if (stored.chatDispatched && sameScope && stored.incident != null && rule.notifyGame
                        && !MonitorHistory.isSilenced(sql, event.machineId, event.kind, event.observedAt)) {
                        InGameAlerts.queueRule(sql, ruleChatMessage(stored.id, stored.ruleId, machine, resolveMachineName(machine),
                            rule.name, event, stored.player, false), false, online, event.observedAt);
                    } else if (!recovered || stored.incident != null) {
                        InGameAlerts.cancelRule(sql, stored.id);
                        canceledGame.add(stored.id);
                    }
                }
            }
            if (!RuleAlertEvents.end(sql, stored)) return false;
            db.recordCustomAlert(event, (connection, incident, observation) -> {
                // 升级前的投递只认共同的故障编号，最后一个匹配规则结束时才收敛。
                if (observation.change != Change.RECOVERED || machine == null) {
                    qq.removeAlertEvent(connection, incident);
                    InGameAlerts.removeIncident(connection, incident);
                    return;
                }
                String name = resolveMachineName(machine);
                qq.recordFault(connection, ruleQqMessage(incident, machine, name, null, observation));
                if (InGameAlerts.consumeActive(connection, incident)
                    && !MonitorHistory.isSilenced(connection, observation.machineId, observation.kind, observation.observedAt)) {
                    InGameAlerts.queueRule(connection, ruleChatMessage(incident, 0, machine, name, null, observation,
                        null, false), false, publicChatOnline, observation.observedAt);
                }
            });
            return true;
        }));
        inGameAlerts.discardPendingRuleAlerts(canceledGame);
        if (closed) publishRuleFault(event);
    }

    private void publishRuleFault(FaultObservation event) {
        synchronized (faultStateLock) {
            foldFault(openFaults, event);
            invalidateFaultPages();
        }
        generation.incrementAndGet();
    }

    private static UUID ruleRecipient(AlertRule rule) {
        return "SELF".equals(rule.recipientScope) ? rule.creatorPlayerId : null;
    }

    private static boolean sameRecipient(RuleAlertEvents.Event event, AlertRule rule) {
        return event.scope.equals(rule.recipientScope) && Objects.equals(event.player, ruleRecipient(rule));
    }

    private static QqFault ruleQqMessage(long id, MachineSnapshot machine, String name, String detail,
        FaultObservation event) {
        return new QqFault(id, machine.machineId, name, machine.dimension, machine.x, machine.y, machine.z,
            event.kind, event.change, event.observedAt, true, detail);
    }

    private static InGameAlerts.Alert ruleChatMessage(long id, long ruleId, MachineSnapshot machine, String name, String detail,
        FaultObservation event, UUID recipient, boolean notice) {
        return new InGameAlerts.Alert(id, machine.machineId, name, machine.dimension, machine.x, machine.y, machine.z,
            event.kind, event.change, detail, event.observedAt, recipient, notice, ruleId);
    }

    private void reportStorage(Throwable error) {
        storageError = "存储操作失败，请查看服务端日志";
        long now = System.currentTimeMillis();
        if (now - lastStorageError >= 30_000 || now < lastStorageError) {
            lastStorageError = now;
            LOG.error(storageError, error);
        }
    }

    private static void closeAssets(DisplayAssets catalog) {
        if (catalog == null) return;
        try {
            catalog.close();
        } catch (java.sql.SQLException ex) {
            LOG.warn("关闭显示资源索引失败", ex);
        }
    }

    private void closeServices() {
        if (backupCopy != null) {
            backupCopy.completeExceptionally(new IOException("停服时备份未能完成"));
            finishBackupIfReady();
        }
        if (web != null) web.close();
        retiredHttp.forEach(MonitorHttpServer::close);
        closeAssets(assets);
        MonitorDatabase current = database;
        if (current != null) {
            try (MonitorDatabase closing = current) {
                MonitorConfig cfg = activeConfig;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                if (cfg != null) {
                    do {
                        flush(closing, cfg, System.currentTimeMillis());
                    } while ((!dirty.isEmpty() || !missing.isEmpty() || !faults.isEmpty() || retryFault != null)
                        && System.nanoTime() < deadline);
                    while ((!recipeQueue.isEmpty() || !recipeBatch.isEmpty() || recipeGapStart.get() != 0)
                        && System.nanoTime() < deadline) {
                        try {
                            flushRecipes(closing, cfg, System.currentTimeMillis());
                            if (lowRecipeSpace) break;
                        } catch (Exception ex) {
                            LOG.error("停服时配方写入失败，将登记剩余明细缺口", ex);
                            break;
                        }
                    }
                }
                closing.execute(sql -> {
                    inGameAlerts.persistDeliveredStarts(sql);
                    return null;
                });
                if (!recipeQueue.isEmpty() || !recipeBatch.isEmpty() || recipeGapStart.get() != 0) {
                    long now = System.currentTimeMillis();
                    closing.execute(sql -> {
                        long from = recipeGapStart.get() == 0 ? now : recipeGapStart.get();
                        if (!recipeQueue.isEmpty()) from = Math.min(from, recipeQueue.element().startedAt);
                        if (!recipeBatch.isEmpty()) from = Math.min(from, recipeBatch.get(0).startedAt);
                        RecipeHistory.gap(sql, from, now + 1, "recipe_shutdown");
                        return null;
                    });
                    LOG.warn("停服写入剩余 {} 条配方，已登记明细缺口", recipeQueue.size() + recipeBatch.size());
                }
                if (!dirty.isEmpty() || !missing.isEmpty() || !faults.isEmpty() || retryFault != null) {
                    long now = System.currentTimeMillis();
                    long from = now;
                    for (MachineSnapshot snapshot : dirty.values()) from = Math.min(from, snapshot.observedAt);
                    for (long earliest : coalescedFrom.values()) from = Math.min(from, earliest);
                    for (FaultWrite fault : faults) from = Math.min(from, fault.event.observedAt);
                    if (retryFault != null) from = Math.min(from, retryFault.event.observedAt);
                    closing.recordGap(null, from, now + 1, "shutdown_backlog");
                    LOG.warn("停服写入剩余 {} 台机器和 {} 条故障，已记录历史缺口", dirty.size(),
                        faults.size() + (retryFault == null ? 0 : 1));
                }
            } catch (Exception ex) {
                LOG.error("关闭监控数据库失败", ex);
            }
        }
    }

    @Override
    public void close() {
        inGameAlerts.close();
        clock.shutdownNow();
        backupWorker.shutdown();
        try {
            // QQ 发出的请求仍需使用单写线程保存结果，停服等待有上限。
            qq.stop().get(5, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException ex) {
            LOG.warn("QQ 后台未能在停服等待时间内保存全部投递结果", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            try {
                if (!backupWorker.awaitTermination(3, TimeUnit.SECONDS)) {
                    backupWorker.shutdownNow();
                    LOG.warn("备份未在停服等待时间内结束");
                }
            } catch (InterruptedException ex) {
                backupWorker.shutdownNow();
                Thread.currentThread().interrupt();
            }
            writer.shutdown();
        }
        try {
            if (!writer.awaitTermination(5, TimeUnit.SECONDS)) {
                writer.shutdownNow();
                LOG.warn("监控后台未在停服等待时间内结束");
            }
        } catch (InterruptedException ex) {
            writer.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /** 在线玩家的不可变坐标快照，供“附近机器”筛选只读查询。 */
    static final class PlayerLocation {

        final int dimension;
        final double x;
        final double y;
        final double z;
        final long observedAt;

        PlayerLocation(int dimension, double x, double y, double z, long observedAt) {
            this.dimension = dimension;
            this.x = x;
            this.y = y;
            this.z = z;
            this.observedAt = observedAt;
        }
    }

    private static final class FaultWrite {
        final MachineSnapshot snapshot;
        final FaultObservation event;

        FaultWrite(MachineSnapshot snapshot, FaultObservation event) {
            this.snapshot = snapshot;
            this.event = event;
        }
    }
}
