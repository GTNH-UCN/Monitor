package dev.ruikoto.gtnhmonitor.bootstrap;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.sun.management.OperatingSystemMXBean;

import dev.ruikoto.gtnhmonitor.model.FaultObservation;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.RecipeCommit;
import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot;
import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot.Resource;
import dev.ruikoto.gtnhmonitor.storage.MonitorDatabase;

/** 在独立 JVM 里驱动发布版后台，跳过 Minecraft 对象并使用真实 HTTP 和 SQLite。 */
public final class BackendLoadFixture {

    private static final int MACHINES = 1000;
    private static final int HISTORY_MINUTES = 60;
    private static final int RECIPES = 100;
    private static final UUID WORLD = new UUID(1, 1);
    private final List<RecipeSnapshot> recipes = new ArrayList<>(RECIPES);
    private final OperatingSystemMXBean os = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private final MonitorRuntime runtime;
    private final Path database;
    private final boolean displayPack;
    private final ScheduledExecutorService sampling = Executors.newSingleThreadScheduledExecutor();
    private volatile long lastObservation;
    private volatile long published;
    private volatile long runs;
    private int burst;
    private long frame = HISTORY_MINUTES + 1;

    private BackendLoadFixture(MonitorRuntime runtime, Path database, boolean displayPack) {
        this.runtime = runtime;
        this.database = database;
        this.displayPack = displayPack;
    }

    public static void main(String[] args) throws Exception {
        Path scratch = Paths.get(args[0]).toAbsolutePath();
        Path game = Files.createDirectory(scratch.resolve("game"));
        Path config = Files.createDirectory(game.resolve("config")).resolve("gtnhmonitor.json");
        int port;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        boolean displayPack = args.length == 2;
        String assets = displayPack ? ",\"assets\":{\"path\":\"" + escapedPath(args[1]) + "\"}" : "";
        Files.write(config, ("{\"web\":{\"port\":" + port + "},\"qq\":{\"enabled\":false}" + assets + "}")
            .getBytes(StandardCharsets.UTF_8));
        try (MonitorRuntime backend = new MonitorRuntime(config, game);
            BufferedReader commands = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            BackendLoadFixture fixture = new BackendLoadFixture(backend, scratch.resolve("game-monitor-data/monitor.db"),
                displayPack);
            try {
                output("READY " + port);
                String line;
                while ((line = commands.readLine()) != null && !"QUIT".equals(line)) fixture.command(line, port);
            } finally {
                fixture.stopSampling();
            }
        }
    }

    private void command(String line, int port) throws Exception {
        String[] args = line.split(" ");
        switch (args[0]) {
            case "BASELINE":
                System.gc();
                Thread.sleep(250);
                measure();
                break;
            case "REGISTER":
                output("SESSION " + runtime.auth().register(args[1], UUID.randomUUID().toString()));
                break;
            case "SEED":
                seed(port);
                output("SEEDED");
                break;
            case "BURST":
            case "START":
                burst = "BURST".equals(line) ? 12 : 0;
                sampling.scheduleAtFixedRate(this::frame, 0, 1, TimeUnit.SECONDS);
                output("STARTED");
                break;
            case "SAMPLE":
                measure();
                break;
            case "STOP":
                stopSampling();
                int persisted = awaitPersisted();
                System.gc();
                Thread.sleep(250);
                measure();
                output("PERSISTED " + persisted);
                break;
            default:
                throw new IllegalArgumentException("未知的本地测试指令");
        }
    }

    private void seed(int port) throws Exception {
        for (int index = 0; index < RECIPES; index++) {
            List<Resource> inputs = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                String registry = displayPack ? "gregtech:gt.blockmachines" : "gregtech:component_" + i;
                int metadata = displayPack ? 401 + (index + i) % 24 : index;
                inputs.add(new Resource("item", registry, metadata, null,
                    "物料组件 " + i, "8", "item", null));
            }
            inputs.add(new Resource("fluid", "distilled_water", 0, null, "蒸馏水", "1000", "mB", null));
            List<Resource> outputs = Arrays.asList(
                new Resource("item", "gregtech:product_" + index, 0, null, "加工产物 " + index, "16", "item", 10000),
                new Resource("fluid", "steam", 0, null, "蒸汽", "200", "mB", 5000));
            recipes.add(new RecipeSnapshot("load-recipe-" + index, inputs, outputs, 200, 128));
        }
        // 每分钟一组历史数据填充聚合桶。实时负载另以一秒一组观测。
        long start = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(HISTORY_MINUTES + 1);
        try (MonitorDatabase db = MonitorDatabase.open(database, start)) {
            for (int minute = 0; minute <= HISTORY_MINUTES; minute++) {
                long at = start + TimeUnit.MINUTES.toMillis(minute);
                db.recordSnapshots(snapshots(at, minute + 1), 60_000);
            }
        }
        runtime.setWorldId(WORLD);
        runtime.start();
        String listener = "HTTP 监听 /127.0.0.1:" + port + "，";
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while ((!runtime.storageReady() || !runtime.status().startsWith(listener)) && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        if (!runtime.storageReady() || !runtime.status().startsWith(listener)) {
            throw new IllegalStateException("本地压测实例未能打开指定监听器：" + runtime.status());
        }
        if (displayPack && runtime.assets() == null) throw new IllegalStateException("指定的显示资源包未加载");
        for (int i = 0; i < 12; i++) {
            MachineSnapshot machine = snapshot(i, System.currentTimeMillis(), frame);
            runtime.fault(machine, new FaultObservation(machine.machineId, (frame + 1) * MACHINES + i, frame * 20,
                machine.observedAt, FaultObservation.Change.STARTED, FaultObservation.Kind.ELECTRIC_POWER_LOSS,
                "local_benchmark"));
        }
    }

