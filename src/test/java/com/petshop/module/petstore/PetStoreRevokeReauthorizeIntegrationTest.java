package com.petshop.module.petstore;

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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 撤销与重新授权（ticket #32，ADR-0016 验收④与「换店重新授权」）。
 *
 * <p>要证明的四件事：</p>
 * <ol>
 *     <li><b>撤销后单店显示「需重新授权」</b>：绒宠社把 appKey 判为无效（{@code 1-013-022-011}），
 *         本机下一次握手就翻状态，页面上看得出来，并且不再当成「未关联」；</li>
 *     <li><b>撤销后新增客户照常入库但不排队</b>：本地客户档案照建、收银照走，队列里不多一条待同步；</li>
 *     <li><b>断网时已入队的记录在撤销后停下</b>：不再每 5 分钟撞一次同样的拒绝；</li>
 *     <li><b>解绑后重新授权到另一家门店</b>：新会员归口新门店，撤销前停下的旧队列不往新门店推（历史归口不变）；
 *         重新授权回同一家门店时，那一批记录会重新排队（不丢）。</li>
 * </ol>
 *
 * <p>全部从页面/HTTP 驱动。绒宠社用 JDK {@link HttpServer} 桩服务模拟，桩服务维护「当前有效凭证」：
 * 撤销就是把 {@link #VALID_KEYS} 清空，重新授权就是把新换出的凭证放进去——这样一次测试里
 * 「撤销 → 拒绝 → 重新授权 → 恢复」走的是同一套 HTTP 行为，而不是打桩改返回值。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:sqlite:./target/petstore-revoke-test.db",
        "app.data-dir=./target/petstore-revoke-data",
        "app.backup-dir=./target/petstore-revoke-data/backup",
        "app.pet-store-api.max-attempts=1",
        "app.pet-store-api.retry-backoff-ms=10",
        "app.pet-store-api.connect-timeout-ms=1000",
        "app.pet-store-api.read-timeout-ms=1500",
        "app.pet-store-api.authorize-callback-port=0"
})
@AutoConfigureMockMvc
class PetStoreRevokeReauthorizeIntegrationTest {

    private static final String TENANT_NAME = "绒宠社北京";
    /** 两家门店：A 是原来关联的，B 是解绑之后重新授权到的那家 */
    private static final long ORG_A = 137L;
    private static final String STORE_A = "宠宝之家";
    private static final long ORG_B = 138L;
    private static final String STORE_B = "多多宠物生活馆";

    private static final String P = "测撤销-";

    private static final HttpServer STUB;
    /** 桩服务认可的凭证：appKey → appSecret。撤销＝清空（旧 appKey 立即失效） */
    private static final ConcurrentHashMap<String, String> VALID_KEYS = new ConcurrentHashMap<>();
    /** 桩服务里「已签发、未兑换」的授权码：码 → 「到期时间|门店机构编号」 */
    private static final ConcurrentHashMap<String, String> ISSUED_CODES = new ConcurrentHashMap<>();
    /** 桩服务里按门店机构编号分开的「会员表」：orgId → (手机号 → 会员编号)，用来证明「归口」是哪家店 */
    private static final ConcurrentHashMap<Long, ConcurrentHashMap<String, Long>> MEMBERS =
            new ConcurrentHashMap<>();
    /** 桩服务收到的建档请求（orgId + 手机号），按顺序 */
    private static final List<String> ASSURE_HITS = Collections.synchronizedList(new ArrayList<>());
    private static final AtomicLong SEQ = new AtomicLong();

