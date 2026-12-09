package dev.ruikoto.gtnhmonitor.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.ruikoto.gtnhmonitor.storage.ActivityLog;

class DashboardAuthTest {

    private static final String PASSWORD = "initial-password";
    @TempDir
    Path directory;

    @Test
    void confirmationIsSingleUseAndBoundToOriginalAccountAndSession() throws Exception {
        MutableClock clock = new MutableClock();
        try (AuthDatabaseFixture fixture = new AuthDatabaseFixture(directory, clock)) {
            DashboardAuth auth = fixture.auth;
            String first = auth.register("Alisa", PASSWORD);
            String second = auth.login("alisa", PASSWORD);
            assertEquals(409, assertThrows(DashboardAuth.Failure.class, () -> auth.register("ALISA", PASSWORD)).status);
            String other = auth.register("Bob", PASSWORD);
            DashboardAuth.Principal original = auth.authenticate(first);
            DashboardAuth.Principal otherAccount = auth.authenticate(other);
            DashboardAuth.ChallengeView challenge = auth.createChallenge(original);
            DashboardAuth.ChallengeView competing = auth.createChallenge(otherAccount);
            UUID player = UUID.randomUUID();
            assertEquals("pending", auth.claim(original));
            assertTrue(auth.confirm(challenge.code, player, "Player"));
            assertFalse(auth.confirm(challenge.code, UUID.randomUUID(), "Other"));
            assertEquals(410, assertThrows(DashboardAuth.Failure.class, () -> auth.claim(auth.authenticate(second))).status);
            clock.millis += 1001;
            assertTrue(auth.confirm(competing.code, player, "Player"));
            assertEquals("bound", auth.claim(original));
            assertEquals(409, assertThrows(DashboardAuth.Failure.class, () -> auth.claim(otherAccount)).status);
            assertEquals(410, assertThrows(DashboardAuth.Failure.class, () -> auth.claim(original)).status);
            assertEquals(player, auth.authenticate(second).playerId);
        }
    }

    @Test
    void importsLegacyAdminsOnceAndRevocationUpdatesExistingSession() throws Exception {
        UUID player = UUID.randomUUID();
        Files.write(directory.resolve("auth.json"), ("{\"admins\":[\"" + player + "\"],\"sessions\":{}}")
            .getBytes(StandardCharsets.UTF_8));
        MutableClock clock = new MutableClock();
        try (AuthDatabaseFixture fixture = new AuthDatabaseFixture(directory, clock)) {
            DashboardAuth auth = fixture.auth;
            String raw = auth.register("Alisa", PASSWORD);
            DashboardAuth.Principal website = auth.authenticate(raw);
            assertFalse(website.admin);
            assertTrue(auth.acceptsCsrf(website, website.csrfToken));
            assertFalse(auth.acceptsCsrf(website, "incorrect"));
            assertTrue(auth.confirm(auth.createChallenge(website).code, player, "Player"));
            assertEquals("bound", auth.claim(website));
            assertTrue(auth.authenticate(raw).admin);
            DashboardAuth.Principal adm = auth.authenticate(raw);
            assertTrue(fixture.<Boolean>write(db -> auth.setAdmin(db, player, false)));
            assertEquals(403, assertThrows(DashboardAuth.Failure.class, () -> auth.revokeSessionAs(adm, adm.sessionId)).status);
            DashboardAuth reopened = new DashboardAuth(fixture, clock);
            fixture.initialize(reopened);
            assertNotNull(reopened.authenticate(raw));
            assertFalse(reopened.authenticate(raw).admin);
        }
    }

    @Test
    void passwordResetRevokesAllSessionsAndDoesNotLeakIntoAudit() throws Exception {
        MutableClock clock = new MutableClock();
        try (AuthDatabaseFixture fixture = new AuthDatabaseFixture(directory, clock)) {
            DashboardAuth auth = fixture.auth;
            String raw = auth.register("Alisa", PASSWORD);
            String second = auth.login("alisa", PASSWORD);
            String code = fixture.write(db -> auth.issueReset(db, "ALISA"));
            auth.resetPassword("alisa", code, "recovery-password");
            assertNull(auth.authenticate(raw));
            assertNull(auth.authenticate(second));
            assertEquals(410, assertThrows(DashboardAuth.Failure.class,
                () -> auth.resetPassword("Alisa", code, "recovery-password")).status);
            assertEquals(401, assertThrows(DashboardAuth.Failure.class, () -> auth.login("Alisa", PASSWORD)).status);
            DashboardAuth.Principal current = auth.authenticate(auth.login("Alisa", "recovery-password"));
            assertNotNull(current);
            var events = fixture.read(db -> ActivityLog.list(db, "all", null, null, 0, Long.MAX_VALUE, null, null, null, 100));
            assertTrue(events.items.stream().anyMatch(row -> row.scope.equals("admin") && row.action.equals("issue_password_reset")));
            assertTrue(events.items.stream().noneMatch(row -> row.target.contains(code) || row.target.contains(PASSWORD)));
        }
    }

