package dev.ruikoto.gtnhmonitor.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.minecraft.event.ClickEvent;
import net.minecraft.event.HoverEvent;
import net.minecraft.util.ChatStyle;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;

import dev.ruikoto.gtnhmonitor.bootstrap.InGameAlerts.Alert;
import dev.ruikoto.gtnhmonitor.config.MonitorConfig;
import dev.ruikoto.gtnhmonitor.model.FaultObservation;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Change;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Activity;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.Availability;
import dev.ruikoto.gtnhmonitor.model.MachineSnapshot.EnergyKind;
import dev.ruikoto.gtnhmonitor.storage.MonitorDatabase;
import dev.ruikoto.gtnhmonitor.storage.MonitorHistory;

class InGameAlertsTest {

    @TempDir
    Path base;

    @Test
    void formatsStartedAndRecoveredMessagesWithIsolatedTeleportLink() {
        UUID machineId = UUID.randomUUID();
        Alert started = new Alert(1L, machineId, "§c石油\n蒸馏§r (进阶蒸馏室)", 0, 120, 64, -85,
            Kind.MAINTENANCE_FAILURE, Change.STARTED, "缺 1 项：扳手", 1_000L);
        IChatComponent startedMsg = InGameAlerts.format(started);
        String plain = startedMsg.getUnformattedText();
        assertTrue(plain.startsWith("[GTNH Monitor] 异常 石油 蒸馏 (进阶蒸馏室) · 维护故障（缺 1 项：扳手） · 主世界 (120, 64, -85) [传送]"));
        assertFalse(plain.contains("§"));
        assertFalse(plain.contains("\n"));

        @SuppressWarnings("unchecked")
        List<IChatComponent> siblings = startedMsg.getSiblings();
        assertFalse(siblings.isEmpty());
        assertNull(startedMsg.getChatStyle().getChatClickEvent());
        assertNull(startedMsg.getChatStyle().getChatHoverEvent());
        assertFalse(startedMsg.getChatStyle().getUnderlined());

        IChatComponent link = siblings.get(siblings.size() - 1);
        assertEquals("[传送]", link.getUnformattedTextForChat());
        ChatStyle linkStyle = link.getChatStyle();
        assertEquals(EnumChatFormatting.AQUA, linkStyle.getColor());
        assertTrue(linkStyle.getUnderlined());
        ClickEvent click = linkStyle.getChatClickEvent();
        assertNotNull(click);
        assertEquals(ClickEvent.Action.RUN_COMMAND, click.getAction());
        assertEquals("/gtmon tp " + machineId, click.getValue());
        assertTrue(click.getValue().length() <= 100);
        HoverEvent hover = linkStyle.getChatHoverEvent();
        assertNotNull(hover);
        assertEquals(HoverEvent.Action.SHOW_TEXT, hover.getAction());
        assertTrue(hover.getValue().getUnformattedText().contains("主世界 (120, 64, -85)"));

        for (int i = 0; i < siblings.size() - 1; i++) {
            ChatStyle partStyle = siblings.get(i).getChatStyle();
            assertNull(partStyle.getChatClickEvent());
            assertNull(partStyle.getChatHoverEvent());
            assertFalse(partStyle.getUnderlined());
        }

        // 验证 MC 1.7.10 网络序列化与反序列化往返后链接和样式保持完整且不超 32767 字节上限
        String packetJson = IChatComponent.Serializer.func_150696_a(startedMsg);
        assertTrue(packetJson.getBytes(StandardCharsets.UTF_8).length < 32_767);
        IChatComponent decoded = IChatComponent.Serializer.func_150699_a(packetJson);
        assertNotNull(decoded);
        assertEquals(plain, decoded.getUnformattedText());
        @SuppressWarnings("unchecked")
        List<IChatComponent> decodedSiblings = decoded.getSiblings();
        IChatComponent decodedLink = decodedSiblings.get(decodedSiblings.size() - 1);
        assertEquals("[传送]", decodedLink.getUnformattedTextForChat());
        assertEquals(EnumChatFormatting.AQUA, decodedLink.getChatStyle().getColor());
        assertTrue(decodedLink.getChatStyle().getUnderlined());
        assertEquals("/gtmon tp " + machineId, decodedLink.getChatStyle().getChatClickEvent().getValue());
        assertTrue(decodedLink.getChatStyle().getChatHoverEvent().getValue().getUnformattedText()
            .contains("主世界 (120, 64, -85)"));
        for (int i = 0; i < decodedSiblings.size() - 1; i++) {
            ChatStyle partStyle = decodedSiblings.get(i).getChatStyle();
            assertNull(partStyle.getChatClickEvent());
            assertNull(partStyle.getChatHoverEvent());
            assertFalse(partStyle.getUnderlined());
        }

        Alert recovered = new Alert(1L, machineId, "石油蒸馏", -1, -10, 72, 200,
            Kind.ELECTRIC_POWER_LOSS, Change.RECOVERED, null, 2_000L);
        IChatComponent recoveredMsg = InGameAlerts.format(recovered);
        assertEquals("[GTNH Monitor] 恢复 石油蒸馏 · 电力不足 · 下界 (-10, 72, 200) [传送]",
            recoveredMsg.getUnformattedText());
        assertEquals(EnumChatFormatting.GREEN,
            ((IChatComponent) recoveredMsg.getSiblings().get(1)).getChatStyle().getColor());
    }