    static {
        try {
            STUB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            STUB.createContext("/open-api/pet-store/token-exchange",
                    PetStoreRevokeReauthorizeIntegrationTest::handleExchange);
            STUB.createContext("/open-api/pet-store/handshake",
                    PetStoreRevokeReauthorizeIntegrationTest::handleHandshake);
            STUB.createContext("/open-api/pet-store/member-assure",
                    PetStoreRevokeReauthorizeIntegrationTest::handleMemberAssure);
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
    private org.springframework.context.ApplicationContext appContext;

    private MockHttpSession session;

    @BeforeEach
    void setUp() throws Exception {
        VALID_KEYS.clear();
        ISSUED_CODES.clear();
        MEMBERS.clear();
        ASSURE_HITS.clear();
        cleanup();

        // 每个用例都从「A 门店已授权连上」起跑：凭证与状态走 store_config，再由页面渲染出来
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_app_key', 'app-key-A')");
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_app_secret', 'app-secret-A')");
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_link_state', 'CONNECTED')");
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_store_name', ?)", STORE_A);
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_store_org_id', ?)", String.valueOf(ORG_A));
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_tenant_name', ?)", TENANT_NAME);
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_last_detail', '')");
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_last_store_name', '')");
        VALID_KEYS.put("app-key-A", "app-secret-A");
        membersOf(ORG_A);
        membersOf(ORG_B);

        session = new MockHttpSession();
        mockMvc.perform(post("/login").session(session)
                .param("username", "admin").param("password", "123456")).andReturn();
        reloadConfig();
    }

    // ==================== 验收④：撤销后显示「需重新授权」、收银照常、不排队 ====================

    /**
     * 绒宠社撤销（桩服务里清掉凭证）→ 本机点「测试连接」→ 页面变「需重新授权」，
     * 还带着「原门店」的名字；同时收银入口照常可访问。
     */
    @Test
    void testRevoked_nextHandshake_showsReauthorizeWithStoreNameAndBusinessWorks() throws Exception {
        // 撤销前：确实连在 A 门店
        assertTrue(pageAfter(mockMvc.perform(post("/system/petstore/verify").session(session))).contains("已连接 " + STORE_A));

        // 绒宠社侧撤销：同一对 appKey 从此被拒
        VALID_KEYS.clear();

        String body = pageAfter(mockMvc.perform(post("/system/petstore/verify").session(session))
                .andExpect(redirectedUrl("/system/petstore")));

        assertTrue(headline(body).startsWith("需重新授权"), "撤销后页面应提示需重新授权，实际：" + headline(body));
        assertTrue(headline(body).contains(STORE_A), "应说明丢的是哪家门店的关联，实际：" + headline(body));
        assertTrue(body.contains("上次连接的门店：" + STORE_A), "页面上应保留上次连接的门店名");
        assertEquals("INVALID", configValue(PetStoreLinkService.K_STATE));
        assertTrue(configValue(PetStoreLinkService.K_STORE_NAME).isEmpty(), "撤销后不应再显示「已连接」的门店");

        // 收银、客户、开单入口照常
        mockMvc.perform(get("/").session(session)).andExpect(status().isOk());
        mockMvc.perform(get("/customers").session(session)).andExpect(status().isOk());
        mockMvc.perform(get("/bills/new").session(session)).andExpect(status().isOk());
    }

    /**
     * 撤销后新增客户：**照常入库**（能查到、能开单），但**不入队**——
     * 这正是验收④里「新建客户照常入库但不排队阻塞」。
     */
    @Test
    void testRevoked_newCustomerSavedLocallyButNotQueued() throws Exception {
        VALID_KEYS.clear();
        pageAfter(mockMvc.perform(post("/system/petstore/verify").session(session)));
        assertEquals("INVALID", configValue(PetStoreLinkService.K_STATE));

        long customerId = createCustomer(P + "撤销后新建", "13800138101");

        assertNotNull(jdbc.queryForObject("SELECT id FROM customer WHERE id = ?", Long.class, customerId),
                "撤销后新建客户必须照常入库");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pet_store_sync WHERE customer_id = ?",
                Integer.class, customerId), "撤销后不应再排队，避免堆出一串注定失败的记录");
        assertFalse(detailPage(customerId).contains("id=\"petStoreSync\""),
                "撤销后新建的客户不建档、也不显示建档标签");
        assertTrue(listPage().contains("撤销后新建"), "客户列表照常可搜到");
        // 收银照常：能开一笔现金单
        settle(customerId);
    }

    /** 断网期间已入队、还没发出去的那条，在凭证被撤销后停下（不再自动重试），状态是「同步失败 + 需重新授权」 */
    @Test
    void testRevoked_pendingRowsParkedAfterCredentialRejected() throws Exception {
        long c1 = createCustomer(P + "断网甲", "13800138111");
        long c2 = createCustomer(P + "断网乙", "13800138112");
        assertEquals(2, pendingCount(), "断网期间两条都应入队");

        // 绒宠社撤销，然后后台补发跑一轮：第一条被拒，第二条不该再撞一次
        VALID_KEYS.clear();
        scheduler.runOnceNow();

        for (long id : new long[]{c1, c2}) {
            PetStoreSync row = syncService.findByCustomer(id);
            assertEquals("FAILED", row.getStatus().name(), "撤销后应标成同步失败");
            assertTrue(row.getLastError() != null && row.getLastError().contains("需重新授权"),
                    "原因应指向重新授权：" + row.getLastError());
            assertNull(row.getNextRetryAt(), "不应再排下次重试（否则每 5 分钟撞一次同样的拒绝）");
        }
        assertEquals(0, ASSURE_HITS.size(), "撤销后一次建档请求都不该真的发出去");
        assertTrue(detailPage(c1).contains("绒宠社已撤销本机关联"), "详情应给出可操作的提示");
    }

