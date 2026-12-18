package dev.ruikoto.gtnhmonitor.web;

import java.io.IOException;
import java.net.URI;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

import com.google.gson.JsonObject;

import dev.ruikoto.gtnhmonitor.assets.DisplayAssets;
import dev.ruikoto.gtnhmonitor.auth.DashboardAuth;

/** 供网页使用的后台快照和查询。实现不得直接访问游戏线程对象。 */
public interface DashboardBackend {

    Collection<?> machines();

    /** 返回单台机器详情。默认使用机器列表中的同一快照。 */
    default JsonObject machineDetail(UUID id) {
        return null;
    }

    /** 可配置的唯一反代入口，例如 https://monitor.example.org。默认只接受本机地址。 */
    default URI publicOrigin() {
        return null;
    }

    /** 当前已校验的可选显示包，网页线程只读取快照。 */
    default DisplayAssets assets() {
        return null;
    }

    /** 指定游戏玩家是否已完成 QQ 绑定。 */
    default boolean isQqBound(UUID playerId) throws IOException {
        return false;
    }

    /** QQ 机器人是否已配置启用。 */
    default boolean isQqEnabled() {
        return false;
    }

    /** 可选后端接口。未实现的路径返回 null。 */
    default Response handle(Request request) throws IOException {
        return null;
    }

    final class Request {
        public final String method;
        public final String path;
        public final Map<String, String> query;
        public final JsonObject body;
        public final DashboardAuth.Principal player;

        Request(String method, String path, Map<String, String> query, JsonObject body, DashboardAuth.Principal player) {
            this.method = method;
            this.path = path;
            this.query = query;
            this.body = body;
            this.player = player;
        }
    }

    final class Response {
        public final int status;
        public final Object body;
        public final String contentType;

        public Response(int status, Object body) {
            this(status, body, "application/json; charset=utf-8");
        }

        private Response(int status, Object body, String contentType) {
            this.status = status;
            this.body = body;
            this.contentType = contentType;
        }

        public static Response ok(Object body) {
            return new Response(200, body);
        }

        /** 预编码只含公共数据的响应，可跨会话复用正文、校验值及压缩结果。 */
        public static Response shared(Object body) throws IOException {
            return ok(new SharedJson(body));
        }

        public static Response png(byte[] bytes) {
            return new Response(200, bytes, "image/png");
        }
    }
}
