package dev.ruikoto.gtnhplatform.game;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

final class WireClientTest {

    @Test
    void batchUsesUtf8GzipAndPostOverActualLoopbackHttp() throws Exception {
        AtomicReference<byte[]> request = new AtomicReference<>();
        byte[] receipt = Files.readAllBytes(GameProtocolTest.FIXTURES.resolve("ack-a2.json"));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/game/v1/batches", exchange -> {
            try {
                if (!"POST".equals(exchange.getRequestMethod())
                    || !"gzip".equals(exchange.getRequestHeaders().getFirst("Content-Encoding"))
                    || !"application/json; charset=UTF-8".equals(exchange.getRequestHeaders().getFirst("Content-Type"))) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                try (InputStream gzip = new GZIPInputStream(exchange.getRequestBody())) {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    byte[] buffer = new byte[2048];
                    int count;
                    while ((count = gzip.read(buffer)) != -1) {
                        bytes.write(buffer, 0, count);
                    }
                    request.set(bytes.toByteArray());
                }
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, receipt.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(receipt);
                }
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            URI origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            byte[] body = "{\"名称\":\"工业高炉\"}".getBytes(StandardCharsets.UTF_8);
            WireClient.Response response = WireClient.forReplay(origin, null, null).post(WireClient.Route.BATCHES, body, true);
            assertEquals(200, response.status);
            assertArrayEquals(body, request.get());
            GameProtocol.requireAck(response.body, GameProtocolTest.BOOT, 2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void replayRejectsDnsNamesCredentialUrlsAndPaths() {
        for (String url : new String[] {
            "http://localhost:18140", "https://game.invalid:18140", "http://name:secret@127.0.0.1:18140",
            "http://127.0.0.1:18140/other", "http://127.0.0.1:18140?foo=bar", "http://127.0.0.1"
        }) {
            assertThrows(IllegalArgumentException.class, () -> WireClient.forReplay(URI.create(url), null, null));
        }
    }

    @Test
    void aeReplayRoutesRejectPlainHttpAndTheProductionClient(@TempDir Path directory) throws Exception {
        WireClient plain = WireClient.forReplay(URI.create("http://127.0.0.1:18140"), null, null);
        assertThrows(IllegalArgumentException.class, () -> plain.post(WireClient.Route.LOCAL_AE_CLAIM, new byte[0], false));

        Path storeFile = directory.resolve("empty.p12");
        char[] password = "fixture-only".toCharArray();
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, password);
        try (OutputStream stream = Files.newOutputStream(storeFile)) {
            store.store(stream, password);
        }
        WireClient production = WireClient.forMod(URI.create("https://game.invalid:18140"), storeFile, password, storeFile, password);
        assertThrows(IllegalArgumentException.class,
            () -> production.post(WireClient.Route.LOCAL_AE_RESULT, new byte[0], false));
    }
}