    // ==================== 解绑后重新授权到另一家门店 ====================

    /**
     * 核心场景：A 门店 → 撤销 → 重新授权到 B 门店。
     *
     * <ul>
     *     <li>新凭证指向 B，页面「已连接 多多宠物生活馆」；</li>
     *     <li>撤销前停在队列里的那条（原本要归口 A）**不往 B 推**，历史归口不变；</li>
     *     <li>重新授权后新增的客户归口 B：桩服务在 B 的会员表里建了档。</li>
     * </ul>
     */
    @Test
    void testRebindToAnotherStore_newMembersBelongToNewStoreHistoryUnchanged() throws Exception {
        // 1) A 门店撤销前断网建了一个客户 → 入队
        long oldCustomer = createCustomer(P + "A店客户", "13800138121");
        assertEquals(1, pendingCount());

        // 2) 绒宠社撤销 A，后台补发把队列停下
        VALID_KEYS.clear();
        scheduler.runOnceNow();
        assertEquals("FAILED", syncService.findByCustomer(oldCustomer).getStatus().name());

        // 3) 解绑后重新授权到 B 门店（走页面上的「粘贴授权码兑换」路径）
        String code = issueCode(ORG_B);
        String body = pageAfter(mockMvc.perform(post("/system/petstore/authorize/exchange").session(session)
                .param("code", code)));
        assertTrue(body.contains("已连接 " + STORE_B), "重新授权后应显示新门店，实际：" + headline(body));
        assertEquals(String.valueOf(ORG_B), configValue(PetStoreLinkService.K_STORE_ORG_ID));
        assertEquals("CONNECTED", configValue(PetStoreLinkService.K_STATE));

        // 4) 撤销前停下的那条不往 B 推：就地作废（已忽略），桩服务一条建档请求都没收到
        PetStoreSync parked = syncService.findByCustomer(oldCustomer);
        assertEquals("IGNORED", parked.getStatus().name(), "换店后旧队列不该被当成新门店的待办");
        assertTrue(parked.getLastError() != null && parked.getLastError().contains("重新授权到了另一家门店"),
                "应留下可读的说明：" + parked.getLastError());
        assertEquals(0, ASSURE_HITS.size(), "撤销前那条不应被推到新门店");

        // 5) 重新授权后新增的客户归口 B
        long newCustomer = createCustomer(P + "B店客户", "13800138122");
        scheduler.runOnceNow();
        assertEquals("DONE", syncService.findByCustomer(newCustomer).getStatus().name(), "新客户应同步到新门店");
        assertEquals(1, ASSURE_HITS.size());
        assertTrue(ASSURE_HITS.get(0).startsWith(ORG_B + ":"), "建档请求必须带上新门店的凭证：" + ASSURE_HITS.get(0));
        assertTrue(membersOf(ORG_B).containsKey("13800138122"), "新会员应归口 B 门店");
        assertFalse(membersOf(ORG_A).containsKey("13800138122"), "不应出现在 A 门店名下");
        assertEquals(1, membersOf(ORG_B).size());
        assertTrue(membersOf(ORG_A).isEmpty(), "A 门店不应新增任何会员");
    }

    /** 重新授权回**同一家**门店：撤销期间停下的记录重新排队，跑一轮就补上，一条不丢 */
    @Test
    void testReauthorizeSameStore_rependingAndDrained() throws Exception {
        long customer = createCustomer(P + "重授权补发", "13800138131");
        VALID_KEYS.clear();
        scheduler.runOnceNow();
        assertEquals("FAILED", syncService.findByCustomer(customer).getStatus().name());

        // 重新授权回 A 门店
        String code = issueCode(ORG_A);
        pageAfter(mockMvc.perform(post("/system/petstore/authorize/exchange").session(session)
                .param("code", code)));
        assertEquals("CONNECTED", configValue(PetStoreLinkService.K_STATE));
        assertEquals("PENDING", syncService.findByCustomer(customer).getStatus().name(),
                "回到同一家门店后，停下的记录应重新排队");

        scheduler.runOnceNow();
        assertEquals("DONE", syncService.findByCustomer(customer).getStatus().name(), "应补发成功");
        assertTrue(membersOf(ORG_A).containsKey("13800138131"));
    }

    // ==================== 辅助 ====================

