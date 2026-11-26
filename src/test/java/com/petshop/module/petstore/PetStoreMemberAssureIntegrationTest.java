package com.petshop.module.petstore;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.petshop.common.SessionUser;
import com.petshop.module.bill.BillForm;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 会员建档与离线补发队列（ticket #31）的端到端集成测试。
 *
 * <p>全部从页面/HTTP 驱动：在客户档案里新增客户 → 看客户列表与客户详情的状态标签 → 看「绒宠社关联 →
 * 会员建档队列」页上的失败原因与重试/忽略按钮，断言的粒度是「页面上的那句话」与「库里的业务状态」。</p>
 *
 * <p>绒宠社用 JDK {@link HttpServer} 桩服务模拟，扮演 {@code POST /open-api/pet-store/member-assure}：</p>
 * <ul>
 *     <li>{@link #GATE} 关着时一律 503 —— 这就是「断网 / 绒宠社不可达」，
 *         不会在本地堆出几十条「同步失败」（真实行为也是连不上就算暂时失败，继续等）；</li>
 *     <li>打开后按「租户 + 手机号」保证会员唯一，{@value #EXISTING_MOBILE} 这个号早就存在于绒宠社，
 *         于是返回 {@code created=false} 与固定的会员编号 —— 补发时**不重复创建**就是靠它验的。</li>
 * </ul>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:sqlite:./target/petstore-member-assure-test.db",
        "app.data-dir=./target/petstore-member-assure-data",
        "app.backup-dir=./target/petstore-member-assure-data/backup",
        // 后台补发线程在测试里由用例手动触发（runOnceNow），轮询间隔拉到很长避免与断言抢时序
        "app.pet-store-api.max-attempts=1",
        "app.pet-store-api.retry-backoff-ms=10",
        "app.pet-store-api.connect-timeout-ms=500",
        "app.pet-store-api.read-timeout-ms=1000",
        "app.pet-store-api.authorize-callback-port=0"
})
@AutoConfigureMockMvc
class PetStoreMemberAssureIntegrationTest {

    /** 桩服务认可的凭证（与 PetStoreLinkService 里存的 store_config 一致） */
    private static final String APP_KEY = "assure-app-key";
    private static final String APP_SECRET = "assure-app-secret";
    private static final String STORE_NAME = "宠宝之家";

    /** 绒宠社里**早就有**这个手机号的会员：补发时应当返回 created=false、不新建 */
    private static final String EXISTING_MOBILE = "13800138009";
    private static final long EXISTING_MEMBER_ID = 9001L;

    private static final String P = "测建档-";

    private static final HttpServer STUB;
    /** 断网开关：关着时桩服务一律 503（模拟绒宠社不可达） */
    private static volatile boolean GATE_OPEN = false;
    /** 桩服务侧「会员表」：手机号 → 会员编号 */
    private static final ConcurrentHashMap<String, Long> MEMBERS = new ConcurrentHashMap<>();
    /** 桩服务收到的建档请求体（断言「确实带上了手机号」用） */
    private static final List<String> RECEIVED_BODIES = Collections.synchronizedList(new ArrayList<>());
    private static java.util.concurrent.atomic.AtomicLong memberSeq = new java.util.concurrent.atomic.AtomicLong(7000);