    @Test
    void omitsTeleportLinkForRemovedMachineStartedAlertAndFormatsDimensions() {
        UUID machineId = UUID.randomUUID();
        Alert removed = new Alert(2L, machineId, "采矿机", 1, 8, 220, 8,
            Kind.MACHINE_REMOVED, Change.STARTED, "拆除监测", 1_000L);
        IChatComponent msg = InGameAlerts.format(removed);
        assertEquals("[GTNH Monitor] 异常 采矿机 · 机器已移除（拆除监测） · 末地 (8, 220, 8)",
            msg.getUnformattedText());
        @SuppressWarnings("unchecked")
        List<IChatComponent> siblings = msg.getSiblings();
        for (IChatComponent part : siblings) {
            assertNull(part.getChatStyle().getChatClickEvent());
        }
        assertEquals("维度 7", InGameAlerts.formatDimension(7));
    }

    @Test
    void recordsNativeAlertsIndependentlyOfQqSwitchAndRespectsFilterSilenceAndRestart() throws Exception {
        Path server = Files.createDirectory(base.resolve("srv"));
        Path configFile = server.resolve("gtnhmonitor.json");
        // QQ 完全关闭且路由设为 disabled，仍应按白名单推送游戏内报警
        Files.write(configFile, ("{\"web\":{\"enabled\":false},\"qq\":{\"enabled\":false,\"route\":\"disabled\","
            + "\"allowedFaultKinds\":[\"ELECTRIC_POWER_LOSS\",\"MAINTENANCE_FAILURE\"]}}")
            .getBytes(StandardCharsets.UTF_8));
        MonitorConfig cfg = MonitorConfig.load(configFile, server);
        long now = System.currentTimeMillis();
        MachineSnapshot m1 = snapshot(now, 1);
        MachineSnapshot m2 = snapshot(now, 2);
        MachineSnapshot m3 = snapshot(now, 3);
        List<Alert> out = new ArrayList<>();

        try (MonitorDatabase db = MonitorDatabase.open(cfg.databasePath, now)) {
            db.execute(sql -> {
                InGameAlerts.initialize(sql);
                return null;
            });
            db.recordSnapshot(m1);
            db.recordSnapshot(m2);
            db.recordSnapshot(m3);

            // 1. 允许类别（电力不足） -> 触发 1 条异常
            db.record(new FaultObservation(m1.machineId, 2, 2, now, Change.STARTED, Kind.ELECTRIC_POWER_LOSS, "power"),
                (sql, id, ev) -> InGameAlerts.recordNative(sql, cfg, id, m1, "机器甲", ev, null, now, out));
            // 2. 非白名单类别（输出异常） -> 不触发也不发恢复
            db.record(new FaultObservation(m1.machineId, 3, 3, now, Change.STARTED, Kind.OUTPUT_FAILURE, "output"),
                (sql, id, ev) -> InGameAlerts.recordNative(sql, cfg, id, m1, "机器甲", ev, null, now, out));
            db.record(new FaultObservation(m1.machineId, 4, 4, now + 1, Change.RECOVERED, Kind.OUTPUT_FAILURE, null),
                (sql, id, ev) -> InGameAlerts.recordNative(sql, cfg, id, m1, "机器甲", ev, null, now + 1, out));
            // 3. 存量 baseline 故障 -> 不触发也不发恢复
            db.record(new FaultObservation(m2.machineId, 2, 2, now, Change.STARTED, Kind.ELECTRIC_POWER_LOSS, "power", true),
                (sql, id, ev) -> InGameAlerts.recordNative(sql, cfg, id, m2, "机器乙", ev, null, now, out));
            db.record(new FaultObservation(m2.machineId, 3, 3, now + 1, Change.RECOVERED, Kind.ELECTRIC_POWER_LOSS, null),
                (sql, id, ev) -> InGameAlerts.recordNative(sql, cfg, id, m2, "机器乙", ev, null, now + 1, out));
            // 4. 静音中的机器 -> 不触发
            db.execute(sql -> MonitorHistory.setSilence(sql, m3.machineId, null, now + 60_000, UUID.randomUUID(), now));
            db.record(new FaultObservation(m3.machineId, 2, 2, now, Change.STARTED, Kind.ELECTRIC_POWER_LOSS, "power"),
                (sql, id, ev) -> InGameAlerts.recordNative(sql, cfg, id, m3, "机器丙", ev, null, now, out));

            assertEquals(1, out.size());
            assertEquals(Change.STARTED, out.get(0).change);
            assertEquals(m1.machineId, out.get(0).machineId);
        }

        // 模拟重启后重新打开数据库：m1 的异常恢复应仍能匹配 chat_alert_incidents 并发出恢复通知
        out.clear();
        try (MonitorDatabase reopened = MonitorDatabase.open(cfg.databasePath, now + 10_000)) {
            reopened.execute(sql -> {
                InGameAlerts.initialize(sql);
                return null;
            });
            reopened.record(new FaultObservation(m1.machineId, 1, 10, now + 10_000, Change.RECOVERED,
                Kind.ELECTRIC_POWER_LOSS, null),
                (sql, id, ev) -> InGameAlerts.recordNative(sql, cfg, id, m1, "机器甲", ev, null, now + 10_000, out));
            assertEquals(1, out.size());
            assertEquals(Change.RECOVERED, out.get(0).change);
            assertEquals(m1.machineId, out.get(0).machineId);

            // REMOVED 静默清理，不触发恢复；孤立行被 maintain 清理
            reopened.record(new FaultObservation(m2.machineId, 2, 11, now + 11_000, Change.STARTED,
                Kind.MAINTENANCE_FAILURE, "缺 1 项：扳手"),
                (sql, id, ev) -> InGameAlerts.recordNative(sql, cfg, id, m2, "机器乙", ev, "缺 1 项：扳手",
                    now + 11_000, out));
            assertEquals(2, out.size());
            reopened.record(new FaultObservation(m2.machineId, 3, 12, now + 12_000, Change.REMOVED, null, null),
                (sql, id, ev) -> InGameAlerts.recordNative(sql, cfg, id, m2, "机器乙", ev, null, now + 12_000, out));
            assertEquals(2, out.size());

            reopened.execute(sql -> {
                InGameAlerts.tryClaimStart(sql, 999_999L);
                InGameAlerts.maintain(sql);
                try (Statement st = sql.createStatement();
                    ResultSet rs = st.executeQuery("SELECT count(*) FROM chat_alert_incidents")) {
                    assertTrue(rs.next());
                    assertEquals(0, rs.getInt(1));
                }
                return null;
            });
        }
    }

