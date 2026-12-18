package dev.ruikoto.gtnhplatform.game;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import dev.ruikoto.gtnhplatform.game.GameProtocol.Frame;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Gap;

/** 游戏 tick 仅复制数据并入队，HTTP、压缩和重传在专用线程执行。 */
public final class CaptureSender implements AutoCloseable {

    @FunctionalInterface
    public interface Transport {
        WireClient.Response post(WireClient.Route route, byte[] payload, boolean gzip) throws IOException;
    }

    private static final int LIVE_BURST = 4;
    private static final int MAX_EXACT_GAPS = 64;
    private static final long RETRY_BASE_MS = 200;
    private static final long RETRY_MAX_MS = 4000;
    private final Thread gameThread = Thread.currentThread();
    private final Thread ioThread;
    private final GameProtocol.Source source;
    private final UUID predecessor;
    private final String startProof;
    private final boolean bindings;
    private final Transport transport;
    private final Consumer<String> diagnostic;
    private final ArrayBlockingQueue<Frame> live;
    private final Deque<Pending> backfill = new ArrayDeque<>();
    private final int backfillLimit;
    private final AtomicReference<Losses> overflow = new AtomicReference<>(Losses.EMPTY);
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong acknowledged = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong lastTick = new AtomicLong();
    private volatile boolean active = true;
    private volatile boolean connected;
    private volatile RestoredIdentities identities;
    private long nextSequence = 1;
    private int recentLive;

    public CaptureSender(GameProtocol.Source source, UUID predecessor, String startProof, Transport transport,
        int liveLimit, int backfillLimit, boolean bindings, Consumer<String> diagnostic) {
        this.source = Objects.requireNonNull(source);
        this.predecessor = predecessor;
        this.startProof = startProof;
        this.bindings = bindings;
        this.transport = Objects.requireNonNull(transport);
        this.diagnostic = Objects.requireNonNull(diagnostic);
        if (backfillLimit < 1) {
            throw new IllegalArgumentException("补传队列容量至少为 1");
        }
        this.live = new ArrayBlockingQueue<>(liveLimit);
        this.backfillLimit = backfillLimit;
        this.ioThread = new Thread(this::send, "gtnh-platform-uplink");
        ioThread.setDaemon(true);
        ioThread.start();
    }

    /** 接纳当前 tick 的数据，队满时立即记录覆盖缺口并返回。 */
    public boolean offer(Frame frame) {
        if (Thread.currentThread() != gameThread) {
            throw new IllegalStateException("采集只能从游戏线程提交");
        }
        if (!active) {
            return false;
        }
        lastTick.set(frame.toTick);
        if (live.offer(frame)) {
            return true;
        }
        recordDrop(frame.fromTick, frame.toTick);
        return false;
    }

    public boolean connected() {
        return connected;
    }

    /** 最近一次完整恢复快照。失联期间仅供观察核对，控制请求同时要求连接就绪。 */
    public RestoredIdentities identities() {
        return identities;
    }

    public long droppedFrames() {
        return dropped.get();
    }

    public long acknowledgedBatches() {
        return acknowledged.get();
    }

    public long failedAttempts() {
        return failed.get();
    }

    private void send() {
        boolean registered = false;
        long delay = RETRY_BASE_MS;
        Pending pending = null;
        try {
            while (active) {
                try {
                    if (!connected) {
                        WireClient.Response response = transport.post(WireClient.Route.HELLO,
                            GameProtocol.hello(source, lastTick.get(), System.currentTimeMillis(), !registered, predecessor,
                                startProof, bindings), false);
                        checkStatus(response.status);
                        boolean identityReady = GameProtocol.requireHello(response.body, source.bootId);
                        registered = true;
                        if (!identityReady) {
                            throw new IOException("机器身份索引暂不可用");
                        }
                        identities = RestoredIdentities.fetch(transport, source);
                        if (!active) {
                            break;
                        }
                        connected = true;
                    }
                    pending = selectPending();
                    if (pending == null) {
                        continue;
                    }
                    WireClient.Response response = transport.post(WireClient.Route.BATCHES, pending.body, true);
                    checkStatus(response.status);
                    GameProtocol.requireAck(response.body, source.bootId, pending.sequence);
                    acknowledged.incrementAndGet();
                    delay = RETRY_BASE_MS;
                    pending = null;
                } catch (IOException ex) {
                    if (!active) {
                        break;
                    }
                    failed.incrementAndGet();
                    connected = false;
                    if (pending != null) {
                        if (backfill.size() == backfillLimit) {
                            Pending oldest = backfill.removeLast();
                            recordAbandoned(oldest);
                        }
                        backfill.addFirst(pending);
                        pending = null;
                    }
                    if (delay == RETRY_BASE_MS) {
                        diagnostic.accept("游戏采集失联，保留有界补传队列");
                    }
                    Thread.sleep(delay);
                    delay = Math.min(delay * 2, RETRY_MAX_MS);
                } catch (IllegalArgumentException | IllegalStateException | com.google.gson.JsonParseException ex) {
                    failed.incrementAndGet();
                    diagnostic.accept("采集端收到不相容响应，已停止发送");
                    break;
                }
            }
        } catch (InterruptedException shutdown) {
            Thread.currentThread().interrupt();
        } finally {
            connected = false;
            active = false;
        }
    }

