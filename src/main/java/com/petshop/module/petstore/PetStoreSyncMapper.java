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
}