    @Test
    void filtersActivityBeforePagingAndRollsBackRegistrationWhenAuditFails() throws Exception {
        MutableClock clock = new MutableClock();
        try (AuthDatabaseFixture fixture = new AuthDatabaseFixture(directory, clock)) {
            DashboardAuth auth = fixture.auth;
            DashboardAuth.Principal one = auth.authenticate(auth.register("Alisa", PASSWORD));
            DashboardAuth.Principal two = auth.authenticate(auth.register("Bob", PASSWORD));
            fixture.write(db -> {
                ActivityLog.record(db, one.accountId, one.username, clock.millis(), "shared",
                    "create_group", "分组", "done");
                ActivityLog.record(db, two.accountId, two.username, clock.millis(), "shared",
                    "set_silence", "全服", "done");
                ActivityLog.record(db, null, null, clock.millis(), "admin", "set_config", "web.port", "done");
                try (var sql = db.createStatement()) {
                    sql.execute("CREATE TRIGGER audit_no_insert BEFORE INSERT ON audit_events"
                        + " BEGIN SELECT RAISE(FAIL,'audit blocked'); END");
                }
                return null;
            });
            assertThrows(java.io.IOException.class, () -> auth.register("Carol", PASSWORD));
            assertEquals(401, assertThrows(DashboardAuth.Failure.class, () -> auth.login("Carol", PASSWORD)).status);
            var own = fixture.read(db -> ActivityLog.list(db, "personal", one.accountId, null, 0, Long.MAX_VALUE,
                null, null, null, 100));
            assertEquals(1, own.items.size());
            assertEquals("Alisa", own.items.get(0).actorName);
            var everyAccount = fixture.read(db -> ActivityLog.list(db, "personal", null, null, 0, Long.MAX_VALUE,
                null, null, null, 100));
            assertEquals(2, everyAccount.items.size());
            var firstPage = fixture.read(db -> ActivityLog.list(db, "shared", one.accountId, null, 0, Long.MAX_VALUE,
                null, null, null, 1));
            assertEquals("Bob", firstPage.items.get(0).actorName);
            assertNotNull(firstPage.nextCursor);
            var last = firstPage.items.get(0);
            var secondPage = fixture.read(db -> ActivityLog.list(db, "shared", one.accountId, null, 0, Long.MAX_VALUE,
                null, last.occurredAt, last.id, 1));
            assertEquals("Alisa", secondPage.items.get(0).actorName);
            assertNull(secondPage.nextCursor);
        }
    }

    @Test
    void expiresChallengesAndSessions() throws Exception {
        MutableClock clock = new MutableClock();
        try (AuthDatabaseFixture fixture = new AuthDatabaseFixture(directory, clock)) {
            DashboardAuth auth = fixture.auth;
            String raw = auth.register("Alisa", PASSWORD);
            DashboardAuth.Principal principal = auth.authenticate(raw);
            DashboardAuth.ChallengeView expired = auth.createChallenge(principal);
            clock.millis += 300001;
            assertFalse(auth.confirm(expired.code, UUID.randomUUID(), "Alisa"));
            assertTrue(auth.isSessionActive(principal));
            clock.millis += DashboardAuth.SESSION_LIFETIME * 1000L + 1;
            assertNull(auth.authenticate(raw));
            assertFalse(auth.isSessionActive(principal));
        }
    }

    private static final class MutableClock extends Clock {
        long millis = 1_000_000;

        @Override
        public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override
        public Clock withZone(ZoneId zone) { return this; }

        @Override
        public Instant instant() { return Instant.ofEpochMilli(millis); }
    }
}