    /** 桩服务让 B 门店换店后旧地址依然可用：这里只维护两家门店的会员表 */
    private static ConcurrentHashMap<String, Long> membersOf(long orgId) {
        return MEMBERS.computeIfAbsent(orgId, k -> new ConcurrentHashMap<>());
    }

    private static synchronized String issueCode(long orgId) {
        String code = "code-" + SEQ.incrementAndGet();
        ISSUED_CODES.put(code, (System.currentTimeMillis() + 60_000) + "|" + orgId);
        return code;
    }

    private long createCustomer(String name, String phone) throws Exception {
        MvcResult r = mockMvc.perform(post("/customers/save").session(session)
                        .param("name", name).param("phone", phone))
                .andExpect(status().is3xxRedirection()).andReturn();
        assertNull(r.getFlashMap().get("errMsg"), "新增客户不应报错：" + r.getFlashMap().get("errMsg"));
        String location = r.getResponse().getRedirectedUrl();
        assertNotNull(location);
        return Long.parseLong(location.substring("/customers/".length()));
    }

    private void settle(long customerId) throws Exception {
        long productId = jdbc.queryForObject("INSERT INTO product(name, sale_price_cent, cost_price_cent, "
                + "stock_qty, is_active, created_at) VALUES(?, 2000, 1000, 10, 1, datetime('now','localtime')) "
                + "RETURNING id", Long.class, P + "零售品");
        String json = "[{\"itemType\":\"PRODUCT\",\"refId\":" + productId + ",\"qty\":1}]";
        MvcResult r = mockMvc.perform(post("/bills/settle").session(session)
                        .param("customerId", String.valueOf(customerId))
                        .param("itemsJson", json)
                        .param("discountYuan", "0")
                        .param("payMethod", "CASH"))
                .andExpect(status().is3xxRedirection()).andReturn();
        assertNull(r.getFlashMap().get("errMsg"), "撤销后也要能结账：" + r.getFlashMap().get("errMsg"));
    }

