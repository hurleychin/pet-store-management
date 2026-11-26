package com.petshop.module.petstore;

import com.petshop.module.petstore.PetStoreApiClient.ExchangeOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 门店授权（ADR-0016「关联方式：授权页」）的单店系统侧编排。
 *
 * <p>一次授权有两个入口，出口只有一个 {@link #exchange}：</p>
 * <ol>
 *     <li><b>本机回跳</b>（主路径）：发起时在 127.0.0.1 上开临时监听 → 浏览器打开绒宠社授权页（带 redirectUri 与 state）
 *         → 授权后 302 回本机 → {@link PetStoreAuthorizeListener} 把授权码交给会话 → 立刻兑换；</li>
 *     <li><b>扫码 + 粘贴</b>（降级）：不填 redirectUri 打开授权页 → 授权人在页面上看到一次性授权码 → 管理员粘贴回单店
 *         → 同样在 60 秒内兑换。</li>
 * </ol>
 *
 * <p>无论哪条路，失败、取消、超时、被他人抢先兑换都只意味着「仍未关联」，本地凭证一个字节都不动；
 * 成功则整对覆盖本地凭证（重复授权即换新凭证，绒宠社侧保证旧 appKey 立即失效）。</p>
 */
@Service
public class PetStoreAuthorizeService {

    private static final Logger log = LoggerFactory.getLogger(PetStoreAuthorizeService.class);

    /**
     * 授权页路径（与 {@code yudao-ui-admin-vue3} 的路由对应）：{@code {后台地址}/pet-store/authorize}
     *
     * <p>后台前端用的是 history 路由（{@code VITE_BASE_PATH=/}），不是 hash 路由——地址里没有 {@code #}，
     * 文档里那个 {@code /#/pet-store/authorize} 的写法在 #28 之后的前端上打不开。</p>
     */
    public static final String AUTHORIZE_PAGE_PATH = "/pet-store/authorize";
    /** 单店系统 client 编号（#28 建的专用 OAuth2 client） */
    public static final String CLIENT_ID = "pet-store";

    private final PetStoreLinkProperties properties;
    private final PetStoreApiClient apiClient;
    private final PetStoreLinkService linkService;
    private final PetStoreAuthorizeListener listener;
    private final PetStoreSyncService syncService;

    /** 当前这一次授权（同一时刻只允许一次；新的一次顶掉旧的，旧的随之作废——发起新授权即作废旧授权码） */
    private final Map<String, PetStoreAuthorizeSession> sessions = new ConcurrentHashMap<>();
    private volatile String currentToken;

    public PetStoreAuthorizeService(PetStoreLinkProperties properties, PetStoreApiClient apiClient,
                                    PetStoreLinkService linkService, PetStoreAuthorizeListener listener,
                                    PetStoreSyncService syncService) {
        this.properties = properties;
        this.apiClient = apiClient;
        this.linkService = linkService;
        this.listener = listener;
        this.syncService = syncService;
        // 本机回调由监听器转交给这里处理（单向注册，避免两个 bean 构造期互相依赖）
        listener.setCallbackHandler(this::onCallback);
    }

    /**
     * 处理本机回调（来自 {@link PetStoreAuthorizeListener}）：校验 state、接住授权码、当场兑换。
     *
     * <p>所有「不该接」的情况都返回可读的结果页而不是异常：回调页是给店员看的，
     * 它只需要知道「成没成、能不能关掉本页、要不要回去重新发起」。</p>
     */
    PetStoreAuthorizeListener.CallbackResult onCallback(String state, String code, String error) {
        if (state == null || state.isEmpty()) {
            return new PetStoreAuthorizeListener.CallbackResult(400, "授权失败",
                    "回调缺少 state 参数，无法确认这是本机发起的授权。请回到单店系统重新发起授权。");
        }
        PetStoreAuthorizeSession session = sessionByState(state);
        if (session == null) {
            return new PetStoreAuthorizeListener.CallbackResult(400, "授权失败",
                    "这次授权已经结束（取消、超时或已成功），请回到单店系统查看当前状态。");
        }
        if (error != null && !error.isEmpty()) {
            // 授权页上点了「取消」：绒宠社按 OAuth2 约定带回 error=access_denied。
            // 这里只把会话作废，不在这里关监听——回调页还要写给浏览器，关监听由监听器在自己回完响应后做
            session.cancel();
            return new PetStoreAuthorizeListener.CallbackResult(200, "已取消授权",
                    "本机仍是「未关联」，收银不受影响。需要时可以在单店系统里重新发起授权。");
        }
        if (code == null || code.isEmpty()) {
            fail(session, "授权页没有带回授权码，请重新发起授权");
            return new PetStoreAuthorizeListener.CallbackResult(400, "授权失败",
                    "绒宠社没有带回授权码。请回到单店系统重新发起授权。");
        }
        if (!session.acceptCode(code)) {
            return new PetStoreAuthorizeListener.CallbackResult(409, "授权未生效",
                    "这个授权码已经被处理过（或本次授权已被取消）。请回到单店系统查看状态。");
        }
        ExchangeOutcome outcome = exchange(session, code);
        if (outcome.isSuccess()) {
            PetStoreLinkView link = linkService.currentView();
            return new PetStoreAuthorizeListener.CallbackResult(200, link.getHeadline(),
                    "可以直接关掉本页，回到单店系统查看。");
        }
        return new PetStoreAuthorizeListener.CallbackResult(400, "授权未完成",
                "没有换成凭证（" + outcome.getMessage() + "）。请回到单店系统重新发起授权。");
    }

    /**
     * 发起一次授权（页面点「去授权」）。
     *
     * @param operatorId 发起人（本地管理员），用于「谁发起的谁能看到结果」
     * @return 发起结果：授权页地址、二维码（扫码降级用），以及是否成功开了本机回调监听
     */
    public AuthorizeStart start(long operatorId) {
        cancelCurrent(); // 上一次没走完的，直接作废
        String token = UUID.randomUUID().toString().replace("-", "");
        // 演示环境（单店跑在服务器上）用外网回调，正式门店用本机回跳；两者只能选一个，见 ADR-0016
        String redirectUri = externalCallbackUri();
        if (redirectUri == null) {
            redirectUri = listener.start();
        } else {
            listener.stop();
        }
        PetStoreAuthorizeSession session = new PetStoreAuthorizeSession(token, redirectUri, operatorId);
        sessions.put(token, session);
        currentToken = token;

        String authorizeUrl = buildAuthorizeUrl(redirectUri, token);
        // 扫码路径：授权页不带 redirectUri，授权人看到授权码后由管理员粘贴回来
        String scanUrl = buildAuthorizeUrl(null, token);
        AuthorizeStart result = new AuthorizeStart();
        result.session = session;
        result.authorizeUrl = authorizeUrl;
        result.scanUrl = scanUrl;
        result.localCallback = redirectUri != null;
        log.info("发起门店授权：本地回调={}，授权页={}", redirectUri, scanUrl);
        return result;
    }

    /**
     * 外网回调地址：配了 {@code authorize-callback-base-url} 才返回，否则 null（由本机回跳接管）。
     *
     * <p>只给演示环境用——单店跑在服务器上时，浏览器回跳 127.0.0.1 会落到浏览器自己的机器，
     * 必然收不到。填了它，回调由 {@code /pet-store/callback} 这个 Controller 接，走反向代理。</p>
     */
    String externalCallbackUri() {
        String base = properties.normalizedAuthorizeCallbackBaseUrl();
        if (base.isEmpty()) {
            return null;
        }
        return base + PetStoreAuthorizeListener.CALLBACK_PATH;
    }

    /** 授权页地址；{@code redirectUri} 为空表示走扫码路径（授权页只展示授权码，不回跳） */
    String buildAuthorizeUrl(String redirectUri, String state) {
        StringBuilder url = new StringBuilder(properties.authorizePageUrl());
        if (url.length() == 0) {
            return "";
        }
        url.append("?clientId=").append(CLIENT_ID).append("&state=").append(state);
        if (redirectUri != null && !redirectUri.isEmpty()) {
            url.append("&redirectUri=").append(encode(redirectUri));
        }
        return url.toString();
    }

    /**
     * 扫码路径：管理员把授权页上的一次性授权码粘贴回来，本机立刻兑换。
     *
     * @return 兑换结果（成功即已覆盖本地凭证）
     */
    public ExchangeOutcome exchangePastedCode(String token, String code) {
        PetStoreAuthorizeSession session = sessionByState(token);
        if (session == null) {
            // 没有会话（页面刷新丢了、或本机重启）：仍然允许直接兑换——授权码本身才是凭据
            PetStoreAuthorizeSession adhoc = new PetStoreAuthorizeSession(token == null ? "" : token, null, 0L);
            return exchange(adhoc, code);
        }
        return exchange(session, code);
    }

    /**
     * 用授权码兑换凭证并整对覆盖本地（成功才覆盖；失败不动本地任何东西）。
     *
     * <p>可重入保护：同一个会话正在兑换时回调已经把它置成 EXCHANGING，粘贴路径据此直接返回「正在兑换」的结果。</p>
     */
    public ExchangeOutcome exchange(PetStoreAuthorizeSession session, String code) {
        if (code == null || code.trim().isEmpty()) {
            String msg = "请填写授权码（授权页上显示的那一串，60 秒内有效）";
            if (session != null) {
                session.fail(msg);
            }
            return ExchangeOutcome.rejected(0, msg);
        }
        ExchangeOutcome outcome = apiClient.exchangeToken(code);
        if (outcome.isSuccess()) {
            // 重新授权前连的是哪家店：决定「撤销期间停下的建档记录要不要重新排队」（ADR-0016 验收④/重授权）
            String previousOrgId = linkService.currentView().getStoreOrgId();
            // 兜底再握一次手：确认这对凭证真的能用，页面才敢显示「已连接 XX 门店」
            PetStoreLinkService.SavedCredential saved = linkService.saveAuthorizedCredential(
                    outcome.getCredential(), outcome.getStoreName(), outcome.getStoreOrgId(),
                    outcome.getTenantName(), outcome.getAuthorizeUserName());
            String name = saved.getStoreName() == null || saved.getStoreName().isEmpty()
                    ? outcome.getStoreName() : saved.getStoreName();
            // 回同一家门店：撤销期间停下的建档记录重新排队；换到另一家门店：那一批就地作废，不往新门店推
            // （历史归口不变——那是旧门店的客户），重新授权后新增的客户才归口新门店
            syncService.afterReauthorize(previousOrgId);
            if (session != null) {
                session.succeed(name);
            }
            log.info("门店授权完成：已连接 {}（授权人 {}）", name, outcome.getAuthorizeUserName());
        } else if (outcome.isCodeRejected()) {
            String msg = "授权码无效或已过期（60 秒内只能兑换一次），请重新发起授权";
            if (session != null) {
                session.fail(msg);
            }
            log.warn("门店授权兑换被拒：{}", outcome.getMessage());
        } else {
            String msg = "兑换凭证失败：" + outcome.getMessage();
            if (session != null) {
                session.fail(msg);
            }
            log.warn("门店授权兑换失败：{}", outcome.getMessage());
        }
        return outcome;
    }

    /** 回调里的失败（缺参数、绒毛社回带了错误）：只改会话状态，不耗授权码 */
    public void fail(PetStoreAuthorizeSession session, String reason) {
        if (session != null) {
            session.fail(reason);
        }
        listener.stop();
    }

    /** 把一个已存在的会话包装成 {@link AuthorizeStart}（测试与页面共用同一份地址拼装逻辑） */
    public AuthorizeStart describe(PetStoreAuthorizeSession session) {
        AuthorizeStart result = new AuthorizeStart();
        result.session = session;
        result.authorizeUrl = buildAuthorizeUrl(session.getRedirectUri(), session.getToken());
        result.scanUrl = buildAuthorizeUrl(null, session.getToken());
        result.localCallback = session.getRedirectUri() != null;
        return result;
    }

    /** 页面轮询：读当前这次授权走到哪一步了；超时的会话当场置成失败（不落库、不影响收银） */
    public PetStoreAuthorizeSession current(long operatorId) {
        String token = currentToken;
        if (token == null) {
            return null;
        }
        PetStoreAuthorizeSession session = sessions.get(token);
        if (session == null) {
            return null;
        }
        session.expireIfWaiting(PetStoreAuthorizeSession.TTL_SECONDS);
        if (session.isFinished()) {
            listener.stop(); // 结束的会话不再需要本机监听
        }
        return session;
    }

    /** 管理员点「取消」：会话作废、监听关掉、本地仍是未关联 */
    public void cancel(PetStoreAuthorizeSession session) {
        if (session == null) {
            cancelCurrent();
            return;
        }
        session.cancel();
        listener.stop();
    }

    /** 按 state 找回会话（回调处理器用）；过期的会话不再接受授权码 */
    public PetStoreAuthorizeSession sessionByState(String state) {
        if (state == null) {
            return null;
        }
        PetStoreAuthorizeSession session = sessions.get(state);
        if (session != null) {
            session.expireIfWaiting(PetStoreAuthorizeSession.TTL_SECONDS);
        }
        return session;
    }

    private void cancelCurrent() {
        String token = currentToken;
        if (token != null) {
            PetStoreAuthorizeSession old = sessions.get(token);
            if (old != null) {
                old.cancel();
            }
            sessions.remove(token);
        }
        listener.stop();
        currentToken = null;
    }

    private static String encode(String value) {
        try {
            return java.net.URLEncoder.encode(value, "UTF-8");
        } catch (Exception e) {
            return value;
        }
    }

    /** 发起结果 */
    public static final class AuthorizeStart {
        private PetStoreAuthorizeSession session;
        private String authorizeUrl;
        private String scanUrl;
        private boolean localCallback;

        /** 会话（页面轮询用它的 token 与状态） */
        public PetStoreAuthorizeSession getSession() {
            return session;
        }

        public String getToken() {
            return session == null ? "" : session.getToken();
        }

        /** 主路径：带本机回跳的授权页地址 */
        public String getAuthorizeUrl() {
            return authorizeUrl;
        }

        /** 降级路径：不带回跳的授权页地址（手机扫码打开后展示一次性授权码） */
        public String getScanUrl() {
            return scanUrl;
        }

        /** 是否成功开了本机端口；false 时页面只给二维码 + 粘贴入口 */
        public boolean isLocalCallback() {
            return localCallback;
        }

        public String getRedirectUri() {
            return session == null ? null : session.getRedirectUri();
        }
    }
}
