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

    /** 兑换凭证路径：用授权页产出的一次性授权码换 appKey/appSecret */
    public static final String TOKEN_EXCHANGE_PATH = "/open-api/pet-store/token-exchange";

    /** 会员建档路径（与绒宠社 /open-api/pet-store/member-assure 对应，ticket #30 已实现） */
    public static final String MEMBER_ASSURE_PATH = "/open-api/pet-store/member-assure";

    /** 凭证无效的错误码：绒宠社说「未关联 / 已撤销 / appKey 无效」（1-013-022-011） */
    public static final int CODE_CREDENTIAL_INVALID = 1_013_022_011;

    /** 会员建档失败：手机号格式不正确（1-013-022-030）——人工改资料，重试同一个号不会变好 */
    public static final int CODE_MOBILE_INVALID = 1_013_022_030;

    /** 会员建档失败，请稍后重试（1-013-022-031）——服务端异常，可重试 */
    public static final int CODE_ASSURE_FAILED = 1_013_022_031;

    /** 授权码无效或已过期（1-013-022-020）：60 秒到期、或已被别人兑换过。重试同一个码没有意义 */
    public static final int CODE_AUTHORIZE_CODE_INVALID = 1_013_022_020;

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

    /**
     * 用一次性授权码换一对凭证（{@code POST /open-api/pet-store/token-exchange}）。
     *
     * <p>该接口是 {@code /open-api/pet-store/**} 里**唯一不走 HMAC 签名**的：此时单店系统还没有凭证，
     * 鉴权靠授权码本身（60 秒、只能兑换一次）。所以这里不带签名头，也不需要本地已有凭证。</p>
     *
     * <p>不做重试：授权码是一次性的，网络抖一下就重发可能撞上「已被自己兑换」，反倒把凭证丢了；
     * 失败就按「重新授权」处理，代价只有 60 秒。</p>
     */
    public ExchangeOutcome exchangeToken(String authorizeCode) {
        if (authorizeCode == null || authorizeCode.trim().isEmpty()) {
            return ExchangeOutcome.rejected(CODE_AUTHORIZE_CODE_INVALID, "没有填写授权码");
        }
        if (!properties.isConfigured()) {
            return ExchangeOutcome.unreachable("未配置 app.pet-store-api.base-url");
        }
        String baseUrl = properties.normalizedBaseUrl();
        byte[] body;
        try {
            body = JSON.writeValueAsString(
                    java.util.Collections.singletonMap("code", authorizeCode.trim())).getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            return ExchangeOutcome.rejected(-1, "授权码内容异常");
        }

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(baseUrl + TOKEN_EXCHANGE_PATH).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(properties.getConnectTimeoutMs());
            conn.setReadTimeout(properties.getReadTimeoutMs());
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
            conn.setRequestProperty("Accept", "application/json");
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body);
            }
            int status = conn.getResponseCode();
            String text = readBody(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
            return parseExchange(status, text);
        } catch (SocketTimeoutException e) {
            return ExchangeOutcome.unreachable("请求超时（" + baseUrl + "）");
        } catch (java.io.IOException e) {
            return ExchangeOutcome.unreachable("连接失败（" + baseUrl + "）：" + e.getMessage());
        } catch (RuntimeException e) {
            log.warn("兑换凭证请求异常", e);
            return ExchangeOutcome.unreachable(e.getMessage());
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * 会员建档：按「租户 + 手机号」保证绒宠社存在一个会员（{@code POST /open-api/pet-store/member-assure}）。
     *
     * <p>这个接口是幂等的——同一手机号重复调用只会返回同一个会员、{@code created=false}，所以断网补发
     * 可以放心重放，不需要本地先查一遍「建过没有」（本地也查不到：单店系统不提供绒宠社会员存在性查询）。</p>
     *
     * <p>只尝试一次（{@code maxAttempts=1}）：重试交给队列做。队列按退避重排下次尝试时间、绒宠社不可达时
     * 一直保持待同步，如果这里再套一层同步重试，会让后台线程被一个断网的请求压住好几秒。</p>
     *
     * @param credential 本地保存的 appKey / appSecret
     * @param mobile     手机号（幂等键的一半）
     * @param name       姓名；仅新建会员时作昵称，已有会员不覆盖。可为空
     * @return 建档结果，**永远不抛异常**（网络问题也算结果），调用方据此改队列状态
     */
    public AssureOutcome memberAssure(PetStoreCredential credential, String mobile, String name) {
        if (credential == null || credential.isBlank()) {
            return AssureOutcome.credentialInvalid("本地没有凭证");
        }
        if (!properties.isConfigured()) {
            return AssureOutcome.unreachable("未配置 app.pet-store-api.base-url");
        }
        String baseUrl = properties.normalizedBaseUrl();
        byte[] body;
        try {
            java.util.Map<String, String> payload = new java.util.LinkedHashMap<>();
            payload.put("mobile", mobile == null ? "" : mobile.trim());
            if (name != null && !name.trim().isEmpty()) {
                payload.put("name", name.trim());
            }
            payload.put("source", "pet-store");
            body = JSON.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            return AssureOutcome.rejected(-1, "请求内容异常：" + e.getMessage());
        }

        String timestamp = String.valueOf(System.currentTimeMillis());
        String nonce = UUID.randomUUID().toString();
        String sign = PetStoreSignature.sign(credential.getAppSecret(), "POST", MEMBER_ASSURE_PATH,
                timestamp, nonce, body);

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(baseUrl + MEMBER_ASSURE_PATH).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(properties.getConnectTimeoutMs());
            conn.setReadTimeout(properties.getReadTimeoutMs());
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("X-AppKey", credential.getAppKey());
            conn.setRequestProperty("X-Timestamp", timestamp);
            conn.setRequestProperty("X-Nonce", nonce);
            conn.setRequestProperty("X-Sign", sign);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body);
            }
            int status = conn.getResponseCode();
            String text = readBody(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
            return parseAssure(status, text);
        } catch (SocketTimeoutException e) {
            return AssureOutcome.unreachable("请求超时（" + baseUrl + "）");
        } catch (java.io.IOException e) {
            return AssureOutcome.unreachable("连接失败（" + baseUrl + "）：" + e.getMessage());
        } catch (RuntimeException e) {
            log.warn("会员建档请求异常", e);
            return AssureOutcome.unreachable(e.getMessage());
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * 解析建档响应：
     * <ul>
     *     <li>{@code code=0} → 拿到会员编号与 created；</li>
     *     <li>{@code 1-013-022-011 / 014} → 凭证无效（撤销或签名不符），需要重新授权；</li>
     *     <li>{@code 1-013-022-030} → 手机号不合法：人工处理，重试无意义；</li>
     *     <li>其余非 0、非 JSON、5xx → 服务不可达 / 暂时失败，可重试。</li>
     * </ul>
     */
    private AssureOutcome parseAssure(int status, String body) {
        JsonNode root = readJson(body);
        if (root == null) {
            return AssureOutcome.unreachable("响应不是预期的 JSON（HTTP " + status + "）");
        }
        int code = root.path("code").asInt(Integer.MIN_VALUE);
        String msg = root.path("msg").asText("");
        if (code == 0) {
            JsonNode data = root.path("data");
            Long memberId = data.has("memberId") && !data.get("memberId").isNull()
                    ? data.get("memberId").asLong() : null;
            if (memberId == null) {
                return AssureOutcome.rejected(-1, "绒宠社没有返回会员编号（HTTP " + status + "）");
            }
            return AssureOutcome.success(memberId, data.path("created").asBoolean(false));
        }
        if (code == Integer.MIN_VALUE) {
            return AssureOutcome.unreachable("响应缺少错误码（HTTP " + status + "）");
        }
        String reason = msg.isEmpty() ? ("HTTP " + status) : msg;
        if (code == CODE_CREDENTIAL_INVALID || code == 1_013_022_014
                || (status == HttpURLConnection.HTTP_UNAUTHORIZED && code != CODE_MOBILE_INVALID)) {
            return AssureOutcome.credentialInvalid(reason);
        }
        if (code == CODE_MOBILE_INVALID) {
            return AssureOutcome.rejected(code, reason);
        }
        // 031 与其它未预期的业务错误：都属于「服务端暂时处理不了」，按可重试处理
        return AssureOutcome.unreachable(reason);
    }

    /**
     * 解析兑换响应：
     * <ul>
     *     <li>{@code code=0} → 拿到凭证与门店信息；</li>
     *     <li>{@code 1-013-022-020} → 授权码过期 / 被抢先兑换，提示重新授权；</li>
     *     <li>其余非 0 → 服务端业务拒绝（门店不存在等），原样带出错误码与中文原因；</li>
     *     <li>非 JSON / 5xx → 服务不可达。</li>
     * </ul>
     */
    private ExchangeOutcome parseExchange(int status, String body) {
        JsonNode root = readJson(body);
        if (root == null) {
            return ExchangeOutcome.unreachable("响应不是预期的 JSON（HTTP " + status + "）");
        }
        int code = root.path("code").asInt(Integer.MIN_VALUE);
        String msg = root.path("msg").asText("");
        if (code == 0) {
            JsonNode data = root.path("data");
            String appKey = data.path("appKey").asText("");
            String appSecret = data.path("appSecret").asText("");
            if (appKey.isEmpty() || appSecret.isEmpty()) {
                return ExchangeOutcome.unreachable("绒宠社没有返回凭证");
            }
            return ExchangeOutcome.success(
                    new PetStoreCredential(appKey, appSecret),
                    data.path("storeName").asText(null),
                    data.has("storeOrgId") ? data.get("storeOrgId").asLong() : null,
                    data.path("tenantName").asText(null),
                    data.path("authorizeUserName").asText(null));
        }
        if (code == Integer.MIN_VALUE) {
            return ExchangeOutcome.unreachable("响应缺少错误码（HTTP " + status + "）");
        }
        return ExchangeOutcome.rejected(code, msg.isEmpty() ? ("HTTP " + status) : msg);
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

    /** 兑换结果：成功（带凭证与门店）/ 授权码被拒（过期或已被兑换）/ 服务不可达 */
    public static final class ExchangeOutcome {

        private final boolean success;
        private final PetStoreCredential credential;
        private final String storeName;
        private final Long storeOrgId;
        private final String tenantName;
        private final String authorizeUserName;
        private final int errorCode;
        private final String message;

        private ExchangeOutcome(boolean success, PetStoreCredential credential, String storeName, Long storeOrgId,
                                String tenantName, String authorizeUserName, int errorCode, String message) {
            this.success = success;
            this.credential = credential;
            this.storeName = storeName;
            this.storeOrgId = storeOrgId;
            this.tenantName = tenantName;
            this.authorizeUserName = authorizeUserName;
            this.errorCode = errorCode;
            this.message = message;
        }

        static ExchangeOutcome success(PetStoreCredential credential, String storeName, Long storeOrgId,
                                       String tenantName, String authorizeUserName) {
            return new ExchangeOutcome(true, credential, storeName, storeOrgId, tenantName, authorizeUserName, 0, "");
        }

        static ExchangeOutcome rejected(int errorCode, String message) {
            return new ExchangeOutcome(false, null, null, null, null, null, errorCode, message);
        }

        static ExchangeOutcome unreachable(String message) {
            return new ExchangeOutcome(false, null, null, null, null, null, -1, message);
        }

        public boolean isSuccess() {
            return success;
        }

        /** 授权码过期 / 已被兑换（含「被他人抢先授权」）——唯一需要提示「重新发起授权」的拒绝 */
        public boolean isCodeRejected() {
            return !success && errorCode == CODE_AUTHORIZE_CODE_INVALID;
        }

        /** 连不上绒宠社：与「码过期」区分开，提示的是检查网络/地址而不是重新授权 */
        public boolean isUnreachable() {
            return !success && errorCode == -1;
        }

        public PetStoreCredential getCredential() {
            return credential;
        }

        public String getStoreName() {
            return storeName;
        }

        public Long getStoreOrgId() {
            return storeOrgId;
        }

        public String getTenantName() {
            return tenantName;
        }

        public String getAuthorizeUserName() {
            return authorizeUserName;
        }

        public int getErrorCode() {
            return errorCode;
        }

        public String getMessage() {
            return message;
        }
    }


    /** 会员建档结果：成功（带会员编号）/ 被拒（手机号不合法等，人工处理）/ 凭证无效 / 服务不可达 */
    public static final class AssureOutcome {

        private final boolean success;
        private final Long memberId;
        private final boolean created;
        private final boolean credentialInvalid;
        private final int errorCode;
        private final String message;

        private AssureOutcome(boolean success, Long memberId, boolean created, boolean credentialInvalid,
                              int errorCode, String message) {
            this.success = success;
            this.memberId = memberId;
            this.created = created;
            this.credentialInvalid = credentialInvalid;
            this.errorCode = errorCode;
            this.message = message;
        }

        static AssureOutcome success(Long memberId, boolean created) {
            return new AssureOutcome(true, memberId, created, false, 0, "");
        }

        static AssureOutcome rejected(int errorCode, String message) {
            return new AssureOutcome(false, null, false, false, errorCode, message);
        }

        static AssureOutcome credentialInvalid(String message) {
            return new AssureOutcome(false, null, false, true, CODE_CREDENTIAL_INVALID, message);
        }

        static AssureOutcome unreachable(String message) {
            return new AssureOutcome(false, null, false, false, -1, message);
        }

        public boolean isSuccess() {
            return success;
        }

        public Long getMemberId() {
            return memberId;
        }

        /** true 本次新建；false 命中已有会员（断网补发时常见，**不重复创建**） */
        public boolean isCreated() {
            return created;
        }

        /** 凭证无效（撤销 / 签名不符）：需要重新授权，队列继续留着等重试 */
        public boolean isCredentialInvalid() {
            return credentialInvalid;
        }

        /** 手机号不合法等「重试不会变好」的拒绝：可以直接标同步失败让人处理 */
        public boolean isPermanentRejection() {
            return !success && errorCode == CODE_MOBILE_INVALID;
        }

        public int getErrorCode() {
            return errorCode;
        }

        public String getMessage() {
            return message;
        }
    }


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
