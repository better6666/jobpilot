package com.jobpilot.license;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * 卡密服务端响应验签（Ed25519）。
 *
 * <p>公钥编译进客户端，<b>不允许从配置覆盖</b>：否则攻击者把自己的公钥写进
 * 配置、自签假响应，签名就白做了。测试通过构造器注入临时公钥。
 *
 * <p>签名覆盖的是一次响应的 {@code payload} 文本（base64url 编码的 JSON），
 * 客户端验证通过后才解码使用。签名格式跨语言固定，服务端见
 * {@code license-server/src/index.ts} 的 {@code signedOk()}。
 */
@Component
public class LicenseSigner {

    /** 生产公钥（Ed25519 / X.509 SPKI / base64）。私钥在卡密服务端的 SIGNING_KEY secret 里。 */
    static final String DEFAULT_PUBLIC_KEY =
            "MCowBQYDK2VwAyEAO54M0NXrTjtGkvrJeU4qcXlAUpHrQdngnJM/Ha/XUBg=";

    private final PublicKey publicKey;

    public LicenseSigner() {
        this(DEFAULT_PUBLIC_KEY);
    }

    public LicenseSigner(String spkiBase64) {
        try {
            byte[] der = Base64.getDecoder().decode(spkiBase64);
            this.publicKey = KeyFactory.getInstance("Ed25519")
                    .generatePublic(new X509EncodedKeySpec(der));
        } catch (Exception e) {
            throw new IllegalStateException("内置签名公钥无效", e);
        }
    }

    /**
     * @param payload base64url 文本，签名覆盖它的 ASCII 字节
     * @param sig     base64url 签名
     */
    public boolean verify(String payload, String sig) {
        if (payload == null || payload.isEmpty() || sig == null || sig.isEmpty()) {
            return false;
        }
        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(publicKey);
            verifier.update(payload.getBytes(StandardCharsets.US_ASCII));
            return verifier.verify(decodeUrl(sig));
        } catch (Exception e) {
            return false;
        }
    }

    /** 解码 base64url；服务端不补 '='，这里统一补齐。 */
    public static byte[] decodePayload(String payload) {
        return decodeUrl(payload);
    }

    private static byte[] decodeUrl(String text) {
        int rem = text.length() % 4;
        String padded = rem == 0 ? text : text + "=".repeat(4 - rem);
        return Base64.getUrlDecoder().decode(padded);
    }
}
