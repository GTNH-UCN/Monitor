package dev.ruikoto.gtnhplatform.game;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.zip.GZIPOutputStream;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

/** 有界的游戏通信。调用者在线程外完成连接和认证。 */
public final class WireClient implements CaptureSender.Transport {

    public enum Route {
        HELLO("hello"), BATCHES("batches"), IDENTITIES("identities"),
        BINDING_REPORT("bindings/minecraft/report"), CONTROL_POLL("control/poll"), CONTROL_RESULT("control/result"),
        AE_READ_SNAPSHOT("ae/read/snapshot"),
        LOCAL_AE_CLAIM("ae/claim", true), LOCAL_AE_RESULT("ae/result", true);

        final String path;
        final boolean replayOnly;

        Route(String path) {
            this(path, false);
        }

        Route(String path, boolean replayOnly) {
            this.path = path;
            this.replayOnly = replayOnly;
        }
    }

    public static final class Response {
        public final int status;
        public final byte[] body;

        public Response(int status, byte[] body) {
            this.status = status;
            this.body = body.clone();
        }
    }

    private static final int CONNECT_TIMEOUT_MS = 2000;
    private static final int READ_TIMEOUT_MS = 5000;
    private static final int BODY_LIMIT = 128 * 1024;
    private final URI origin;
    private final SSLSocketFactory tls;
    private final String localToken;
    private final boolean replay;

    private WireClient(URI target, SSLSocketFactory tls, String localToken, boolean replay) {
        String scheme = target.getScheme();
        String host = target.getHost();
        if (host == null || target.getUserInfo() != null || target.getPort() < 1 || target.getPort() > 65535
            || target.getQuery() != null || target.getFragment() != null
            || (!target.getPath().isEmpty() && !"/".equals(target.getPath()))) {
            throw new IllegalArgumentException("游戏通信地址必须为带显式端口的源站地址");
        }
        boolean https = "https".equals(scheme);
        if (replay) {
            if (!("127.0.0.1".equals(host) || "[::1]".equals(host)) || (!https && !"http".equals(scheme))) {
                throw new IllegalArgumentException("本地回放仅接受显式回环地址");
            }
        }
        if ((!replay && !https) || (https && tls == null)) {
            throw new IllegalArgumentException("HTTPS 通信需要独立信任配置");
        }
        this.origin = target;
        this.tls = tls;
        this.localToken = localToken;
        this.replay = replay;
    }

    public static WireClient forMod(URI origin, Path trustStore, char[] trustPassword, Path keyStore, char[] keyPassword)
        throws IOException, GeneralSecurityException {
        return new WireClient(origin, socketFactory(trustStore, trustPassword, keyStore, keyPassword), null, false);
    }

    static WireClient forReplay(URI origin, SSLSocketFactory tls, String token) {
        return new WireClient(origin, tls, token, true);
    }

    static SSLSocketFactory socketFactory(Path trustStore, char[] trustPassword, Path keyStore, char[] keyPassword)
        throws IOException, GeneralSecurityException {
        KeyStore trust = loadStore(trustStore, trustPassword);
        TrustManagerFactory trustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManager.init(trust);
        KeyManagerFactory keyManager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManager.init(loadStore(keyStore, keyPassword), keyPassword);
        SSLContext context = SSLContext.getInstance("TLSv1.2");
        context.init(keyManager.getKeyManagers(), trustManager.getTrustManagers(), new SecureRandom());
        return context.getSocketFactory();
    }

    private static KeyStore loadStore(Path path, char[] password) throws IOException, GeneralSecurityException {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream stream = Files.newInputStream(path)) {
            store.load(stream, password);
        }
        return store;
    }

    @Override
    public Response post(Route route, byte[] json, boolean gzip) throws IOException {
        if (route.replayOnly && (!replay || !"https".equals(origin.getScheme()))) {
            throw new IllegalArgumentException("AE 模拟路由仅可通过本机 HTTPS 回放调用");
        }
        byte[] payload = gzip ? gzip(json) : json;
        HttpURLConnection connection = (HttpURLConnection) origin.resolve("/game/v1/" + route.path).toURL()
            .openConnection(Proxy.NO_PROXY);
        try {
            if (connection instanceof HttpsURLConnection) {
                ((HttpsURLConnection) connection).setSSLSocketFactory(tls);
            }
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(route == Route.CONTROL_POLL ? 25000 : READ_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(payload.length);
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            connection.setRequestProperty("Accept", "application/json");
            if (gzip) {
                connection.setRequestProperty("Content-Encoding", "gzip");
            }
            if (localToken != null) {
                connection.setRequestProperty("Authorization", "Bearer " + localToken);
            }
            try (OutputStream stream = connection.getOutputStream()) {
                stream.write(payload);
            }
            int status = connection.getResponseCode();
            try (InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
                return new Response(status, stream == null ? new byte[0] : readBounded(stream));
            }
        } finally {
            connection.disconnect();
        }
    }

    static byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream stream = new GZIPOutputStream(bytes)) {
            stream.write(data);
        }
        return bytes.toByteArray();
    }

    private static byte[] readBounded(InputStream stream) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = stream.read(buffer)) != -1) {
            if (out.size() + count > BODY_LIMIT) {
                throw new IOException("游戏通信响应超过大小限制");
            }
            out.write(buffer, 0, count);
        }
        return out.toByteArray();
    }
}
