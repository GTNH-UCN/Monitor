package dev.ruikoto.gtnhmonitor.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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

class DashboardAuthTest {

    @TempDir
    Path directory;

    @Test
    void confirmationAndClaimAreSingleUseAndBoundToOriginalBrowser() throws Exception {
        Path file = directory.resolve("auth.json");
        DashboardAuth auth = DashboardAuth.open(file);
        DashboardAuth.ChallengeView original = auth.createChallenge(null);
        DashboardAuth.ChallengeView other = auth.createChallenge(null);
        UUID player = UUID.randomUUID();
        assertEquals(DashboardAuth.ClaimStatus.PENDING, auth.claim(original.browserToken).status);
        assertTrue(auth.confirm(original.code, player, "Alisa"));
        assertFalse(auth.confirm(original.code, UUID.randomUUID(), "Another"));
        assertEquals(DashboardAuth.ClaimStatus.PENDING, auth.claim(other.browserToken).status);
        assertEquals(DashboardAuth.ClaimStatus.EXPIRED, auth.claim(original.code).status);
        DashboardAuth.Claim claimed = auth.claim(original.browserToken);
        assertEquals(DashboardAuth.ClaimStatus.SIGNED_IN, claimed.status);
        assertEquals(DashboardAuth.ClaimStatus.EXPIRED, auth.claim(original.browserToken).status);
        assertEquals(player, auth.authenticate(claimed.sessionToken).playerId);

        String serialized = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        assertFalse(serialized.contains(original.code));
        assertFalse(serialized.contains(claimed.sessionToken));
    }

    @Test
    void rotatesRoleAndRevokesPersistedSessions() throws Exception {
        Path file = directory.resolve("auth.json");
        DashboardAuth auth = DashboardAuth.open(file);
        DashboardAuth.ChallengeView challenge = auth.createChallenge(null);
        UUID player = UUID.randomUUID();
        assertTrue(auth.confirm(challenge.code, player, "Alisa"));
        String raw = auth.claim(challenge.browserToken).sessionToken;
        DashboardAuth.Principal before = auth.authenticate(raw);
        assertFalse(before.admin);
        assertTrue(auth.acceptsCsrf(before, before.csrfToken));
        assertFalse(auth.acceptsCsrf(before, "incorrect"));
        assertTrue(auth.setAdmin(player, true));
        DashboardAuth reopened = DashboardAuth.open(file);
        DashboardAuth.Principal after = reopened.authenticate(raw);
        assertNotNull(after);
        assertTrue(after.admin);
        assertTrue(reopened.isSessionActive(after.sessionId, player));
        assertFalse(reopened.isSessionActive(after.sessionId, UUID.randomUUID()));
        DashboardAuth.ChallengeView other = reopened.createChallenge(null);
        assertTrue(reopened.confirm(other.code, UUID.randomUUID(), "Bob"));
        String otherToken = reopened.claim(other.browserToken).sessionToken;
        DashboardAuth.Principal target = reopened.authenticate(otherToken);
        assertNotNull(target);
        assertTrue(reopened.setAdmin(player, false));
        assertEquals(DashboardAuth.RevokeStatus.NOT_ADMIN, reopened.revokeSessionAs(after, target.sessionId));
        assertFalse(reopened.authenticate(raw).admin);
        assertTrue(reopened.revokeSession(after.sessionId));
        assertEquals(DashboardAuth.RevokeStatus.NO_SESSION, reopened.revokeSessionAs(after, target.sessionId));
        assertNotNull(reopened.authenticate(otherToken));
        assertFalse(reopened.isSessionActive(after.sessionId, player));
        assertNull(DashboardAuth.open(file).authenticate(raw));
    }

    @Test
    void expiredChallengeCannotBeConfirmedAndSessionExpires() throws Exception {
        MutableClock clock = new MutableClock();
        DashboardAuth auth = DashboardAuth.open(directory.resolve("auth.json"), clock);
        DashboardAuth.ChallengeView expired = auth.createChallenge(null);
        clock.millis += 300001;
        assertFalse(auth.confirm(expired.code, UUID.randomUUID(), "Alisa"));
        DashboardAuth.ChallengeView active = auth.createChallenge(expired.browserToken);
        assertTrue(auth.confirm(active.code, UUID.randomUUID(), "Alisa"));
        String carried = auth.claim(active.browserToken).sessionToken;
        DashboardAuth.Principal principal = auth.authenticate(carried);
        assertNotNull(principal);
        assertTrue(auth.isSessionActive(principal.sessionId, principal.playerId));
        clock.millis += DashboardAuth.SESSION_LIFETIME * 1000L + 1;
        assertNull(auth.authenticate(carried));
        assertFalse(auth.isSessionActive(principal.sessionId, principal.playerId));
    }

    private static final class MutableClock extends Clock {
        long millis = 1_000_000;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }
    }
}