    private String listPage() throws Exception {
        return mockMvc.perform(get("/customers").session(session)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String detailPage(long customerId) throws Exception {
        return mockMvc.perform(get("/customers/" + customerId).session(session)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String currentPage() throws Exception {
        return mockMvc.perform(get("/system/petstore").session(session)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /** 表单提交后跟一次 302，读真正渲染出来的页面（状态行与提示语都在页面上） */
    private String pageAfter(org.springframework.test.web.servlet.ResultActions submit) throws Exception {
        MvcResult result = submit.andReturn();
        int status = result.getResponse().getStatus();
        assertTrue(status >= 300 && status < 400, "表单提交应重定向，实际 HTTP " + status);
        session.removeAttribute(org.springframework.web.servlet.DispatcherServlet.OUTPUT_FLASH_MAP_ATTRIBUTE);
        return currentPage();
    }

    private String configValue(String key) {
        return jdbc.queryForObject("SELECT v FROM store_config WHERE k = ?", String.class, key);
    }

    private int pendingCount() {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM pet_store_sync WHERE status = 'PENDING'",
                Integer.class);
        return n == null ? 0 : n;
    }

    private static String headline(String html) {
        int start = html.indexOf("id=\"linkHeadline\"");
        if (start < 0) {
            return "(没有找到状态行)";
        }
        int from = html.indexOf('>', start) + 1;
        int to = html.indexOf('<', from);
        return html.substring(from, to).trim();
    }

    /** 直接改库后要让 ConfigService 的进程内缓存失效，页面才读得到新值 */
    private void reloadConfig() {
        try {
            Object configService = appContext.getBean("configService");
            java.lang.reflect.Field f = configService.getClass().getDeclaredField("cache");
            f.setAccessible(true);
            ((java.util.Map<?, ?>) f.get(configService)).clear();
        } catch (Exception e) {
            throw new IllegalStateException("清 ConfigService 缓存失败", e);
        }
    }

    private void cleanup() {
        jdbc.update("DELETE FROM pet_store_sync WHERE customer_id IN "
                + "(SELECT id FROM customer WHERE name LIKE ?)", P + "%");
        jdbc.update("DELETE FROM bill_item WHERE bill_id IN "
                + "(SELECT id FROM bill WHERE customer_id IN (SELECT id FROM customer WHERE name LIKE ?))", P + "%");
        jdbc.update("DELETE FROM bill WHERE customer_id IN (SELECT id FROM customer WHERE name LIKE ?)", P + "%");
        jdbc.update("DELETE FROM product WHERE name LIKE ?", P + "%");
        jdbc.update("DELETE FROM customer WHERE name LIKE ?", P + "%");
    }

    // ==================== 桩服务：绒宠社 ====================

    /** 兑换凭证：码必须还在 60 秒内且只能用一次；成功即把该门店的新凭证放进有效表 */
    private static void handleExchange(HttpExchange exchange) throws IOException {
        String body = read(exchange.getRequestBody());
        String code = jsonField(body, "code");
        String issued = code == null ? null : ISSUED_CODES.remove(code);
        if (issued == null) {
            respond(exchange, 200, "{\"code\":1013022020,\"msg\":\"授权码无效或已过期，请在单店系统重新发起授权\","
                    + "\"data\":null}");
            return;
        }
        String[] parts = issued.split("\\|");
        if (Long.parseLong(parts[0]) < System.currentTimeMillis()) {
            respond(exchange, 200, "{\"code\":1013022020,\"msg\":\"授权码无效或已过期，请在单店系统重新发起授权\","
                    + "\"data\":null}");
            return;
        }
        long orgId = Long.parseLong(parts[1]);
        String appKey = "app-key-" + orgId + "-" + SEQ.incrementAndGet();
        String appSecret = "app-secret-" + orgId + "-" + SEQ.get();
        VALID_KEYS.clear();
        VALID_KEYS.put(appKey, appSecret);
        respond(exchange, 200, "{\"code\":0,\"msg\":\"\",\"data\":{\"linkId\":9,\"tenantId\":162,\"tenantName\":\""
                + TENANT_NAME + "\",\"storeOrgId\":" + orgId + ",\"storeName\":\""
                + (orgId == ORG_A ? STORE_A : STORE_B) + "\",\"appKey\":\"" + appKey + "\",\"appSecret\":\""
                + appSecret + "\",\"authorizeUserName\":\"某店长\"}}");
    }

    /** 握手：只有当前有效的 appKey 能过；其余一律「关联已撤销 / appKey 无效」 */
    private static void handleHandshake(HttpExchange exchange) throws IOException {
        String appKey = exchange.getRequestHeaders().getFirst("X-AppKey");
        if (!VALID_KEYS.containsKey(appKey)) {
            respond(exchange, 401, "{\"code\":1013022011,\"msg\":\"单店系统未关联或关联已撤销（appKey 无效），"
                    + "请重新授权\",\"data\":null}");
            return;
        }
        // 门店信息跟着凭证走：凭证是哪家门店换来的，握手就告诉你是哪家
        long orgId = appKey.contains("-138-") ? ORG_B : ORG_A;
        respond(exchange, 200, "{\"code\":0,\"msg\":\"\",\"data\":{\"tenantId\":162,\"tenantName\":\""
                + TENANT_NAME + "\",\"storeOrgId\":" + orgId + ",\"storeName\":\""
                + (orgId == ORG_A ? STORE_A : STORE_B) + "\",\"status\":0,\"linkId\":9}}");
    }

    /** 会员建档：凭证决定归口门店，会员按「门店 + 手机号」唯一 */
    private static void handleMemberAssure(HttpExchange exchange) throws IOException {
        String appKey = exchange.getRequestHeaders().getFirst("X-AppKey");
        if (!VALID_KEYS.containsKey(appKey)) {
            respond(exchange, 401, "{\"code\":1013022011,\"msg\":\"单店系统未关联或关联已撤销（appKey 无效），"
                    + "请重新授权\",\"data\":null}");
            return;
        }
        long orgId = appKey.contains("-138-") ? ORG_B : ORG_A;
        String body = read(exchange.getRequestBody());
        String mobile = jsonField(body, "mobile");
        ASSURE_HITS.add(orgId + ":" + mobile);
        ConcurrentHashMap<String, Long> members = membersOf(orgId);
        Long existing = members.get(mobile);
        boolean created = existing == null;
        Long memberId = created ? members.computeIfAbsent(mobile, k -> 10_000L + SEQ.incrementAndGet()) : existing;
        respond(exchange, 200, "{\"code\":0,\"msg\":\"\",\"data\":{\"memberId\":" + memberId
                + ",\"created\":" + created + "}}");
    }

    private static String jsonField(String json, String name) {
        if (json == null) {
            return null;
        }
        int idx = json.indexOf("\"" + name + "\"");
        if (idx < 0) {
            return null;
        }
        int colon = json.indexOf(':', idx);
        int first = json.indexOf('"', colon);
        int second = json.indexOf('"', first + 1);
        return first < 0 || second < 0 ? null : json.substring(first + 1, second);
    }

    private static String read(InputStream in) throws IOException {
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = stream.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        }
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
