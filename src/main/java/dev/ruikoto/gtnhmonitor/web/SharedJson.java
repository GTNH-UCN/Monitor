package dev.ruikoto.gtnhmonitor.web;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;

import com.google.gson.Gson;
import com.google.gson.JsonArray;

/** 仅供不含个人数据的公共快照复用。按未压缩字节校验，协商编码时无需重新构造响应。 */
final class SharedJson {

    private static final Gson GSON = new Gson();
    final byte[] raw;
    final String etag;
    private volatile byte[] compressed;

    SharedJson(Object value) throws IOException {
        raw = encode(value);
        etag = HttpCompression.weakEtag(raw);
    }

    /** 状态页为完整 JSON 对象，在末尾追加目录，避免再解析和序列化所有状态。 */
    SharedJson(SharedJson state, JsonArray catalog) throws IOException {
        byte[] data = encode(catalog);
        byte[] label = ",\"catalog\":".getBytes(StandardCharsets.UTF_8);
        int offset = state.raw.length - 1;
        raw = java.util.Arrays.copyOf(state.raw, state.raw.length + label.length + data.length);
        System.arraycopy(label, 0, raw, offset, label.length);
        System.arraycopy(data, 0, raw, offset + label.length, data.length);
        raw[raw.length - 1] = '}';
        etag = HttpCompression.weakEtag(raw);
    }

    static byte[] encode(Object value) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(2048);
        try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(buffer, StandardCharsets.UTF_8), 2048)) {
            GSON.toJson(value, writer);
        }
        return buffer.toByteArray();
    }

    byte[] gzip() throws IOException {
        byte[] cached = compressed;
        if (cached != null) return cached;
        synchronized (this) {
            if (compressed == null) {
                byte[] gzip = HttpCompression.gzip(raw);
                compressed = gzip.length < raw.length ? gzip : raw;
            }
            return compressed;
        }
    }
}
