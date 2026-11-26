package com.petshop.module.petstore;

/**
 * 绒宠社关联状态——页面「绒宠社关联」上看到的那句话（ADR-0016）。
 *
 * 只描述「最后一次握手的结果」，不代表本地能否收银：任何一种状态都不影响登录、开卡、核销、寄养。
 */
public enum PetStoreLinkState {

    /** 本地还没填凭证 */
    UNLINKED("未关联", "还没有关联绒宠社门店。可以把绒宠社门店的 appKey / appSecret 填进来完成关联"),
    /** 凭证填了、握手成功；storeName 是对方告诉我们的门店名 */
    CONNECTED("已连接", ""),
    /** 绒宠社明确说这对凭证不认（已撤销 / appKey 不存在 / 签名对不上）→ 需要重新授权 */
    INVALID("需重新授权", "绒宠社已撤销了本机的关联（或这对凭证已失效），请重新授权后再试。收银、开卡、核销、寄养仍然照常"),
    /** 连不上 / 超时 / 返回的不是我们能理解的东西 → 服务不可达，下次开机再试 */
    UNREACHABLE("服务不可达", "暂时连不上绒宠社。收银不受影响，晚点可以点「测试连接」重试");

    private final String label;
    private final String hint;

    PetStoreLinkState(String label, String hint) {
        this.label = label;
        this.hint = hint;
    }

    public String getLabel() {
        return label;
    }

    public String getHint() {
        return hint;
    }

    /** 存进 store_config 的值就是枚举名，读回来找不到时按「未关联」处理（旧版本 zip 回退也安全） */
    public static PetStoreLinkState of(String name) {
        if (name == null || name.trim().isEmpty()) {
            return UNLINKED;
        }
        for (PetStoreLinkState state : values()) {
            if (state.name().equals(name.trim())) {
                return state;
            }
        }
        return UNLINKED;
    }

}
