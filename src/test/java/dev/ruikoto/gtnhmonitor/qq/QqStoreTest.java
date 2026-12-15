package dev.ruikoto.gtnhmonitor.qq;

import static dev.ruikoto.gtnhmonitor.model.FaultObservation.Change.RECOVERED;
import static dev.ruikoto.gtnhmonitor.model.FaultObservation.Change.STARTED;
import static dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind.ELECTRIC_POWER_LOSS;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.JDBC;

import dev.ruikoto.gtnhmonitor.model.FaultObservation;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.qq.QqTransport.SendResult;
import dev.ruikoto.gtnhmonitor.qq.QqTransport.Target;
import dev.ruikoto.gtnhmonitor.storage.MachineIdentities;
import dev.ruikoto.gtnhmonitor.storage.MonitorDatabase;
import dev.ruikoto.gtnhmonitor.storage.MonitorHistory;

class QqStoreTest {

    private static final long START = 1770000000000L;
    private static final UUID MACHINE = UUID.fromString("efdc7645-f547-4971-8b3b-27831c356922");
    private static final UUID PLAYER = UUID.fromString("dc12fa12-e752-4ac2-8f12-3818ac5f8a94");
    private static final QqStore.MuteCheck UNMUTED = (c, machine, kind, now) -> false;

    @TempDir
    Path directory;

    @Test
    void bindingIsOneToOneAccountScopedAndChallengeConsumptionIsAtomic() throws Exception {
        try (Connection c = database()) {
            QqStore.Binding binding = bind(c, "1234", PLAYER, "person_one");
            assertTrue(binding.bound);
            assertFalse(binding.maskedOpenId.contains("person"));
            assertFalse(QqStore.binding(c, "9999", PLAYER).bound);
            UUID other = UUID.randomUUID();
            String challenge = QqStore.newCode(c, "1234", other, false, START);
            String conflict = QqStore.consume(c, "1234", false, challenge, "person_one", START + 1, admin -> false);
            assertTrue(conflict.contains("解除原绑定"));
            assertTrue(QqStore.unbind(c, "1234", PLAYER));
            assertTrue(QqStore.consume(c, "1234", false, challenge, "person_one", START + 2, admin -> false)
                .contains("已绑定"));
            assertTrue(QqStore.consume(c, "1234", false, challenge, "person_two", START + 3, admin -> false)
                .contains("无效"));
            assertFalse(QqStore.binding(c, "1234", PLAYER).bound);
            assertTrue(QqStore.binding(c, "1234", other).bound);
        }
    }

    @Test
    void bindingAndCodeConsumptionRollBackWhenTheAuditWriteFails() throws Exception {
        try (Connection c = database(); var sql = c.createStatement()) {
            String code = QqStore.newCode(c, "1234", PLAYER, false, START);
            sql.execute("CREATE TRIGGER reject_qq_audit BEFORE INSERT ON audit_events"
                + " WHEN NEW.action='qq_bound' BEGIN SELECT RAISE(ABORT,'audit failure'); END");
            assertThrows(SQLException.class, () -> QqStore.inTransaction(c, db ->
                QqStore.consume(db, "1234", false, code, "mock_user", START + 1, admin -> false)));
            assertFalse(QqStore.binding(c, "1234", PLAYER).bound);
            sql.execute("DROP TRIGGER reject_qq_audit");
            assertTrue(QqStore.inTransaction(c, db ->
                QqStore.consume(db, "1234", false, code, "mock_user", START + 2, admin -> false)).contains("已绑定"));
        }
    }

    @Test
    void privateRejectionsAndUnknownResultsFallbackToGroupAndPrivateAndGroupSendsBoth() throws Exception {
        try (Connection c = database()) {
            QqConfig config = config(QqConfig.Route.ONLINE_PRIVATE_FALLBACK_GROUP);
            bind(c, config.appId, PLAYER, "person_abcdef");
            registerGroup(c, config.appId);
            Set<UUID> online = Collections.singleton(PLAYER);
            record(c, config, 1, MACHINE, START, STARTED);
            QqStore.Work personal = claim(c, config, online, START + 10000);
            assertNotNull(personal);
            assertEquals(Target.Kind.PRIVATE, personal.target.kind);
            QqStore.finish(c, config.appId, personal, state(SendResult.State.REJECTED), START + 10001);
            QqStore.Work group = claim(c, config, online, START + 10002);
            assertNotNull(group);
            assertEquals(Target.Kind.GROUP, group.target.kind);
            QqStore.finish(c, config.appId, group, state(SendResult.State.SENT), START + 10003);

            // 私聊返回 DELIVERY_UNKNOWN 时同样回退发群，避免漏报。
            record(c, config, 2, UUID.randomUUID(), START + 11000, STARTED);
            QqStore.Work unknown = claim(c, config, online, START + 21000);
            assertEquals(Target.Kind.PRIVATE, unknown.target.kind);
            QqStore.finish(c, config.appId, unknown, state(SendResult.State.DELIVERY_UNKNOWN), START + 21001);
            QqStore.Work fallbackGroup = claim(c, config, online, START + 21002);
            assertNotNull(fallbackGroup);
            assertEquals(Target.Kind.GROUP, fallbackGroup.target.kind);
            QqStore.finish(c, config.appId, fallbackGroup, state(SendResult.State.SENT), START + 21003);
            assertTrue(QqStore.deliveries(c, 2).stream().anyMatch(d -> "DELIVERY_UNKNOWN".equals(d.status)));
            assertTrue(QqStore.deliveries(c, 2).stream().anyMatch(d -> "SENT".equals(d.status)));

            // 自定义规则绕过默认 allowedFaultKinds，且 PRIVATE_AND_GROUP 同时发送私聊和群聊。
            QqConfig both = config(QqConfig.Route.PRIVATE_AND_GROUP);
            QqStore.inTransaction(c, tx -> {
                QqStore.recordFault(tx, both, new QqFault(3, UUID.randomUUID(), "油泵", 0, 1, 64, 1,
                    FaultObservation.Kind.STOPPED_RUNNING, STARTED, START + 30000, true), START + 30000);
                return null;
            });
            QqStore.Work first = claim(c, both, online, START + 40000);
            assertNotNull(first);
            QqStore.finish(c, both.appId, first, state(SendResult.State.SENT), START + 40001);
            QqStore.Work second = claim(c, both, online, START + 40002);
            assertNotNull(second);
            assertTrue(first.target.kind != second.target.kind);
            assertTrue(second.content.contains("停止运行"));

            // 批次内同时存在“冷却抑制的旧故障 + 私聊失败的新故障”时，新故障仍须回退发群，不得被抑制记录吞掉。
            UUID machineOne = UUID.randomUUID();
            UUID machineTwo = UUID.randomUUID();
            long batchBase = START + 100_000;
            record(c, config, 10, machineOne, batchBase, STARTED);
            QqStore.Work warm = claim(c, config, online, batchBase + 10_000);
            assertNotNull(warm);
            QqStore.finish(c, config.appId, warm, state(SendResult.State.SENT), batchBase + 10_001);
            // 同一窗口内 machineOne 再次故障（冷却抑制）+ machineTwo 首次故障（应发送）
            record(c, config, 11, machineOne, batchBase + 20_000, STARTED);
            record(c, config, 12, machineTwo, batchBase + 20_001, STARTED);
            QqStore.Work mixedPrivate = claim(c, config, online, batchBase + 31_000);
            assertNotNull(mixedPrivate);
            assertEquals(Target.Kind.PRIVATE, mixedPrivate.target.kind);
            QqStore.finish(c, config.appId, mixedPrivate, state(SendResult.State.REJECTED), batchBase + 31_001);
            QqStore.Work mixedFallback = claim(c, config, online, batchBase + 31_002);
            assertNotNull(mixedFallback);
            assertEquals(Target.Kind.GROUP, mixedFallback.target.kind);
        }
    }

