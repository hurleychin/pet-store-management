package com.petshop.module.petstore;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 签名一致性测试（单店系统侧，ticket #27）
 *
 * 基准是 {@code docs/对外接口文档.md}「单店系统开放接口 → 签名示例」里那组数值；
 * 绒宠社侧 {@code PetStoreSignConsistencyTest} 用同一组数值算，两边的期望签名逐字节相同。
 * 只要有人改了签名串的拼接方式（比如 bodyMd5 空串写成空串的 MD5、URI 带上查询串），这里就会红。
 */
class PetStoreHandshakeSignConsistencyTest {

    // ==================== 与 docs/对外接口文档.md 一致（改动须同步文档与两侧测试） ====================

    private static final String APP_SECRET = "pet-store-demo-secret";
    private static final String TIMESTAMP = "1732771200000";

    @Test
    void testSign_matchesDocumentedExample() {
        byte[] body = ("{\"mobile\":\"13800138000\",\"name\":\"小白\",\"storeOrgId\":137,"
                + "\"source\":\"pet-store\"}").getBytes(StandardCharsets.UTF_8);

        String sign = PetStoreSignature.sign(APP_SECRET, "POST", "/open-api/pet-store/member-assure",
                TIMESTAMP, "9f2a6c3e-1d4b-4c11-8c8e-2f4f1b7d2a10", body);

        assertEquals("ee6db5d57c02c218aaf956c3b57980ac", PetStoreSignature.md5Hex(body));
        assertEquals("b17d79aaa012d20cac20d3221b251328332297416bbd58cd55336f82917fd41c", sign);
    }

    @Test
    void testSign_handshakeUsesEmptyBodyMd5() {
        String sign = PetStoreSignature.sign(APP_SECRET, "GET", "/open-api/pet-store/handshake",
                TIMESTAMP, "3c1d8a52-7b6e-4f0a-9a5e-5c8b2d4f6e71", new byte[0]);

        assertEquals("ee57d865deac7fc9db1c5bcda2011b553e657e73e01af9c8d905bbff63a42f4e", sign);
    }

}
