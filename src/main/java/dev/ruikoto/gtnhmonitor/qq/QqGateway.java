package dev.ruikoto.gtnhmonitor.qq;

import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** 在 QQ 后台线程上推进单分片网关状态机。WebSocket 回调只写入有界邮箱。 */
final class QqGateway implements AutoCloseable {

    private static final int GROUP_AND_C2C_INTENT = 1 << 25;
    private static final long HANDSHAKE_TIMEOUT_MILLIS = 15000;

    interface Persistence {

        Session load() throws Exception;

        void save(Session session) throws Exception;

        void dispatch(Session session, String type, JsonObject data) throws Exception;
    }

    static final class Session {

        final String id;
        final long sequence;

        Session(String id, long sequence) {
            this.id = id;
            this.sequence = sequence;
        }
    }

    private final QqTransport transport;
    private final Persistence persistence;
    private QqTransport.Socket socket;
    private Inbox inbox;
    private Session session;
    private boolean sessionLoaded;
    private boolean awaitingAck;
    private boolean ready;
    private boolean permanentFailure;
    private long handshakeDeadline;
    private long heartbeatInterval;
    private long nextHeartbeat;
    private long nextConnect;
    private long identifyBlockedUntil;
    private int failures;
    private String status = "等待 QQ 网关连接";

    QqGateway(QqTransport transport, Persistence persistence) {
        this.transport = transport;
        this.persistence = persistence;
    }

    String status() {
        return status;
    }

    boolean ready() {
        return ready;
    }

    boolean failedPermanently() {
        return permanentFailure;
    }

    void step(long now) {
        if (permanentFailure) return;
        try {
            if (socket == null) {
                if (now >= nextConnect) connect(now);
                return;
            }
            if (inbox.overflow.get()) {
                retry(now, "QQ 事件队列已满，正在恢复会话");
                return;
            }
            for (int count = 0; count < 32 && socket != null; count++) {
                Object event = inbox.events.poll();
                if (event == null) break;
                if (event instanceof Integer) handleClose((Integer) event, now);
                else handleMessage((String) event, now);
            }
            if (socket == null) return;
            if (!ready && now >= handshakeDeadline) {
                retry(now, "QQ 网关握手超时");
            } else if (heartbeatInterval > 0 && now >= nextHeartbeat) {
                if (awaitingAck) retry(now, "QQ 网关心跳无应答");
                else heartbeat(now);
            }
        } catch (Exception ex) {
            retry(now, "QQ 网关连接或事件持久化失败");
        }
    }

    private void connect(long now) throws Exception {
        if (!sessionLoaded) {
            session = persistence.load();
            sessionLoaded = true;
        }
        QqTransport.GatewayAddress address = transport.gateway(now);
        if (address.shards != 1) {
            fail("QQ 账号需要 " + address.shards + " 个分片，当前仅支持单分片");
            return;
        }
        if (address.identifiesRemaining == 0) {
            identifyBlockedUntil = now + Math.max(1000, address.resetAfterMillis);
            if (session == null) {
                nextConnect = identifyBlockedUntil;
                status = "等待 QQ 网关鉴权配额重置";
                return;
            }
        } else {
            identifyBlockedUntil = 0;
        }
        inbox = new Inbox();
        socket = transport.connect(address.url, inbox);
        handshakeDeadline = now + HANDSHAKE_TIMEOUT_MILLIS;
        status = "正在连接 QQ 网关";
    }

    private void handleMessage(String message, long now) throws Exception {
        JsonElement parsed = JsonParser.parseString(message);
        if (!parsed.isJsonObject()) throw new IOException("QQ 网关帧格式无效");
        JsonObject frame = parsed.getAsJsonObject();
        long op = QqApiClient.integer(frame, "op", -1);
        JsonObject data = QqApiClient.object(frame, "d");
        if (op == 10) {
            hello(data, now);
        } else if (op == 0) {
            dispatch(frame, data);
        } else if (op == 11) {
            awaitingAck = false;
        } else if (op == 1) {
            heartbeat(now);
        } else if (op == 7) {
            retry(now, "QQ 网关要求重新连接");
        } else if (op == 9) {
            // 网关可明确允许恢复。只有 boolean true 才复用旧会话。
            JsonElement allowed = frame.get("d");
            if (allowed == null || !allowed.isJsonPrimitive() || !allowed.getAsJsonPrimitive().isBoolean()
                || !allowed.getAsBoolean()) clearSession();
            retry(now, "QQ 网关会话已失效");
        }
    }

