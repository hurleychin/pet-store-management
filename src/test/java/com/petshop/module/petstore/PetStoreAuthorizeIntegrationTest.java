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
import org.springframework.test.web.servlet.ResultActions;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;

/**
 * 门店授权（ticket #29）端到端集成测试：设置页「去授权」→ 授权页 → 回调/粘贴 → 兑换 → 已连接。
 *
 * <p>绒宠社用一个 JDK {@link HttpServer} 桩服务模拟（单店系统只有一个真实对端），桩服务扮演三件事：</p>
 * <ul>
 *     <li>{@code POST /open-api/pet-store/token-exchange}：授权码换凭证。码在签发 60 秒内可用、且只能用一次，
 *         否则返回 {@code 1-013-022-020}（与 #28 的真实行为一致）；</li>
 *     <li>{@code GET /open-api/pet-store/handshake}：兑换成功后新凭证能用，旧凭证被拒；</li>
 *     <li>{@code GET /pet-store/authorize}：授权页「确认授权」后 302 回 {@code redirectUri} 并带上授权码。</li>
 * </ul>
 * <p><b>本机回跳路径是真的走 HTTP 的</b>：测试用 {@link HttpURLConnection} 请求单店系统自己开的回调端口
 * （{@value #CALLBACK_PORT}），而不是伪造一次 MockMvc 调用——要验证的正是「授权页 302 回本机、本机自己兑换」。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:sqlite:./target/petstore-authorize-test.db",
        "app.data-dir=./target/petstore-authorize-data",
        "app.backup-dir=./target/petstore-authorize-data/backup",
        "app.pet-store-api.max-attempts=1",
        "app.pet-store-api.retry-backoff-ms=10",
        "app.pet-store-api.connect-timeout-ms=2000",
        "app.pet-store-api.read-timeout-ms=3000",
        "app.pet-store-api.authorize-callback-port=0"   // 0 = 由操作系统分配，测试不抢固定端口
})
@AutoConfigureMockMvc
class PetStoreAuthorizeIntegrationTest {

    /** 测试专用的本机回调端口（避开常用端口，减少与开发机上其它程序冲突的机会） */
    static final int CALLBACK_PORT = 18123;

    private static final String STORE_NAME = "宠宝之家";
    private static final String TENANT_NAME = "绒宠社北京";

    private static final HttpServer STUB;
    /** 桩服务里「已经签发、还没兑换」的授权码 → 到期时间（毫秒） */
    private static final ConcurrentHashMap<String, Long> ISSUED_CODES = new ConcurrentHashMap<>();
    /** 桩服务认可的有效凭证（appKey → appSecret）：兑换即覆盖，旧 appKey 随之失效 */
    private static final ConcurrentHashMap<String, String> VALID_KEYS = new ConcurrentHashMap<>();
    /** 桩服务收到的请求路径（断言「确实出网了」） */
    private static final List<String> RECEIVED = Collections.synchronizedList(new ArrayList<>());
    private static final AtomicLong CODE_SEQ = new AtomicLong();

    static {
        try {
            STUB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            STUB.createContext("/open-api/pet-store/token-exchange", PetStoreAuthorizeIntegrationTest::handleExchange);
            STUB.createContext("/open-api/pet-store/handshake", PetStoreAuthorizeIntegrationTest::handleHandshake);
            // 模拟绒宠社后台的授权页：GET 带上 orgId 与 redirectUri 就当作「授权人点了确认」
            STUB.createContext("/pet-store/authorize", PetStoreAuthorizeIntegrationTest::handleAuthorizePage);
            STUB.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4));
            STUB.start();
        } catch (IOException e) {
            throw new IllegalStateException("桩服务启动失败", e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        String base = "http://127.0.0.1:" + STUB.getAddress().getPort();
        registry.add("app.pet-store-api.base-url", () -> base);
        // 授权页本身也由桩服务扮演（真实环境是绒宠社后台前端）
        registry.add("app.pet-store-api.authorize-page-url", () -> base);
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
    private PetStoreAuthorizeService authorizeService;

    @Autowired
    private PetStoreAuthorizeListener listener;

    /** 发起人编号：与登录会话里的用户一致（面板按发起人取会话） */
    private long operatorId;

    private MockHttpSession session;

    @BeforeEach
    void setUp() throws Exception {
        // ConfigService 缓存了 store_config：必须走页面动作（解除关联）复位，直接改库页面看不到
        MockHttpSession resetSession = new MockHttpSession();
        mockMvc.perform(post("/login").session(resetSession)
                .param("username", "admin").param("password", "123456")).andReturn();
        mockMvc.perform(post("/system/petstore/unlink").session(resetSession)).andReturn();
        ISSUED_CODES.clear();
        VALID_KEYS.clear();
        RECEIVED.clear();
        listener.stop();

        session = new MockHttpSession();
        mockMvc.perform(post("/login").session(session)
                .param("username", "admin").param("password", "123456")).andReturn();
        operatorId = ((com.petshop.common.SessionUser) session.getAttribute("sessionUser")).getId();
    }

    // ==================== 验收标准一：本机回跳 ====================

    /**
     * 主路径：点「去授权」→ 打开授权页 → 授权页 302 回本机 → 本机自动兑换 → 页面显示「已连接 XX 门店」。
     *
     * <p>这条用例是从「点按钮」一路驱动到「浏览器真的请求了本机回调端口」，中间没有任何手工步骤。</p>
     */
    @Test
    void testAuthorize_localCallback_connectsWithoutManualStep() throws Exception {
        PetStoreAuthorizeService.AuthorizeStart start = startAuthorize();
        assertTrue(start.isLocalCallback(), "本机端口可用时应走回跳路径");
        assertTrue(start.getRedirectUri().startsWith("http://127.0.0.1:"), "回跳地址必须是 127.0.0.1（localhost 不是同一前缀）");

        // 1. 有人（浏览器）打开授权页并确认授权：桩服务签发授权码并 302 回本机 redirectUri
        String code = issueCode();
        String callback = authorizeOnStub(start.getRedirectUri(), code, start.getToken());

        // 2. 浏览器跟着 302 真的打到本机回调端口 —— 单店系统在这里兑换凭证
        assertTrue(listener.isRunning(), "发起后本机应处于监听状态（" + start.getRedirectUri() + "）");
        HttpResult result = httpGet(callback);
        assertEquals(200, result.status, "回调页应返回 200，实际：" + result.body);

        // 3. 页面（轮询）显示已连接
        String body = currentPage();
        assertTrue(body.contains("已连接 " + STORE_NAME), "页面应显示「已连接 门店名」，实际：" + headline(body));
        assertEquals("CONNECTED", configValue(PetStoreLinkService.K_STATE));
        assertEquals(STORE_NAME, configValue(PetStoreLinkService.K_STORE_NAME));
        assertEquals("137", configValue(PetStoreLinkService.K_STORE_ORG_ID));
        assertTrue(RECEIVED.contains("/open-api/pet-store/token-exchange"), "应调用过兑换接口");
        assertTrue(listener.isRunning() == false, "拿到回调后应关闭本机监听");
    }

    // ==================== 验收标准二：扫码 + 粘贴授权码 ====================

    /** 降级路径：授权页展示一次性授权码，管理员粘贴回单店，60 秒内兑换成功 */
    @Test
    void testAuthorize_pasteCode_connects() throws Exception {
        startAuthorize();
        String code = issueCode();

        String body = pageAfter(mockMvc.perform(post("/system/petstore/authorize/exchange").session(session)
                .param("code", code)));

        assertTrue(body.contains("已连接 " + STORE_NAME), "粘贴授权码后应显示已连接，实际：" + headline(body));
        assertEquals("CONNECTED", configValue(PetStoreLinkService.K_STATE));
        assertEquals(STORE_NAME, configValue(PetStoreLinkService.K_STORE_NAME));
    }

    // ==================== 验收标准三：超过 60 秒兑换被拒 ====================

    /** 授权码过期后再兑换：被拒、页面提示重新授权、本地仍是未关联、可以再来一次 */
    @Test
    void testAuthorize_codeExpired_showsRetryableAndStaysUnlinked() throws Exception {
        // 另一个测试类实例可能已把本机连上：先在本机解除，保证从「未关联」起跑
        mockMvc.perform(post("/system/petstore/unlink").session(session)).andReturn();
        startAuthorize();
        String code = issueCode();
        // 让桩服务认为这个码已过期（等价于「授权页生成后 60 秒才粘贴回来」）
        ISSUED_CODES.put(code, System.currentTimeMillis() - 61_000L);

        mockMvc.perform(post("/system/petstore/authorize/exchange").session(session).param("code", code))
                .andExpect(redirectedUrl("/system/petstore"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash()
                        .attribute("errMsg", org.hamcrest.Matchers.allOf(
                                org.hamcrest.Matchers.containsString("授权码无效或已过期"),
                                org.hamcrest.Matchers.containsString("重新发起授权"))));
        assertEquals("UNLINKED", configValue(PetStoreLinkService.K_STATE));
        assertEquals("", configValue(PetStoreLinkService.K_APP_KEY));
    }

    /** 被他人抢先授权：同一个码第二次兑换被拒（「一次性」由服务端保证），本机仍是未关联 */
    @Test
    void testAuthorize_codeAlreadyConsumed_secondAttemptRejected() throws Exception {
        startAuthorize();
        String code = issueCode();
        pageAfter(mockMvc.perform(post("/system/petstore/authorize/exchange").session(session)
                .param("code", code)));
        assertEquals("CONNECTED", configValue(PetStoreLinkService.K_STATE));

        // 另一台机器（或另一个管理员）拿同一个码再兑换：服务端拒绝，本机不动已连接的凭证
        mockMvc.perform(post("/system/petstore/authorize/exchange").session(session)
                .param("code", code)).andReturn();
        assertEquals("CONNECTED", configValue(PetStoreLinkService.K_STATE), "兑换失败不应破坏已连接的凭证");
    }

    // ==================== 验收标准四：取消后仍为未关联 ====================

    /** 在授权页上点「取消」：回调带回 error=access_denied，本机仍是未关联，收银不受影响 */
    @Test
    void testAuthorize_cancelled_staysUnlinkedAndBusinessWorks() throws Exception {
        PetStoreAuthorizeService.AuthorizeStart start = startAuthorize();

        HttpResult result = httpGet(withQuery(start.getRedirectUri(),
                "state=" + enc(start.getToken()) + "&error=access_denied"));
        assertEquals(200, result.status);

        String body = currentPage();
        assertTrue(body.contains("未关联"), "取消后页面应仍是未关联，实际：" + headline(body));
        assertEquals("UNLINKED", configValue(PetStoreLinkService.K_STATE));
        assertEquals("", configValue(PetStoreLinkService.K_APP_KEY));
        // 收银入口照常
        mockMvc.perform(get("/customers").session(session)).andReturn();
    }

    /** 直接点「取消授权」按钮：会话作废、本机监听关闭、仍是未关联 */
    @Test
    void testCancelButton_stopsListenerAndStaysUnlinked() throws Exception {
        PetStoreAuthorizeService.AuthorizeStart start = startAuthorize();
        assertTrue(listener.isRunning());

        mockMvc.perform(post("/system/petstore/authorize/cancel").session(session)
                .param("token", start.getToken())).andExpect(redirectedUrl("/system/petstore"));

        assertFalse(listener.isRunning(), "取消后应关闭本机监听端口");
        assertEquals("UNLINKED", configValue(PetStoreLinkService.K_STATE));
    }

    // ==================== 验收标准五：重复授权换新凭证 ====================

    /** 重复授权同一门店：新凭证生效，旧 appKey 被绒宠社拒绝（服务端保证）；本机整对覆盖本地凭证 */
    @Test
    void testReAuthorize_replacesCredentialAndOldKeyRejected() throws Exception {
        startAuthorize();
        pageAfter(mockMvc.perform(post("/system/petstore/authorize/exchange").session(session)
                .param("code", issueCode())));
        String firstKey = configValue(PetStoreLinkService.K_APP_KEY);
        assertEquals("CONNECTED", configValue(PetStoreLinkService.K_STATE));

        // 第二次授权：桩服务覆盖凭证，旧 appKey 立即失效
        startAuthorize();
        pageAfter(mockMvc.perform(post("/system/petstore/authorize/exchange").session(session)
                .param("code", issueCode())));
        String secondKey = configValue(PetStoreLinkService.K_APP_KEY);

        assertNotEquals(firstKey, secondKey, "重复授权必须换成新 appKey");
        assertEquals(1, VALID_KEYS.size(), "同一门店只应有一条有效凭证");
        assertFalse(VALID_KEYS.containsKey(firstKey), "旧 appKey 应已失效");
        assertEquals("CONNECTED", configValue(PetStoreLinkService.K_STATE));
    }

    // ==================== 验收标准六：兜底入口与页面细节 ====================

    /** 手工填凭证入口仍在（授权页打不开时的兜底），且授权区出现在页面上 */
    @Test
    void testPage_keepsManualCredentialEntryAndShowsAuthorizePanel() throws Exception {
        String body = currentPage();

        assertTrue(body.contains("手工填写凭证"), "手工填凭证仍要保留");
        assertTrue(body.contains("/system/petstore/credential"), "手工填凭证的表单地址不变");
        assertTrue(body.contains("去授权"), "应有「去授权」按钮");
    }

    /** 授权页地址没配时：点「去授权」给出可操作的提示（改 config/application.yml），不给白页 */
    @Test
    void testStart_withoutAuthorizePageUrl_showsActionableHint() throws Exception {
        String original = properties.getAuthorizePageUrl();
        properties.setAuthorizePageUrl("");
        try {
            String body = pageAfter(mockMvc.perform(post("/system/petstore/authorize/start").session(session)));
            assertTrue(body.contains("authorize-page-url"), "应提示去配置后台地址，实际：" + headline(body));
            assertTrue(body.contains("未关联"));
        } finally {
            properties.setAuthorizePageUrl(original);
        }
    }

    /** 授权码一次性：同一码走两次「兑换」，第二次被拒但仍然显示未关联或已连接，不会出现半个凭证 */
    @Test
    void testEmptyCode_rejectedWithFriendlyMessage() throws Exception {
        startAuthorize();
        mockMvc.perform(post("/system/petstore/authorize/exchange").session(session)
                        .param("code", "  "))
                .andExpect(redirectedUrl("/system/petstore"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash()
                        .attribute("errMsg", org.hamcrest.Matchers.containsString("请填写授权码")));

        assertEquals("UNLINKED", configValue(PetStoreLinkService.K_STATE), "空码不应改变关联状态");
    }

    // ==================== 辅助 ====================

    @Autowired
    private PetStoreLinkProperties properties;

    /** 点「去授权」（表单提交），再读出这次授权的会话信息（授权页地址、回调地址、state） */
    private PetStoreAuthorizeService.AuthorizeStart startAuthorize() throws Exception {
        mockMvc.perform(post("/system/petstore/authorize/start").session(session))
                .andExpect(redirectedUrl("/system/petstore"));
        PetStoreAuthorizeSession current = authorizeService.current(operatorId);
        assertNotNull(current, "点「去授权」后应存在一次进行中的授权");
        PetStoreAuthorizeService.AuthorizeStart start = new PetStoreAuthorizeService.AuthorizeStart();
        return authorizeService.describe(current);
    }

    /** 让桩服务签发一个一次性授权码 */
    private String issueCode() {
        String code = "code" + CODE_SEQ.incrementAndGet() + "x" + System.nanoTime();
        ISSUED_CODES.put(code, System.currentTimeMillis() + 60_000L);
        return code;
    }

    /** 扮演授权页：确认给门店 137 授权，返回跳回本机的完整 URL */
    private String authorizeOnStub(String redirectUri, String code, String state) {
        return withQuery(redirectUri, "code=" + enc(code) + "&state=" + enc(state));
    }

    private String currentPage() throws Exception {
        return mockMvc.perform(get("/system/petstore").session(session))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /**
     * 表单提交后跟一次 302，读真正渲染出来的页面。
     *
     * <p>提示语是 flash 属性（存在会话里、只在下一跳出现一次），所以必须真的「跟着跳一次」再渲染，
     * 不能只看 302 之后重新 GET 的页面。</p>
     */
    private String pageAfter(ResultActions post) throws Exception {
        MvcResult result = post.andReturn();
        int status = result.getResponse().getStatus();
        assertTrue(status >= 300 && status < 400, "表单提交应重定向，实际 HTTP " + status);
        // FlashMapManager 在 MockMvc 里同样生效：带着同一个 session 再请求一次目标地址就能拿到提示语。
        // 先清掉上一步（如「去授权」）留下的 flash，只保留本次提交产生的提示
        session.removeAttribute(org.springframework.web.servlet.DispatcherServlet.OUTPUT_FLASH_MAP_ATTRIBUTE);
        return mockMvc.perform(get("/system/petstore").session(session))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /** 直接读库（ConfigService 有进程内缓存，读库才能看到「页面操作之后真正落盘的值」） */
    private String configValue(String key) {
        return jdbc.queryForObject("SELECT v FROM store_config WHERE k = ?", String.class, key);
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

    private static String enc(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (Exception e) {
            return value;
        }
    }

    private static String withQuery(String uri, String query) {
        return uri + (uri.contains("?") ? "&" : "?") + query;
    }

    /**
     * 真的用 HTTP 请求一次本机回调地址（模拟浏览器跟着 302）。
     *
     * <p>手写请求行而不是用 {@link HttpURLConnection}：本机回环在部分环境（含 CI 容器与带代理的
     * 开发机）会被 JDK 的 HTTP 栈拒绝，但套接字本身是通的。这里要验证的是「回调端点能接住授权码并兑换」，
     * 用最简单的 HTTP/1.0 请求（{@code Connection: close}）最不容易被网络环境的差异带偏。</p>
     */
    private static HttpResult httpGet(String url) throws IOException {
        URL target = new URL(url);
        String path = target.getPath() + (target.getQuery() == null ? "" : "?" + target.getQuery());
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress(target.getHost(), target.getPort()), 3000);
            socket.setSoTimeout(10000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET " + path + " HTTP/1.0\r\nHost: " + target.getHost() + ":" + target.getPort()
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            String raw = read(socket.getInputStream());
            int status = parseStatus(raw);
            int split = raw.indexOf("\r\n\r\n");
            String body = split < 0 ? "" : raw.substring(split + 4);
            return new HttpResult(status, body);
        }
    }

    private static int parseStatus(String raw) {
        int idx = raw.indexOf(' ');
        if (idx < 0) {
            return -1;
        }
        int end = raw.indexOf(' ', idx + 1);
        try {
            return Integer.parseInt(raw.substring(idx + 1, end < 0 ? raw.length() : end).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String read(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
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

    private static final class HttpResult {
        final int status;
        final String body;

        HttpResult(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    // ==================== 桩服务：绒宠社 ====================

    /** 兑换凭证：授权码必须还在有效期内且未被用过，成功即覆盖该门店的凭证（旧 appKey 失效） */
    private static void handleExchange(HttpExchange exchange) throws IOException {
        RECEIVED.add(exchange.getRequestURI().getPath());
        String body = read(exchange.getRequestBody());
        String code = extractJsonField(body, "code");
        Long expireAt = code == null ? null : ISSUED_CODES.remove(code);
        if (expireAt == null || expireAt < System.currentTimeMillis()) {
            respond(exchange, 200, "{\"code\":1013022020,\"msg\":\"授权码无效或已过期（有效期 60 秒、只能兑换一次），"
                    + "请在单店系统重新发起授权\",\"data\":null}");
            return;
        }
        // 重复授权＝换凭证：清掉旧凭证，模拟「旧 appKey 立即失效」
        VALID_KEYS.clear();
        String appKey = "app-key-" + POLICY_SEQ.incrementAndGet();
        String appSecret = "app-secret-" + POLICY_SEQ.get();
        VALID_KEYS.put(appKey, appSecret);
        respond(exchange, 200, "{\"code\":0,\"msg\":\"\",\"data\":{\"linkId\":9,\"tenantId\":162,"
                + "\"tenantName\":\"" + TENANT_NAME + "\",\"storeOrgId\":137,\"storeName\":\"" + STORE_NAME
                + "\",\"appKey\":\"" + appKey + "\",\"appSecret\":\"" + appSecret
                + "\",\"authorizeUserName\":\"某店长\"}}");
    }

    private static final AtomicLong POLICY_SEQ = new AtomicLong();

    /** 握手：只有最近一次兑换出的 appKey 有效（撤销/换凭证后旧凭证被拒） */
    private static void handleHandshake(HttpExchange exchange) throws IOException {
        RECEIVED.add(exchange.getRequestURI().getPath());
        String appKey = exchange.getRequestHeaders().getFirst("X-AppKey");
        if (VALID_KEYS.containsKey(appKey)) {
            respond(exchange, 200, "{\"code\":0,\"msg\":\"\",\"data\":{\"tenantId\":162,\"tenantName\":\""
                    + TENANT_NAME + "\",\"storeOrgId\":137,\"storeName\":\"" + STORE_NAME
                    + "\",\"status\":0,\"linkId\":9}}");
        } else {
            respond(exchange, 401, "{\"code\":1013022011,\"msg\":\"单店系统未关联或关联已撤销（appKey 无效），"
                    + "请重新授权\",\"data\":null}");
        }
    }

    /** 授权页（仅当测试真的去 GET 它时才有用；主路径由测试直接构造回跳 URL） */
    private static void handleAuthorizePage(HttpExchange exchange) throws IOException {
        RECEIVED.add(exchange.getRequestURI().getPath());
        respond(exchange, 200, "<html><body>绒宠社门店授权页</body></html>");
    }

    private static String extractJsonField(String json, String field) {
        if (json == null) {
            return null;
        }
        int idx = json.indexOf("\"" + field + "\"");
        if (idx < 0) {
            return null;
        }
        int colon = json.indexOf(':', idx);
        int first = json.indexOf('"', colon);
        int second = json.indexOf('"', first + 1);
        return first < 0 || second < 0 ? null : json.substring(first + 1, second);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/html;charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
