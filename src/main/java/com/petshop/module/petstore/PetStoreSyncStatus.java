package com.petshop.module.petstore;

/**
 * 会员建档的同步状态——客户列表与客户详情上看到的那枚小标签（ADR-0016「会员建档的规则」）。
 *
 * <p>只描述「本地这条客户在绒宠社建没建档」，不代表本地能否收银：任何一种状态都不影响新增客户、
 * 开卡、核销、寄养（本地优先是底线）。</p>
 */
public enum PetStoreSyncStatus {

    /** 已入队、还没成功建档（断网、绒宠社不可达、上次失败待重试都算这个） */
    PENDING("待同步", "muted"),
    /** 绒宠社确认会员已存在（本次新建或原本就有） */
    DONE("已同步", "ok"),
    /** 绒宠社明确拒绝（手机号不合法等），或重试超过上限：需要本地管理员重试或忽略 */
    FAILED("同步失败", "danger"),
    /** 管理员忽略：不再自动重试，也不再出现在失败统计里 */
    IGNORED("已忽略", "muted");

    private final String label;
    /** 页面上对应的徽标样式（theme.css 的 .badge 修饰类） */
    private final String badge;

    PetStoreSyncStatus(String label, String badge) {
        this.label = label;
        this.badge = badge;
    }

    public String getLabel() {
        return label;
    }

    public String getBadge() {
        return badge;
    }

    /** 存进数据库的值就是枚举名；读到不认识的值按「待同步」处理（旧版本 zip 回退也安全） */
    public static PetStoreSyncStatus of(String name) {
        if (name == null || name.trim().isEmpty()) {
            return null;
        }
        for (PetStoreSyncStatus state : values()) {
            if (state.name().equals(name.trim())) {
                return state;
            }
        }
        return PENDING;
    }
}