    @Test
    void confirmedRecipientFailureSuppressesLaterSendsUntilAvailabilityReturns() throws Exception {
        try (Connection c = database()) {
            QqConfig config = config(QqConfig.Route.PRIVATE_ONLY);
            bind(c, config.appId, PLAYER, "person_abcdef");
            Set<UUID> online = Collections.singleton(PLAYER);
            record(c, config, 1, MACHINE, START, STARTED);
            QqStore.Work attempt = claim(c, config, online, START + 10000);
            assertNotNull(attempt);
            QqStore.finish(c, config.appId, attempt, new SendResult(SendResult.State.TARGET_UNAVAILABLE, null,
                "40054013", null, 0), START + 10001);
            assertTrue(QqStore.binding(c, config.appId, PLAYER).bound);
            assertEquals("TARGET_UNAVAILABLE", QqStore.deliveries(c, 1).get(0).status);
            record(c, config, 2, UUID.randomUUID(), START + 11000, STARTED);
            assertNull(claim(c, config, online, START + 21000));
            QqStore.setAvailability(c, config.appId, attempt.target, true);
            record(c, config, 3, UUID.randomUUID(), START + 22000, STARTED);
            assertNotNull(claim(c, config, online, START + 32000));
        }
    }

    @Test
    void personalAndAllOnlineRoutesKeepOwnersAndCategoriesOutOfEachOthersBatches() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        UUID onlinePlayer = UUID.randomUUID();
        UUID anotherOfflinePlayer = UUID.randomUUID();
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            bind(c, config.appId, PLAYER, "owner_offline");
            bind(c, config.appId, onlinePlayer, "online_recipient");
            bind(c, config.appId, anotherOfflinePlayer, "other_owner");
            Set<UUID> online = Collections.singleton(onlinePlayer);

            assertTrue(recordCustom(c, config, 1, 1, PLAYER, "PRIVATE_ONLY", true, false, online, "本人的提醒", START));
            assertTrue(recordCustom(c, config, 2, 2, onlinePlayer, "PRIVATE_ONLY", true, false, online, "另一人的提醒", START));
            assertTrue(recordCustom(c, config, 3, 3, null, "PRIVATE_ONLY", true, false, online, "在线提醒", START));
            assertTrue(recordCustom(c, config, 4, 4, null, "PRIVATE_ONLY", false, false, online, "在线故障", START));

            QqStore.Work owner = claim(c, config, online, START + 10000);
            assertNotNull(owner);
            assertEquals("owner_offline", owner.target.openId);
            assertTrue(owner.content.contains("机器通知"));
            assertTrue(owner.content.contains("本人的提醒"));
            assertFalse(owner.content.contains("另一人的提醒"));
            assertFalse(owner.content.contains("在线提醒"));
            QqStore.finish(c, config.appId, owner, state(SendResult.State.SENT), START + 10001);

            QqStore.Work other = claim(c, config, online, START + 10002);
            assertNotNull(other);
            assertEquals("online_recipient", other.target.openId);
            assertTrue(other.content.contains("另一人的提醒"));
            assertFalse(other.content.contains("本人的提醒"));
            assertFalse(other.content.contains("在线提醒"));
            QqStore.finish(c, config.appId, other, state(SendResult.State.SENT), START + 10003);

            QqStore.Work notice = claim(c, config, online, START + 10004);
            assertNotNull(notice);
            assertEquals("online_recipient", notice.target.openId);
            assertTrue(notice.content.contains("在线提醒"));
            assertFalse(notice.content.contains("在线故障"));
            QqStore.finish(c, config.appId, notice, state(SendResult.State.SENT), START + 10005);

