package com.petshop.module.petstore;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 绒宠社开放接口的部署参数（{@code app.pet-store-api} 段，来自外置 config/application.yml）。
 *
 * 地址是**部署环境参数**，不进数据库：同一台店内电脑换成测试环境或生产环境只改 yml，不动 data/。
 * 凭证与关联状态则相反，必须跟着 data/ 走（换机恢复后不用重新填）。
 */
@Component
@ConfigurationProperties(prefix = "app.pet-store-api")
public class PetStoreLinkProperties {

    /** 绒宠社服务地址，如 https://api.example.com；留空表示这台机器不连绒宠社 */
    private String baseUrl = "";
    /**
     * 绒宠社管理后台地址（授权页所在的前端），如 https://admin.example.com。
     *
     * <p>与 {@link #baseUrl}（API 服务）分开：授权页是前端路由，和开放接口不一定同域。留空时「去授权」
     * 提示去改配置，二维码与粘贴入口照常可用。</p>
     */
    private String authorizePageUrl = "";
    /** 本机回跳监听的起始端口（端口被占时顺延最多 10 个） */
    private int authorizeCallbackPort = 8123;
    /**
     * 外网回调地址（不带路径），如 <b>仅用于演示环境</b>：单店不是跑在店里的电脑上、而是跑在服务器上时，
     * 浏览器回跳 {@code 127.0.0.1} 会落到浏览器所在的那台机器，本机回跳必然失败。
     *
     * <p>填了它就改走 {@code {本地址}/pet-store/callback}（由反向代理转到单店自己的 Controller），
     * 不再在本机开端口；留空 = 本机回跳（正式门店的形态，见 ADR-0016）。</p>
     */
    private String authorizeCallbackBaseUrl = "";
    /** 建连超时（毫秒）：店内网络到公网，3 秒足够，再久只会让管理员以为页面卡死 */
    private int connectTimeoutMs = 3000;
    /** 读取超时（毫秒） */
    private int readTimeoutMs = 5000;
    /** 握手总尝试次数（含第一次）；只对「服务不可达」重试 */
    private int maxAttempts = 2;
    /** 重试间隔基数（毫秒），第 n 次失败后等 n×base */
    private int retryBackoffMs = 300;

    /** 服务地址去掉末尾斜杠；为空返回空串（调用方据此给出「未配置绒宠社地址」） */
    public String normalizedBaseUrl() {
        String url = baseUrl == null ? "" : baseUrl.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    public boolean isConfigured() {
        return !normalizedBaseUrl().isEmpty();
    }

    /** 授权页地址 = 后台地址 + 授权页路由；后台地址没配时返回空串 */
    public String authorizePageUrl() {
        String url = authorizePageUrl == null ? "" : authorizePageUrl.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        if (url.isEmpty()) {
            return "";
        }
        return url + PetStoreAuthorizeService.AUTHORIZE_PAGE_PATH;
    }

    /** 外网回调地址去掉末尾斜杠；为空表示走本机回跳 */
    public String normalizedAuthorizeCallbackBaseUrl() {
        String url = authorizeCallbackBaseUrl == null ? "" : authorizeCallbackBaseUrl.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    public String getAuthorizeCallbackBaseUrl() { return authorizeCallbackBaseUrl; }
    public void setAuthorizeCallbackBaseUrl(String v) { this.authorizeCallbackBaseUrl = v; }

    public boolean isAuthorizeConfigured() {
        return !authorizePageUrl().isEmpty();
    }

    public String getAuthorizePageUrl() { return authorizePageUrl; }
    public void setAuthorizePageUrl(String authorizePageUrl) { this.authorizePageUrl = authorizePageUrl; }
    public int getAuthorizeCallbackPort() { return authorizeCallbackPort; }
    public void setAuthorizeCallbackPort(int authorizeCallbackPort) { this.authorizeCallbackPort = authorizeCallbackPort; }

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
    public int getConnectTimeoutMs() { return connectTimeoutMs; }
    public void setConnectTimeoutMs(int v) { this.connectTimeoutMs = v; }
    public int getReadTimeoutMs() { return readTimeoutMs; }
    public void setReadTimeoutMs(int v) { this.readTimeoutMs = v; }
    public int getMaxAttempts() { return maxAttempts; }
    public void setMaxAttempts(int v) { this.maxAttempts = v; }
    public int getRetryBackoffMs() { return retryBackoffMs; }
    public void setRetryBackoffMs(int v) { this.retryBackoffMs = v; }
}
