package dev.ruikoto.gtnhplatform.game;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import dev.ruikoto.gtnhplatform.game.GameProtocol.Source;

/** 通过独立有界队列上报玩家提交的一次性码，不在游戏线程调用网络。 */
public final class BindingReporter implements AutoCloseable {

    public enum Outcome {
        REPORTED, REJECTED, UNAVAILABLE, UNKNOWN, CANCELLED
    }

    public static final class Ticket {
        private final UUID request = UUID.randomUUID();
        private final UUID player;
        private final String code;
        private final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        private final AtomicReference<Outcome> result = new AtomicReference<>();

        private Ticket(UUID player, String code) {
            this.player = player;
            this.code = code;
        }

        public Outcome outcome() {
            return result.get();
        }

        /** 退出会话时撤回仍在队列中的请求。已上报的绑定还要由原网页会话确认。 */
        public void cancel() {
            finish(Outcome.CANCELLED);
        }

        private void finish(Outcome value) {
            result.compareAndSet(null, value);
        }
    }

    private static final Pattern CODE = Pattern.compile("[A-Z2-9]{6,32}");
    private final Source source;
    private final CaptureSender.Transport transport;
    private final BooleanSupplier connected;
    private final ArrayBlockingQueue<Ticket> pending = new ArrayBlockingQueue<>(24);
    private final Thread worker;
    private volatile boolean active = true;

    public BindingReporter(Source source, CaptureSender.Transport transport, BooleanSupplier connected) {
        this.source = Objects.requireNonNull(source);
        this.transport = Objects.requireNonNull(transport);
        this.connected = Objects.requireNonNull(connected);
        worker = new Thread(this::run, "gtnh-platform-binding");
        worker.setDaemon(true);
        worker.start();
    }

    public static boolean validCode(String code) {
        return code != null && CODE.matcher(code).matches();
    }

    /** 返回空表示采集身份未就绪或队列已满。无需等待网络。 */
    public Ticket offer(UUID player, String code) {
        if (!validCode(code)) {
            throw new IllegalArgumentException("绑定码格式无效");
        }
        if (!active || !connected.getAsBoolean()) {
            return null;
        }
        Ticket ticket = new Ticket(Objects.requireNonNull(player), code);
        return pending.offer(ticket) ? ticket : null;
    }

    private void run() {
        try {
            while (active) {
                Ticket ticket = pending.take();
                if (ticket.outcome() != null) {
                    continue;
                }
                if (!active || !connected.getAsBoolean() || System.nanoTime() - ticket.deadline >= 0) {
                    ticket.finish(Outcome.UNAVAILABLE);
                    continue;
                }
                try {
                    WireClient.Response reply = transport.post(WireClient.Route.BINDING_REPORT,
                        GameProtocol.bindingReport(source, System.currentTimeMillis(), ticket.request, ticket.player,
                            ticket.code), false);
                    switch (reply.status) {
                        case 204:
                            ticket.finish(Outcome.REPORTED);
                            break;
                        case 400:
                        case 401:
                        case 403:
                        case 404:
                        case 409:
                            ticket.finish(Outcome.REJECTED);
                            break;
                        default:
                            ticket.finish(Outcome.UNKNOWN);
                            break;
                    }
                } catch (IOException lost) {
                    // 连接中断可能已消费一次性码。只回报未知，由原网页会话查询结果。
                    ticket.finish(Outcome.UNKNOWN);
                }
            }
        } catch (InterruptedException shutdown) {
            Thread.currentThread().interrupt();
        } finally {
            active = false;
            Ticket ticket;
            while ((ticket = pending.poll()) != null) {
                ticket.finish(Outcome.UNAVAILABLE);
            }
        }
    }

    @Override
    public void close() {
        active = false;
        worker.interrupt();
    }
}
