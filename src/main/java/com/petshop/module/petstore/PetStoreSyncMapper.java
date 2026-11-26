package com.petshop.module.petstore;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 会员建档队列的存取（{@code pet_store_sync}）。
 *
 * <p>「同一手机号只有一条未完成的记录」由 {@code uq_pet_store_sync_pending} 这个分部唯一索引兜底，
 * 所以写入一律 {@code INSERT OR IGNORE}：断网期间同一手机号被重复入队（例如同一个客户删了又建）
 * 不会堆出两条待同步，只会留下那条已经在排队的。</p>
 */
@Mapper
public interface PetStoreSyncMapper {

    /** 入队（已存在同手机号的待同步/同步失败记录时忽略，不报错） */
    int insertPending(PetStoreSync row);

    PetStoreSync findById(@Param("id") Long id);

    /** 某客户最近一条建档记录（列表/详情显示状态用）；没有记录返回 null */
    PetStoreSync findLatestByCustomer(@Param("customerId") Long customerId);

    /** 有待同步/同步失败的客户，按创建顺序（断网补发按顺序走） */
    List<PetStoreSync> findDue(@Param("now") LocalDateTime now, @Param("limit") int limit);

    /** 待同步/同步失败的总条数（系统设置页的「失败条数」） */
    long countAttention();

    List<PetStoreSync> findAttention(@Param("limit") int limit);

    int markDone(@Param("id") Long id, @Param("memberId") Long memberId, @Param("now") LocalDateTime now);

    int markFailed(@Param("id") Long id, @Param("attempts") int attempts, @Param("error") String error,
                   @Param("nextRetryAt") LocalDateTime nextRetryAt, @Param("now") LocalDateTime now);

    /** 再次排队（手动重试：清零退避时间，尝试次数保留） */
    int requeue(@Param("id") Long id, @Param("now") LocalDateTime now);

    /** 忽略：不再自动重试 */
    int ignore(@Param("id") Long id, @Param("now") LocalDateTime now);

    /** 重新纳入补发（管理员把忽略的改回待同步，或客户手机号改了之后的重新建档） */
    int reopen(@Param("id") Long id, @Param("phone") String phone, @Param("name") String name,
               @Param("now") LocalDateTime now);

    /**
     * 凭证被绒宠社撤销时调用：把还没发出去的待同步记录一次性标为「同步失败、需重新授权」。
     *
     * <p>清空 {@code next_retry_at} 意味着它们不再自动重试（否则后台线程会每 5 分钟撞一次同样的拒绝），
     * 重新授权回同一家门店时由 {@link #reopenNeedsReauthorize} 把这一批重新排队。</p>
     *
     * @return 受影响的条数
     */
    int parkPending(@Param("error") String error, @Param("now") LocalDateTime now);

    /** 重新授权成功：把因撤销而停下的记录重新排队（只认 last_error 里带「需重新授权」的） */
    int reopenNeedsReauthorize(@Param("now") LocalDateTime now);

    /**
     * 重新授权到了另一家门店：把「因撤销停下」的记录就地作废（IGNORED + 原因），不往新门店推。
     *
     * <p>历史归口不变——它们当初是给旧门店的客户建的吗，新门店的凭证去建只会把旧店的客户搬到新店名下。</p>
     *
     * @return 受影响的条数
     */
    int abandonNeedsReauthorize(@Param("reason") String reason, @Param("storeOrgId") String storeOrgId,
                                @Param("now") LocalDateTime now);
}
