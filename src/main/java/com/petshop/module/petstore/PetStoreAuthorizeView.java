package com.petshop.module.petstore;

/**
 * 「门店授权」面板的只读视图（渲染进 {@code /system/petstore} 页面）。
 *
 * <p>三块内容：</p>
 * <ul>
 *     <li>主路径：授权页地址（浏览器有就点「去授权」直接打开），以及二维码（收银一体机没浏览器时用手机扫）；</li>
 *     <li>降级路径：粘贴一次性授权码的输入框；</li>
 *     <li>状态：等授权 / 已连接 XX 门店 / 失败原因（过期、被抢先兑换、取消）。</li>
 * </ul>
 * 所有文本都在服务端拼好，页面不再做逻辑判断——这套页面的验收就是「页面上那句话」。
 */
public class PetStoreAuthorizeView {

    /** 当前是否有一次进行中的授权 */
    private boolean active;
    /** 会话 token（页面轮询与提交粘贴都用它） */
    private String token = "";
    /** 主路径授权页地址（带本机回跳） */
    private String authorizeUrl = "";
    /** 降级路径授权页地址（手机扫码；授权后页面展示一次性授权码） */
    private String scanUrl = "";
    /** 授权页地址的二维码（data URI，SVG）；地址没配或过长时为 null */
    private String qrDataUri;
    /** 是否成功开了本机回调端口；false 时只能走扫码 + 粘贴 */
    private String callbackHint = "";
    /** 会话状态（WAITING / EXCHANGING / SUCCESS / FAILED / CANCELLED） */
    private String status = "";
    /** 给管理员看的一句话（成功是「已连接 XX 门店」，失败是可重试的原因） */
    private String message = "";
    /** 门授权页地址（后台）是否已配置 */
    private boolean pageConfigured;
    /** 是否正在兑换（页面轮询期间显示「正在兑换」） */
    private boolean exchanging;

    public boolean isActive() { return active; }
    public void setActive(boolean active) { this.active = active; }
    public String getToken() { return token; }
    public void setToken(String token) { this.token = token; }
    public String getAuthorizeUrl() { return authorizeUrl; }
    public void setAuthorizeUrl(String authorizeUrl) { this.authorizeUrl = authorizeUrl; }
    public String getScanUrl() { return scanUrl; }
    public void setScanUrl(String scanUrl) { this.scanUrl = scanUrl; }
    public String getQrDataUri() { return qrDataUri; }
    public void setQrDataUri(String qrDataUri) { this.qrDataUri = qrDataUri; }
    public String getCallbackHint() { return callbackHint; }
    public void setCallbackHint(String callbackHint) { this.callbackHint = callbackHint; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getMessage() { return message; }
    public void setMessage(String message) { this.message = message; }
    public boolean isPageConfigured() { return pageConfigured; }
    public void setPageConfigured(boolean pageConfigured) { this.pageConfigured = pageConfigured; }
    public boolean isExchanging() { return exchanging; }
    public void setExchanging(boolean exchanging) { this.exchanging = exchanging; }

    public boolean isSuccess() {
        return PetStoreAuthorizeSession.Status.SUCCESS.name().equals(status);
    }

    public boolean isFailed() {
        return PetStoreAuthorizeSession.Status.FAILED.name().equals(status)
                || PetStoreAuthorizeSession.Status.CANCELLED.name().equals(status);
    }

    /** 降级路径的二维码地址：优先扫码专用地址，其次主路径地址 */
    public String getQrContent() {
        return scanUrl != null && !scanUrl.isEmpty() ? scanUrl : authorizeUrl;
    }
}