    private void frame() {
        long at = System.currentTimeMillis();
        int cycles = burst > 0 ? 3 : 1;
        for (int cycle = 0; cycle < cycles; cycle++) {
            for (int index = 0; index < MACHINES; index++) {
                MachineSnapshot machine = snapshot(index, at, frame);
                if (machine.recipe != null) {
                    runtime.recipeCommitted(new RecipeCommit(machine.machineId, WORLD, machine.runSequence,
                        machine.gameTick, at, machine.recipe, machine.parallel, (index + frame) / 8));
                    runs++;
                }
                if (cycle == cycles - 1) runtime.publish(machine);
            }
            frame++;
        }
        if (burst > 0) burst--;
        published += MACHINES;
        lastObservation = at;
    }

    private List<MachineSnapshot> snapshots(long at, long sequence) {
        List<MachineSnapshot> batch = new ArrayList<>(MACHINES);
        for (int index = 0; index < MACHINES; index++) batch.add(snapshot(index, at, sequence));
        return batch;
    }

    private MachineSnapshot snapshot(int index, long at, long sequence) {
        boolean running = burst > 0 || (index + sequence) % 8 != 0;
        return new MachineSnapshot(new UUID(0, index + 1L), WORLD, index % 3, index, 64, index % 117,
            400 + index % 25, "模拟生产机 " + index, "gregtech.api.metatileentity.MeasurementFixture",
            MachineSnapshot.Availability.LOADED,
            running ? MachineSnapshot.Activity.RUNNING : MachineSnapshot.Activity.IDLE, true, true,
            MachineSnapshot.EnergyKind.EU, at, sequence * MACHINES + index, sequence * 20,
            running ? (int) ((sequence * 20) % 200) : 0, running ? 200 : 0, running ? 128L : null,
            1, sequence * MACHINES + index, running ? recipes.get(index % RECIPES) : null);
    }

    private void measure() {
        long heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
        com.sun.management.ThreadMXBean threads =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long allocated = 0, http = 0, gc = 0;
        for (java.lang.management.GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            gc += Math.max(0, bean.getCollectionTime());
        }
        for (long id : threads.getAllThreadIds()) {
            java.lang.management.ThreadInfo info = threads.getThreadInfo(id);
            long bytes = Math.max(0L, threads.getThreadAllocatedBytes(id));
            allocated += bytes;
            if (info != null && info.getThreadName().equals("GTNH Monitor HTTP")) http += bytes;
        }
        output("METRICS " + System.nanoTime() + " " + os.getProcessCpuTime() + " " + heap + " "
            + lastObservation + " " + published + " " + runtime.live().size() + " " + runtime.droppedMachines() + " "
            + runtime.droppedFaults() + " " + runtime.storageReady() + " " + allocated + " " + http + " " + gc + " " + runs);
    }

    private int awaitPersisted() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        int count = 0;
        do {
            count = runtime.read(connection -> {
                try (PreparedStatement sql = connection.prepareStatement(
                    "SELECT count(*) FROM machines WHERE observed_at>=?")) {
                    sql.setLong(1, lastObservation);
                    try (ResultSet rows = sql.executeQuery()) {
                        return rows.next() ? rows.getInt(1) : 0;
                    }
                }
            });
            if (count == MACHINES && runtime.read(connection -> {
                try (PreparedStatement sql = connection.prepareStatement(
                    "SELECT coalesce(sum(entries),0)+(SELECT count(*) FROM recipe_runs) FROM recipe_blocks");
                    ResultSet rows = sql.executeQuery()) {
                    return rows.next() && rows.getLong(1) == runs;
                }
            })) return count;
            Thread.sleep(200);
        } while (System.nanoTime() < deadline);
        return count;
    }

    private void stopSampling() throws InterruptedException {
        sampling.shutdown();
        if (!sampling.awaitTermination(5, TimeUnit.SECONDS)) {
            sampling.shutdownNow();
            throw new IllegalStateException("模拟采样线程未正常退出");
        }
    }

    private static void output(String message) {
        System.out.println("GTNH_PERF " + message);
        System.out.flush();
    }

    private static String escapedPath(String path) {
        if (path.codePoints().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("显示包路径无效");
        return path.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
