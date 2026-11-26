package com.petshop.module.petstore;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 单店系统出网请求的 HMAC-SHA256 签名（ADR-0016，协议与绒宠社合作商开放接口一致）。
 *
 * <pre>
 * message = HTTP_METHOD + "\n" + URI + "\n" + timestamp + "\n" + nonce + "\n" + bodyMd5
 * sign    = HMAC-SHA256(appSecret, message)   十六进制小写
 * </pre>
 *
 * 约定（与 {@code docs/对外接口文档.md}「签名示例」一致，绒宠社侧有同一份基准的测试）：
 * <ul>
 *     <li>{@code HTTP_METHOD} 大写；</li>
 *     <li>{@code URI} 只含路径，不含域名与查询串；</li>
 *     <li>{@code timestamp} 毫秒级；</li>
 *     <li>{@code bodyMd5} 是请求体原始字节的 MD5；**无 body 时传空串**，不是空串的 MD5。</li>
 * </ul>
 */
public final class PetStoreSignature {

    private PetStoreSignature() {}

    public static String sign(String appSecret, String method, String uri, String timestamp, String nonce, byte[] body) {
        String bodyMd5 = body == null || body.length == 0 ? "" : md5Hex(body);
        return sign(appSecret, method, uri, timestamp, nonce, bodyMd5);
    }

    static String sign(String appSecret, String method, String uri, String timestamp, String nonce, String bodyMd5) {
        String message = method + "\n" + uri + "\n" + timestamp + "\n" + nonce + "\n" + bodyMd5;
        return hmacSha256(appSecret, message);
    }

    public static String md5Hex(byte[] data) {
        return hex(sha("MD5", data));
    }

    static String hmacSha256(String secret, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return hex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 计算失败", e);
        }
    }

    private static byte[] sha(String algorithm, byte[] data) {
        try {
            return MessageDigest.getInstance(algorithm).digest(data);
        } catch (Exception e) {
            throw new IllegalStateException(algorithm + " 计算失败", e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

}
