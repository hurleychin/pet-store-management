package com.petshop.module.petstore;

import com.petshop.common.BizException;
import com.petshop.common.ErrorCode;
import com.petshop.module.petstore.PetStoreApiClient.AssureOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会员建档（ADR-0016）：本地新增客户 → 在同一个事务里入队 → 后台线程按退避补发到绒宠社。
 *
 * <p>三条底线，违反任一条都是 bug：</p>
 * <ol>
 *     <li><b>不阻塞</b>：请求线程只写一行 {@code pet_store_sync}，出网调用只发生在后台线程上；</li>
 *     <li><b>不回滚业务</b>：客户新增成功绝不能因为队列写失败而回滚（见 {@code CustomerService} 里的 try/catch）；</li>
 *     <li><b>不丢、不自动放弃</b>：绒宠社不可达时记录一直是「待同步」，退避上限 5 分钟，一直重试下去；
 *         只有「手机号不合法」这类重试也不会变好的拒绝才直接标「同步失败」，等管理员重试或忽略。</li>
 * </ol>
 *
 * <p>未关联（没有凭证 / 已撤销）时**不入队、也不报错**：本地照常新增客户，只是不会在绒宠社建档。
 * 后来才关联上门店时，**对已有的老客户不自动补建**（ADR-0016 只要求「新增客户时触发」，
 * 悄悄把几百个存量客户推给绒宠社属于另一件事，要做得单独立项）。</p>
 */
@Service
public class PetStoreSyncService {

    private static final Logger log = LoggerFactory.getLogger(PetStoreSyncService.class);

    /** 单次后台扫描最多处理多少条：一次断网堆积几百条也不会让一轮跑太久 */
    public static final int BATCH_LIMIT = 20;

    /** 退避表（秒）：第 n 次失败后等 n 项；超出就按最后一项（5 分钟）一直重试 */
    private static final int[] BACKOFF_SECONDS = {15, 30, 60, 120, 300};

    private final PetStoreSyncMapper mapper;
    private final PetStoreLinkService linkService;
    private final PetStoreApiClient apiClient;

    public PetStoreSyncService(PetStoreSyncMapper mapper, PetStoreLinkService linkService,
                               PetStoreApiClient apiClient) {
        this.mapper = mapper;
        this.linkService = linkService;
        this.apiClient = apiClient;
    }

    // ==================== 入队（在新增客户的同一事务里） ====================

    /**
     * 客户新增成功后调用：**只写本地队列，不发网络请求**。
     *
     * @return 是否入队（未关联 / 手机号为空时返回 false，调用方无需处理）
     */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public boolean enqueue(Long customerId, String phone, String name) {
        if (customerId == null || phone == null || phone.trim().isEmpty()) {
            return false;
        }
        if (!shouldEnqueue()) {
            // 未关联 / 已被撤销不是错误：本地客户照常建，只是不进绒宠社（ADR-0016「未完成不影响单店」）
            return false;
        }
        LocalDateTime now = LocalDateTime.now();
        PetStoreSync row = new PetStoreSync();
        row.setCustomerId(customerId);
        row.setPhone(phone.trim());
        row.setName(name);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        int n = mapper.insertPending(row);
        return n > 0;
    }

    /**
     * 客户手机号改了：队列里那条还没成功的记录跟着改号码，并重新排队。
     *
     * <p>不改号码的话，绒宠社会拿着旧手机号建档，店员搜新号搜不到人。已同步的不动
     * （绒宠社那边的会员手机号不由单店系统改写）。</p>
     */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void phoneChanged(Long customerId, String phone, String name) {
        if (customerId == null || phone == null || phone.trim().isEmpty()) {
            return;
        }
        PetStoreSync row = mapper.findLatestByCustomer(customerId);
        if (row == null || row.getStatus() == PetStoreSyncStatus.DONE
                || row.getStatus() == PetStoreSyncStatus.IGNORED) {
            return;
        }
        if (phone.trim().equals(row.getPhone())) {
            return;
        }
        mapper.reopen(row.getId(), phone.trim(), name, LocalDateTime.now());
    }

    /** 当前关联状态（页面渲染用；未关联 / 需重新授权时模板把建档标签换成一句提示） */
    public PetStoreLinkState linkState() {
        return linkService.currentView().getState();
    }

    /** 是否已关联（有凭证且状态为「已连接」）——只有确认连上的才会入队，见 {@link #enqueue} 的注释 */
    public boolean isLinked() {
        PetStoreLinkView view = linkService.currentView();
        return !view.getAppKey().isEmpty()
                && linkService.currentCredential().getAppSecret().length() > 0
                && view.getState() == PetStoreLinkState.CONNECTED;
    }

