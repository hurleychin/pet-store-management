package com.petshop.module.petstore;

/**
 * 绒宠社关联的一对凭证（appKey / appSecret）。
 *
 * 存在本地 SQLite 的 {@code store_config} 里（随 data/ 一起备份与换机，ADR-0016「配置落位」）；
 * 页面只回显 appKey 与 appSecret 掩码，绝不回显明文 secret。
 */
public final class PetStoreCredential {

    private final String appKey;
    private final String appSecret;

    public PetStoreCredential(String appKey, String appSecret) {
        this.appKey = appKey == null ? "" : appKey.trim();
        this.appSecret = appSecret == null ? "" : appSecret.trim();
    }

    public String getAppKey() {
        return appKey;
    }

    public String getAppSecret() {
        return appSecret;
    }

    public boolean isBlank() {
        return appKey.isEmpty() || appSecret.isEmpty();
    }

    /** appKey 只露头尾，中间固定打码；短 key 全打码，避免「打码后等于原文」 */
    public String getAppKeyMasked() {
        return mask(appKey);
    }

    public String getAppSecretMasked() {
        return mask(appSecret);
    }

    /** 通用掩码：8 位以下全打码，以上保留前 4 后 4 */
    public static String mask(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        if (value.length() <= 8) {
            return "********";
        }
        return value.substring(0, 4) + "********" + value.substring(value.length() - 4);
    }

}
