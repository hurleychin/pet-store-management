package com.petshop.module.petstore;

import java.time.LocalDateTime;

/**
 * 会员建档的离线补发队列（{@code pet_store_sync}，ADR-0016「会员建档的规则」）。
 *
 * <p>一行 = 「某个客户要在绒宠社建一次档」这件事。新增客户时在本地的同一个事务里写进来，
 * 后台线程再拿去调 {@code POST /open-api/pet-store/member-assure}：请求本身永远不在新增客户的
 * 事务里、也不在请求线程上跑，所以绒宠社断了也不会把收银卡住。</p>
 *
 * <p>注意这张表**不是**收银流水：状态字段是会被改写的（待同步 → 已同步 / 同步失败），
 * 与「只增不改的流水表」那组（card_consume_log / product_ledger…）不是一回事。</p>
 */
public class PetStoreSync {

    private Long id;
    /** 本地客户 id（customer.id），用来在列表/详情里带出状态 */
    private Long customerId;
    /** 建档用的手机号；同一手机号只允许有一条未完成的记录 */
    private String phone;
    /** 客户姓名，仅首次建档时作昵称用（绒宠社已有会员时不覆盖） */
    private String name;
    private PetStoreSyncStatus status;
    /** 已经尝试过的次数（含最后一次失败的那次） */
    private int attempts;
    /** 最近一次失败的原因（一句话中文，给店员看） */
    private String lastError;
    /** 绒宠社返回的会员编号；已同步后才有值 */
    private Long memberId;
    /** 下次自动重试的时间；为空表示立即可以试 */
    private LocalDateTime nextRetryAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getCustomerId() { return customerId; }
    public void setCustomerId(Long customerId) { this.customerId = customerId; }
    public String getPhone() { return phone; }
    public void setPhone(String phone) { this.phone = phone; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public PetStoreSyncStatus getStatus() { return status; }
    public void setStatus(PetStoreSyncStatus status) { this.status = status; }
    public int getAttempts() { return attempts; }
    public void setAttempts(int attempts) { this.attempts = attempts; }
    public String getLastError() { return lastError; }
    public void setLastError(String lastError) { this.lastError = lastError; }
    public Long getMemberId() { return memberId; }
    public void setMemberId(Long memberId) { this.memberId = memberId; }
    public LocalDateTime getNextRetryAt() { return nextRetryAt; }
    public void setNextRetryAt(LocalDateTime nextRetryAt) { this.nextRetryAt = nextRetryAt; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
