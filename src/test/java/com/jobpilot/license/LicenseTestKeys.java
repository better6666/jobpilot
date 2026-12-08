package com.jobpilot.license;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;

/**
 * 测试用签名器：按卡密服务端 {@code signedOk()} 的格式造响应信封。
 *
 * <p>跨语言的字节级格式由 {@link LicenseSignerTest} 的固定向量兜住；这里
 * 只管"给业务测试一套能验过的签名"，免得每个用例都手写 base64 和签名。
 */
final class LicenseTestKeys {

    private final KeyPair keyPair = generateKeyPair();
    private final ObjectMapper mapper = new ObjectMapper();

    static LicenseTestKeys create() {
        return new LicenseTestKeys();
    }

    LicenseSigner signer() {
        return new LicenseSigner(publicKeyBase64());
    }

    String publicKeyBase64() {
        return Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded());
    }

    /** 完整响应：{@code {"success":true,"data":...,"payload":...,"sig":...}} */
    JsonNode response(String dataJson) {
        String payload = payloadOf(dataJson);
        ObjectNode node = mapper.createObjectNode();
        node.put("success", true);
        try {
            node.set("data", mapper.readTree(dataJson));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        node.put("payload", payload);
        node.put("sig", sign(payload));
        return node;
    }

    /** 只给 data 的载荷（落库用的签名凭证就取它的 payload/sig） */
    String payloadOf(String dataJson) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(dataJson.getBytes(StandardCharsets.UTF_8));
    }

    private String sign(String payload) {
        try {
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(keyPair.getPrivate());
            signer.update(payload.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static KeyPair generateKeyPair() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
