package com.jobpilot.license;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验签器与跨语言签名格式的契约测试。
 *
 * <p>固定向量由 openssl 按服务端同样格式生成（Ed25519 over base64url payload 的
 * ASCII 字节），证明 Node/Workers 签出来的东西 Java 端认得，避免两边实现漂移。
 */
class LicenseSignerTest {

    private static final String PUB =
            "MCowBQYDK2VwAyEAPDmMslxlY+hLe59MlxWBAFZFSZo3gtb46THvM19VIY4=";
    private static final String PAYLOAD = "eyJwbGFucyI6W119";
    private static final String SIG =
            "eUtSyRPiY1oAxNAg5Gs_iNhOfNXeqPeFiZVnRZ3RV-k5u6gfVjuMeUVfylqyRmbRTLdhHyWBWDxBKkfwfeHuDA";

    @Test
    void openssl生成的签名能被验证通过() {
        LicenseSigner signer = new LicenseSigner(PUB);
        assertTrue(signer.verify(PAYLOAD, SIG));
    }

    @Test
    void 篡改载荷后验签失败() {
        LicenseSigner signer = new LicenseSigner(PUB);
        assertFalse(signer.verify(PAYLOAD + "x", SIG));
    }

    @Test
    void 空签名或空载荷一律失败() {
        LicenseSigner signer = new LicenseSigner(PUB);
        assertFalse(signer.verify(null, SIG));
        assertFalse(signer.verify(PAYLOAD, null));
        assertFalse(signer.verify("", SIG));
        assertFalse(signer.verify(PAYLOAD, ""));
    }

    @Test
    void 别的公钥验不过这把签名() {
        // 用生产公钥验测试签名：必须失败
        LicenseSigner production = new LicenseSigner();
        assertFalse(production.verify(PAYLOAD, SIG));
    }

    @Test
    void 载荷解码回原JSON() {
        assertArrayEquals("{\"plans\":[]}".getBytes(StandardCharsets.UTF_8),
                LicenseSigner.decodePayload(PAYLOAD));
    }
}
