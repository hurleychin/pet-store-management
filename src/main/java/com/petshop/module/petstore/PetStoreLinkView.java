package com.petshop.module.petstore;

/** 「绒宠社关联」页面的只读视图（只含掩码，不含明文 secret）。 */
public class PetStoreLinkView {

    private PetStoreLinkState state = PetStoreLinkState.UNLINKED;
    private String storeName = "";
    private String tenantName = "";
    private String storeOrgId = "";
    private String appKey = "";
    private String appKeyMasked = "";
    private String appSecretMasked = "";
    private String lastCheckAt = "";
    private String lastDetail = "";
    private String baseUrl = "";

    /** 页面标题那句话：「已连接 宠宝之家」/「未关联」/「凭证无效」/「服务不可达」 */
    public String getHeadline() {
        if (state == PetStoreLinkState.CONNECTED) {
            String name = storeName == null || storeName.isEmpty() ? "绒宠社门店" : storeName;
            return "已连接 " + name;
        }
        return state.getLabel();
    }

    public boolean isConnected() {
        return state == PetStoreLinkState.CONNECTED;
    }

    public PetStoreLinkState getState() { return state; }
    public void setState(PetStoreLinkState state) { this.state = state; }
    public String getStoreName() { return storeName; }
    public void setStoreName(String storeName) { this.storeName = storeName; }
    public String getTenantName() { return tenantName; }
    public void setTenantName(String tenantName) { this.tenantName = tenantName; }
    public String getStoreOrgId() { return storeOrgId; }
    public void setStoreOrgId(String storeOrgId) { this.storeOrgId = storeOrgId; }
    public String getAppKey() { return appKey; }
    public void setAppKey(String appKey) { this.appKey = appKey; }
    public String getAppKeyMasked() { return appKeyMasked; }
    public void setAppKeyMasked(String appKeyMasked) { this.appKeyMasked = appKeyMasked; }
    public String getAppSecretMasked() { return appSecretMasked; }
    public void setAppSecretMasked(String appSecretMasked) { this.appSecretMasked = appSecretMasked; }
    public String getLastCheckAt() { return lastCheckAt; }
    public void setLastCheckAt(String lastCheckAt) { this.lastCheckAt = lastCheckAt; }
    public String getLastDetail() { return lastDetail; }
    public void setLastDetail(String lastDetail) { this.lastDetail = lastDetail; }
    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
}
