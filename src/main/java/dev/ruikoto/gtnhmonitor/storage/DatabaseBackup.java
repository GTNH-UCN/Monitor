package dev.ruikoto.gtnhmonitor.storage;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import org.sqlite.JDBC;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteConnection;

/** 备份数据库通过 SQLite 快照接口生成，只轮换本模块的完整副本。 */
final class DatabaseBackup {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmssSSS'Z'")
        .withResolverStyle(ResolverStyle.STRICT)
        .withZone(ZoneOffset.UTC);
    private static final String PREFIX = "gtnhmonitor-";
    private static final int STAMP_SIZE = 19;
    private static final Pattern PUBLISHED = Pattern.compile("gtnhmonitor-[0-9]{8}T[0-9]{9}Z"
        + "-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.db");

    private DatabaseBackup() {}

    static Path create(Path source, Path directory, long now, int keep) throws IOException, SQLException {
        if (now < 0 || keep < 1 || keep > 30) throw new IllegalArgumentException("无效的备份保留策略");
        checkInterrupted();
        Path target = targetDirectory(source, directory);
        MonitorDatabase.createPrivateDirectories(target);
        String name = PREFIX + STAMP.format(Instant.ofEpochMilli(now)) + "-" + UUID.randomUUID();
        Path pending = Files.createTempFile(target, ".gtnhmonitor-", ".pending");
        Path published = target.resolve(name + ".db");
        try {
            try (Connection reader = MonitorDatabase.openReader(source)) {
                // 分页复制期间固定 SQLite 读快照，避免单写线程每次提交都让在线备份从头开始。
                // 校验临时副本前即释放快照，缩短阻塞 WAL 回收的时间。
                reader.setAutoCommit(false);
                try (Statement pin = reader.createStatement();
                    ResultSet identity = pin.executeQuery("SELECT server_id FROM monitor_identity WHERE id=1")) {
                    if (!identity.next()) throw new SQLException("备份源缺少监控服务器标识");
                }
                checkInterrupted();
                int code = reader.unwrap(SQLiteConnection.class).getDatabase()
                    .backup("main", pending.toString(), null, 50, 40, 1024);
                checkInterrupted();
                if (code != 0) throw new SQLException("SQLite 备份未完成，状态码 " + code);
                reader.commit();
            }
            // 私有临时副本已写完，且不会再被修改。用 immutable 校验，避免生成无法随副本发布的 WAL 辅助文件。
            SQLiteConfig validation = new SQLiteConfig();
            validation.setReadOnly(true);
            String copy = "jdbc:sqlite:" + pending.toUri().toASCIIString() + "?immutable=1";
            try (Connection check = new JDBC().connect(copy, validation.toProperties());
                Statement sql = check.createStatement();
                ResultSet checkResult = sql.executeQuery("PRAGMA quick_check")) {
                if (!checkResult.next() || !"ok".equals(checkResult.getString(1)) || checkResult.next()) {
                    throw new SQLException("SQLite 备份完整性检查失败");
                }
            }
            // 原生复制和校验可能晚于停服等待上限才返回，此时只清理临时副本。
            checkInterrupted();
            Files.move(pending, published, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | SQLException | RuntimeException error) {
            try {
                Files.deleteIfExists(pending);
            } catch (IOException cleanup) {
                error.addSuppressed(cleanup);
            }
            throw error;
        }

        List<Path> copies = copies(target);
        copies.remove(published);
        for (int i = keep - 1; i < copies.size(); i++) Files.deleteIfExists(copies.get(i));
        return published;
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("监控备份已中断");
    }

    static Long lastCompletedAt(Path source, Path directory) throws IOException {
        List<Path> copies = copies(targetDirectory(source, directory));
        if (copies.isEmpty()) return null;
        return parseTimestamp(copies.get(0).getFileName().toString());
    }

    static long bytes(Path source, Path directory) throws IOException {
        long total = 0;
        for (Path copy : copies(targetDirectory(source, directory))) total += Files.size(copy);
        return total;
    }

    private static Path targetDirectory(Path source, Path directory) throws IOException {
        Path target = directory.toAbsolutePath().normalize();
        Path expected = source.getParent().resolve("backups");
        if (!target.equals(expected)) throw new IOException("备份目录必须是监控数据目录下的 backups");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
            && !target.toRealPath().equals(source.getParent().toRealPath().resolve("backups"))) {
            throw new IOException("备份目录不可跳出监控数据目录");
        }
        return target;
    }

    private static List<Path> copies(Path target) throws IOException {
        List<Path> copies = new ArrayList<>();
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return copies;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(target)) {
            for (Path file : files) {
                if (parseTimestamp(file.getFileName().toString()) != null
                    && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) copies.add(file);
            }
        }
        copies.sort(Comparator.reverseOrder());
        return copies;
    }

    private static Long parseTimestamp(String name) {
        if (!PUBLISHED.matcher(name).matches()) return null;
        try {
            return Instant.from(STAMP.parse(name.substring(PREFIX.length(), PREFIX.length() + STAMP_SIZE))).toEpochMilli();
        } catch (DateTimeParseException ex) {
            return null;
        }
    }
}
