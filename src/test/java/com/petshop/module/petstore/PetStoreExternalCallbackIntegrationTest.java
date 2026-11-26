package com.petshop.module.petstore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 外网回跳（演示环境）：配置了 {@code app.pet-store-api.authorize-callback-base-url} 时，
 * 授权页回跳的是「反向代理到单店」的公网地址，而不是本机 127.0.0.1 端口。
 *
 * <p>背景：演示时单店部署在服务器（如 store.rongchongshe.cn → :8090），浏览器在另一台机器上，
 * 回跳 127.0.0.1 会落到浏览器自己的机器，本机回跳必然收不到。正式门店仍是本机回跳（ADR-0016），
 * 所以这里只验证「配置生效 / 不配置时行为不变 / 回调端点不需要登录」三点，不重跑整条兑换流程。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:sqlite:./target/petstore-external-callback-test.db",
        "app.data-dir=./target/petstore-external-callback-data",
        "app.backup-dir=./target/petstore-external-callback-data/backup",
        "app.pet-store-api.max-attempts=1",
        "app.pet-store-api.retry-backoff-ms=10",
        "app.pet-store-api.authorize-callback-port=0",
        "app.pet-store-api.base-url=http://127.0.0.1:1",          // 本用例不真出网，只需通过「已配置」校验
        "app.pet-store-api.authorize-page-url=https://admin.example.com"
})
@AutoConfigureMockMvc
class PetStoreExternalCallbackIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private PetStoreAuthorizeService authorizeService;
    @Autowired
    private PetStoreAuthorizeListener listener;
    @Autowired
    private PetStoreLinkProperties properties;

    private long operatorId;
    private MockHttpSession session;

    @BeforeEach
    void setUp() throws Exception {
        mockMvc.perform(post("/login").session(new MockHttpSession())
                .param("username", "admin").param("password", "123456")).andReturn();
        session = new MockHttpSession();
        mockMvc.perform(post("/login").session(session)
                .param("username", "admin").param("password", "123456")).andReturn();
        operatorId = ((com.petshop.common.SessionUser) session.getAttribute("sessionUser")).getId();
    }

    @AfterEach
    void tearDown() {
        properties.setAuthorizeCallbackBaseUrl("");
        listener.stop();
    }

    @Test
    void testExternalBaseUrl_usesProxyCallbackAndSkipsLocalPort() throws Exception {
        properties.setAuthorizeCallbackBaseUrl("https://store.example.com/");

        mockMvc.perform(post("/system/petstore/authorize/start").session(session))
                .andExpect(redirectedUrl("/system/petstore"));

        PetStoreAuthorizeSession current = authorizeService.current(operatorId);
        assertNotNull(current, "点「去授权」后应存在一次进行中的授权");
        assertEqualsRedirect(current.getRedirectUri(), "https://store.example.com/pet-store/callback");
        assertFalse(listener.isRunning(), "配置了外网回调就不应再占本机端口");
    }

    @Test
    void testWithoutExternalBaseUrl_keepsLocalCallback() throws Exception {
        properties.setAuthorizeCallbackBaseUrl("");

        mockMvc.perform(post("/system/petstore/authorize/start").session(session))
                .andExpect(redirectedUrl("/system/petstore"));

        PetStoreAuthorizeSession current = authorizeService.current(operatorId);
        assertNotNull(current);
        assertTrue(current.getRedirectUri() == null || current.getRedirectUri().startsWith("http://127.0.0.1:"),
                "未配置外网回调时应保持本机回跳或降级扫码，实际 " + current.getRedirectUri());
    }

    @Test
    void testCallbackEndpoint_doesNotRequireLogin() throws Exception {
        // 未登录直接访问回调端点：应拿到「授权失败」的结果页（400），而不是被重定向到 /login
        mockMvc.perform(get(PetStoreAuthorizeListener.CALLBACK_PATH))
                .andExpect(status().is4xxClientError());
    }

    private static void assertEqualsRedirect(String actual, String expected) {
        if (actual == null) {
            throw new AssertionError("回调地址为空，期望 " + expected);
        }
        org.junit.jupiter.api.Assertions.assertEquals(expected, actual);
        org.junit.jupiter.api.Assertions.assertTrue(actual.getBytes(StandardCharsets.UTF_8).length > 0);
        assertNull(null);
    }
}