    static {
        try {
            STUB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            STUB.createContext("/open-api/pet-store/member-assure",
                    PetStoreMemberAssureIntegrationTest::handleMemberAssure);
            STUB.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4));
            STUB.start();
        } catch (IOException e) {
            throw new IllegalStateException("桩服务启动失败", e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.pet-store-api.base-url",
                () -> "http://127.0.0.1:" + STUB.getAddress().getPort());
    }

    @AfterAll
    static void stopStub() {
        STUB.stop(0);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PetStoreSyncService syncService;

    @Autowired
    private PetStoreSyncScheduler scheduler;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private org.springframework.context.ApplicationContext appContext;

    private MockHttpSession session;

    /** 桩服务每收到一次建档请求就 +1（断言「补发时确实重放过」「不重复创建」用） */
    private static final java.util.concurrent.atomic.AtomicInteger HITS =
            new java.util.concurrent.atomic.AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        GATE_OPEN = false;
        MEMBERS.clear();
        MEMBERS.put(EXISTING_MOBILE, EXISTING_MEMBER_ID);
        RECEIVED_BODIES.clear();
        HITS.set(0);

        // 上次运行留下的场景数据：按前缀清干净（同一份 db 文件会被多个用例共用）
        cleanup();
        // 关联状态与凭证：走 store_config（ConfigService 有进程内缓存，所以先清缓存再写库）
        jdbc.update("DELETE FROM pet_store_sync");
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_app_key', ?)", APP_KEY);
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_app_secret', ?)", APP_SECRET);
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_link_state', 'CONNECTED')");
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_store_name', ?)", STORE_NAME);

        session = new MockHttpSession();
        mockMvc.perform(post("/login").session(session)
                .param("username", "admin").param("password", "123456")).andReturn();
    }

    // ==================== 验收标准二：断网 3 个客户，恢复后全部补发 ====================

    /**
     * 核心场景：断网（桩服务 503）新建 3 个客户，其中 1 个是绒宠社已有会员 →
     * 本地全是「待同步」→ 恢复网络后后台补发 → 全部「已同步」，已有会员不重复创建。
     */
    @Test
    void testOfflineCreates_threeCustomersThenRecover_allSyncedWithoutDuplicate() throws Exception {
        long c1 = createCustomer(P + "小白", "13800138001");
        long c2 = createCustomer(P + "小黑", "13800138002");
        long c3 = createCustomer(P + "已有会员", EXISTING_MOBILE);

        // 断网期间：三条都在队列里等着，档已建好、一个请求都发不出去（503）
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM pet_store_sync WHERE status = 'PENDING'",
                Integer.class));
        assertTrue(listPage().contains("待同步"), "客户列表应显示待同步");
        assertTrue(detailPage(c1).contains("待同步"), "客户详情应显示待同步");
        assertTrue(queuePage().contains("待处理 3 条"), "设置页应显示失败/待处理条数");
        assertTrue(detailPage(c1).contains("等待补发"), "详情应说明会自动补发");

        // 本地业务完全不受影响：客户能查到、能开单
        assertNotNull(jdbc.queryForObject("SELECT id FROM customer WHERE id = ?", Long.class, c1));
        settle(c1, "CASH");

        // 恢复网络：跑一轮后台补发
        GATE_OPEN = true;
        scheduler.runOnceNow();

        assertEquals("DONE", syncStatus(c1));
        assertEquals("DONE", syncStatus(c2));
        assertEquals("DONE", syncStatus(c3));
        Long m1 = memberIdOf(c1);
        Long m3 = memberIdOf(c3);
        assertNotNull(m1, "已同步应记下会员编号");
        assertEquals(EXISTING_MEMBER_ID, m3.longValue(), "已有会员应复用原有编号，不新建");
        assertEquals(EXISTING_MEMBER_ID, MEMBERS.get(EXISTING_MOBILE).longValue(), "已有会员的编号不能被改掉");
        assertEquals(3, MEMBERS.size(), "绒宠社侧只应有 3 个会员（2 新建 + 1 原有）");
        assertTrue(listPage().contains("已同步"), "客户列表应显示已同步");
        String detail = detailPage(c3);
        assertTrue(detail.contains("已关联会员 " + EXISTING_MEMBER_ID), "详情应显示已关联的会员编号：" + detail);
        assertTrue(queuePage().contains("全部已同步"), "队列页应显示全部已同步");
    }

    // ==================== 验收标准三：断网期间新增/开卡/核销/寄养不受影响 ====================

    /**
     * 绒宠社不可达时，新增客户、开卡、核销、寄养全部照常走完——本地优先是底线（ADR-0016 决策 3）。
     */
    @Test
    void testOffline_businessFlowsUnaffected() throws Exception {
        // 1) 新增客户（断网）
        long customerId = createCustomer(P + "断网客户", "13800138011");
        long petId = insertPet(customerId);
        assertEquals(1, pendingCount(), "断网也要入队");

        // 2) 开卡
        long cardTypeId = jdbc.queryForObject("INSERT INTO card_type(name, service_ids, paid_qty, gift_qty, "
                + "price_cent, valid_days, is_active) VALUES(?, '', 3, 0, 30000, 365, 1) RETURNING id",
                Long.class, P + "断网卡");
        MvcResult sell = mockMvc.perform(post("/cards/sell").session(session)
                        .param("customerId", String.valueOf(customerId))
                        .param("cardTypeId", String.valueOf(cardTypeId))
                        .param("receivedYuan", "300.00")
                        .param("payMethod", "CASH"))
                .andExpect(status().is3xxRedirection()).andReturn();
        assertNull(sell.getFlashMap().get("errMsg"), "断网也要能开卡：" + sell.getFlashMap().get("errMsg"));
        long cardId = Long.parseLong(sell.getResponse().getRedirectedUrl().replace("/cards/", ""));

        // 3) 核销（用卡抵扣一次美容单项）
        long beautyCategoryId = jdbc.queryForObject("INSERT INTO service_category(name, degree, sort_no, is_visible) "
                + "VALUES(?, 'SHOWER', 0, 1) RETURNING id", Long.class, P + "洗护");
        long beautyItemId = jdbc.queryForObject("INSERT INTO service_beauty_item(name, category_id, retail_price_cent) "
                + "VALUES(?, ?, 10000) RETURNING id", Long.class, P + "精洗", beautyCategoryId);
        long billId = settleItems(customerId, petId, beautyItem(cardId, beautyItemId));
        assertEquals(1, jdbc.queryForObject("SELECT used_paid FROM customer_card WHERE id = ?",
                Integer.class, cardId), "断网也要能核销");

        // 4) 寄养：建单 + 疫情有效后入住
        jdbc.update("INSERT INTO pet_event(pet_id, event_type, happened_on, next_due_on, created_at) "
                + "VALUES(?, 'VACCINE', ?, ?, ?)", petId, LocalDate.now().toString(),
                LocalDate.now().plusMonths(6).toString(), now());
        long roomId = jdbc.queryForObject("INSERT INTO boarding_room(code, room_type, daily_price_cent, "
                + "is_active, created_at) VALUES(?, 'S', 8000, 1, ?) RETURNING id",
                Long.class, P + "R01", now());
        MvcResult create = mockMvc.perform(post("/boarding/save").session(session)
                        .param("customerId", String.valueOf(customerId))
                        .param("petId", String.valueOf(petId))
                        .param("roomId", String.valueOf(roomId))
                        .param("startAt", LocalDate.now() + " 10:00")
                        .param("plannedEndOn", LocalDate.now().plusDays(2).toString())
                        .param("unitPriceYuan", "80.00")
                        .param("depositYuan", "0"))
                .andExpect(status().is3xxRedirection()).andReturn();
        assertNull(create.getFlashMap().get("errMsg"), "断网也要能建寄养单：" + create.getFlashMap().get("errMsg"));
        long boardingId = Long.parseLong(create.getResponse().getRedirectedUrl().replace("/boarding/", ""));
        MvcResult checkin = mockMvc.perform(post("/boarding/" + boardingId + "/checkin").session(session))
                .andExpect(status().is3xxRedirection()).andReturn();
        assertNull(checkin.getFlashMap().get("errMsg"), "断网也要能入住：" + checkin.getFlashMap().get("errMsg"));
        assertEquals("CHECKED_IN", jdbc.queryForObject("SELECT status FROM boarding_order WHERE id = ?",
                String.class, boardingId));

        // 以上全部走完，队列里还是那一条待同步；网络恢复后自动补上
        assertEquals(1, pendingCount());
        GATE_OPEN = true;
        scheduler.runOnceNow();
        assertEquals("DONE", syncStatus(customerId));
        assertTrue(billId > 0);
    }

    // ==================== 验收标准四：手动重试与忽略 ====================

    /** 同步失败（手机号不合法属「重试也不会变好」）→ 队列页显示原因 → 手动重试 → 仍失败 → 可忽略 */
    @Test
    void testPermanentFailure_manualRetryThenIgnore_stopsAutoRetry() throws Exception {
        GATE_OPEN = true;
        // 绒宠社侧校验手机号的桩：以 000 结尾的一律判「手机号格式不正确」
        long bad = createCustomer(P + "坏号码", "13800138000");
        scheduler.runOnceNow();

        PetStoreSync row = syncService.findByCustomer(bad);
        assertEquals("FAILED", row.getStatus().name(), "手机号不合法应直接同步失败（不无限重试）");
        assertTrue(row.getLastError() != null && row.getLastError().contains("手机号"), "原因应可读：" + row.getLastError());
        assertTrue(detailPage(bad).contains("同步失败"));
        String queue = queuePage();
        assertTrue(queue.contains("同步失败"), "队列页应显示同步失败");
        assertTrue(queue.contains("手机号"), "队列页应显示失败原因");

        // 手动重试：还是同一个号，仍旧失败，但不丢记录
        MvcResult retry = mockMvc.perform(post("/system/petstore/sync/" + row.getId() + "/retry").session(session))
                .andExpect(status().is3xxRedirection()).andReturn();
        assertNull(retry.getFlashMap().get("okMsg"), "这次不应成功");
        assertTrue(String.valueOf(retry.getFlashMap().get("errMsg")).contains("没有同步成功"));
        assertEquals("FAILED", syncStatus(bad));

        // 忽略：不再自动重试，也不出现在待处理里
        mockMvc.perform(post("/system/petstore/sync/" + row.getId() + "/ignore").session(session))
                .andExpect(status().is3xxRedirection()).andReturn();
        assertEquals("IGNORED", syncStatus(bad));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pet_store_sync WHERE status IN ('PENDING','FAILED')",
                Integer.class));

        int before = HITS.get();
        scheduler.runOnceNow();
        scheduler.runOnceNow();
        assertEquals(before, HITS.get(), "忽略后不应再尝试");
        assertEquals("IGNORED", syncStatus(bad), "忽略后状态保持不变");
    }

    /** 暂时失败（断网）→ 手动重试成功 → 变「已同步」 */
    @Test
    void testTemporaryFailure_manualRetry_succeeds() throws Exception {
        long c = createCustomer(P + "手动重试", "13800138021");
        Integer id = jdbc.queryForObject("SELECT id FROM pet_store_sync WHERE customer_id = ?", Integer.class, c);
        jdbc.update("UPDATE pet_store_sync SET status='FAILED', attempts=1, last_error='连接失败' WHERE id = ?", id);
        assertEquals("FAILED", syncStatus(c));

        GATE_OPEN = true;
        MvcResult retry = mockMvc.perform(post("/system/petstore/sync/" + id + "/retry").session(session))
                .andExpect(status().is3xxRedirection()).andReturn();
        assertNotNull(retry.getFlashMap().get("okMsg"), "手动重试应成功");
        assertEquals("DONE", syncStatus(c));
        assertNotNull(memberIdOf(c));
        assertTrue(detailPage(c).contains("已同步"));
    }

    // ==================== 验收标准四（续）：未关联不入队、关联后不补建存量 ====================

    /**
     * 未关联时不入队也不报错；验证「关联后才建的客户会入队」，同时验证
     * 「关联之前建的老客户**不自动补建**」（ADR-0016 只要求新增客户时触发）。
     */
    @Test
    void testUnlinked_doesNotEnqueueAndLaterLinkDoesNotBackfillOldCustomers() throws Exception {
        // 先在「未关联」状态下建一个老客户
        mockMvc.perform(post("/system/petstore/unlink").session(session)).andReturn();
        long oldCustomer = createCustomer(P + "关联前", "13800138031");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pet_store_sync", Integer.class),
                "未关联时不应入队");
        assertTrue(detailPage(oldCustomer).contains("客户"), "未关联也能正常打开客户详情");

        // 关联回来：直接写 store_config，再让 ConfigService 的进程内缓存失效
        linkAgain();

        // 关联后新增的客户入队
        GATE_OPEN = true;
        long newCustomer = createCustomer(P + "关联后", "13800138032");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pet_store_sync", Integer.class),
                "关联后新增应入队");
        scheduler.runOnceNow();
        assertEquals("DONE", syncStatus(newCustomer));

        // 老客户不补建：没有队列记录，也没有会员
        assertNull(syncService.findByCustomer(oldCustomer), "关联前的老客户不自动补建");
        assertFalse(MEMBERS.containsKey("13800138031"), "老客户不应被推到绒宠社");
    }

    // ==================== 辅助 ====================

    /** 清理本测试造的数据（一律以「测建档-」开头，或挂在这些客户身上） */
    private void cleanup() {
        jdbc.update("DELETE FROM pet_store_sync WHERE customer_id IN "
                + "(SELECT id FROM customer WHERE name LIKE ?)", P + "%");
        jdbc.update("DELETE FROM card_consume_log WHERE bill_id IN "
                + "(SELECT id FROM bill WHERE customer_id IN (SELECT id FROM customer WHERE name LIKE ?))", P + "%");
        jdbc.update("DELETE FROM bill_item WHERE bill_id IN "
                + "(SELECT id FROM bill WHERE customer_id IN (SELECT id FROM customer WHERE name LIKE ?))", P + "%");
        jdbc.update("DELETE FROM customer_card WHERE customer_id IN "
                + "(SELECT id FROM customer WHERE name LIKE ?)", P + "%");
        jdbc.update("DELETE FROM bill WHERE customer_id IN (SELECT id FROM customer WHERE name LIKE ?)", P + "%");
        jdbc.update("DELETE FROM boarding_log WHERE order_id IN "
                + "(SELECT id FROM boarding_order WHERE customer_id IN "
                + "(SELECT id FROM customer WHERE name LIKE ?))", P + "%");
        jdbc.update("DELETE FROM boarding_order WHERE customer_id IN "
                + "(SELECT id FROM customer WHERE name LIKE ?)", P + "%");
        jdbc.update("DELETE FROM boarding_room WHERE code LIKE ?", P + "%");
        jdbc.update("DELETE FROM pet_event WHERE pet_id IN "
                + "(SELECT id FROM pet WHERE owner_id IN (SELECT id FROM customer WHERE name LIKE ?))", P + "%");
        jdbc.update("DELETE FROM pet WHERE owner_id IN (SELECT id FROM customer WHERE name LIKE ?)", P + "%");
        jdbc.update("DELETE FROM customer WHERE name LIKE ?", P + "%");
        jdbc.update("DELETE FROM product WHERE name LIKE ?", P + "%");
        jdbc.update("DELETE FROM service_beauty_item WHERE name LIKE ?", P + "%");
        jdbc.update("DELETE FROM service_category WHERE name LIKE ?", P + "%");
        jdbc.update("DELETE FROM card_type WHERE name LIKE ?", P + "%");
    }

    private void linkAgain() {
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_app_key', ?)", APP_KEY);
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_app_secret', ?)", APP_SECRET);
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_link_state', 'CONNECTED')");
        // ConfigService 缓存了「未关联」时的空值，必须让它在下一个请求里重读
        forceConfigCacheReload();
    }

    /** 解除关联走页面接口会清缓存；重新写库后同样让缓存失效（否则 isLinked 仍读到旧值） */
    private void forceConfigCacheReload() {
        // 走一次「保存门店参数」等价不了，这里直接用反射清 ConfigService 的缓存最干净
        try {
            Object configService = appContext.getBean("configService");
            java.lang.reflect.Field f = configService.getClass().getDeclaredField("cache");
            f.setAccessible(true);
            ((java.util.Map<?, ?>) f.get(configService)).clear();
        } catch (Exception e) {
            throw new IllegalStateException("清 ConfigService 缓存失败", e);
        }
    }

    private long createCustomer(String name, String phone) throws Exception {
        MvcResult r = mockMvc.perform(post("/customers/save").session(session)
                        .param("name", name).param("phone", phone))
                .andExpect(status().is3xxRedirection()).andReturn();
        assertNull(r.getFlashMap().get("errMsg"), "新增客户不应报错：" + r.getFlashMap().get("errMsg"));
        String location = r.getResponse().getRedirectedUrl();
        assertTrue(location != null && location.startsWith("/customers/"), "建档成功应跳到详情：" + location);
        return Long.parseLong(location.substring("/customers/".length()));
    }

    private String listPage() throws Exception {
        return mockMvc.perform(get("/customers").session(session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String detailPage(long customerId) throws Exception {
        return mockMvc.perform(get("/customers/" + customerId).session(session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String queuePage() throws Exception {
        return mockMvc.perform(get("/system/petstore/sync").session(session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String syncStatus(long customerId) {
        List<String> rows = jdbc.queryForList(
                "SELECT status FROM pet_store_sync WHERE customer_id = ? ORDER BY id DESC",
                String.class, customerId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Long memberIdOf(long customerId) {
        List<Long> ids = jdbc.queryForList(
                "SELECT member_id FROM pet_store_sync WHERE customer_id = ? ORDER BY id DESC",
                Long.class, customerId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    private int pendingCount() {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM pet_store_sync WHERE status = 'PENDING'", Integer.class);
        return n == null ? 0 : n;
    }

    private long insertPet(long ownerId) {
        return jdbc.queryForObject("INSERT INTO pet(owner_id, name, species, gender, is_active, created_at) "
                + "VALUES(?, ?, 'DOG', 'UNKNOWN', 1, ?) RETURNING id", Long.class, ownerId, P + "豆豆", now());
    }

    private BillForm.Item beautyItem(long cardId, long beautyItemId) {
        BillForm.Item it = new BillForm.Item();
        it.setItemType("SERVICE");
        it.setItemSource("BEAUTY");
        it.setRefId(beautyItemId);
        it.setCardId(cardId);
        it.setQty(1);
        return it;
    }

    private long settleItems(long customerId, long petId, BillForm.Item item) throws Exception {
        item.setPetId(petId);
        String json = objectMapper.writeValueAsString(java.util.Collections.singletonList(item));
        MvcResult r = mockMvc.perform(post("/bills/settle").session(session)
                        .param("customerId", String.valueOf(customerId))
                        .param("itemsJson", json)
                        .param("discountYuan", "0")
                        .param("payMethod", "CASH"))
                .andExpect(status().is3xxRedirection()).andReturn();
        assertNull(r.getFlashMap().get("errMsg"), "核销不应报错：" + r.getFlashMap().get("errMsg"));
        return Long.parseLong(r.getResponse().getRedirectedUrl().replace("/bills/", ""));
    }

    private void settle(long customerId, String payMethod) throws Exception {
        // 现金开单不收卡：直接结一笔商品单，验证断网时收银照常
        long productId = jdbc.queryForObject("INSERT INTO product(name, sale_price_cent, cost_price_cent, "
                + "stock_qty, is_active, created_at) VALUES(?, 10000, 5000, 10, 1, ?) RETURNING id",
                Long.class, P + "零售品", now());
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("itemType", "PRODUCT");
        item.put("refId", productId);
        item.put("qty", 1);
        String json = objectMapper.writeValueAsString(java.util.Collections.singletonList(item));
        MvcResult r = mockMvc.perform(post("/bills/settle").session(session)
                        .param("customerId", String.valueOf(customerId))
                        .param("itemsJson", json)
                        .param("discountYuan", "0")
                        .param("payMethod", payMethod))
                .andExpect(status().is3xxRedirection()).andReturn();
        assertNull(r.getFlashMap().get("errMsg"), "断网也要能结账：" + r.getFlashMap().get("errMsg"));
    }

    private static String now() {
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    // ==================== 桩服务：会员建档 ====================

    private static void handleMemberAssure(HttpExchange exchange) throws IOException {
        String body = readBody(exchange.getRequestBody());
        if (!GATE_OPEN) {
            // 断网：连不上 / 服务不可达。真实环境是 IO 异常或 5xx，这里用 503 表达「暂时不可用」
            respond(exchange, 503, "{\"code\":1013022031,\"msg\":\"服务暂时不可用\",\"data\":null}");
            return;
        }
        HITS.incrementAndGet();
        RECEIVED_BODIES.add(body);
        String mobile = field(body, "mobile");
        if (mobile == null || mobile.trim().isEmpty() || mobile.endsWith("000") || !mobile.matches("1\\d{10}")) {
            respond(exchange, 200, "{\"code\":1013022030,\"msg\":\"会员建档失败：手机号格式不正确\",\"data\":null}");
            return;
        }
        Long existing = MEMBERS.get(mobile);
        boolean created = existing == null;
        Long memberId = created ? MEMBERS.computeIfAbsent(mobile, key -> memberSeq.incrementAndGet())
                : existing;
        respond(exchange, 200, "{\"code\":0,\"msg\":\"\",\"data\":{\"memberId\":" + memberId
                + ",\"created\":" + created + "}}");
    }

    private static String field(String json, String name) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"" + name + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json == null ? "" : json);
        return m.find() ? m.group(1) : null;
    }

    private static String readBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[2048];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toString(StandardCharsets.UTF_8.name());
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
