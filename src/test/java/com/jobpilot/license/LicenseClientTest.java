package com.jobpilot.license;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * LicenseClient 的地址健壮性与响应验签。
 *
 * <p>安全边界：任何 2xx 响应都必须带 Ed25519 签名；未签名/签名错误属于硬失败，
 * 不能降级成"服务端不可达"（否则假服务端回个空就能拿宽限）。
 */
class LicenseClientTest {

    /** 测试专用密钥对；跨语言格式由 LicenseSignerTest 的固定向量覆盖 */
    private static final KeyPair TEST_KEY = generateKey();
    private static final String TEST_PUB =
            Base64.getEncoder().encodeToString(TEST_KEY.getPublic().getEncoded());

    private final Map<Integer, HttpServer> servers = new ConcurrentHashMap<>();
    private LicenseClient client;

    @BeforeEach
    void setUp() {
        client = new LicenseClient(new ObjectMapper(), new LicenseSigner(TEST_PUB));
    }

    private static KeyPair generateKey() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 按服务端格式签名：payload = base64url(json)，sig = sign(payload 的 ASCII) */
    private static String signedBody(String dataJson) throws Exception {
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(dataJson.getBytes(StandardCharsets.UTF_8));
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(TEST_KEY.getPrivate());
        signer.update(payload.getBytes(StandardCharsets.US_ASCII));
        String sig = Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign());
        return "{\"success\":true,\"payload\":\"" + payload + "\",\"sig\":\"" + sig + "\"}";
    }

    // ---------------------------------------------------------------- 地址健壮性

    @Test
    void apiBase为空时返回null不抛异常() {
        assertNull(client.post("", "/verify", Map.of("token", "t")));
        assertNull(client.post("   ", "/verify", Map.of("token", "t")));
        assertNull(client.post(null, "/verify", Map.of("token", "t")));
    }

    @Test
    void apiBase缺少协议头时返回null不抛异常() {
        assertNull(client.post("localhost:8787", "/verify", Map.of("token", "t")));
        assertNull(client.post("jobpilot.example.com", "/verify", Map.of("token", "t")));
    }

    @Test
    void apiBase不是合法URI时返回null不抛异常() {
        assertNull(client.post("http://[坏地址", "/verify", Map.of("token", "t")));
    }

    @Test
    void 连不上的合法地址返回null不抛异常() {
        // 127.0.0.1:1 是保留未监听端口，必然连接失败
        assertNull(client.post("http://127.0.0.1:1", "/verify", Map.of("token", "t")));
    }

    @Test
    void 远程明文http直接拒绝() {
        LicenseClient.LicenseServerException e = assertThrows(
                LicenseClient.LicenseServerException.class,
                () -> client.post("http://license.example.com", "/verify", Map.of("token", "t")));
        assertEquals("INSECURE_TRANSPORT", e.getCode());
    }

    // ---------------------------------------------------------------- 验签

    @Test
    void 签名响应验签通过后解出data() throws Exception {
        String base = serve(exchange -> respond(exchange, 200,
                signedBody("{\"type\":\"time\",\"remaining_days\":29}")));
        try {
            JsonNode node = client.post(base, "/verify", Map.of("token", "t"));
            assertNotNull(node);
            assertEquals("time", node.path("data").path("type").asText());
            assertEquals(29, node.path("data").path("remaining_days").asInt());
        } finally {
            stop(base);
        }
    }

    @Test
    void 未签名响应是硬失败而不是网络降级() throws Exception {
        String base = serve(exchange -> respond(exchange, 200,
                "{\"success\":true,\"data\":{\"type\":\"time\"}}"));
        try {
            LicenseClient.LicenseServerException e = assertThrows(
                    LicenseClient.LicenseServerException.class,
                    () -> client.post(base, "/verify", Map.of("token", "t")));
            assertEquals("BAD_SIGNATURE", e.getCode());
        } finally {
            stop(base);
        }
    }

    @Test
    void 签名被篡改时硬失败() throws Exception {
        String signed = signedBody("{\"type\":\"time\"}");
        int sigStart = signed.indexOf("\"sig\":\"") + 7;
        char[] sig = signed.substring(sigStart, signed.lastIndexOf('"')).toCharArray();
        sig[0] = sig[0] == 'A' ? 'B' : 'A';
        String tampered = signed.substring(0, sigStart) + new String(sig)
                + signed.substring(sigStart + sig.length);

        String base = serve(exchange -> respond(exchange, 200, tampered));
        try {
            LicenseClient.LicenseServerException e = assertThrows(
                    LicenseClient.LicenseServerException.class,
                    () -> client.post(base, "/verify", Map.of("token", "t")));
            assertEquals("BAD_SIGNATURE", e.getCode());
        } finally {
            stop(base);
        }
    }

    @Test
    void 套餐读取遇到暂时的404会重试且验签() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        String base = serve(exchange -> {
            boolean ready = calls.incrementAndGet() > 1;
            respond(exchange, ready ? 200 : 404, ready ? signedBody("{\"plans\":[]}") : "Not Found");
        });
        try {
            JsonNode node = client.get(base, "/api/plans");
            assertNotNull(node);
            assertTrue(node.path("success").asBoolean());
            assertEquals(2, calls.get());
        } finally {
            stop(base);
        }
    }

    @Test
    void GET未签名响应返回null不影响页面() throws Exception {
        String base = serve(exchange -> respond(exchange, 200,
                "{\"success\":true,\"data\":{\"plans\":[]}}"));
        try {
            assertNull(client.get(base, "/api/plans"));
        } finally {
            stop(base);
        }
    }

    // ---------------------------------------------------------------- 本地服务端

    private interface Handler {
        void handle(com.sun.net.httpserver.HttpExchange exchange) throws Exception;
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private String serve(Handler handler) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                handler.handle(exchange);
            } catch (Exception e) {
                exchange.sendResponseHeaders(500, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        int port = server.getAddress().getPort();
        servers.put(port, server);
        return "http://127.0.0.1:" + port;
    }

    private void stop(String base) {
        int port = Integer.parseInt(base.substring(base.lastIndexOf(':') + 1));
        HttpServer server = servers.remove(port);
        if (server != null) {
            server.stop(0);
        }
    }
}