    private void hello(JsonObject data, long now) throws IOException {
        if (heartbeatInterval > 0) throw new IOException("QQ 网关重复发送 HELLO");
        heartbeatInterval = QqApiClient.integer(data, "heartbeat_interval", -1);
        if (heartbeatInterval < 1000 || heartbeatInterval > 300000) {
            throw new IOException("QQ 网关心跳周期无效");
        }
        if (session == null && now < identifyBlockedUntil) {
            closeSocket();
            nextConnect = identifyBlockedUntil;
            status = "等待 QQ 网关鉴权配额重置";
            return;
        }
        nextHeartbeat = now + ThreadLocalRandom.current().nextLong(heartbeatInterval);
        JsonObject payload = new JsonObject();
        payload.addProperty("token", "QQBot " + transport.token(now));
        if (session != null) {
            payload.addProperty("session_id", session.id);
            payload.addProperty("seq", session.sequence);
            send(6, payload);
        } else {
            payload.addProperty("intents", GROUP_AND_C2C_INTENT);
            send(2, addShard(payload));
        }
    }

    private static JsonObject addShard(JsonObject payload) {
        com.google.gson.JsonArray shard = new com.google.gson.JsonArray();
        shard.add(0);
        shard.add(1);
        payload.add("shard", shard);
        return payload;
    }

    private void dispatch(JsonObject frame, JsonObject data) throws Exception {
        String type = QqApiClient.string(frame, "t");
        long sequence = QqApiClient.integer(frame, "s", -1);
        if (type == null || sequence < 0) throw new IOException("QQ 网关事件缺少序号或类型");
        if ("READY".equals(type)) {
            String sessionId = QqApiClient.string(data, "session_id");
            if (sessionId == null || sessionId.length() > 256) throw new IOException("QQ 网关缺少会话标识");
            Session fresh = new Session(sessionId, sequence);
            persistence.save(fresh);
            session = fresh;
            connected();
            return;
        }
        if (session == null) throw new IOException("QQ 网关尚未通过鉴权");
        if ("RESUMED".equals(type)) {
            if (sequence > session.sequence) {
                Session resumed = new Session(session.id, sequence);
                persistence.save(resumed);
                session = resumed;
            }
            connected();
            return;
        }
        if (sequence <= session.sequence) return;
        Session next = new Session(session.id, sequence);
        persistence.dispatch(next, type, data);
        session = next;
    }

    private void connected() {
        failures = 0;
        ready = true;
        status = "QQ 网关已连接";
    }

    private void heartbeat(long now) {
        JsonObject frame = new JsonObject();
        frame.addProperty("op", 1);
        if (session == null) frame.add("d", JsonNull.INSTANCE);
        else frame.addProperty("d", session.sequence);
        socket.send(frame.toString());
        awaitingAck = true;
        nextHeartbeat = now + heartbeatInterval;
    }

    private void send(int op, JsonObject payload) {
        JsonObject frame = new JsonObject();
        frame.addProperty("op", op);
        frame.add("d", payload);
        socket.send(frame.toString());
    }

    private void handleClose(int code, long now) throws Exception {
        if (code == 4013 || code == 4014) {
            fail("QQ 网关拒绝订阅群聊与私聊事件（" + code + "）");
        } else if (code == 4004 || code == 4010 || code == 4011 || code == 4012) {
            fail("QQ 网关鉴权或分片配置错误（" + code + "）");
        } else {
            if (code == 4007 || code == 4009) clearSession();
            retry(now, "QQ 网关断开（" + code + "）");
        }
    }

    private void clearSession() throws Exception {
        persistence.save(null);
        session = null;
    }

    private void fail(String reason) {
        permanentFailure = true;
        closeSocket();
        status = reason;
    }

    private void retry(long now, String reason) {
        closeSocket();
        failures = Math.min(failures + 1, 8);
        long delay = Math.min(60000, 1000L << (failures - 1));
        nextConnect = now + delay + ThreadLocalRandom.current().nextLong(500);
        status = reason;
    }

    private void closeSocket() {
        if (socket != null) socket.close();
        socket = null;
        inbox = null;
        heartbeatInterval = 0;
        awaitingAck = false;
        ready = false;
    }

    @Override
    public void close() {
        closeSocket();
        permanentFailure = true;
    }

    private static final class Inbox implements QqTransport.Listener {

        private final ArrayBlockingQueue<Object> events = new ArrayBlockingQueue<>(128);
        private final AtomicBoolean overflow = new AtomicBoolean();

        @Override
        public void message(String message) {
            if (message.length() > 65536 || !events.offer(message)) overflow.set(true);
        }

        @Override
        public void closed(int code) {
            if (!events.offer(code)) overflow.set(true);
        }
    }
}