            QqStore.Work fault = claim(c, config, online, START + 10006);
            assertNotNull(fault);
            assertEquals("online_recipient", fault.target.openId);
            assertTrue(fault.content.contains("机器故障"));
            assertTrue(fault.content.contains("在线故障"));
            assertFalse(fault.content.contains("在线提醒"));
            QqStore.finish(c, config.appId, fault, state(SendResult.State.SENT), START + 10007);
            assertNull(claim(c, config, online, START + 10008));
        }
    }

    @Test
    void explicitPrivatePriorityFallsBackOnlyForEventsWithNoPossiblePrivateDelivery() throws Exception {
        QqConfig config = config(QqConfig.Route.PRIVATE_ONLY);
        Set<UUID> offline = Collections.emptySet();
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            bind(c, config.appId, PLAYER, "owner_offline");

            assertTrue(recordCustom(c, config, 1, 1, PLAYER, "PREFER_PRIVATE", true, false, offline, "首条", START));
            QqStore.Work uncertain = claim(c, config, offline, START + 10000);
            assertNotNull(uncertain);
            assertEquals(Target.Kind.PRIVATE, uncertain.target.kind);
            QqStore.finish(c, config.appId, uncertain, state(SendResult.State.DELIVERY_UNKNOWN), START + 10001);
            assertNull(claim(c, config, offline, START + 10002));

            long later = START + 20000;
            assertTrue(recordCustom(c, config, 2, 1, PLAYER, "PREFER_PRIVATE", true, false, offline, "冷却中", later));
            assertTrue(recordCustom(c, config, 3, 2, PLAYER, "PREFER_PRIVATE", true, false, offline, "可回退", later));
            QqStore.Work attempt = claim(c, config, offline, later + 10000);
            assertNotNull(attempt);
            assertEquals(Target.Kind.PRIVATE, attempt.target.kind);
            assertFalse(attempt.content.contains("冷却中"));
            assertTrue(attempt.content.contains("可回退"));
            QqStore.finish(c, config.appId, attempt, state(SendResult.State.REJECTED), later + 10001);

            QqStore.Work fallback = claim(c, config, offline, later + 10002);
            assertNotNull(fallback);
            assertEquals(Target.Kind.GROUP, fallback.target.kind);
            assertFalse(fallback.content.contains("冷却中"));
            assertTrue(fallback.content.contains("可回退"));
            QqStore.finish(c, config.appId, fallback, state(SendResult.State.SENT), later + 10003);

            assertTrue(recordCustom(c, config, 4, 3, null, "PREFER_PRIVATE", true, false, offline, "无人在线", later + 20000));
            QqStore.Work noOnline = claim(c, config, offline, later + 30000);
            assertNotNull(noOnline);
            assertEquals(Target.Kind.GROUP, noOnline.target.kind);
            assertTrue(noOnline.content.contains("无人在线"));
        }
    }

    @Test
    void oneShotRequiresAnEligibleTargetAndItsQueuedEventDoesNotSendRecovery() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        Set<UUID> offline = Collections.emptySet();
        try (Connection c = database()) {
            assertFalse(recordCustom(c, config, 1, 1, null, "GROUP_ONLY", false, true, offline, "一次性规则", START));
            registerGroup(c, config.appId);
            bind(c, config.appId, PLAYER, "owner_offline");
            assertFalse(recordCustom(c, config, 1, 1, null, "PRIVATE_ONLY", false, true, offline, "一次性规则", START));
            assertTrue(recordCustom(c, config, 1, 1, null, "GROUP_ONLY", false, true, offline, "一次性规则", START));

            QqStore.Work fault = claim(c, config, offline, START + 10000);
            assertNotNull(fault);
            assertEquals(Target.Kind.GROUP, fault.target.kind);
            QqStore.finish(c, config.appId, fault, state(SendResult.State.SENT), START + 10001);
            record(c, config, 1, MACHINE, START + 11000, RECOVERED);
            assertNull(claim(c, config, offline, START + 21000));
            QqStore.maintain(c, config.appId, config.appId, START + 31L * 86_400_000);
            assertTrue(QqStore.deliveries(c, 1).isEmpty());
        }
    }

    @Test
    void faultDetailCombinesIndependentRuleEventsIntoTheSameDeliveryRecord() throws Exception {
        QqConfig config = config(QqConfig.Route.PRIVATE_ONLY);
        Set<UUID> offline = Collections.emptySet();
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            assertTrue(recordCustom(c, config, 1, 1, null, "GROUP_ONLY", false, false, offline, "规则一", START));
            assertTrue(recordCustom(c, config, 2, 2, null, "GROUP_ONLY", false, false, offline, "规则二", START));
            QqStore.associateCustomFault(c, 1, 3);
            QqStore.associateCustomFault(c, 2, 3);
            assertEquals("COLLECTING", QqStore.deliveries(c, 3).get(0).status);

            QqStore.Work work = claim(c, config, offline, START + 10000);
            assertNotNull(work);
            assertTrue(work.content.contains("（2 条）"));
            QqStore.finish(c, config.appId, work, state(SendResult.State.SENT), START + 10001);
            List<QqStore.Delivery> deliveries = QqStore.deliveries(c, 3);
            assertEquals(1, deliveries.size());
            assertEquals("SENT", deliveries.get(0).status);
        }
    }

    @Test
    void cancellingLegacyRuleEventKeepsOtherRulesQueuedAgainstTheSameFault() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        Set<UUID> offline = Collections.emptySet();
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            // 升级前规则直接用网页故障编号投递，没有独立的规则编号。
            assertTrue(QqStore.recordFault(c, config, new QqFault(1, MACHINE, "旧规则机器", 0, -1, 62, 13,
                FaultObservation.Kind.STOPPED_RUNNING, STARTED, START, true), START));
            assertTrue(recordCustom(c, config, 2, 5, null, "GROUP_ONLY", false, false, offline, "仍启用的规则", START));
            QqStore.associateCustomFault(c, 2, 1);

            QqStore.removeAlertEvent(c, 1);
            assertNull(claim(c, config, offline, START + 10000));
            QqStore.Work remaining = claim(c, config, offline, START + 10001);
            assertNotNull(remaining);
            assertTrue(remaining.content.contains("仍启用的规则"));
            assertFalse(remaining.content.contains("旧规则机器"));
            QqStore.finish(c, config.appId, remaining, state(SendResult.State.SENT), START + 10002);
        }
    }

    @Test
    void revokingRuleDeliveriesCancelsQueuedRecoveriesAndShortFaultsWithoutAffectingOtherRules() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        Set<UUID> offline = Collections.emptySet();
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            long editedRule = 10;
            assertTrue(recordCustom(c, config, 1, editedRule, null, "GROUP_ONLY", false, false, offline, "已发异常", START));
            QqStore.Work sent = claim(c, config, offline, START + 10000);
            assertNotNull(sent);
            QqStore.finish(c, config.appId, sent, state(SendResult.State.SENT), START + 10001);
            record(c, config, 1, MACHINE, START + 11000, RECOVERED);

            assertTrue(recordCustom(c, config, 2, editedRule, null, "GROUP_ONLY", false, false, offline,
                "已恢复待发", START + 12000));
            assertTrue(recordCustom(c, config, 3, 20, null, "GROUP_ONLY", false, false, offline,
                "保留同批规则", START + 12000));
            record(c, config, 2, MACHINE, START + 13000, RECOVERED);
            QqStore.prepare(c, config, offline, START + 13000);

            QqStore.removeRuleDeliveries(c, editedRule);
            assertNull(claim(c, config, offline, START + 21000));
            QqStore.Work remaining = claim(c, config, offline, START + 22000);
            assertNotNull(remaining);
            assertTrue(remaining.content.contains("保留同批规则"));
            assertFalse(remaining.content.contains("已恢复待发"));
            QqStore.finish(c, config.appId, remaining, state(SendResult.State.SENT), START + 22001);
            List<QqStore.Delivery> history = QqStore.deliveries(c, 1);
            assertTrue(history.stream().anyMatch(d -> "FAULT".equals(d.kind) && "SENT".equals(d.status)));
            assertTrue(history.stream().anyMatch(d -> "RECOVERY".equals(d.kind) && "CANCELLED".equals(d.status)));
        }
    }

    @Test
    void noticeBatchIncludesEveryReminderWithoutReferringToFaultHistory() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        Set<UUID> offline = Collections.emptySet();
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            for (int id = 1; id <= 9; id++) {
                assertTrue(recordCustom(c, config, id, id, null, "GROUP_ONLY", true, true, offline, "提醒" + id, START));
            }

            QqStore.Work first = claim(c, config, offline, START + 10000);
            assertNotNull(first);
            assertTrue(first.content.contains("机器通知（8 条）"));
            for (int id = 1; id <= 8; id++) assertTrue(first.content.contains("提醒" + id));
            assertFalse(first.content.contains("另有"));
            QqStore.finish(c, config.appId, first, state(SendResult.State.SENT), START + 10001);

            QqStore.Work next = claim(c, config, offline, START + 10002);
            assertNotNull(next);
            assertTrue(next.content.contains("提醒9"));
            assertFalse(next.content.contains("另有"));
            QqStore.finish(c, config.appId, next, state(SendResult.State.SENT), START + 10003);
            assertNull(claim(c, config, offline, START + 10004));
        }
    }

    @Test
    void expiredUnpreparedBatchReportsExpiryInsteadOfNoTargets() throws Exception {
        try (Connection c = database()) {
            QqConfig config = config(QqConfig.Route.GROUP_ONLY);
            registerGroup(c, config.appId);
            record(c, config, 1, MACHINE, START, STARTED);
            assertNull(claim(c, config, Collections.emptySet(), START + 30 * 60000L));
            assertEquals("EXPIRED", QqStore.deliveries(c, 1).get(0).status);
        }
    }

    @Test
    void maintenanceRetiresOldDeliveryHistoryWithoutAConfiguredAccount() throws Exception {
        try (Connection c = database()) {
            QqConfig config = config(QqConfig.Route.GROUP_ONLY);
            registerGroup(c, config.appId);
            record(c, config, 1, MACHINE, START, STARTED);
            QqStore.Work attempted = claim(c, config, Collections.emptySet(), START + 10000);
            assertNotNull(attempted);
            QqStore.finish(c, config.appId, attempted, state(SendResult.State.SENT), START + 10001);
            assertNull(claim(c, config, Collections.emptySet(), START + 10002));
            QqStore.maintain(c, null, null, START + 31L * 86_400_000);
            assertTrue(QqStore.deliveries(c, 1).isEmpty());
            assertEquals(1, QqStore.groups(c, config.appId).size());
        }
    }

    @Test
    void registeringAnExistingGroupRestoresAvailabilityAndPreservesItsSettings() throws Exception {
        try (Connection c = database()) {
            QqConfig config = config(QqConfig.Route.GROUP_ONLY);
            QqStore.Group original = registerGroup(c, config.appId);
            QqStore.groupEnabled(c, config.appId, original.id, false);
            QqStore.setAvailability(c, config.appId, new Target(Target.Kind.GROUP, "group_abcdef"), false);
            assertFalse(QqStore.groups(c, config.appId).get(0).available);
            QqStore.Group registered = registerGroup(c, config.appId);
            assertEquals(original.id, registered.id);
            assertEquals(original.alias, registered.alias);
            assertFalse(registered.enabled);
            assertTrue(registered.available);
        }
    }

    @Test
    void aDelayedWriteKeepsTheOriginalAggregationDeadline() throws Exception {
        try (Connection c = database()) {
            QqConfig config = new QqConfig(true, "1234", "test_secret", "测试服", QqConfig.Route.GROUP_ONLY, 600,
                59, true, 20, 10, EnumSet.of(ELECTRIC_POWER_LOSS), 1);
            registerGroup(c, config.appId);
            QqStore.recordFault(c, config, new QqFault(1, MACHINE, "研磨机", 0, 0, 64, 0, ELECTRIC_POWER_LOSS,
                STARTED, START), START + 2000);
            QqStore.Work work = claim(c, config, Collections.emptySet(), START + 59000);
            assertNotNull(work);
            assertEquals(START + 60000, work.expires);
            QqStore.finish(c, config.appId, work, state(SendResult.State.RETRY), START + 60000);
            assertEquals("EXPIRED", QqStore.deliveries(c, 1).get(0).status);
        }
    }

    @Test
    void restartPointsInterruptedSendToUnknownAndPersistsMachineCooldown() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            record(c, config, 1, MACHINE, START, STARTED);
            record(c, config, 2, UUID.randomUUID(), START + 5000, STARTED);
            QqStore.Work aggregate = claim(c, config, Collections.emptySet(), START + 10000);
            assertNotNull(aggregate);
            assertTrue(aggregate.content.contains("（2 条）"));
            // 模拟平台请求发出后宿主退出，尚无发件回执。
        }
        try (Connection c = database()) {
            QqStore.recoverInterrupted(c, config.appId);
            assertEquals("DELIVERY_UNKNOWN", QqStore.deliveries(c, 1).get(0).status);
            assertEquals("DELIVERY_UNKNOWN", QqStore.deliveries(c, 2).get(0).status);
            record(c, config, 3, MACHINE, START + 30000, STARTED);
            assertNull(claim(c, config, Collections.emptySet(), START + 40000));
            assertEquals("SUPPRESSED", QqStore.deliveries(c, 3).get(0).status);
            record(c, config, 4, MACHINE, START + 610000, STARTED);
            assertNotNull(claim(c, config, Collections.emptySet(), START + 620000));
        }
    }

    @Test
    void cancelsOfflinePrivateBeforeSendAndRecoveryTargetsOriginallyNotifiedPlayer() throws Exception {
        QqConfig config = config(QqConfig.Route.ONLINE_PRIVATE_FALLBACK_GROUP);
        try (Connection c = database()) {
            bind(c, config.appId, PLAYER, "person_abcdef");
            String group = registerGroup(c, config.appId).id;
            record(c, config, 1, MACHINE, START, STARTED);
            QqStore.prepare(c, config, Collections.singleton(PLAYER), START + 10000);
            assertNull(QqStore.claim(c, config, Collections.emptySet(), UNMUTED, START + 10001));
            QqStore.Work fallback = claim(c, config, Collections.emptySet(), START + 10002);
            assertEquals(Target.Kind.GROUP, fallback.target.kind);
            assertEquals(group, fallback.targetId);
            assertTrue(fallback.content.startsWith("## 🔴 机器故障 · 电力不足"));
            QqStore.finish(c, config.appId, fallback, state(SendResult.State.SENT), START + 10003);

            UUID second = UUID.randomUUID();
            record(c, config, 2, second, START + 10010, STARTED);
            QqStore.Work original = claim(c, config, Collections.singleton(PLAYER), START + 20010);
            assertEquals(Target.Kind.PRIVATE, original.target.kind);
            QqStore.finish(c, config.appId, original, state(SendResult.State.SENT), START + 20011);
            record(c, config, 2, second, START + 22000, RECOVERED);
            assertNull(claim(c, config, Collections.emptySet(), START + 22001));
            QqStore.Work recovery = claim(c, config, Collections.emptySet(), START + 32000);
            assertNotNull(recovery);
            assertEquals("RECOVERY", recovery.operation);
            assertEquals(original.target.openId, recovery.target.openId);
            assertFalse(recovery.markdown());
            assertTrue(recovery.content.contains("北京时间"));
            assertTrue(recovery.content.contains("持续 11 秒"), recovery.content);
            assertTrue(recovery.content.endsWith("/gtmon tp " + second));
        }
    }

    @Test
    void aShortFaultResolvedDuringAggregationProducesOnlyOneMessage() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            record(c, config, 1, MACHINE, START, STARTED);
            record(c, config, 1, MACHINE, START + 500, RECOVERED);
            QqStore.Work aggregate = claim(c, config, Collections.emptySet(), START + 10000);
            assertTrue(aggregate.content.contains("短时故障已恢复"));
            assertTrue(aggregate.content.contains("发生 02月02日 10:40:00"));
            assertTrue(aggregate.content.contains("已恢复 02月02日 10:40:00 · 持续 不足 1 秒"));
            QqStore.finish(c, config.appId, aggregate, state(SendResult.State.SENT), START + 10001);
            assertNull(claim(c, config, Collections.emptySet(), START + 10002));
            assertEquals(1, QqStore.deliveries(c, 1).size());
        }
    }

    @Test
    void maintenanceRetainsFreshRecoveryForALongRunningFault() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            record(c, config, 1, MACHINE, START, STARTED);
            QqStore.Work original = claim(c, config, Collections.emptySet(), START + 10000);
            assertNotNull(original);
            QqStore.finish(c, config.appId, original, state(SendResult.State.SENT), START + 10001);
            long recovered = START + 31L * 86_400_000;
            record(c, config, 1, MACHINE, recovered, RECOVERED);
            QqStore.maintain(c, config.appId, "5678", recovered);
            QqStore.prepare(c, config, Collections.emptySet(), recovered);
            QqStore.maintain(c, config.appId, config.appId, recovered + 1);
            QqStore.Work recovery = QqStore.claim(c, config, Collections.emptySet(), UNMUTED, recovered + 10000);
            assertNotNull(recovery);
            assertEquals("RECOVERY", recovery.operation);
            assertEquals(original.target.openId, recovery.target.openId);
        }
    }

    @Test
    void simultaneousAndCrossBatchRecoveriesAggregateIntoOneMessagePerTarget() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            UUID[] machines = new UUID[30];
            for (int i = 0; i < 15; i++) {
                machines[i] = UUID.randomUUID();
                record(c, config, i + 1, machines[i], START, STARTED);
            }
            QqStore.Work firstBatch = claim(c, config, Collections.emptySet(), START + 10000);
            assertNotNull(firstBatch);
            QqStore.finish(c, config.appId, firstBatch, state(SendResult.State.SENT), START + 10001);

            // 第二批故障在后续时间触发，与第一批分属不同 batch。
            for (int i = 15; i < 30; i++) {
                machines[i] = UUID.randomUUID();
                record(c, config, i + 1, machines[i], START + 20000, STARTED);
            }
            QqStore.Work secondBatch = claim(c, config, Collections.emptySet(), START + 30000);
            assertNotNull(secondBatch);
            QqStore.finish(c, config.appId, secondBatch, state(SendResult.State.SENT), START + 30001);

            // 30 台机器在聚合窗口内先后恢复（前半部分先被 prepare，后半部分 3 秒后恢复并入同一投递）。
            for (int i = 0; i < 15; i++) {
                record(c, config, i + 1, machines[i], START + 40000, RECOVERED);
            }
            assertNull(claim(c, config, Collections.emptySet(), START + 40500));
            for (int i = 15; i < 30; i++) {
                record(c, config, i + 1, machines[i], START + 43000, RECOVERED);
            }
            assertNull(claim(c, config, Collections.emptySet(), START + 43500));

            QqStore.Work recovery = claim(c, config, Collections.emptySet(), START + 50000);
            assertNotNull(recovery);
            assertEquals("RECOVERY", recovery.operation);
            assertTrue(recovery.content.contains("供能已恢复（30 条）"), recovery.content);
            assertTrue(recovery.content.contains("另有 22 条，请查看监控网页"), recovery.content);
            QqStore.finish(c, config.appId, recovery, state(SendResult.State.SENT), START + 50001);
            assertNull(claim(c, config, Collections.emptySet(), START + 65000));

            for (int i = 1; i <= 30; i++) {
                int incidentId = i;
                assertTrue(QqStore.deliveries(c, incidentId).stream()
                    .anyMatch(d -> "RECOVERY".equals(d.kind) && "SENT".equals(d.status)),
                    "incident " + incidentId + " should link to the aggregated recovery delivery");
            }
        }
    }

    @Test
    void maintenanceRetainsCrossBatchFaultReferencedByPendingRecoveryAndRateLimitExpiresZombieDelivery() throws Exception {
        // 使用 1 分钟队列超时与每目标每分钟 1 条限流，验证限流超时不形成僵尸合并且跨批次维护不误删故障。
        QqConfig tight = new QqConfig(true, "1234", "fake_secret", "测试服", QqConfig.Route.GROUP_ONLY,
            600, 10, true, 10, 1, EnumSet.of(ELECTRIC_POWER_LOSS), 1);
        try (Connection c = database()) {
            registerGroup(c, tight.appId);
            UUID m1 = UUID.randomUUID();
            UUID m2 = UUID.randomUUID();
            UUID m3 = UUID.randomUUID();
            record(c, tight, 1, m1, START, STARTED);
            QqStore.Work f1 = claim(c, tight, Collections.emptySet(), START + 10000);
            QqStore.finish(c, tight.appId, f1, state(SendResult.State.SENT), START + 10001);

            record(c, tight, 2, m2, START + 75000, STARTED);
            QqStore.Work f2 = claim(c, tight, Collections.emptySet(), START + 85000);
            QqStore.finish(c, tight.appId, f2, state(SendResult.State.SENT), START + 85001);

            // 31 天后跨批次合并恢复，随后执行维护：两条跨批次故障都必须被保留。
            long later = START + 31L * 86_400_000L;
            record(c, tight, 1, m1, later, RECOVERED);
            record(c, tight, 2, m2, later + 1000, RECOVERED);
            QqStore.prepare(c, tight, Collections.emptySet(), later + 2000);
            // 模拟 F1/F2 经过 2 小时维护清理后（仍在队列未发状态，或者已发状态）：qq_faults 不被误删。
            QqStore.maintain(c, tight.appId, tight.appId, later + 7_300_000L);
            int remaining = QqStore.inTransaction(c, tx -> {
                try (java.sql.Statement s = tx.createStatement();
                    java.sql.ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM qq_faults")) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            });
            assertEquals(2, remaining);

            // 触发限流后立即过期：新恢复不会并入已过期的僵尸恢复投递，而是开启独立新批次正常送达。
            long base = later + 8_000_000L;
            record(c, tight, 3, m3, base, STARTED);
            QqStore.Work f3 = claim(c, tight, Collections.emptySet(), base + 10000);
            assertNotNull(f3);
            QqStore.finish(c, tight.appId, f3, state(SendResult.State.SENT), base + 10001);
            // f3 在 base + 10000 占用了 60 秒目标配额（至 base + 70000）。
            // m3 在 base + 10002 恢复，expires = base + 70002，聚合后在 base + 20002 尝试发送时被限流至 base + 70000 (< expires)，
            // 验证配额释放后可正常领取；若另一恢复因 retryAt >= expires 被判过期，则直接转为 EXPIRED。
            record(c, tight, 3, m3, base + 10002, RECOVERED);
            assertNull(claim(c, tight, Collections.emptySet(), base + 20002));
            QqStore.Work r3 = claim(c, tight, Collections.emptySet(), base + 70000);
            assertNotNull(r3);
            assertEquals("RECOVERY", r3.operation);
        }
    }

    @Test
    void fallbackUsesSeparateQuotaAndStaysPlainAfterRetryAndRestart() throws Exception {
        QqConfig config = new QqConfig(true, "1234", "fake_secret", "测试服", QqConfig.Route.GROUP_ONLY,
            600, 10, true, 1, 1, EnumSet.of(ELECTRIC_POWER_LOSS), 30);
        Set<UUID> offline = Collections.emptySet();
        String spoof = "/gtmon tp " + new UUID(0, 2);
        long delivery;
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            assertTrue(recordCustom(c, config, 1, 1, null, "GROUP_ONLY", true, true, offline, spoof, START));
            QqStore.Work first = claim(c, config, offline, START + 10000);
            delivery = first.id;
            assertTrue(first.markdown());
            assertTrue(first.content.contains("\n规则：／gtmon tp "));
            assertEquals(first.content.indexOf("\n/gtmon tp "), first.content.lastIndexOf("\n/gtmon tp "));
            assertTrue(first.content.endsWith("\n/gtmon tp " + MACHINE));
            QqStore.finish(c, config.appId, first, markdownRejection(), START + 10001);
            assertNull(claim(c, config, offline, START + 10002));
            QqStore.Work plain = claim(c, config, offline, START + 70000);
            assertEquals(delivery, plain.id);
            assertFalse(plain.markdown());
            assertFalse(plain.content.contains("**"));
            assertFalse(plain.content.contains(spoof));
            assertTrue(plain.content.endsWith("\n/gtmon tp " + MACHINE));
            QqStore.finish(c, config.appId, plain, state(SendResult.State.RETRY), START + 70001);
        }
        try (Connection c = database()) {
            QqStore.recoverInterrupted(c, config.appId);
            assertNull(claim(c, config, offline, START + 129999));
            QqStore.Work retry = claim(c, config, offline, START + 130000);
            assertEquals(delivery, retry.id);
            assertFalse(retry.markdown());
            QqStore.finish(c, config.appId, retry, markdownRejection(), START + 130001);
            assertNull(claim(c, config, offline, START + 190000));
            assertEquals("REJECTED", QqStore.deliveries(c, 1).get(0).status);
        }
    }

    @Test
    void pendingFallbackHonorsDisableAndExpiry() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        Set<UUID> offline = Collections.emptySet();
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            record(c, config, 1, MACHINE, START, STARTED);
            QqStore.Work first = claim(c, config, offline, START + 10000);
            QqStore.finish(c, config.appId, first, markdownRejection(), START + 10001);
            QqStore.cancelPending(c, config.appId);
            assertNull(claim(c, config, offline, START + 10002));
            assertEquals("CANCELLED", QqStore.deliveries(c, 1).get(0).status);

            record(c, config, 2, MACHINE, START + 20000, STARTED);
            QqStore.Work second = claim(c, config, offline, START + 30000);
            QqStore.finish(c, config.appId, second, markdownRejection(), second.expires);
            assertEquals("EXPIRED", QqStore.deliveries(c, 2).get(0).status);
        }
    }

    private static SendResult markdownRejection() {
        return new SendResult(SendResult.State.REJECTED, null, "40034011", null, 0);
    }

    @Test
    void groupNotificationShowsBeijingMidnightAndStandaloneCommand() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        long at = java.time.Instant.parse("2026-12-12T15:59:59Z").toEpochMilli();
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            record(c, config, 1, MACHINE, at, STARTED);
            record(c, config, 1, MACHINE, at + 3000, RECOVERED);
            QqStore.Work work = claim(c, config, Collections.emptySet(), at + 10000);
            assertTrue(work.content.startsWith("## 🟡 短时故障已恢复\n测试服 · 北京时间"));
            assertTrue(work.content.contains("**研磨机 · 电力不足**"));
            assertTrue(work.content.contains("发生 12月12日 23:59:59"));
            assertTrue(work.content.contains("已恢复 12月13日 00:00:02 · 持续 3 秒"));
            assertTrue(work.content.endsWith("\n/gtmon tp " + MACHINE));
            assertTrue(work.markdown());
        }
    }

    @Test
    void longNoticesKeepEachCommandWithItsMachineAndNeutralizeMarkup() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        Set<UUID> offline = Collections.emptySet();
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            String longText = String.join("", Collections.nCopies(80, "🔧"));
            for (int i = 1; i <= 8; i++) {
                QqFault fault = new QqFault(i, new UUID(0, i), "机器" + i + "**\n" + longText, 0, i, 64, -9,
                    FaultObservation.Kind.STOPPED_RUNNING, STARTED, START, true, "[提醒](链接)" + longText);
                assertTrue(QqStore.recordCustomAlert(c, config, fault, START, true, i, null, "GROUP_ONLY",
                    true, true, offline));
            }
            QqStore.Work work = claim(c, config, offline, START + 10000);
            assertTrue(work.content.length() <= 2000);
            assertFalse(work.content.contains("[提醒]"));
            assertTrue(work.content.contains("机器1＊＊"));
            String[] blocks = work.content.split("\n\n");
            assertEquals(9, blocks.length);
            for (int i = 1; i <= 8; i++) {
                assertTrue(blocks[i].contains("机器" + i));
                assertTrue(blocks[i].endsWith("\n/gtmon tp " + new UUID(0, i)));
            }
        }
    }

    @Test
    void nativeFaultRemovedWhileQueuedOmitsTeleport() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            record(c, config, 1, MACHINE, START, STARTED);
            QqStore.removeFault(c, 1);
            QqStore.Work work = claim(c, config, Collections.emptySet(), START + 10000);
            assertTrue(work.content.contains("机器已移除"));
            assertFalse(work.content.contains("/gtmon tp"));
        }
    }

    @Test
    void removedMachineHasNoCommandAndUnloadedChunkExplainsPrerequisite() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        Set<UUID> offline = Collections.emptySet();
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            UUID unloaded = UUID.randomUUID();
            QqStore.recordCustomAlert(c, config, new QqFault(1, MACHINE, "研磨机", 0, 1, 64, 2,
                FaultObservation.Kind.MACHINE_REMOVED, STARTED, START), START, true, 1, null, "GROUP_ONLY",
                true, true, offline);
            QqStore.recordCustomAlert(c, config, new QqFault(2, unloaded, "电炉", 0, 3, 64, 4,
                FaultObservation.Kind.CHUNK_UNLOADED, STARTED, START), START, true, 2, null, "GROUP_ONLY",
                true, true, offline);
            QqStore.Work work = claim(c, config, offline, START + 10000);
            assertFalse(work.content.contains(MACHINE.toString()));
            assertTrue(work.content.contains("区块加载后可传送\n/gtmon tp " + unloaded));
        }
    }

    @Test
    void maintenanceFaultAlertIncludesMissingToolDetailAndOmitsItOnRecovery() throws Exception {
        QqConfig cfg = new QqConfig(true, "1234", "fake_secret", "测试服", QqConfig.Route.GROUP_ONLY,
            600, 10, true, 20, 10, EnumSet.of(FaultObservation.Kind.MAINTENANCE_FAILURE), 30);
        try (Connection c = database()) {
            registerGroup(c, cfg.appId);
            QqStore.inTransaction(c, tx -> {
                QqStore.recordFault(tx, cfg, new QqFault(77, MACHINE, "工业高炉", 0, 12, 64, -34,
                    FaultObservation.Kind.MAINTENANCE_FAILURE, STARTED, START, false, "缺 2 项：扳手、焊锡"), START);
                return null;
            });
            QqStore.Work alert = claim(c, cfg, Collections.emptySet(), START + 10000);
            assertNotNull(alert);
            assertTrue(alert.content.contains("工业高炉**\n详情：缺 2 项：扳手、焊锡"), alert.content);
            QqStore.finish(c, cfg.appId, alert, state(SendResult.State.SENT), START + 10001);

            QqStore.inTransaction(c, tx -> {
                QqStore.recordFault(tx, cfg, new QqFault(77, MACHINE, "工业高炉", 0, 12, 64, -34,
                    FaultObservation.Kind.MAINTENANCE_FAILURE, RECOVERED, START + 20000), START + 20000);
                return null;
            });
            QqStore.Work recovery = claim(c, cfg, Collections.emptySet(), START + 30000);
            assertNotNull(recovery);
            assertEquals("RECOVERY", recovery.operation);
            assertTrue(recovery.content.contains("工业高炉 · 维护故障**\n📍 主世界 · 维度 0"), recovery.content);
            assertFalse(recovery.content.contains("缺 2 项"), recovery.content);
        }
    }

    @Test
    void maintenanceAlertReadsLatestToolDetailWhenClaimedAndRetried() throws Exception {
        QqConfig config = new QqConfig(true, "1234", "fake_secret", "测试服", QqConfig.Route.GROUP_ONLY,
            600, 10, true, 20, 10, EnumSet.of(FaultObservation.Kind.MAINTENANCE_FAILURE), 30);
        try (MonitorDatabase monitor = MonitorDatabase.open(directory.resolve("maintenance.db"), START)) {
            monitor.execute(tx -> {
                QqStore.initialize(tx);
                registerGroup(tx, config.appId);
                return null;
            });
            monitor.record(new FaultObservation(MACHINE, 1, 1, START, STARTED,
                FaultObservation.Kind.MAINTENANCE_FAILURE, "缺 3 项：扳手、焊锡、撬棍"), (tx, id, event) -> {
                    QqStore.recordFault(tx, config, new QqFault(id, MACHINE, "工业高炉", 0, 12, 64, -34,
                        event.kind, event.change, event.observedAt, false, event.gtReason), START);
                });
            monitor.record(new FaultObservation(MACHINE, 2, 2, START + 1000, STARTED,
                FaultObservation.Kind.MAINTENANCE_FAILURE, "缺 2 项：焊锡、撬棍", true));
            QqStore.Work first = monitor.execute(tx -> claim(tx, config, Collections.emptySet(), START + 10000));
            assertNotNull(first);
            assertTrue(first.content.contains("工业高炉**\n详情：缺 2 项：焊锡、撬棍"), first.content);
            monitor.execute(tx -> {
                QqStore.finish(tx, config.appId, first, state(SendResult.State.RETRY), START + 10001);
                return null;
            });

            monitor.record(new FaultObservation(MACHINE, 3, 3, START + 11000, STARTED,
                FaultObservation.Kind.MAINTENANCE_FAILURE, "缺 1 项：撬棍", true));
            QqStore.Work retry = monitor.execute(tx -> claim(tx, config, Collections.emptySet(), START + 12001));
            assertNotNull(retry);
            assertEquals(first.id, retry.id);
            assertTrue(retry.content.contains("工业高炉**\n详情：缺 1 项：撬棍"), retry.content);
        }
    }

    @Test
    void disabledPeriodClosesOldFaultWithoutSendingAfterReenable() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            record(c, config, 1, MACHINE, START, STARTED);
            QqStore.Work original = claim(c, config, Collections.emptySet(), START + 10000);
            assertNotNull(original);
            QqStore.finish(c, config.appId, original, state(SendResult.State.SENT), START + 10001);
            record(c, QqConfig.disabled(), 1, MACHINE, START + 11000, RECOVERED);
            assertNull(claim(c, config, Collections.emptySet(), START + 12000));
            QqStore.maintain(c, config.appId, config.appId, START + 31L * 86_400_000);
            assertTrue(QqStore.deliveries(c, 1).isEmpty());
        }
    }

    private static MachineSnapshot occupant(UUID id, int meta, int sequence) {
        return new MachineSnapshot(id, PLAYER, 0, -1, 62, 13, meta, "研磨机", "Machine",
            MachineSnapshot.Availability.LOADED, MachineSnapshot.Activity.IDLE, true, true,
            MachineSnapshot.EnergyKind.EU, START + sequence, sequence, sequence, 0, 0, null, null);
    }

    @Test
    void mergeKeepsMostRecentCooldownPerRecipientAndRuleOnLegacySchemas() throws Exception {
        try (Connection c = database(); Statement sql = c.createStatement()) {
            sql.execute("ALTER TABLE qq_cooldowns DROP COLUMN reservation");
            sql.execute("INSERT INTO qq_cooldowns VALUES('app','old','fault','GROUP','a',20),"
                + "('app','current','fault','GROUP','a',10),('app','old','fault','GROUP','b',30),"
                + "('app','current','fault','GROUP','b',40),('app','old','fault/1','GROUP','a',50)");
            QqStore.transferCooldowns(c, "old", "current");
            try (ResultSet rows = sql.executeQuery("SELECT machine,committed_at FROM qq_cooldowns ORDER BY committed_at")) {
                for (int expected : new int[] { 20, 40, 50 }) {
                    assertTrue(rows.next());
                    assertEquals("current", rows.getString(1));
                    assertEquals(expected, rows.getInt(2));
                }
                assertFalse(rows.next());
            }
        }
    }

    @Test
    void identityChangeKeepsCooldownAfterRetryAndCancelsArchivedRequests() throws Exception {
        UUID current = UUID.randomUUID();
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        Set<UUID> offline = Collections.emptySet();
        try (MonitorDatabase db = MonitorDatabase.open(directory.resolve("rekey.db"), START)) {
            db.recordSnapshot(occupant(MACHINE, 1, 1));
            db.execute(c -> {
                QqStore.initialize(c);
                registerGroup(c, config.appId);
                record(c, config, 1, MACHINE, START, STARTED);
                QqStore.Work original = claim(c, config, offline, START + 10000);
                db.recordSnapshot(occupant(current, 1, 2));
                assertEquals(1, MachineIdentities.reconcile(c, START + 10001));
                QqStore.finish(c, config.appId, original, state(SendResult.State.RETRY), START + 10002);
                QqStore.Work retry = claim(c, config, offline, START + 12002);
                assertEquals(original.id, retry.id);
                assertTrue(retry.content.contains("/gtmon tp " + current));
                QqStore.finish(c, config.appId, retry, state(SendResult.State.SENT), START + 12003);
                record(c, config, 2, current, START + 13000, STARTED);
                assertNull(claim(c, config, offline, START + 23000));
                assertEquals("SUPPRESSED", QqStore.deliveries(c, 2).get(0).status);

                record(c, config, 3, current, START + 620000, STARTED);
                QqStore.Work queued = claim(c, config, offline, START + 630000);
                QqStore.finish(c, config.appId, queued, state(SendResult.State.RETRY), START + 630001);
                db.recordSnapshot(occupant(UUID.randomUUID(), 2, 3));
                assertEquals(1, MachineIdentities.reconcile(c, START + 630002));
                assertNull(claim(c, config, offline, START + 632001));
                assertEquals("CANCELLED", QqStore.deliveries(c, 3).get(0).status);
                return null;
            });
        }
    }

    @Test
    void independentlySettlesTwoInFlightClaimsAfterIdentityMerge() throws Exception {
        UUID current = UUID.randomUUID();
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        Set<UUID> offline = Collections.emptySet();
        try (MonitorDatabase db = MonitorDatabase.open(directory.resolve("merge.db"), START)) {
            db.recordSnapshot(occupant(MACHINE, 1, 1));
            db.recordSnapshot(occupant(current, 1, 2));
            db.execute(c -> {
                QqStore.initialize(c);
                registerGroup(c, config.appId);
                record(c, config, 1, MACHINE, START, STARTED);
                assertNotNull(claim(c, config, offline, START + 10000));
                record(c, config, 2, current, START + 11000, STARTED);
                QqStore.Work second = claim(c, config, offline, START + 21000);
                assertEquals(1, MachineIdentities.reconcile(c, START + 21001));
                QqStore.finish(c, config.appId, second, state(SendResult.State.REJECTED), START + 21002);
                record(c, config, 3, current, START + 22000, STARTED);
                assertNull(claim(c, config, offline, START + 32000));
                QqStore.recoverInterrupted(c, config.appId);
                record(c, config, 4, current, START + 33000, STARTED);
                assertNull(claim(c, config, offline, START + 43000));
                record(c, config, 5, current, START + 610000, STARTED);
                assertNotNull(claim(c, config, offline, START + 620000));
                return null;
            });
        }
    }

    @Test
    void machinePurgeAndItsNotificationRemovalCommitTogetherAfterRetry() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        UUID world = UUID.randomUUID();
        MachineSnapshot loaded = new MachineSnapshot(MACHINE, world, 0, 0, 64, 0, 1, "泵", "Machine",
            MachineSnapshot.Availability.LOADED, MachineSnapshot.Activity.IDLE, true, true,
            MachineSnapshot.EnergyKind.EU, START, 1, 1, 0, 0, null, null);
        long maintenanceAt = START + 86_400_002;
        long budget = 512L * 1024 * 1024;
        try (MonitorDatabase db = MonitorDatabase.open(directory.resolve("purge.db"), START)) {
            db.execute(tx -> {
                QqStore.initialize(tx);
                return null;
            });
            db.recordSnapshot(loaded);
            db.record(new FaultObservation(MACHINE, 1, 1, START, STARTED, ELECTRIC_POWER_LOSS, "power_loss"),
                (tx, id, event) -> QqStore.recordFault(tx, config,
                    new QqFault(id, MACHINE, "泵", 0, 0, 64, 0, event.kind, event.change, event.observedAt), START));
            db.recordSnapshot(loaded.withAvailability(MachineSnapshot.Availability.REMOVED, START + 1, 2, 2));

            List<UUID> evicted = new ArrayList<>();
            assertThrows(SQLException.class, () -> db.maintenance(maintenanceAt, 30, 180, budget, (tx, id) -> {
                QqStore.removeFault(tx, id);
                throw new SQLException("模拟通知关联写入失败");
            }, evicted::addAll));
            assertTrue(evicted.isEmpty());
            assertNull(db.recentFaults(MACHINE, 10).get(0).endedAt);
            assertEquals(1, db.read(tx -> MonitorHistory.lastMachines(tx, world, START)).size());
            assertFalse(db.<Boolean>read(QqStoreTest::notificationRemoved));

            db.maintenance(maintenanceAt, 30, 180, budget, QqStore::removeFault, purged -> {
                evicted.addAll(purged);
                assertDoesNotThrow(() -> {
                    assertTrue(db.read(tx -> MonitorHistory.lastMachines(tx, world, START)).isEmpty());
                    assertTrue(db.<Boolean>read(QqStoreTest::notificationRemoved));
                });
            });
            assertEquals(Collections.singletonList(MACHINE), evicted);
            assertEquals(FaultObservation.Change.REMOVED, db.recentFaults(MACHINE, 10).get(0).endChange);
        }
    }

    @Test
    void aCommittedClaimWithoutAnySendCanBeSafelyReclaimed() throws Exception {
        QqConfig config = new QqConfig(true, "1234", "fake_secret", "测试服", QqConfig.Route.GROUP_ONLY,
            600, 10, true, 1, 1, EnumSet.of(ELECTRIC_POWER_LOSS), 1);
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            record(c, config, 1, MACHINE, START, STARTED);
            QqStore.Work unreturned = claim(c, config, Collections.emptySet(), START + 10000);
            assertNotNull(unreturned);
            QqStore.releaseUnsentClaim(c, config.appId, START + 10001);
            QqStore.Work next = claim(c, config, Collections.emptySet(), START + 10001);
            assertNotNull(next);
            assertEquals(unreturned.id, next.id);
            assertEquals(unreturned.attempts, next.attempts);
            QqStore.releaseUnsentClaim(c, config.appId, next.expires);
            assertEquals("EXPIRED", QqStore.deliveries(c, 1).get(0).status);
            assertEquals(next.expires, QqStore.limitUntil(c, config, next.target, next.expires));
        }
    }

    @Test
    void releasingAnUnsentRetryKeepsEarlierDispatchesAndMigratedHistory() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        try (Connection c = database(); Statement sql = c.createStatement()) {
            sql.execute("ALTER TABLE qq_dispatch DROP COLUMN reservation");
            sql.executeUpdate("INSERT INTO qq_dispatch VALUES('1234','GROUP','group_abcdef'," + START + ")");
            QqStore.initialize(c);
            registerGroup(c, config.appId);
            record(c, config, 1, MACHINE, START, STARTED);
            QqStore.Work first = claim(c, config, Collections.emptySet(), START + 10000);
            assertNotNull(first);
            QqStore.finish(c, config.appId, first, state(SendResult.State.RETRY), START + 10001);
            QqStore.Work retry = claim(c, config, Collections.emptySet(), START + 12001);
            assertNotNull(retry);
            QqStore.releaseUnsentClaim(c, config.appId, START + 12002);
            QqStore.Work interrupted = claim(c, config, Collections.emptySet(), START + 12002);
            assertNotNull(interrupted);
            QqStore.recoverInterrupted(c, config.appId);
            assertEquals("DELIVERY_UNKNOWN", QqStore.deliveries(c, 1).get(0).status);
            try (ResultSet rows = sql.executeQuery("SELECT attempted_at FROM qq_dispatch ORDER BY attempted_at")) {
                assertTrue(rows.next());
                assertEquals(START, rows.getLong(1));
                assertTrue(rows.next());
                assertEquals(START + 10000, rows.getLong(1));
                assertTrue(rows.next());
                assertEquals(START + 12002, rows.getLong(1));
                assertFalse(rows.next());
            }
        }
    }

    @Test
    void disablingWithoutCredentialsPreventsOldNotificationsWhenEnabledAgain() throws Exception {
        QqConfig config = config(QqConfig.Route.GROUP_ONLY);
        try (Connection c = database()) {
            registerGroup(c, config.appId);
            record(c, config, 1, MACHINE, START, STARTED);
            assertEquals("COLLECTING", QqStore.deliveries(c, 1).get(0).status);
        }
        try (Connection c = database()) {
            QqStore.inTransaction(c, tx -> {
                QqStore.cancelPendingOtherAccounts(tx, null);
                return null;
            });
            assertNull(claim(c, config, Collections.emptySet(), START + 10000));
            record(c, config, 2, MACHINE, START + 30000, STARTED);
            assertNotNull(claim(c, config, Collections.emptySet(), START + 40000));
        }
    }

    private static boolean notificationRemoved(Connection connection) throws SQLException {
        try (Statement query = connection.createStatement();
            ResultSet rows = query.executeQuery("SELECT removed FROM qq_faults")) {
            assertTrue(rows.next());
            return rows.getBoolean(1);
        }
    }

    private Connection database() throws Exception {
        return openDatabase(directory.resolve("test.db"));
    }

    static Connection openDatabase(Path file) throws Exception {
        try (MonitorDatabase monitor = MonitorDatabase.open(file, START)) {
            monitor.execute(connection -> {
                QqStore.initialize(connection);
                return null;
            });
        }
        return new JDBC().connect("jdbc:sqlite:" + file, new Properties());
    }

    static QqConfig config(QqConfig.Route route) {
        return new QqConfig(true, "1234", "fake_secret", "测试服", route, 600, 10, true, 20, 10,
            EnumSet.of(ELECTRIC_POWER_LOSS), 30);
    }

    private static QqStore.Binding bind(Connection connection, String app, UUID player, String openId) throws Exception {
        String code = QqStore.newCode(connection, app, player, false, START);
        assertTrue(QqStore.consume(connection, app, false, code, openId, START + 1, admin -> false).contains("已绑定"));
        return QqStore.binding(connection, app, player);
    }

    private static QqStore.Group registerGroup(Connection connection, String app) throws Exception {
        String code = QqStore.newCode(connection, app, PLAYER, true, START);
        assertTrue(QqStore.consume(connection, app, true, code, "group_abcdef", START + 2, PLAYER::equals)
            .contains("已登记"));
        return QqStore.groups(connection, app).get(0);
    }

    private static void record(Connection c, QqConfig config, long id, UUID machine, long at,
        FaultObservation.Change change) throws Exception {
        QqStore.inTransaction(c, tx -> {
            QqStore.recordFault(tx, config, new QqFault(id, machine, "研磨机", 0, -1, 62, 13, ELECTRIC_POWER_LOSS,
                change, at), at);
            return null;
        });
    }

    private static boolean recordCustom(Connection c, QqConfig config, long id, long ruleId, UUID owner, String mode,
        boolean notice, boolean oneShot, Set<UUID> online, String ruleName, long at) throws Exception {
        return QqStore.inTransaction(c, tx -> QqStore.recordCustomAlert(tx, config,
            new QqFault(id, MACHINE, "研磨机", 0, -1, 62, 13, FaultObservation.Kind.STOPPED_RUNNING, STARTED, at,
                true, ruleName),
            at, true, ruleId, owner, mode, notice, oneShot, online));
    }

    private static QqStore.Work claim(Connection c, QqConfig config, Set<UUID> online, long now) throws Exception {
        return QqStore.inTransaction(c, tx -> {
            QqStore.prepare(tx, config, online, now);
            return QqStore.claim(tx, config, online, UNMUTED, now);
        });
    }

    private static SendResult state(SendResult.State state) {
        return new SendResult(state, state == SendResult.State.SENT ? "test_message" : null, null, null, 0);
    }
}
