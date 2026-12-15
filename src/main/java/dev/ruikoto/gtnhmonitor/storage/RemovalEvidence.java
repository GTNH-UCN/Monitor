package dev.ruikoto.gtnhmonitor.storage;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

/** 仅在升级至 v10 的事务中读取旧备份的拆除证据，不还原旧快照或用户数据。 */
final class RemovalEvidence {

    private RemovalEvidence() {}

    static void load(Connection db, Path database) throws SQLException {
        Path file = database.resolveSibling(database.getFileName() + ".removals-v10.json");
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return;
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 16L * 1024 * 1024) {
                throw new SQLException("拆除证据必须是普通文件且不超过 16 MiB");
            }
            try (JsonReader input = new JsonReader(new InputStreamReader(
                Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS), StandardCharsets.UTF_8))) {
                read(db, input);
            }
        } catch (IOException | IllegalArgumentException | IllegalStateException ex) {
            throw new SQLException("无法校验拆除证据 " + file, ex);
        }
    }

    private static String uuid(JsonReader input) throws IOException {
        String text = input.nextString();
        if (!UUID.fromString(text).toString().equals(text)) throw new IllegalArgumentException("无效的拆除身份");
        return text;
    }

    private static void read(Connection db, JsonReader input) throws IOException, SQLException {
        input.beginArray();
        try (PreparedStatement check = db.prepareStatement("SELECT 1 FROM monitor_identity WHERE id=1 AND server_id=?")) {
            check.setString(1, uuid(input));
            try (ResultSet row = check.executeQuery()) {
                if (!row.next()) throw new SQLException("拆除证据来自其他服务器");
            }
        }
        int count = input.nextInt();
        if (count < 1 || count > 100_000) throw new SQLException("拆除证据数量无效");
        // 导出时仅包含当前库已清理的身份。运行编号和起始时间共同确认备份所属时间线。
        try (PreparedStatement insert = db.prepareStatement(
            "INSERT INTO machine_identity(old_id,world_id,dimension,x,y,z,meta_id,run_id,sequence,recorded_at,reason)"
                + " SELECT ?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,'REMOVED'"
                + " WHERE EXISTS(SELECT 1 FROM server_runs WHERE id=?8 AND started_at=?11)"
                + " AND NOT EXISTS(SELECT 1 FROM machines WHERE machine_id=?1)"
                + " AND ?9>=0 AND ?10>0")) {
            for (int row = 0; row < count; row++) {
                input.beginArray();
                insert.setString(1, uuid(input));
                insert.setString(2, uuid(input));
                for (int field = 3; field <= 7; field++) insert.setInt(field, input.nextInt());
                for (int field = 8; field <= 11; field++) insert.setLong(field, input.nextLong());
                input.endArray();
                if (insert.executeUpdate() != 1) throw new SQLException("拆除证据与当前库冲突，行号 " + (row + 1));
            }
        }
        input.endArray();
        if (input.peek() != JsonToken.END_DOCUMENT) throw new SQLException("拆除证据包含多余内容");
    }
}
