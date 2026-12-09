package dev.ruikoto.gtnhmonitor.auth;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;

import dev.ruikoto.gtnhmonitor.storage.ActivityLog;
import dev.ruikoto.gtnhmonitor.storage.MonitorDatabase;

/** 网站账号、会话和游戏身份。SQLite 单写线程提交更新后才发布权限快照。 */
public final class DashboardAuth {

    public static final long SESSION_LIFETIME = Duration.ofDays(14).getSeconds();
    private static final int MAX_SESSIONS = 512;
    private static final int PASSWORD_ITERATIONS = 600_000;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String SALT_DUMMY = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[16]);
    private final Storage storage;
    private final Clock clock;
    private final Semaphore passwordWorkers = new Semaphore(2);
    private final Map<UUID, Challenge> challenges = new HashMap<>();
    private final Map<UUID, Long> nextAttempt = new HashMap<>();
    // 只有存储写线程可访问重置码。
    private final Map<String, Reset> resets = new HashMap<>();
    private volatile State state = new State();

    public interface Storage {
        <T> T read(MonitorDatabase.SqlQuery<T> job) throws IOException;
        <T> T write(MonitorDatabase.SqlQuery<T> job) throws IOException;
    }

    public DashboardAuth(Storage storage) {
        this(storage, Clock.systemUTC());
    }

    DashboardAuth(Storage storage, Clock clock) {
        this.storage = storage;
        this.clock = clock;
    }

    /** 导入旧授权名单。迁移标记和名单一起提交，后续启动不会恢复已撤销的授权。 */
    public void initialize(Connection db, Path legacyFile) throws Exception {
        MonitorDatabase.transact(db, () -> {
            try (PreparedStatement sql = db.prepareStatement(
                "INSERT INTO web_auth_migration(id) VALUES(1) ON CONFLICT DO NOTHING")) {
                if (sql.executeUpdate() == 1 && Files.exists(legacyFile)) {
                    if (Files.size(legacyFile) > 2 * 1024 * 1024) throw new IOException("旧认证状态文件超过大小上限");
                    try (Reader reader = Files.newBufferedReader(legacyFile, StandardCharsets.UTF_8)) {
                        LegacyState legacy = new Gson().fromJson(reader, LegacyState.class);
                        if (legacy == null || legacy.admins == null || legacy.admins.contains(null)) {
                            throw new IOException("旧管理员授权名单无效");
                        }
                        try (PreparedStatement grant = db.prepareStatement(
                            "INSERT INTO web_admins(player_id) VALUES(?) ON CONFLICT DO NOTHING")) {
                            for (UUID id : legacy.admins) {
                                grant.setString(1, id.toString());
                                grant.executeUpdate();
                            }
                        }
                    } catch (JsonParseException ex) {
                        throw new IOException("旧认证状态文件无法解析", ex);
                    }
                }
            }
            return null;
        });
        state = loadState(db);
    }

    public void unavailable() {
        state = new State();
    }

    public String register(String username, String password) throws IOException {
        String name = username(username);
        String hash = newPassword(password);
        return storage.write(db -> update(db, () -> {
            if (account(db, name) != null) throw failure(409, "username_taken", "用户名已被使用");
            Account account = new Account(UUID.randomUUID(), name, hash);
            try (PreparedStatement sql = db.prepareStatement("INSERT INTO web_accounts(id,username,password) VALUES(?,?,?)")) {
                sql.setString(1, account.id.toString());
                sql.setString(2, name);
                sql.setString(3, hash);
                sql.executeUpdate();
            }
            personal(db, account, "register", "网站账号");
            return createSession(db, account);
        }));
    }

    public String login(String username, String password) throws IOException {
        String name = username(username);
        Account verified = verify(name, password);
        return storage.write(db -> update(db, () -> {
            String token = createSession(db, requireCurrent(db, verified));
            personal(db, verified, "login", "网站账号");
            return token;
        }));
    }

    public void changePassword(Principal principal, String currentPassword, String password) throws IOException {
        Account verified;
        try {
            verified = verify(principal.username, currentPassword);
        } catch (Failure ex) {
            if (!"invalid_credentials".equals(ex.code)) throw ex;
            throw failure(400, "invalid_current_password", "当前密码错误");
        }
        String hash = newPassword(password);
        storage.write(db -> {
            update(db, () -> {
                requireActive(principal);
                Account account = requireCurrent(db, verified);
                writePassword(db, account.id, hash);
                personal(db, account, "change_password", "网站账号");
                return null;
            });
            resets.remove(verified.username.toLowerCase(Locale.ROOT));
            return null;
        });
    }

    /** 从真实服务器控制台调用。令牌只返回给操作者，日志只记账号。 */
    public String issueReset(Connection db, String username) throws SQLException {
        String name = username(username);
        Account account = account(db, name);
        if (account == null) throw failure(404, "account_not_found", "网站账号不存在");
        String code = token(18);
        long now = clock.millis();
        ActivityLog.record(db, null, null, now, "admin", "issue_password_reset", account.username, "done");
        resets.values().removeIf(reset -> reset.expiresAt <= now);
        resets.put(name.toLowerCase(Locale.ROOT), new Reset(digest(code), now + Duration.ofMinutes(15).toMillis()));
        return code;
    }

    public void resetPassword(String username, String code, String password) throws IOException {
        String name = username(username);
        if (code == null || !code.matches("[A-Za-z0-9_-]{24}")) throw invalidReset();
        String hash = newPassword(password);
        storage.write(db -> {
            String key = name.toLowerCase(Locale.ROOT);
            Reset reset = resets.get(key);
            if (reset == null || reset.expiresAt <= clock.millis() || !equal(reset.digest, digest(code))) {
                throw invalidReset();
            }
            update(db, () -> {
                Account account = account(db, name);
                if (account == null) throw invalidReset();
                writePassword(db, account.id, hash);
                personal(db, account, "reset_password", "网站账号");
                return null;
            });
            resets.remove(key);
            return null;
        });
    }

    public ChallengeView createChallenge(Principal principal) throws IOException {
        return storage.write(db -> {
            Principal active = requireActive(principal);
            if (active.playerId != null) throw failure(409, "player_linked", "此账号已绑定游戏身份");
            long now = clock.millis();
            synchronized (challenges) {
                challenges.values().removeIf(challenge -> challenge.expiresAt <= now);
                if (!challenges.containsKey(active.accountId) && challenges.size() >= 128) {
                    throw failure(429, "challenge_limit", "等待游戏绑定的人数已达上限");
                }
                String code = token(6).toUpperCase(Locale.ROOT);
                String hash = digest(code);
                for (Challenge other : challenges.values()) {
                    if (equal(other.codeHash, hash)) throw failure(429, "challenge_limit", "请重新生成绑定码");
                }
                long expires = now + Duration.ofMinutes(5).toMillis();
                challenges.put(active.accountId, new Challenge(hash, active.sessionId, expires));
                return new ChallengeView(code, expires);
            }
        });
    }

    /** 游戏线程只确认内存中的挑战。游戏指令入口负责检查正版玩家身份。 */
    public boolean confirm(String code, UUID playerId, String playerName) {
        if (code == null || !code.matches("[A-Za-z0-9_-]{8}") || playerId == null
            || playerName == null || playerName.isEmpty() || playerName.length() > 32) return false;
        long now = clock.millis();
        String hash = digest(code.toUpperCase(Locale.ROOT));
        synchronized (challenges) {
            nextAttempt.values().removeIf(next -> next <= now);
            if (nextAttempt.size() >= 1024 || nextAttempt.putIfAbsent(playerId, now + 1000) != null) return false;
            for (Challenge challenge : challenges.values()) {
                if (challenge.expiresAt > now && challenge.playerId == null && equal(hash, challenge.codeHash)) {
                    challenge.playerId = playerId;
                    challenge.playerName = playerName;
                    return true;
                }
            }
        }
        return false;
    }

    public String claim(Principal principal) throws IOException {
        return storage.write(db -> {
            Principal active = requireActive(principal);
            Challenge challenge;
            synchronized (challenges) {
                challenge = challenges.get(active.accountId);
                if (challenge == null || !challenge.sessionId.equals(active.sessionId)
                    || challenge.expiresAt <= clock.millis()) {
                    throw failure(410, "challenge_expired", "绑定码已失效，请生成新绑定码");
                }
                if (challenge.playerId == null) return "pending";
            }
            update(db, () -> {
                try (PreparedStatement sql = db.prepareStatement(
                    "UPDATE web_accounts SET player_id=?,player_name=? WHERE id=? AND player_id IS NULL"
                        + " AND NOT EXISTS (SELECT 1 FROM web_accounts WHERE player_id=?)")) {
                    sql.setString(1, challenge.playerId.toString());
                    sql.setString(2, challenge.playerName);
                    sql.setString(3, active.accountId.toString());
                    sql.setString(4, challenge.playerId.toString());
                    if (sql.executeUpdate() != 1) throw failure(409, "player_linked", "此游戏身份或网站账号已绑定");
                }
                try (PreparedStatement sql = db.prepareStatement(
                    "INSERT INTO favorites(player_id,machine_id) SELECT ?,machine_id FROM favorites WHERE player_id=?"
                        + " ON CONFLICT DO NOTHING")) {
                    sql.setString(1, active.accountId.toString());
                    sql.setString(2, challenge.playerId.toString());
                    sql.executeUpdate();
                }
                ActivityLog.record(db, active.accountId, active.username, clock.millis(), "personal",
                    "bind_minecraft", challenge.playerName, "done");
                return null;
            });
            synchronized (challenges) {
                challenges.remove(active.accountId);
            }
            return "bound";
        });
    }

    public Principal authenticate(String rawToken) {
        if (rawToken == null || !rawToken.matches("[A-Za-z0-9_-]{43}")) return null;
        State current = state;
        Session session = current.sessions.get(digest(rawToken));
        if (session == null || session.expiresAt <= clock.millis()) return null;
        return new Principal(session, current.admins.contains(session.playerId), digest("csrf:" + rawToken));
    }

    public boolean acceptsCsrf(Principal principal, String supplied) {
        return supplied != null && supplied.length() <= 64 && equal(principal.csrfToken, supplied);
    }

    public boolean isAdmin(UUID playerId) {
        return playerId != null && state.admins.contains(playerId);
    }

    public boolean isSessionActive(Principal principal) {
        return session(state, principal) != null;
    }

    private Session session(State current, Principal principal) {
        Session session = current.byId.get(principal.sessionId);
        return session != null && session.accountId.equals(principal.accountId) && session.expiresAt > clock.millis()
            ? session : null;
    }

    private Principal requireActive(Principal principal) {
        State current = state;
        Session session = session(current, principal);
        if (session == null) throw failure(401, "login_required", "会话已失效，请重新登录");
        return new Principal(session, current.admins.contains(session.playerId), principal.csrfToken);
    }

    public Set<UUID> admins() {
        return Collections.unmodifiableSet(state.admins);
    }

    public boolean setAdmin(Connection db, UUID player, boolean granted) throws SQLException {
        return update(db, () -> {
            try (PreparedStatement sql = db.prepareStatement(granted
                ? "INSERT INTO web_admins(player_id) VALUES(?) ON CONFLICT DO NOTHING"
                : "DELETE FROM web_admins WHERE player_id=?")) {
                sql.setString(1, player.toString());
                if (sql.executeUpdate() == 0) return false;
            }
            ActivityLog.record(db, null, null, clock.millis(), "admin",
                granted ? "grant_admin" : "revoke_admin", player.toString(), "done");
            return true;
        });
    }

    public List<Session> sessions() {
        long now = clock.millis();
        List<Session> active = new ArrayList<>();
        for (Session session : state.sessions.values()) {
            if (session.expiresAt > now) active.add(session);
        }
        active.sort((a, b) -> Long.compare(b.createdAt, a.createdAt));
        return active;
    }

    public void logout(Principal principal) throws IOException {
        storage.write(db -> update(db, () -> {
            requireActive(principal);
            deleteSession(db, principal.sessionId);
            ActivityLog.record(db, principal.accountId, principal.username, clock.millis(), "personal",
                "logout", "网站账号", "done");
            return null;
        }));
    }

    public boolean revokeSessionAs(Principal principal, UUID target) throws IOException {
        return storage.write(db -> update(db, () -> {
            if (!requireActive(principal).admin) throw failure(403, "admin_required", "需要监控管理员权限");
            Session session = state.byId.get(target);
            if (session == null || session.expiresAt <= clock.millis() || !deleteSession(db, target)) return false;
            ActivityLog.record(db, principal.accountId, principal.username, clock.millis(), "admin",
                "revoke_session", session.username, "done");
            return true;
        }));
    }

    private static boolean deleteSession(Connection db, UUID target) throws SQLException {
        try (PreparedStatement sql = db.prepareStatement("DELETE FROM web_sessions WHERE id=?")) {
            sql.setString(1, target.toString());
            return sql.executeUpdate() == 1;
        }
    }

    private String createSession(Connection db, Account account) throws SQLException {
        long now = clock.millis();
        try (PreparedStatement sql = db.prepareStatement("DELETE FROM web_sessions WHERE expires_at<=?")) {
            sql.setLong(1, now);
            sql.executeUpdate();
        }
        try (PreparedStatement sql = db.prepareStatement("SELECT count(*) FROM web_sessions");
            ResultSet row = sql.executeQuery()) {
            if (row.next() && row.getInt(1) >= MAX_SESSIONS) throw failure(429, "session_limit", "会话数已达上限");
        }
        String raw = token(32);
        try (PreparedStatement sql = db.prepareStatement(
            "INSERT INTO web_sessions(id,digest,account_id,created_at,expires_at) VALUES(?,?,?,?,?)")) {
            sql.setString(1, UUID.randomUUID().toString());
            sql.setString(2, digest(raw));
            sql.setString(3, account.id.toString());
            sql.setLong(4, now);
            sql.setLong(5, now + SESSION_LIFETIME * 1000);
            sql.executeUpdate();
        }
        return raw;
    }

    private static void writePassword(Connection db, UUID account, String hash) throws SQLException {
        try (PreparedStatement sql = db.prepareStatement("UPDATE web_accounts SET password=? WHERE id=?")) {
            sql.setString(1, hash);
            sql.setString(2, account.toString());
            sql.executeUpdate();
        }
        try (PreparedStatement sql = db.prepareStatement("DELETE FROM web_sessions WHERE account_id=?")) {
            sql.setString(1, account.toString());
            sql.executeUpdate();
        }
    }

    private void personal(Connection db, Account account, String action, String target) throws SQLException {
        ActivityLog.record(db, account.id, account.username, clock.millis(), "personal", action, target, "done");
    }

    private static Account account(Connection db, String username) throws SQLException {
        try (PreparedStatement sql = db.prepareStatement("SELECT id,username,password FROM web_accounts WHERE username=?")) {
            sql.setString(1, username);
            try (ResultSet row = sql.executeQuery()) {
                return row.next() ? new Account(UUID.fromString(row.getString(1)), row.getString(2), row.getString(3)) : null;
            }
        }
    }

    private static Account requireCurrent(Connection db, Account verified) throws SQLException {
        Account current = account(db, verified.username);
        if (current == null || !verified.id.equals(current.id) || !equal(verified.password, current.password)) {
            throw invalidCredentials();
        }
        return current;
    }

    private Account verify(String name, String password) throws IOException {
        Account account = storage.read(db -> account(db, name));
        String salt = account == null ? SALT_DUMMY : account.password.split(":", 2)[0];
        String submitted = passwordHash(password, salt);
        if (account == null || !equal(account.password, submitted)) throw invalidCredentials();
        return account;
    }

    private String newPassword(String password) {
        return passwordHash(password, token(16));
    }

    private String passwordHash(String password, String salt) {
        if (password == null || password.length() < 8 || password.length() > 128) {
            throw failure(400, "invalid_password", "密码需为 8 至 128 个字符");
        }
        if (!passwordWorkers.tryAcquire()) throw failure(429, "rate_limited", "认证请求较多，请稍后重试");
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), Base64.getUrlDecoder().decode(salt),
            PASSWORD_ITERATIONS, 256);
        try {
            return salt + ":" + Base64.getUrlEncoder().withoutPadding().encodeToString(
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Java 无法计算密码哈希", ex);
        } finally {
            spec.clearPassword();
            passwordWorkers.release();
        }
    }

    private static String username(String raw) {
        if (raw == null || !raw.matches("[A-Za-z0-9_-]{3,32}")) {
            throw failure(400, "invalid_username", "用户名需为 3 至 32 位字母、数字、下划线或连字符");
        }
        return raw;
    }

    private <T> T update(Connection db, MonitorDatabase.SqlTransaction<T, SQLException> job) throws SQLException {
        State[] updated = new State[1];
        T result = MonitorDatabase.transact(db, () -> {
            T value = job.run();
            updated[0] = loadState(db);
            return value;
        });
        state = updated[0];
        return result;
    }

    private State loadState(Connection db) throws SQLException {
        State loaded = new State();
        try (PreparedStatement sql = db.prepareStatement("SELECT player_id FROM web_admins");
            ResultSet rows = sql.executeQuery()) {
            while (rows.next()) loaded.admins.add(UUID.fromString(rows.getString(1)));
        }
        try (PreparedStatement sql = db.prepareStatement(
            "SELECT s.id,s.digest,s.created_at,s.expires_at,a.id,a.username,a.player_id,a.player_name"
                + " FROM web_sessions s JOIN web_accounts a ON a.id=s.account_id WHERE s.expires_at>?")) {
            sql.setLong(1, clock.millis());
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) {
                    String player = rows.getString(7);
                    Session session = new Session(UUID.fromString(rows.getString(1)), UUID.fromString(rows.getString(5)),
                        rows.getString(6), player == null ? null : UUID.fromString(player), rows.getString(8),
                        rows.getLong(3), rows.getLong(4));
                    loaded.sessions.put(rows.getString(2), session);
                    loaded.byId.put(session.id, session);
                }
            }
        }
        return loaded;
    }

    private static boolean equal(String expected, String actual) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }

    private static String token(int bytes) {
        byte[] value = new byte[bytes];
        RANDOM.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static String digest(String value) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Java 缺少 SHA-256", ex);
        }
    }

    private static Failure invalidCredentials() {
        return failure(401, "invalid_credentials", "用户名或密码错误");
    }

    private static Failure invalidReset() {
        return failure(410, "reset_expired", "重置码无效或已过期");
    }

    private static Failure failure(int status, String code, String message) {
        return new Failure(status, code, message);
    }

    public static final class Failure extends RuntimeException {
        public final int status;
        public final String code;

        Failure(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }

    private static final class LegacyState {
        Set<UUID> admins;
    }

    private static final class State {
        final Set<UUID> admins = new HashSet<>();
        final Map<String, Session> sessions = new HashMap<>();
        final Map<UUID, Session> byId = new HashMap<>();
    }

    private static final class Reset {
        final String digest;
        final long expiresAt;

        Reset(String digest, long expiresAt) {
            this.digest = digest;
            this.expiresAt = expiresAt;
        }
    }

    private static final class Account {
        final UUID id;
        final String username;
        final String password;

        Account(UUID id, String username, String password) {
            this.id = id;
            this.username = username;
            this.password = password;
        }
    }

    private static final class Challenge {
        final String codeHash;
        final UUID sessionId;
        final long expiresAt;
        UUID playerId;
        String playerName;

        Challenge(String codeHash, UUID sessionId, long expiresAt) {
            this.codeHash = codeHash;
            this.sessionId = sessionId;
            this.expiresAt = expiresAt;
        }
    }

    public static final class ChallengeView {
        public final String code;
        public final long expiresAt;

        ChallengeView(String code, long expiresAt) {
            this.code = code;
            this.expiresAt = expiresAt;
        }
    }

    public static final class Principal {
        public final UUID sessionId;
        public final UUID accountId;
        public final String username;
        public final UUID playerId;
        public final String playerName;
        public final boolean admin;
        public final String csrfToken;

        Principal(Session session, boolean admin, String csrfToken) {
            this.sessionId = session.id;
            this.accountId = session.accountId;
            this.username = session.username;
            this.playerId = session.playerId;
            this.playerName = session.playerName;
            this.admin = admin;
            this.csrfToken = csrfToken;
        }
    }

    public static final class Session {
        public final UUID id;
        public final UUID accountId;
        public final String username;
        public final UUID playerId;
        public final String playerName;
        public final long createdAt;
        public final long expiresAt;

        Session(UUID id, UUID accountId, String username, UUID playerId, String playerName, long createdAt,
            long expiresAt) {
            this.id = id;
            this.accountId = accountId;
            this.username = username;
            this.playerId = playerId;
            this.playerName = playerName;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
        }
    }
}