    @Test
    void keepsPersonalRuleMessageUntilVerifiedRecipientIsOnlineAfterRestart() throws Exception {
        Path database = base.resolve("chat-outbox.db");
        long now = System.currentTimeMillis();
        MachineSnapshot machine = snapshot(now, 1);
        UUID recipient = UUID.randomUUID();
        Alert personal = new Alert(1, machine.machineId, "油泵", 0, 10, 64, 0,
            Kind.STOPPED_RUNNING, Change.STARTED, "配方完成", now, recipient, true);
        Alert publicNotice = new Alert(2, machine.machineId, "油泵", 0, 10, 64, 0,
            Kind.STOPPED_RUNNING, Change.STARTED, "公共消息", now, null, true);
        try (MonitorDatabase db = MonitorDatabase.open(database, now)) {
            db.execute(sql -> {
                InGameAlerts.initialize(sql);
                assertTrue(InGameAlerts.queueRule(sql, personal, true, Collections.singleton(recipient), now));
                assertTrue(InGameAlerts.queueRule(sql, publicNotice, true, Collections.singleton(recipient), now));
                return null;
            });
        }
        try (MonitorDatabase db = MonitorDatabase.open(database, now + 1000)) {
            InGameAlerts out = new InGameAlerts();
            db.execute(sql -> {
                out.transferRuleAlerts(sql, Collections.emptySet(), Collections.singleton(recipient), now + 1000);
                List<Alert> publicAlerts = out.drainPending();
                assertEquals(1, publicAlerts.size());
                assertEquals(publicNotice.incidentId, publicAlerts.get(0).incidentId);
                out.transferRuleAlerts(sql, Collections.singleton(recipient), Collections.singleton(recipient), now + 2000);
                List<Alert> personalAlerts = out.drainPending();
                assertEquals(1, personalAlerts.size());
                assertEquals(recipient, personalAlerts.get(0).recipient);
                assertTrue(InGameAlerts.format(personalAlerts.get(0)).getUnformattedText().startsWith("[GTNH Monitor] 通知"));
                out.transferRuleAlerts(sql, Collections.singleton(recipient), Collections.singleton(recipient), now + 3000);
                assertTrue(out.drainPending().isEmpty());
                return null;
            });
        }
    }

