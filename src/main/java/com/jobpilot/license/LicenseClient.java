package com.jobpilot.license;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;

/**
 * 卡密服务端 HTTP 客户端（JDK 自带 HttpClient，不引第三方依赖）。
 *
 * <p>所有成功响应都必须是 Ed25519 签名的信封
 * {@code {"payload":"<base64url json>","sig":"<base64url sig>"}}；
 * 验签通过才解码使用。这样即使把 {@code api-base} 指向攻击者自建的服务端，
 * 没有私钥也造不出客户端认可的响应。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LicenseClient {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final ObjectMapper objectMapper;
    private final LicenseSigner licenseSigner;

    /** 服务端明确拒绝（卡不存在 / 已到期 / 已作废等业务错误） */
    public static class LicenseServerException extends RuntimeException {
        private final int status;
        private final String code;

        public LicenseServerException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public int getStatus() {
            return status;
        }

        public String getCode() {
            return code;
        }
    }

    /** 网络不可达：连不上、超时、响应体无法解析 */
    public static class LicenseUnavailableException extends RuntimeException {
        public LicenseUnavailableException(String message) {
            super(message);
        }
    }

    /**
     * GET 一个只读端点。和 {@link #post} 一样，网络不可达返回 null——
     * 调用方要能区分"服务端说没有"和"服务端没答上"，前者照常显示，
     *后者按不可用处理。
     */
    public JsonNode get(String apiBase, String path) {
        String base = apiBase == null ? "" : apiBase.trim();
        if (base.isBlank()) {
            return null;
        }
        URI uri;
        try {
            uri = URI.create(base.replaceAll("/+$", "") + path);
        } catch (IllegalArgumentException e) {
            log.warn("license.api-base 不是合法地址: {}", base);
            return null;
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            log.warn("license.api-base 不是合法的 http(s) 地址: {}", base);
            return null;
        }
        if (insecureRemote(uri)) {
            log.warn("license.api-base 必须使用 https（本机回环除外）: {}", base);
            return null;
        }
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();
        } catch (IllegalArgumentException e) {
            log.warn("license.api-base 不是合法地址: {}", base);
            return null;
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    String bodyText = response.body();
                    JsonNode parsed = (bodyText == null || bodyText.isBlank())
                            ? objectMapper.createObjectNode()
                            : objectMapper.readTree(bodyText);
                    try {
                        return verifyAndUnwrap(parsed);
                    } catch (LicenseServerException e) {
                        log.warn("卡密服务端 GET {} 验签失败: {}", path, e.getMessage());
                        return null;
                    }
                }
                log.warn("卡密服务端 GET {} 返回 {}", path, status);
                if (status != 404 && status < 500) return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (IOException | IllegalArgumentException e) {
                log.warn("卡密服务端 GET 失败 | {} | {}", path, e.toString());
            }
            if (attempt == 0) {
                try {
                    Thread.sleep(250);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * @return 响应体 JSON；网络不可达（未配置地址 / 地址非法 / 连不上）返回 null，
     *         由调用方按宽限逻辑处理
     * @throws LicenseServerException 服务端返回了明确的业务错误
     */
    public JsonNode post(String apiBase, String path, Map<String, Object> body) {
        String base = apiBase == null ? "" : apiBase.trim();
        if (base.isBlank()) {
            log.warn("未配置 license.api-base，{} 请求跳过（按服务端不可达处理）", path);
            return null;
        }
        URI uri;
        try {
            uri = URI.create(base.replaceAll("/+$", "") + path);
        } catch (IllegalArgumentException e) {
            log.warn("license.api-base 不是合法地址: {}（{}）", base, e.getMessage());
            return null;
        }
        // "localhost:8787" 这种写法 URI.create 会把 localhost 解析成 scheme，
        // 所以不能只查 scheme 是否为 null，必须白名单校验
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            log.warn("license.api-base 不是合法的 http(s) 地址: {}", base);
            return null;
        }
        if (insecureRemote(uri)) {
            throw new LicenseServerException(400, "INSECURE_TRANSPORT",
                    "卡密服务端必须使用 https（本机回环除外）");
        }
        try {
            String json = objectMapper.writeValueAsString(body);
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(15))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            String bodyText = response.body();
            JsonNode node = (bodyText == null || bodyText.isBlank())
                    ? objectMapper.createObjectNode()
                    : objectMapper.readTree(bodyText);
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                return verifyAndUnwrap(node);
            }
            JsonNode error = node.path("error");
            throw new LicenseServerException(status,
                    error.path("code").asText("HTTP_" + status),
                    error.path("message").asText("服务端返回 " + status));
        } catch (LicenseServerException e) {
            throw e;
        } catch (IOException | InterruptedException | IllegalArgumentException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("卡密服务端请求失败 | {} | {}", path, e.toString());
            return null;
        }
    }

    /**
     * 验证签名信封并解出 data。
     *
     * <p>返回 {@code {"success":true,"data":<载荷>,"payload":...,"sig":...}}，
     * 调用方原有的 {@code node.path("data")} 写法不用改。签名缺失或错误一律抛
     * {@code BAD_SIGNATURE}——这是硬失败，绝不能降级成"网络不可达"，
     * 否则假服务端随便回个东西就能拿到宽限。
     *
     * <p>信封原文一并带出去：{@code LicenseService} 要把 {@code grace_until}
     * 连同签名一起落库，离线时重新验签，免得本地改库就能续命。
     */
    private JsonNode verifyAndUnwrap(JsonNode node) {
        JsonNode payloadNode = node.get("payload");
        JsonNode sigNode = node.get("sig");
        if (payloadNode == null || !payloadNode.isTextual()
                || sigNode == null || !sigNode.isTextual()) {
            throw new LicenseServerException(401, "BAD_SIGNATURE", "卡密服务端响应未签名");
        }
        String payload = payloadNode.asText();
        String sig = sigNode.asText();
        if (!licenseSigner.verify(payload, sig)) {
            throw new LicenseServerException(401, "BAD_SIGNATURE", "卡密服务端响应签名校验失败");
        }
        try {
            JsonNode data = objectMapper.readTree(LicenseSigner.decodePayload(payload));
            ObjectNode wrapper = objectMapper.createObjectNode();
            wrapper.put("success", true);
            wrapper.set("data", data);
            wrapper.put("payload", payload);
            wrapper.put("sig", sig);
            return wrapper;
        } catch (IOException e) {
            throw new LicenseServerException(500, "BAD_RESPONSE", "签名载荷解析失败");
        }
    }

    /** 明文 http 只允许本机回环（本地联调）；远程必须 https。 */
    private static boolean insecureRemote(URI uri) {
        if (!"http".equalsIgnoreCase(uri.getScheme())) {
            return false;
        }
        String host = uri.getHost();
        if (host == null) {
            return true;
        }
        String h = host.toLowerCase(Locale.ROOT);
        return !(h.equals("127.0.0.1") || h.equals("localhost") || h.equals("::1")
                || h.equals("0:0:0:0:0:0:0:1"));
    }
}
