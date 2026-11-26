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
