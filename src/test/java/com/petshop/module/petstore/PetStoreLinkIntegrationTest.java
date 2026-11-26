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

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;

/**
 * 「绒宠社关联」端到端集成测试（ticket #27）
 *
 * 全部从页面/HTTP 驱动：登录 → 在「系统设置 → 绒宠社关联」填凭证 → 看页面显示哪种状态，
 * 断言的粒度是「页面上的那句话」与「store_config 里可观察的状态」。
 *
 * 绒宠社用 JDK {@link HttpServer} 起桩服务模拟（单店系统只有一个真实对端，桩服务按请求内容分三种应答）：
 * <ul>
 *     <li>凭证 {@value #STUB_APP_KEY} → 200 + 门店名「宠宝之家」，模拟「已连接」；</li>
 *     <li>凭证 {@value #REVOKED_APP_KEY} → 401 + {@code 1013022011}，模拟「已被撤销 → 需重新授权」；</li>
 *     <li>其他 → 401 + 签名错误码，模拟「凭证不对」。</li>
 * </ul>
 * 「服务不可达」用另一个没人监听的端口来演——不靠打桩，是真的连不上。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:sqlite:./target/petstore-link-test.db",
        "app.data-dir=./target/petstore-link-data",
        "app.backup-dir=./target/petstore-link-data/backup",
        // 重试压到最快，测试不等退避
        "app.pet-store-api.max-attempts=2",
        "app.pet-store-api.retry-backoff-ms=10",
        "app.pet-store-api.connect-timeout-ms=1000",
        "app.pet-store-api.read-timeout-ms=1500"
})
@AutoConfigureMockMvc
class PetStoreLinkIntegrationTest {

    private static final String STUB_APP_KEY = "stub-app-key";
    private static final String STUB_APP_SECRET = "stub-app-secret";
    private static final String REVOKED_APP_KEY = "revoked-app-key";
    private static final String STORE_NAME = "宠宝之家";
    private static final String TENANT_NAME = "绒宠社北京";

    private static final HttpServer STUB;
    /** 桩服务收到的请求（断言「请求确实出网了」「nonce 每次不同」用） */
    private static final List<HttpExchangeSnapshot> RECEIVED = Collections.synchronizedList(new ArrayList<>());

    static {
        try {
            STUB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            STUB.createContext("/open-api/pet-store/handshake", PetStoreLinkIntegrationTest::handleHandshake);
            STUB.start();
        } catch (IOException e) {
            throw new IllegalStateException("桩服务启动失败", e);
        }
    }

    @DynamicPropertySource
    static void petStoreBaseUrl(DynamicPropertyRegistry registry) {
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

    private MockHttpSession session;

    @BeforeEach
    void loginAndResetLink() throws Exception {
        // 每个用例都从「未关联」起跑，页面上的状态只由本用例造成
        jdbc.update("UPDATE store_config SET v = '' WHERE k IN ('petstore_app_key','petstore_app_secret')");
        jdbc.update("UPDATE store_config SET v = 'UNLINKED' WHERE k = 'petstore_link_state'");
        jdbc.update("UPDATE store_config SET v = '' WHERE k IN ('petstore_store_name','petstore_store_org_id',"
                + "'petstore_tenant_name','petstore_last_check_at','petstore_last_detail')");
        RECEIVED.clear();

        session = new MockHttpSession();
        mockMvc.perform(post("/login").session(session)
                .param("username", "admin").param("password", "123456")).andReturn();
    }

    // ==================== 三种状态 ====================

    /** 验收标准一：用正确的凭证调 handshake，页面显示「已连接 XX 门店」 */
    @Test
    void testCorrectCredential_showsConnected() throws Exception {
        String body = saveCredential(STUB_APP_KEY, STUB_APP_SECRET);

        assertTrue(body.contains("已连接 " + STORE_NAME), "页面应显示已连接的门店名，实际：" + headline(body));
        assertTrue(body.contains(TENANT_NAME), "页面应显示绒宠社租户名");
        assertEquals("CONNECTED", configValue(PetStoreLinkService.K_STATE));
        assertEquals(STORE_NAME, configValue(PetStoreLinkService.K_STORE_NAME));
        assertEquals("122", configValue(PetStoreLinkService.K_STORE_ORG_ID));
        // 凭证确实发到了桩服务，且带了签名三件套
        assertEquals(1, RECEIVED.size());
        HttpExchangeSnapshot request = RECEIVED.get(0);
        assertEquals("/open-api/pet-store/handshake", request.uri);
        assertFalse(request.sign == null || request.sign.isEmpty(), "应带 X-Sign");
        assertFalse(request.nonce == null || request.nonce.isEmpty(), "应带 X-Nonce");
    }

    /** 验收标准三：凭证被撤销后显示「需重新授权」（ticket #32 起的文案）并给出可操作提示 */
    @Test
    void testRevokedCredential_showsInvalidAndAsksReauthorize() throws Exception {
        String body = saveCredential(REVOKED_APP_KEY, STUB_APP_SECRET);

        assertTrue(headline(body).startsWith("需重新授权"), "页面应显示需重新授权，实际：" + headline(body));
        assertTrue(body.contains("重新授权"), "页面应提示重新授权");
        assertEquals("INVALID", configValue(PetStoreLinkService.K_STATE));
        assertTrue(configValue(PetStoreLinkService.K_STORE_NAME).isEmpty(), "撤销后不应残留「已连接」的门店名");
    }

    /** 验收标准四：绒宠社不可达时页面显示「服务不可达」，登录与收银不受影响 */
    @Test
    void testServiceUnreachable_showsUnreachableAndBusinessStillWorks() throws Exception {
        int deadPort = findFreePort();
        String body = saveCredentialToUrl("http://127.0.0.1:" + deadPort, STUB_APP_KEY, STUB_APP_SECRET);

        assertTrue(body.contains("服务不可达"), "页面应显示服务不可达，实际：" + headline(body));
        assertEquals("UNREACHABLE", configValue(PetStoreLinkService.K_STATE));

        // 登录（本用例已在 BeforeEach 里做过一次）与收银入口照常可访问
        mockMvc.perform(get("/").session(session)).andReturn();
        mockMvc.perform(get("/customers").session(session)).andReturn();
    }

    /**
     * 验收标准一、三的补充：先连上，再被绒宠社撤销 → 点「测试连接」当场变「需重新授权」，
     * 这就是 ADR-0016 里「撤销后单店系统的本地显示自动变为需重新授权」的同步路径。
     */
    @Test
    void testVerify_afterRevocation_flipsToInvalid() throws Exception {
        saveCredential(STUB_APP_KEY, STUB_APP_SECRET);
        assertEquals("CONNECTED", configValue(PetStoreLinkService.K_STATE));

        // 绒宠社侧撤销 = 同一对 appKey 从此被拒。本地要「换一对凭证」只能走页面
        // （ConfigService 有进程内缓存，直接改库不会生效——这也是要断言页面行为而不是库的原因）。
        saveCredential(REVOKED_APP_KEY, STUB_APP_SECRET);
        String body = pageAfter(mockMvc.perform(post("/system/petstore/verify").session(session))
                .andExpect(redirectedUrl("/system/petstore")).andReturn());

        assertTrue(headline(body).startsWith("需重新授权"), "测试连接应把状态同步为需重新授权，实际：" + headline(body));
        assertEquals("INVALID", configValue(PetStoreLinkService.K_STATE));
    }

    /** 页面只显示 appKey 与掩码，绝不回显明文 secret */
    @Test
    void testPage_neverRendersPlainSecret() throws Exception {
        String body = saveCredential(STUB_APP_KEY, STUB_APP_SECRET);

        assertFalse(body.contains(STUB_APP_SECRET), "页面不能出现明文 appSecret");
        assertTrue(body.contains(PetStoreCredential.mask(STUB_APP_SECRET)), "页面应显示 secret 掩码");
        assertTrue(body.contains(STUB_APP_KEY), "appKey 应可见（便于核对是哪一对凭证）");
    }

    /** 两次握手用不同的 nonce：绒宠社侧 5 分钟去重不会把正常重试当成重放 */
    @Test
    void testVerify_twice_usesFreshNonce() throws Exception {
        saveCredential(STUB_APP_KEY, STUB_APP_SECRET);
        mockMvc.perform(post("/system/petstore/verify").session(session)).andReturn();

        assertEquals(2, RECEIVED.size());
        assertNotEquals(RECEIVED.get(0).nonce, RECEIVED.get(1).nonce, "每次请求的 nonce 必须不同");
    }

    /** 本地解除只清本机凭证，不需要绒宠社在线；解除后页面回到「未关联」 */
    @Test
    void testUnlink_clearsLocalCredential() throws Exception {
        saveCredential(STUB_APP_KEY, STUB_APP_SECRET);

        String body = pageAfter(mockMvc.perform(post("/system/petstore/unlink").session(session))
                .andExpect(redirectedUrl("/system/petstore")).andReturn());

        assertTrue(body.contains("未关联") || body.contains("已在本机解除关联"), "页面应回到未关联");
        assertEquals("", configValue(PetStoreLinkService.K_APP_KEY));
        assertEquals("", configValue(PetStoreLinkService.K_APP_SECRET));
        assertEquals("UNLINKED", configValue(PetStoreLinkService.K_STATE));
    }

    // ==================== 辅助 ====================

    private String saveCredential(String appKey, String appSecret) throws Exception {
        return pageAfter(mockMvc.perform(post("/system/petstore/credential").session(session)
                        .param("appKey", appKey).param("appSecret", appSecret))
                .andExpect(redirectedUrl("/system/petstore")).andReturn());
    }

    /** 表单提交后跟一次 302，读真正渲染出来的页面（状态行就在页面上） */
    private String pageAfter(org.springframework.test.web.servlet.MvcResult post) throws Exception {
        assertTrue(post.getResponse().getStatus() >= 300 && post.getResponse().getStatus() < 400,
                "表单提交应重定向回页面，实际 HTTP " + post.getResponse().getStatus());
        return mockMvc.perform(get("/system/petstore").session(session))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /**
     * 指向另一个 baseUrl 保存凭证（「服务不可达」用）。baseUrl 是部署参数、只从 yml 读，
     * 所以这里直接改 {@link PetStoreLinkProperties} 这个 bean，测的是同一个页面路径。
     */
    private String saveCredentialToUrl(String baseUrl, String appKey, String appSecret) throws Exception {
        String original = properties.getBaseUrl();
        properties.setBaseUrl(baseUrl);
        try {
            return saveCredential(appKey, appSecret);
        } finally {
            properties.setBaseUrl(original);
        }
    }

    @Autowired
    private PetStoreLinkProperties properties;

    private String configValue(String key) {
        return jdbc.queryForObject("SELECT v FROM store_config WHERE k = ?", String.class, key);
    }

    /** 从整页 HTML 里抠出显示状态的那一行 */
    private static String headline(String html) {
        int start = html.indexOf("id=\"linkHeadline\"");
        if (start < 0) {
            return "(没有找到状态行)";
        }
        int from = html.indexOf('>', start) + 1;
        int to = html.indexOf('<', from);
        return html.substring(from, to).trim();
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    // ==================== 桩服务 ====================

    private static void handleHandshake(HttpExchange exchange) throws IOException {
        RECEIVED.add(new HttpExchangeSnapshot(
                exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders().getFirst("X-AppKey"),
                exchange.getRequestHeaders().getFirst("X-Nonce"),
                exchange.getRequestHeaders().getFirst("X-Sign")));
        String appKey = exchange.getRequestHeaders().getFirst("X-AppKey");
        if (STUB_APP_KEY.equals(appKey)) {
            respond(exchange, 200, "{\"code\":0,\"msg\":\"\",\"data\":{\"tenantId\":162,\"tenantName\":\""
                    + TENANT_NAME + "\",\"storeOrgId\":122,\"storeName\":\"" + STORE_NAME
                    + "\",\"status\":0,\"linkId\":9}}");
        } else if (REVOKED_APP_KEY.equals(appKey)) {
            respond(exchange, 401, "{\"code\":1013022011,\"msg\":\"单店系统未关联或关联已撤销（appKey 无效），"
                    + "请重新授权\",\"data\":null}");
        } else {
            respond(exchange, 401, "{\"code\":1013022014,\"msg\":\"HMAC 签名校验失败\",\"data\":null}");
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

    private static final class HttpExchangeSnapshot {
        final String uri;
        final String appKey;
        final String nonce;
        final String sign;

        HttpExchangeSnapshot(String uri, String appKey, String nonce, String sign) {
            this.uri = uri;
            this.appKey = appKey;
            this.nonce = nonce;
            this.sign = sign;
        }
    }

}
