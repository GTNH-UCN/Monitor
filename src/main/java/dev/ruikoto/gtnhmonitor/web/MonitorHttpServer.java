package dev.ruikoto.gtnhmonitor.web;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import dev.ruikoto.gtnhmonitor.auth.DashboardAuth;

/** 管理监控网页的监听器和有界工作线程。 */
public final class MonitorHttpServer implements AutoCloseable {

    private final HttpServer server;
    private final ThreadPoolExecutor workers;

    private MonitorHttpServer(HttpServer server, ThreadPoolExecutor workers) {
        this.server = server;
        this.workers = workers;
    }

    /** 绑定独立 Web 端口。端口被占用时将 IOException 交给调用方处理。 */
    public static MonitorHttpServer start(String host, int port) throws IOException {
        return start(host, port, null, null);
    }

    /** 启动认证后台与同源静态网页。热切换端口时复用认证状态。 */
    public static MonitorHttpServer start(String host, int port, DashboardAuth auth, DashboardBackend backend)
        throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 32);
        ThreadPoolExecutor workers = new ThreadPoolExecutor(
            4,
            4,
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(32),
            runnable -> {
                Thread thread = new Thread(runnable, "GTNH Monitor HTTP");
                thread.setDaemon(true);
                return thread;
            });
        try {
            server.setExecutor(workers);
            server.createContext("/healthz", MonitorHttpServer::health);
            if (auth != null && backend != null) {
                DashboardApi api = new DashboardApi(auth, backend);
                server.createContext("/api/", api::handle);
                server.createContext("/", DashboardAssets::handle);
            }
            server.start();
            return new MonitorHttpServer(server, workers);
        } catch (RuntimeException ex) {
            server.stop(0);
            workers.shutdownNow();
            throw ex;
        }
    }

    public InetSocketAddress address() {
        return server.getAddress();
    }

    private static void health(HttpExchange exchange) throws IOException {
        try {
            if (!exchange.getRequestURI().getRawPath().equals("/healthz")) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            if (!exchange.getRequestMethod().equals("GET")) {
                exchange.getResponseHeaders().set("Allow", "GET");
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            byte[] body = "{\"status\":\"ok\"}\n".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        } finally {
            exchange.close();
        }
    }

    @Override
    public void close() {
        server.stop(0);
        workers.shutdownNow();
    }
}
