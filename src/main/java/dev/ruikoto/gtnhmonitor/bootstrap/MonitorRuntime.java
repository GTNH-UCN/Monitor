package dev.ruikoto.gtnhmonitor.bootstrap;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import dev.ruikoto.gtnhmonitor.config.MonitorConfig;
import dev.ruikoto.gtnhmonitor.storage.MonitorDatabase;
import dev.ruikoto.gtnhmonitor.web.MonitorHttpServer;

/** 在后台串行管理配置、HTTP 监听器与 SQLite 连接。 */
final class MonitorRuntime implements AutoCloseable {

    private static final Logger LOG = LogManager.getLogger("GTNH Monitor");
    private final Path configFile;
    private final Path serverDir;
    private final ThreadPoolExecutor control;
    private MonitorDatabase database;
    private MonitorConfig activeConfig;
    private MonitorHttpServer web;
    private volatile String status = "正在加载监控配置";

    MonitorRuntime(Path configFile, Path serverDir) {
        this.configFile = configFile;
        this.serverDir = serverDir;
        control = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(2), runnable -> {
            Thread thread = new Thread(runnable, "GTNH Monitor Storage");
            thread.setDaemon(true);
            return thread;
        }) {
            @Override
            protected void terminated() {
                closeServices();
            }
        };
    }

    boolean requestReload() {
        try {
            control.execute(this::reload);
            return true;
        } catch (RejectedExecutionException ex) {
            return false;
        }
    }

    String status() {
        return status;
    }

    private void reload() {
        MonitorConfig candidate;
        try {
            candidate = MonitorConfig.load(configFile, serverDir);
            if (database != null && !candidate.databasePath.equals(activeConfig.databasePath)) {
                throw new IOException("已打开数据库，修改数据目录需要离线迁移");
            }
        } catch (IOException | RuntimeException ex) {
            reportConfigFailure(ex);
            return;
        }

        String webError = null;
        try {
            applyWeb(candidate);
        } catch (IOException | RuntimeException ex) {
            if (activeConfig != null) {
                reportConfigFailure(ex);
                return;
            }
            // 首次监听失败时仍初始化存储，修复端口后可从控制台重载。
            webError = "HTTP 启动失败：" + ex.getMessage();
            LOG.error(webError, ex);
        }
        activeConfig = candidate;

        if (database == null) {
            try {
                database = MonitorDatabase.open(activeConfig.databasePath, System.currentTimeMillis());
            } catch (IOException | SQLException | LinkageError ex) {
                status = serviceStatus() + "。数据库初始化失败：" + ex.getMessage();
                if (webError != null) status += "。" + webError;
                LOG.error("{}", status, ex);
                return;
            }
        }
        status = serviceStatus();
        if (webError == null) {
            LOG.info("配置已应用，{}", status);
        } else {
            status += "。" + webError;
            LOG.warn("{}", status);
        }
    }

    private void reportConfigFailure(Exception ex) {
        status = "配置应用失败，" + serviceStatus() + "。原因：" + ex.getMessage();
        LOG.error("{}", status, ex);
    }

    private void applyWeb(MonitorConfig candidate) throws IOException {
        if (candidate.webEnabled && (web == null || candidate.webPort != activeConfig.webPort
            || !candidate.webBindAddress.equals(activeConfig.webBindAddress))) {
            MonitorHttpServer replacement = MonitorHttpServer.start(candidate.webBindAddress, candidate.webPort);
            if (web != null) web.close();
            web = replacement;
        } else if (!candidate.webEnabled && web != null) {
            web.close();
            web = null;
        }
    }

    private String serviceStatus() {
        return (web == null ? "HTTP 未监听" : "HTTP 监听 " + web.address())
            + (database == null ? "，数据库未就绪" : "，数据库就绪");
    }

    private void closeServices() {
        if (web != null) web.close();
        if (database != null) {
            try {
                database.close();
            } catch (SQLException ex) {
                LOG.error("关闭监控数据库失败", ex);
            }
        }
    }

    @Override
    public void close() {
        control.shutdown();
        try {
            if (!control.awaitTermination(5, TimeUnit.SECONDS)) {
                control.shutdownNow();
                LOG.warn("监控后台未在停服等待时间内结束");
            }
        } catch (InterruptedException ex) {
            control.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