    /**
     * 新建客户时该不该入队（ADR-0016 验收④：撤销后新建客户「照常入库但不排队阻塞」）。
     *
     * <p>与 {@link #isLinked()} 的差别只在「握手中断」：上一次握手没连上（服务不可达）但本地还有凭证时，
     * 仍然入队——断网建档靠的就是它。但凭证已被绒宠社拒绝（撤销 / 换了门店而旧凭证失效）时不入队：
     * 此时再排队只会得到一串「需重新授权」的失败记录，重新授权后也不会自动补发，对店员零价值。</p>
     */
    private boolean shouldEnqueue() {
        if (isLinked()) {
            return true;
        }
        PetStoreLinkView view = linkService.currentView();
        if (view.getAppKey().isEmpty()) {
            return false;
        }
        PetStoreLinkState state = view.getState();
        return state == PetStoreLinkState.UNREACHABLE;
    }

    // ==================== 发送（只由后台线程调） ====================

    /**
     * 把到期的待同步记录按顺序补发一轮。
     *
     * @return 本轮成功条数
     */
    public int drainDue() {
        PetStoreCredential credential = linkService.currentCredential();
        if (credential.isBlank()) {
            return 0;
        }
        List<PetStoreSync> due = mapper.findDue(LocalDateTime.now(), BATCH_LIMIT);
        int ok = 0;
        for (PetStoreSync row : due) {
            if (send(credential, row)) {
                ok++;
            }
        }
        return ok;
    }

    /**
     * 立刻发一条（手动重试 / 后台补发都走这里）。失败只改状态，永不抛异常到调用方。
     *
     * @return 是否成功建档
     */
    public boolean send(PetStoreCredential credential, PetStoreSync row) {
        AssureOutcome outcome = apiClient.memberAssure(credential, row.getPhone(), row.getName());
        LocalDateTime now = LocalDateTime.now();
        if (outcome.isSuccess()) {
            mapper.markDone(row.getId(), outcome.getMemberId(), now);
            log.info("会员建档成功：客户 {} → 绒宠社会员 {}（created={}）",
                    row.getCustomerId(), outcome.getMemberId(), outcome.isCreated());
            return true;
        }
        if (outcome.isCredentialInvalid()) {
            // 凭证被撤销（或已换成别的门店）：这批记录留着（重新授权回同一家店时会被重新排队），
            // 但先把队列里还没发出去的一并标成「需重新授权」，免得每 5 分钟重复撞一次同样的错误。
            mapper.markFailed(row.getId(), row.getAttempts() + 1,
                    PARKED_ERROR + "（" + outcome.getMessage() + "）",
                    null, now);
            int parked = mapper.parkPending(PARKED_ERROR, now);
            if (parked > 0) {
                log.warn("凭证被绒宠社拒绝：另有 {} 条待同步记录已标为「需重新授权」，重新授权回同一家门店后会自动重新排队",
                        parked);
            }
            log.warn("会员建档被拒（凭证无效）：客户 {} {}——等待重新授权后补发", row.getCustomerId(),
                    outcome.getMessage());
            return false;
        }
        int attempts = row.getAttempts() + 1;
        if (outcome.isPermanentRejection()) {
            // 手机号不合法这类：重试不会变好，直接同步失败，留给管理员重试/忽略
            mapper.markFailed(row.getId(), attempts, outcome.getMessage(), null, now);
            log.warn("会员建档失败（不可重试）：客户 {} {}", row.getCustomerId(), outcome.getMessage());
            return false;
        }
        mapper.markFailed(row.getId(), attempts,
                outcome.getMessage() == null || outcome.getMessage().isEmpty() ? "暂时同步不上" : outcome.getMessage(),
                now.plusSeconds(backoffSeconds(attempts)), now);
        log.debug("会员建档暂时失败，{} 秒后重试：客户 {} {}", backoffSeconds(attempts), row.getCustomerId(),
                outcome.getMessage());
        return false;
    }

    private static long backoffSeconds(int attempts) {
        int index = Math.min(Math.max(attempts, 1), BACKOFF_SECONDS.length) - 1;
        return BACKOFF_SECONDS[index];
    }

    // ==================== 页面/接口用的查询与动作 ====================

    /** 某客户的同步状态；没有建档记录返回 null（未关联时新增的客户就是这样） */
    public PetStoreSyncStatus statusOf(Long customerId) {
        PetStoreSync row = mapper.findLatestByCustomer(customerId);
        return row == null ? null : row.getStatus();
    }

    /** 批量取客户 → 状态（客户列表页一页 20 条，逐条查也可以，但一次查完更省） */
    public Map<Long, PetStoreSyncStatus> statusByCustomer(List<Long> customerIds) {
        Map<Long, PetStoreSyncStatus> map = new LinkedHashMap<>();
        for (Long id : customerIds) {
            PetStoreSyncStatus s = statusOf(id);
            if (s != null) {
                map.put(id, s);
            }
        }
        return map;
    }

    public PetStoreSync findByCustomer(Long customerId) {
        return mapper.findLatestByCustomer(customerId);
    }

    public PetStoreSync mustFind(Long id) {
        PetStoreSync row = mapper.findById(id);
        if (row == null) {
            throw new BizException(ErrorCode.PARAM_INVALID, "同步记录不存在");
        }
        return row;
    }

    /** 需要处理的条数（待同步 + 同步失败），系统设置页与侧边栏用 */
    public long countAttention() {
        return mapper.countAttention();
    }