    @Test
    void rollsBackIncidentClaimWhenTransactionFailsAndHandlesClosedBroadcastSafely() throws Exception {
        Path server = Files.createDirectory(base.resolve("rollback"));
        Path configFile = server.resolve("gtnhmonitor.json");
        Files.write(configFile, "{\"web\":{\"enabled\":false}}".getBytes(StandardCharsets.UTF_8));
        MonitorConfig cfg = MonitorConfig.load(configFile, server);
        long now = System.currentTimeMillis();
        MachineSnapshot machine = snapshot(now, 5);
        List<Alert> staged = new ArrayList<>();

        try (MonitorDatabase db = MonitorDatabase.open(cfg.databasePath, now)) {
            db.execute(sql -> {
                InGameAlerts.initialize(sql);
                return null;
            });
            db.recordSnapshot(machine);
            assertThrows(SQLException.class, () -> db.record(
                new FaultObservation(machine.machineId, 2, 2, now, Change.STARTED, Kind.ELECTRIC_POWER_LOSS, "power"),
                (sql, id, ev) -> {
                    InGameAlerts.recordNative(sql, cfg, id, machine, "回滚测试机", ev, null, now, staged);
                    throw new SQLException("simulated_after_claim");
                }));
            // 事务已回滚，chat_alert_incidents 必须无残留，否则后续真正发生同编号故障时会丢失通知
            db.execute(sql -> {
                try (Statement st = sql.createStatement();
                    ResultSet rs = st.executeQuery("SELECT count(*) FROM chat_alert_incidents")) {
                    assertTrue(rs.next());
                    assertEquals(0, rs.getInt(1));
                }
                return null;
            });
        }

        InGameAlerts queue = new InGameAlerts();
        queue.enqueueAll(staged);
        queue.broadcastPending(null);
        assertEquals(1, queue.drainPending().size());
        queue.enqueueAll(staged);
        queue.close();
        assertTrue(queue.drainPending().isEmpty());
        queue.enqueueAll(staged);
        assertTrue(queue.drainPending().isEmpty());
    }

    private static MachineSnapshot snapshot(long now, int x) {
        return new MachineSnapshot(UUID.randomUUID(), UUID.randomUUID(), 0, x, 64, 0, 301, "Macerator",
            "fixture.BasicMachine", Availability.LOADED, Activity.RUNNING, true, null, EnergyKind.EU, now,
            1L, 1L, 0, 0, 0L, null);
    }
}
