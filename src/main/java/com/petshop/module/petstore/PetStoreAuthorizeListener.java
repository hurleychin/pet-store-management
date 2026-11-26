package com.petshop.module.petstore;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 本机回环回调监听（ADR-0016「两条浏览器路径」之一的本机回跳路径）。
 *
 * <p>为什么是本机监听而不是「让浏览器把码交回来」：授权页由绒宠社后台承载，授权完成后按
 * {@code redirectUri} 302 回单店系统。绒宠社那边的 client 只放行 {@code http://127.0.0.1:} 前缀，
 * 所以回跳必须落到单店系统自己开的临时端口上。监听只在「等授权」时存在，拿到一次回调就关掉。</p>
 *
 * <p>用 JDK 自带的 {@link HttpServer}（{@code com.sun.net.httpserver}），不引入 Web 框架之外的东西；
 * 不占 8080（那是收银页面自己的端口），从 {@code app.pet-store-api.authorize-callback-port}（默认 8123）
 * 起顺延找空端口——端口被占只影响这一次授权，重开一次页面换个端口就好。</p>
 */
@Service
public class PetStoreAuthorizeListener implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(PetStoreAuthorizeListener.class);

    /** 回调路径：与 docs/对外接口文档.md 里的示例 {@code http://127.0.0.1:8123/pet-store/callback} 一致 */
    public static final String CALLBACK_PATH = "/pet-store/callback";

    /** 回调地址固定用 127.0.0.1，不能用 localhost：绒宠社 client 的 redirect_uris 是前缀匹配，两者不是同一个前缀 */
    private static final String LOOPBACK_HOST = "127.0.0.1";

    /** 回调处理器：拿到授权码后由 {@link PetStoreAuthorizeService} 决定怎么兑换（避免两个 bean 相互构造依赖） */
    public interface CallbackHandler {
        /**
         * @param state 授权页原样带回的 state
         * @param code  一次性授权码；为空表示没有（授权被拒或参数缺失）
         * @param error 授权页带回的错误码，如 {@code access_denied}（取消）；为空表示没有
         * @return 给浏览器看的结果
         */
        CallbackResult onCallback(String state, String code, String error);
    }

    /** 回调处理结果：状态码 + 标题 + 一句话说明，直接渲染成极简结果页 */
    public static final class CallbackResult {
        private final int httpStatus;
        private final String title;
        private final String detail;

        public CallbackResult(int httpStatus, String title, String detail) {
            this.httpStatus = httpStatus;
            this.title = title;
            this.detail = detail;
        }

        /** 渲染成给浏览器看的结果页（本机监听与外网回调用同一份样式） */
        public String toHtml() {
            return page(title, detail);
        }

        public int getHttpStatus() { return httpStatus; }
        public String getTitle() { return title; }
        public String getDetail() { return detail; }
    }

    private final PetStoreLinkProperties properties;

    private volatile HttpServer server;
    private ExecutorService executor;
    private volatile CallbackHandler handler;

    public PetStoreAuthorizeListener(PetStoreLinkProperties properties) {
        this.properties = properties;
    }

    /** 由 {@link PetStoreAuthorizeService} 在启动时注册（单向依赖：service → listener） */
    public void setCallbackHandler(CallbackHandler handler) {
        this.handler = handler;
    }

    /**
     * 在 {@code basePort} 起顺延找一个空端口开监听，返回带端口的回调地址；全部端口都被占时返回 null
     * （页面据此降级为「只做二维码 + 粘贴授权码」）。
     */
    public synchronized String start() {
        stop();
        int configured = properties.getAuthorizeCallbackPort();
        if (configured <= 0) {
            // 0 = 让操作系统分配一个空闲端口（只在测试里用；部署环境一律显式配置，别让店员看到端口乱跳）
            if (!bind(0)) {
                return null;
            }
            String url = currentUrl();
            log.info("已在本机监听授权回调（系统分配端口）：{}", url);
            return url;
        }
        int basePort = Math.max(1, configured);
        for (int offset = 0; offset < PetStoreAuthorizeSession.PORT_SCAN; offset++) {
            if (bind(basePort + offset)) {
                String url = currentUrl();
                log.info("已在本机监听授权回调：{}", url);
                return url;
            }
        }
        log.warn("没有可用的本机回调端口（{}-{}），本次授权降级为扫描二维码 + 粘贴授权码",
                basePort, basePort + PetStoreAuthorizeSession.PORT_SCAN - 1);
        return null;
    }

    /** 在指定端口上开监听；端口被占（常见于上次授权页面没关完）返回 false 让调用方换下一个 */
    private boolean bind(int port) {
        try {
            HttpServer created = HttpServer.create(new InetSocketAddress(LOOPBACK_HOST, port), 0);
            created.createContext(CALLBACK_PATH, this::handle);
            created.setExecutor(executor());
            created.start();
            server = created;
            return true;
        } catch (IOException e) {
            log.debug("端口 {} 不可用：{}", port, e.getMessage());
            return false;
        }
    }

    /** 当前监听对应的回调地址（端口由系统分配时从这里取真实端口） */
    private String currentUrl() {
        HttpServer current = server;
        if (current == null) {
            return null;
        }
        return "http://" + LOOPBACK_HOST + ":" + current.getAddress().getPort() + CALLBACK_PATH;
    }

    /** 当前监听的端口；未监听返回 -1 */
    public int port() {
        HttpServer current = server;
        return current == null ? -1 : current.getAddress().getPort();
    }

    /** 关掉监听（拿到一次回调、取消授权、超时、应用退出时都调） */
    public synchronized void stop() {
        if (server != null) {
            try {
                server.stop(0);
            } catch (Exception e) {
                log.debug("关闭回听端口异常：{}", e.getMessage());
            }
            server = null;
        }
    }

    /** 是否正在监听 */
    public boolean isRunning() {
        return server != null;
    }

    /** 处理器：把参数交给业务方，业务方决定「接不接、兑换不兑换」，这里只负责渲染结果页 */
    private void handle(HttpExchange exchange) throws IOException {
        String query = exchange.getRequestURI().getRawQuery();
        String state = param(query, "state");
        // 授权码参数名：绒宠社侧目前是 OAuth2 标准的 code（见 #28 的返回 URL 构造），petStoreCode 兼容文档写法
        String code = param(query, "petStoreCode");
        if (code == null || code.isEmpty()) {
            code = param(query, "code");
        }
        String error = param(query, "error");
        CallbackHandler caller = handler;
        if (caller == null) {
            respond(exchange, 503, page("暂时无法接收回调", "单店系统还没有准备好接收授权回调，请回到单店系统重新发起授权。"));
            return;
        }
        CallbackResult result;
        try {
            result = caller.onCallback(state, code, error);
        } catch (RuntimeException e) {
            log.warn("授权回调处理异常", e);
            result = new CallbackResult(500, "授权未完成", "本机处理回调时出错，请回到单店系统查看状态并重新发起授权。");
        }
        // 先把结果页写给浏览器，再关监听：反过来的话套接字已经关掉，浏览器只会看到「连接被重置」
        respond(exchange, result.httpStatus, page(result.title, result.detail));
        stop(); // 只接一次回调，接到就撤掉监听
    }

    private static String param(String query, String name) {
        if (query == null || query.isEmpty()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int idx = pair.indexOf('=');
            String key = idx < 0 ? pair : pair.substring(0, idx);
            if (key.equals(name)) {
                String value = idx < 0 ? "" : pair.substring(idx + 1);
                try {
                    return URLDecoder.decode(value, StandardCharsets.UTF_8.name());
                } catch (Exception e) {
                    return value;
                }
            }
        }
        return null;
    }

    private static void respond(HttpExchange exchange, int status, String html) throws IOException {
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/html;charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /** 浏览器里看到的极简结果页：不引 CDN、不依赖单店系统页面样式，只说「成没成、能不能关」 */
    private static String page(String title, String detail) {
        return "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><title>" + escape(title)
                + "</title></head><body style=\"font-family:-apple-system,'PingFang SC',sans-serif;"
                + "background:#fff;color:#111;margin:0;padding:56px 24px;text-align:center\">"
                + "<div style=\"max-width:520px;margin:0 auto;border:1px solid #E5E5E5;border-radius:4px;padding:32px\">"
                + "<h2 style=\"font-size:20px;margin:0 0 12px\">" + escape(title) + "</h2>"
                + "<p style=\"font-size:14px;color:#555;line-height:1.7;margin:0\">" + escape(detail) + "</p>"
                + "</div></body></html>";
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private synchronized ExecutorService executor() {
        if (executor == null || executor.isShutdown()) {
            executor = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "petstore-authorize-callback");
                thread.setDaemon(true);
                return thread;
            });
        }
        return executor;
    }

    @Override
    public void destroy() {
        stop();
        synchronized (this) {
            if (executor != null) {
                executor.shutdownNow();
                executor = null;
            }
        }
    }
}
