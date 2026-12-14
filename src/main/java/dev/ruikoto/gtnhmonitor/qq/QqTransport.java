package dev.ruikoto.gtnhmonitor.qq;

import java.io.IOException;
import java.net.URI;

/** QQ 通信边界，便于用可控平台复现重试和送达未知。 */
interface QqTransport {

    GatewayAddress gateway(long now) throws IOException;

    String token(long now) throws IOException;

    default SendResult send(Target target, String content, String replyTo, long now) {
        return send(target, content, replyTo, now, false);
    }

    /** 每次只发送一种格式，降级由投递队列重新领取并计入限流。 */
    SendResult send(Target target, String content, String replyTo, long now, boolean markdown);

    Socket connect(URI address, Listener listener);

    interface Listener {

        void message(String message);

        void closed(int code);
    }

    interface Socket {

        void send(String message);

        void close();
    }

    final class GatewayAddress {

        final URI url;
        final int shards;
        final int identifiesRemaining;
        final long resetAfterMillis;

        GatewayAddress(URI url, int shards, int identifiesRemaining, long resetAfterMillis) {
            this.url = url;
            this.shards = shards;
            this.identifiesRemaining = identifiesRemaining;
            this.resetAfterMillis = resetAfterMillis;
        }
    }

    final class Target {

        enum Kind {
            PRIVATE,
            GROUP
        }

        final Kind kind;
        final String openId;

        Target(Kind kind, String openId) {
            if (!openId.matches("[0-9A-Za-z_-]{1,256}")) {
                throw new IllegalArgumentException("无效的 QQ 目标标识");
            }
            this.kind = kind;
            this.openId = openId;
        }
    }

    final class SendResult {

        enum State {
            SENT,
            RETRY,
            REJECTED,
            TARGET_UNAVAILABLE,
            DELIVERY_UNKNOWN
        }

        final State state;
        final String messageId;
        final String platformCode;
        final String traceId;
        final long retryAfterMillis;

        boolean markdownRejected() {
            return state == State.REJECTED && ("304036".equals(platformCode) || "40034127".equals(platformCode)
                || "40034011".equals(platformCode) || "40034124".equals(platformCode));
        }

        SendResult(State state, String messageId, String platformCode, String traceId, long retryAfterMillis) {
            this.state = state;
            this.messageId = messageId;
            this.platformCode = platformCode;
            this.traceId = traceId;
            this.retryAfterMillis = retryAfterMillis;
        }
    }
}
