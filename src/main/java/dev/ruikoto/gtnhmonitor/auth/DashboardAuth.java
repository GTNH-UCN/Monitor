package dev.ruikoto.gtnhmonitor.auth;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;

/** Web 登录挑战与会话。游戏线程只确认内存中的挑战，不读写文件。 */
public final class DashboardAuth {

    private static final int MAX_CHALLENGES = 128;
    private static final int MAX_SESSIONS = 512;
    private static final long CHALLENGE_LIFETIME = Duration.ofMinutes(5).toMillis();
    public static final long SESSION_LIFETIME = Duration.ofDays(14).getSeconds();
    private static final Gson GSON = new Gson();
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Path file;
    private final Clock clock;
    private final Map<String, Challenge> challenges = new HashMap<>();
    private final Map<UUID, Long> nextAttempt = new HashMap<>();
    private final Object updates = new Object();
    private volatile State state;

    private DashboardAuth(Path file, Clock clock, State state) {
        this.file = file;
        this.clock = clock;
        this.state = state;
    }

    public static DashboardAuth open(Path file) throws IOException {
        return open(file, Clock.systemUTC());
    }

    static DashboardAuth open(Path file, Clock clock) throws IOException {
        State state = new State();
        if (Files.exists(file)) {
            if (Files.size(file) > 2 * 1024 * 1024) throw new IOException("认证状态文件超过大小上限");
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                state = GSON.fromJson(reader, State.class);
                if (state == null || state.admins == null || state.sessions == null
                    || state.admins.contains(null) || state.sessions.containsKey(null)
                    || state.sessions.containsValue(null) || state.sessions.size() > MAX_SESSIONS) {
                    throw new IOException("认证状态文件内容无效");
                }
            } catch (JsonParseException ex) {
                throw new IOException("认证状态文件无法解析", ex);
            }
        }
        return new DashboardAuth(file.toAbsolutePath(), clock, state);
    }

    /** 将旧浏览器挑战作废，创建仅由新 Cookie 领取的挑战。 */
    public ChallengeView createChallenge(String previousToken) {
        long now = clock.millis();
        synchronized (challenges) {
            challenges.values().removeIf(challenge -> challenge.expiresAt <= now);
            if (validToken(previousToken)) challenges.remove(digest(previousToken));
            if (challenges.size() >= MAX_CHALLENGES) return null;
            String code = token(6).toUpperCase(Locale.ROOT);
            String codeHash = digest(code);
            for (Challenge active : challenges.values()) {
                if (active.codeHash.equals(codeHash)) return null;
            }
            String browserToken = token(32);
            long expiresAt = now + CHALLENGE_LIFETIME;
            challenges.put(digest(browserToken), new Challenge(codeHash, expiresAt));
            return new ChallengeView(code, browserToken, expiresAt);
        }
    }

    /** 仅由来自已认证 MC 玩家的指令调用。 */
    public boolean confirm(String code, UUID playerId, String playerName) {
        if (code == null || !code.matches("[A-Za-z0-9_-]{8}") || playerId == null
            || playerName == null || playerName.isEmpty() || playerName.length() > 32) return false;
        long now = clock.millis();
        synchronized (challenges) {
            nextAttempt.values().removeIf(next -> next <= now);
            if (nextAttempt.size() >= 1024 || nextAttempt.putIfAbsent(playerId, now + 1000) != null) return false;
            String hash = digest(code.toUpperCase(Locale.ROOT));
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

    /** 仅持有创建时专用 Cookie 的浏览器可领取。持久化完成后才消耗挑战。 */
    public Claim claim(String browserToken) throws IOException {
        if (!validToken(browserToken)) return new Claim(ClaimStatus.EXPIRED, null);
        String key = digest(browserToken);
        synchronized (updates) {
            Challenge challenge;
            long now = clock.millis();
            synchronized (challenges) {
                challenge = challenges.get(key);
                if (challenge == null || challenge.expiresAt <= now || challenge.claiming) {
                    return new Claim(ClaimStatus.EXPIRED, null);
                }
                if (challenge.playerId == null) return new Claim(ClaimStatus.PENDING, null);
                challenge.claiming = true;
            }
            try {
                State updated = copyCurrent(now);
                if (updated.sessions.size() >= MAX_SESSIONS) return new Claim(ClaimStatus.FULL, null);
                String raw = token(32);
                Session session = new Session(UUID.randomUUID(), challenge.playerId, challenge.playerName, now,
                    now + SESSION_LIFETIME * 1000);
                updated.sessions.put(digest(raw), session);
                save(updated);
                synchronized (challenges) {
                    challenges.remove(key);
                }
                return new Claim(ClaimStatus.SIGNED_IN, raw);
            } finally {
                synchronized (challenges) {
                    challenge.claiming = false;
                }
            }
        }
    }

    public Principal authenticate(String rawToken) {
        if (!validToken(rawToken)) return null;
        State current = state;
        Session session = current.sessions.get(digest(rawToken));
        if (session == null || session.expiresAt <= clock.millis()) return null;
        return new Principal(session, current.admins.contains(session.playerId), digest("csrf:" + rawToken));
    }

    public boolean acceptsCsrf(Principal principal, String supplied) {
        return supplied != null && supplied.length() <= 64 && equal(principal.csrfToken, supplied);
    }

    public boolean isAdmin(UUID playerId) {
        return state.admins.contains(playerId);
    }

    /** 检查已解析的会话在后台任务实际执行前仍属于该玩家且尚未失效。 */
    public boolean isSessionActive(UUID sessionId, UUID playerId) {
        if (sessionId == null || playerId == null) return false;
        long now = clock.millis();
        for (Session session : state.sessions.values()) {
            if (session.id.equals(sessionId) && session.playerId.equals(playerId) && session.expiresAt > now) return true;
        }
        return false;
    }

    public Set<UUID> admins() {
        return Collections.unmodifiableSet(state.admins);
    }

    /** 由控制台处理的后台任务调用。 */
    public boolean setAdmin(UUID playerId, boolean admin) throws IOException {
        synchronized (updates) {
            State updated = copyCurrent(clock.millis());
            boolean changed = admin ? updated.admins.add(playerId) : updated.admins.remove(playerId);
            if (changed) save(updated);
            return changed;
        }
    }

    public List<Session> sessions() {
        long now = clock.millis();
        List<Session> result = new ArrayList<>();
        for (Session session : state.sessions.values()) {
            if (session.expiresAt > now) result.add(session);
        }
        result.sort((a, b) -> Long.compare(b.createdAt, a.createdAt));
        return result;
    }

    public boolean revokeSession(UUID sessionId) throws IOException {
        synchronized (updates) {
            State updated = copyCurrent(clock.millis());
            Iterator<Session> iterator = updated.sessions.values().iterator();
            while (iterator.hasNext()) {
                if (sessionId.equals(iterator.next().id)) {
                    iterator.remove();
                    save(updated);
                    return true;
                }
            }
            return false;
        }
    }

    public enum RevokeStatus { REVOKED, NO_SESSION, NOT_ADMIN, NOT_FOUND }

    /** 对他人会话的撤销与当前授权检查共用认证状态写锁。 */
    public RevokeStatus revokeSessionAs(Principal principal, UUID target) throws IOException {
        synchronized (updates) {
            if (!isSessionActive(principal.sessionId, principal.playerId)) return RevokeStatus.NO_SESSION;
            if (!state.admins.contains(principal.playerId)) return RevokeStatus.NOT_ADMIN;
            return revokeSession(target) ? RevokeStatus.REVOKED : RevokeStatus.NOT_FOUND;
        }
    }

    private State copyCurrent(long now) {
        State copy = new State();
        copy.admins.addAll(state.admins);
        for (Map.Entry<String, Session> entry : state.sessions.entrySet()) {
            if (entry.getValue().expiresAt > now) copy.sessions.put(entry.getKey(), entry.getValue());
        }
        return copy;
    }

    private void save(State updated) throws IOException {
        Path dir = file.getParent();
        Files.createDirectories(dir);
        Path temp = Files.createTempFile(dir, ".auth-", ".json");
        try {
            Files.write(temp, GSON.toJson(updated).getBytes(StandardCharsets.UTF_8));
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            state = updated;
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static boolean validToken(String token) {
        return token != null && token.matches("[A-Za-z0-9_-]{43}");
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
            return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Java 缺少 SHA-256", ex);
        }
    }

    private static final class State {
        Set<UUID> admins = new HashSet<>();
        Map<String, Session> sessions = new HashMap<>();
    }

    private static final class Challenge {
        final String codeHash;
        final long expiresAt;
        UUID playerId;
        String playerName;
        boolean claiming;

        Challenge(String codeHash, long expiresAt) {
            this.codeHash = codeHash;
            this.expiresAt = expiresAt;
        }
    }

    public static final class ChallengeView {
        public final String code;
        public final String browserToken;
        public final long expiresAt;

        ChallengeView(String code, String browserToken, long expiresAt) {
            this.code = code;
            this.browserToken = browserToken;
            this.expiresAt = expiresAt;
        }
    }

    public enum ClaimStatus { SIGNED_IN, PENDING, EXPIRED, FULL }

    public static final class Claim {
        public final ClaimStatus status;
        public final String sessionToken;

        Claim(ClaimStatus status, String sessionToken) {
            this.status = status;
            this.sessionToken = sessionToken;
        }
    }

    public static final class Principal {
        public final UUID sessionId;
        public final UUID playerId;
        public final String playerName;
        public final boolean admin;
        public final String csrfToken;

        Principal(Session session, boolean admin, String csrfToken) {
            this.sessionId = session.id;
            this.playerId = session.playerId;
            this.playerName = session.playerName;
            this.admin = admin;
            this.csrfToken = csrfToken;
        }
    }

    public static final class Session {
        public final UUID id;
        public final UUID playerId;
        public final String playerName;
        public final long createdAt;
        public final long expiresAt;

        Session(UUID id, UUID playerId, String playerName, long createdAt, long expiresAt) {
            this.id = id;
            this.playerId = playerId;
            this.playerName = playerName;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
        }
    }
}
