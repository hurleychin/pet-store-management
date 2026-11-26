package com.petshop.module.petstore;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 绒宠社开放接口的 HTTP 客户端——单店系统的第一次出网（ADR-0016）。
 *
 * 只依赖 JDK {@link HttpURLConnection}，**不引入任何 HTTP 客户端库**（pom.xml 保持不动）：
 * 出网调用只有「握手」和后续「会员建档」两类，够用即可，少一个依赖就少一份在店内电脑上出问题的机会。
 *
 * 超时与重试：
 * <ul>
 *     <li>连接/读取都短于店内收银能接受的程度——本地优先是底线，任何绒宠社交互都不许把流程卡住；</li>
 *     <li>只对「服务不可达」重试（IO 异常 / 超时），不重试「凭证无效」（重试也不会变好，且会被当成攻击）；</li>
 *     <li>重试次数有限（{@code maxAttempts}），间隔递增；因此绒宠社挂掉时最坏耗时 = 次数 × 超时，有上界。</li>
 * </ul>
 */
@Component
public class PetStoreApiClient {

    private static final Logger log = LoggerFactory.getLogger(PetStoreApiClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 握手接口路径（与绒宠社 /open-api/pet-store/handshake 对应） */
    public static final String HANDSHAKE_PATH = "/open-api/pet-store/handshake";

    /** 凭证无效的错误码：绒宠社说「未关联 / 已撤销 / appKey 无效」（1-013-022-011） */
    public static final int CODE_CREDENTIAL_INVALID = 1_013_022_011;

    private final PetStoreLinkProperties properties;

    public PetStoreApiClient(PetStoreLinkProperties properties) {
        this.properties = properties;
    }

    /**
     * 调握手，判断这对凭证是否仍然有效。
     *
     * @param credential 本地保存的 appKey / appSecret
     * @return 握手结果，永远不抛异常（网络问题也算结果），调用方据此设置页面状态
     */
    public HandshakeOutcome handshake(PetStoreCredential credential) {
        if (credential == null || credential.isBlank()) {
            return HandshakeOutcome.unlinked();
        }
        int attempts = Math.max(1, properties.getMaxAttempts());
        String lastError = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                return doHandshake(credential);
            } catch (PetStoreUnreachableException e) {
                lastError = e.getMessage();
                log.warn("握手第 {}/{} 次失败：{}", attempt, attempts, e.getMessage());
                if (attempt < attempts && !sleepBeforeRetry(attempt)) {
                    break;
                }
            } catch (RuntimeException e) {
                // 解析失败等本地缺陷：不重试，按服务不可达处理（不能让页面炸掉）
                log.warn("握手请求异常", e);
                lastError = e.getMessage();
                break;
            }
        }
        return HandshakeOutcome.unreachable(lastError);
    }

    private HandshakeOutcome doHandshake(PetStoreCredential credential) {
        String baseUrl = properties.normalizedBaseUrl();
        String timestamp = String.valueOf(System.currentTimeMillis());
        String nonce = UUID.randomUUID().toString();
        String sign = PetStoreSignature.sign(credential.getAppSecret(), "GET", HANDSHAKE_PATH,
                timestamp, nonce, new byte[0]);

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(baseUrl + HANDSHAKE_PATH).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(properties.getConnectTimeoutMs());
            conn.setReadTimeout(properties.getReadTimeoutMs());
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("X-AppKey", credential.getAppKey());
            conn.setRequestProperty("X-Timestamp", timestamp);
            conn.setRequestProperty("X-Nonce", nonce);
            conn.setRequestProperty("X-Sign", sign);

            int status = conn.getResponseCode();
            String body = readBody(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
            return parse(credential, status, body);
        } catch (SocketTimeoutException e) {
            throw new PetStoreUnreachableException("请求超时（" + baseUrl + "）", e);
        } catch (java.io.IOException e) {
            throw new PetStoreUnreachableException("连接失败（" + baseUrl + "）：" + e.getMessage(), e);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * 解析握手响应：
     * <ul>
     *     <li>HTTP 200 且 {@code code=0} → 已连接（取 data 里的门店名、店铺机构编号）；</li>
     *     <li>HTTP 401 且错误码是「凭证无效」→ 凭证无效；</li>
     *     <li>其余（签名/时间戳/nonce 不合格、5xx、非 JSON）→ 服务不可达，交给用户重试或查本机时钟。</li>
     * </ul>
     */
    private HandshakeOutcome parse(PetStoreCredential credential, int status, String body) {
        JsonNode root = readJson(body);
        if (root == null) {
            return HandshakeOutcome.unreachable("响应不是预期的 JSON（HTTP " + status + "）");
        }
        int code = root.path("code").asInt(Integer.MIN_VALUE);
        String msg = root.path("msg").asText("");
        if (status == HttpURLConnection.HTTP_OK && code == 0) {
            JsonNode data = root.path("data");
            return HandshakeOutcome.connected(
                    data.path("storeName").asText(null),
                    data.has("storeOrgId") ? data.get("storeOrgId").asLong() : null,
                    data.path("tenantName").asText(null));
        }
        if (code == CODE_CREDENTIAL_INVALID) {
            return HandshakeOutcome.invalid(msg.isEmpty() ? "凭证无效" : msg);
        }
        return HandshakeOutcome.unreachable(msg.isEmpty() ? ("HTTP " + status) : msg);
    }

    private static JsonNode readJson(String body) {
        if (body == null || body.trim().isEmpty()) {
            return null;
        }
        try {
            return JSON.readTree(body);
        } catch (Exception e) {
            return null;
        }
    }

    private static String readBody(InputStream in) {
        if (in == null) {
            return "";
        }
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = stream.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return "";
        }
    }

    /** 重试间隔递增：1 次失败后等 retryBackoffMs，第 2 次后等 2×；返回 false 表示线程被中断，放弃重试 */
    private boolean sleepBeforeRetry(int attempt) {
        try {
            Thread.sleep(properties.getRetryBackoffMs() * attempt);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 出网失败（连不上、超时、读不到）——可重试 */
    static class PetStoreUnreachableException extends RuntimeException {
        PetStoreUnreachableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    // ==================== 结果 ====================

    /** 握手结果：状态 + 对方告诉我们的门店信息 */
    public static final class HandshakeOutcome {

        private final PetStoreLinkState state;
        private final String storeName;
        private final Long storeOrgId;
        private final String tenantName;
        private final String detail;

        private HandshakeOutcome(PetStoreLinkState state, String storeName, Long storeOrgId,
                                 String tenantName, String detail) {
            this.state = state;
            this.storeName = storeName;
            this.storeOrgId = storeOrgId;
            this.tenantName = tenantName;
            this.detail = detail;
        }

        static HandshakeOutcome unlinked() {
            return new HandshakeOutcome(PetStoreLinkState.UNLINKED, null, null, null, "未填写凭证");
        }

        static HandshakeOutcome connected(String storeName, Long storeOrgId, String tenantName) {
            return new HandshakeOutcome(PetStoreLinkState.CONNECTED, storeName, storeOrgId, tenantName,
                    "握手成功");
        }

        static HandshakeOutcome invalid(String detail) {
            return new HandshakeOutcome(PetStoreLinkState.INVALID, null, null, null, detail);
        }

        static HandshakeOutcome unreachable(String detail) {
            return new HandshakeOutcome(PetStoreLinkState.UNREACHABLE, null, null, null, detail);
        }

        public PetStoreLinkState getState() {
            return state;
        }

        /** 已连接时的门店名；其他状态为 null */
        public String getStoreName() {
            return storeName;
        }

        public Long getStoreOrgId() {
            return storeOrgId;
        }

        public String getTenantName() {
            return tenantName;
        }

        /** 给管理员看的一句话原因（进日志与页面小字） */
        public String getDetail() {
            return detail;
        }

        public boolean isConnected() {
            return state == PetStoreLinkState.CONNECTED;
        }
    }

}
