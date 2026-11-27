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
    /** 上次连接上的是哪家门店（门店名）；撤销后 headline 用它拼「原门店」，避免店员看不出丢的是哪家店的关联 */
    private String lastStoreName = "";
    /** 是否为「恢复了脱敏备份」导致的需重新授权（凭证已不在，而不是被绒宠社拒绝） */
    private boolean redactedRestore = false;

    /**
     * 页面标题那句话：「已连接 宠宝之家」/「未关联」/「需重新授权」/「服务不可达」。
     *
     * <p>凭证被绒宠社撤销（或换了门店而旧凭证失效）时说的是「需重新授权」而不是干巴巴的「未关联」：
     * ADR-0016 要求单店侧在撤销后显示需要重新授权，否则店长会以为只是没配过。</p>
     */
    public String getHeadline() {
        if (state == PetStoreLinkState.CONNECTED) {
            String name = storeName == null || storeName.isEmpty() ? "绒宠社门店" : storeName;
            return "已连接 " + name;
        }
        if (state == PetStoreLinkState.INVALID) {
            String name = lastStoreName == null ? "" : lastStoreName.trim();
            // 换机恢复（备份里凭证已脱敏）与「绒宠社撤销」不是一回事：这里没有「不认本机凭证」，只是凭证不在了
            if (!name.isEmpty() && isRedactedRestore()) {
                return "需重新授权（原门店 " + name + "）";
            }
            return name.isEmpty() ? "需重新授权" : "需重新授权（原门店 " + name + " 已不认本机凭证）";
        }
        return state.getLabel();
    }

    /**
     * 页面状态行下面那句话：恢复脱敏备份时要说清「凭证已不在、点去授权就能回来」，
     * 不能沿用「绒宠社已撤销了本机关联」——那不是撤销，店长会去找运营对质。
     */
    public String getHint() {
        if (isRedactedRestore()) {
            return "本机凭证已不在（备份里不含凭证，已脱敏），请重新授权。登录、收银、开卡、核销、寄养都照常";
        }
        return state.getHint();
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
    public String getLastStoreName() { return lastStoreName; }
    public void setLastStoreName(String lastStoreName) { this.lastStoreName = lastStoreName; }
    public boolean isRedactedRestore() { return redactedRestore; }
    public void setRedactedRestore(boolean redactedRestore) { this.redactedRestore = redactedRestore; }
}