    private Pending selectPending() throws InterruptedException {
        if (!backfill.isEmpty() && (recentLive >= LIVE_BURST || live.isEmpty())) {
            recentLive = 0;
            return backfill.removeLast();
        }
        if (recentLive >= LIVE_BURST) {
            Pending gap = selectGap();
            if (gap != null) {
                recentLive = 0;
                return gap;
            }
        }
        Frame frame = live.poll(100, TimeUnit.MILLISECONDS);
        if (frame != null) {
            recentLive++;
            return new Pending(nextSequence++, source, frame);
        }
        return selectGap();
    }

    private Pending selectGap() {
        Losses missing = overflow.getAndSet(Losses.EMPTY);
        if (missing == Losses.EMPTY) return null;
        List<Gap> gaps = new ArrayList<>();
        long from = Long.MAX_VALUE;
        long to = 0;
        for (Ticks interval : missing.exact) {
            gaps.add(new Gap(interval.from, interval.to, "overflow"));
            from = Math.min(from, interval.from);
            to = Math.max(to, interval.to);
        }
        if (missing.uncertain != null) {
            Ticks interval = missing.uncertain;
            gaps.add(new Gap(interval.from, interval.to, "overflow_uncertain"));
            from = Math.min(from, interval.from);
            to = Math.max(to, interval.to);
        }
        Frame gap = new Frame(from, to, System.currentTimeMillis(), Collections.emptyList(), Collections.emptyList(), gaps,
            Collections.emptyList());
        return new Pending(nextSequence++, source, gap, missing);
    }

    private void recordDrop(long from, long to) {
        dropped.incrementAndGet();
        overflow.getAndUpdate(old -> old.withExact(new Ticks(from, to)));
    }

    private void recordAbandoned(Pending pending) {
        if (pending.losses == null) {
            dropped.incrementAndGet();
            // 旧批次可能已经落库，未取得的确认只说明该窗口的交付结果未知。
            overflow.getAndUpdate(old -> old.withUncertain(new Ticks(pending.fromTick, pending.toTick)));
        } else {
            overflow.getAndUpdate(old -> old.merge(pending.losses));
        }
    }

    static void checkStatus(int status) throws IOException {
        if (status == 200) {
            return;
        }
        if (status == 408 || status == 429 || status >= 500) {
            throw new IOException("游戏通信暂不可用");
        }
        throw new IllegalArgumentException("游戏通信被拒绝，HTTP " + status);
    }

    /** 关闭只发出退出信号，连接由通信线程在读写时限内释放。 */
    @Override
    public void close() {
        active = false;
        ioThread.interrupt();
    }

    private static final class Ticks {
        final long from;
        final long to;

        Ticks(long from, long to) {
            this.from = from;
            this.to = to;
        }

        Ticks spanning(Ticks other) {
            return new Ticks(Math.min(from, other.from), Math.max(to, other.to));
        }
    }

    /** 精确区间只合并相交或相邻的帧，区间数量超限时保留已记录的精确证据。 */
    private static final class Losses {
        static final Losses EMPTY = new Losses(Collections.emptyList(), null);
        final List<Ticks> exact;
        final Ticks uncertain;

        Losses(List<Ticks> exact, Ticks uncertain) {
            this.exact = exact;
            this.uncertain = uncertain;
        }

        Losses withExact(Ticks interval) {
            int start = 0;
            while (start < exact.size() && exact.get(start).to < interval.from) start++;
            int end = start;
            while (end < exact.size() && exact.get(end).from <= interval.to) interval = interval.spanning(exact.get(end++));
            if (start == end && exact.size() == MAX_EXACT_GAPS) return withUncertain(interval);
            List<Ticks> merged = new ArrayList<>(exact.size() + 1);
            merged.addAll(exact.subList(0, start));
            merged.add(interval);
            merged.addAll(exact.subList(end, exact.size()));
            return new Losses(merged, uncertain);
        }

        Losses withUncertain(Ticks interval) {
            return new Losses(exact, uncertain == null ? interval : uncertain.spanning(interval));
        }

        Losses merge(Losses other) {
            Losses merged = this;
            for (Ticks interval : other.exact) merged = merged.withExact(interval);
            return other.uncertain == null ? merged : merged.withUncertain(other.uncertain);
        }
    }

    private static final class Pending {
        final long sequence;
        final long fromTick;
        final long toTick;
        final byte[] body;
        final Losses losses;

        Pending(long sequence, GameProtocol.Source source, Frame frame) {
            this(sequence, source, frame, null);
        }

        Pending(long sequence, GameProtocol.Source source, Frame frame, Losses losses) {
            this.sequence = sequence;
            this.fromTick = frame.fromTick;
            this.toTick = frame.toTick;
            this.body = GameProtocol.batch(source, sequence, frame);
            this.losses = losses;
        }
    }
}