    public List<PetStoreSync> attentionList(int limit) {
        return mapper.findAttention(Math.max(1, Math.min(limit, 200)));
    }

    /** 待处理记录的摘要：失败原因 → 条数（系统设置页「失败条数与原因」） */
    public List<Map<String, Object>> failureGroups() {
        List<PetStoreSync> rows = mapper.findAttention(200);
        Map<String, Integer> counter = new LinkedHashMap<>();
        for (PetStoreSync row : rows) {
            String reason = row.getLastError();
            if (reason == null || reason.trim().isEmpty()) {
                reason = "还没同步过（等待补发）";
            }
            Integer n = counter.get(reason);
            counter.put(reason, n == null ? 1 : n + 1);
        }
        List<Map<String, Object>> groups = new ArrayList<>();
        for (Map.Entry<String, Integer> e : counter.entrySet()) {
            Map<String, Object> group = new LinkedHashMap<>();
            group.put("reason", e.getKey());
            group.put("count", e.getValue());
            groups.add(group);
        }
        return groups;
    }

    /**
     * 手动重试一条：清零退避、立刻发一次。
     *
     * <p>未关联时只重新排队不发送——没有凭证，发了也只是白连一次。</p>
     */
    public boolean retry(Long id) {
        PetStoreSync row = mustFind(id);
        if (row.getStatus() == PetStoreSyncStatus.DONE) {
            return true;
        }
        mapper.requeue(id, LocalDateTime.now());
        PetStoreCredential credential = linkService.currentCredential();
        if (credential.isBlank() || !isLinked()) {
            return false;
        }
        row.setStatus(PetStoreSyncStatus.PENDING);
        return send(credential, row);
    }

    /**
     * 重新授权成功后的收尾（ADR-0016「换店重新授权」，ticket #32）。
     *
     * <ul>
     *     <li><b>回到同一家门店</b>：撤销/换凭证期间停下的建档记录重新排队，下一轮补发自动补上；</li>
     *     <li><b>授权到了另一家门店</b>：那些记录**就地作废**。历史归口不变——它们当初是给旧门店的人建的档，
     *         推到新门店等于把 A 店的客户搬到 B 店名下；而重新排队又会被新门店的凭证真的发出去，
     *         所以必须显式停掉。旧门店的已建档会员不受影响（绒宠社侧不动）。</li>
     * </ul>
     *
     * @param previousStoreOrgId 这次授权之前连着的门店机构编号（未关联 / 需重新授权时为空）
     */
    public void afterReauthorize(String previousStoreOrgId) {
        String current = linkService.currentView().getStoreOrgId();
        boolean sameStore = previousStoreOrgId != null && !previousStoreOrgId.isEmpty()
                && previousStoreOrgId.equals(current);
        if (sameStore) {
            reopenAfterReauthorize();
        } else {
            int dropped = mapper.abandonNeedsReauthorize(PARKED_ERROR, current, LocalDateTime.now());
            if (dropped > 0) {
                log.info("重新授权到了另一家门店（{}）：{} 条原属其他门店的建档记录已停止推送，历史归口不变",
                        current, dropped);
            }
        }
    }

    /** 撤销后停下的记录的原因字样（也用于重新排队/作废时按它筛） */
    static final String PARKED_ERROR = "绒宠社已撤销本机关联，需重新授权";

    /** 重新授权回同一家门店后，把「因为它被撤销而停下的失败记录」重新排队。
     *     * 重新授权回同一家门店后，把「因为它被撤销而停下的失败记录」重新排队。
     *
     * <p>只挑 last_error 里带 {@code 需重新授权} 的那些：手机号不合法这类真失败不动。
     * 该不该补发由「凭证对应的门店」决定，调用方（授权成功处）负责比对门店机构编号。</p>
     *
     * @return 重新排队的条数
     */
    public int reopenAfterReauthorize() {
        int n = mapper.reopenNeedsReauthorize(LocalDateTime.now());
        if (n > 0) {
            log.info("重新授权成功：{} 条暂停的建档记录已重新排队", n);
        }
        return n;
    }

    /** 忽略：不再自动重试（ADR-0016「由单店本地管理员手动重试或忽略」） */
    public void ignore(Long id) {
        PetStoreSync row = mustFind(id);
        if (row.getStatus() == PetStoreSyncStatus.DONE) {
            throw new BizException(ErrorCode.PARAM_INVALID, "已同步的记录不需要忽略");
        }
        mapper.ignore(id, LocalDateTime.now());
    }

    /** 全部重试（系统设置页的「重试全部」）；返回本轮成功的条数 */
    public int retryAll() {
        PetStoreCredential credential = linkService.currentCredential();
        List<PetStoreSync> rows = mapper.findAttention(200);
        if (rows.isEmpty()) {
            return 0;
        }
        for (PetStoreSync row : rows) {
            mapper.requeue(row.getId(), LocalDateTime.now());
        }
        if (credential.isBlank() || !isLinked()) {
            return 0;
        }
        int ok = 0;
        for (PetStoreSync row : rows) {
            if (send(credential, row)) {
                ok++;
            }
        }
        return ok;
    }
}
