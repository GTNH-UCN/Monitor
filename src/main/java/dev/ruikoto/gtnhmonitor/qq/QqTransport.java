package dev.ruikoto.gtnhmonitor.qq;

import java.io.IOException;
import java.net.URI;

/** QQ 通信边界，便于用可控平台复现重试和送达未知。 */
interface QqTransport {

    GatewayAddress gateway(long now) throws IOException;

    String token(long now) throws IOException;

    SendResult send(Target target, String content, String replyTo, long now);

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

        SendResult(State state, String messageId, String platformCode, String traceId, long retryAfterMillis) {
            this.state = state;
            this.messageId = messageId;
            this.platformCode = platformCode;
            this.traceId = traceId;
            this.retryAfterMillis = retryAfterMillis;
        }
    }
}
