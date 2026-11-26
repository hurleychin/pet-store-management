package com.petshop.module.petstore;

import com.petshop.common.SessionUser;
import com.petshop.module.audit.AuditService;
import com.petshop.module.petstore.PetStoreApiClient.ExchangeOutcome;
import com.petshop.module.petstore.qr.QrSvg;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 系统设置 → 绒宠社关联 → 门店授权（ADR-0016「关联方式：授权页」，ticket #29）
 *
 * <p>它是 {@code /system/petstore} 页面上的「去授权」那一块，与手工填凭证并列：</p>
 * <ul>
 *     <li>{@code POST /system/petstore/authorize/start}：发起一次授权（开本机回调端口、拼授权页地址）；</li>
 *     <li>{@code GET  /system/petstore/authorize/status}：页面轮询用，返回 JSON（状态 + 那句话）；</li>
 *     <li>{@code POST /system/petstore/authorize/exchange}：扫码降级路径，粘贴授权码后立刻兑换；</li>
 *     <li>{@code POST /system/petstore/authorize/cancel}：取消，页面回到「未关联」。</li>
 * </ul>
 *
 * <p>本机回跳的回调不在这里：它由 {@link PetStoreAuthorizeListener} 在自己的端口上接收（127.0.0.1:8123 起），
 * 与收银页面的 8080 无关。</p>
 *
 * <p>全部路径在 {@code /system/**} 下，因此都已经过 {@code LoginInterceptor} + {@code AdminInterceptor}：
 * 只有本地管理员能发起授权、能看到结果。</p>
 */
@Controller
public class PetStoreAuthorizeController {

    private final PetStoreAuthorizeService authorizeService;
    private final PetStoreLinkService linkService;
    private final PetStoreLinkProperties properties;
    private final AuditService auditService;

    public PetStoreAuthorizeController(PetStoreAuthorizeService authorizeService, PetStoreLinkService linkService,
                                       PetStoreLinkProperties properties, AuditService auditService) {
        this.authorizeService = authorizeService;
        this.linkService = linkService;
        this.properties = properties;
        this.auditService = auditService;
    }

    /** 发起授权：成功后重定向回页面，页面随即显示授权页链接与二维码并开始轮询 */
    @PostMapping("/system/petstore/authorize/start")
    public String start(HttpServletRequest request, RedirectAttributes ra) {
        if (!properties.isAuthorizeConfigured()) {
            ra.addFlashAttribute("errMsg", "还没有配置绒宠社后台地址（config/application.yml 的 "
                    + "app.pet-store-api.authorize-page-url），无法打开授权页；可以先让运营在门店管理页发起授权后粘贴授权码");
            return "redirect:/system/petstore";
        }
        if (!properties.isConfigured()) {
            ra.addFlashAttribute("errMsg", "还没有配置绒宠社开放接口地址（app.pet-store-api.base-url），"
                    + "即便授权成功也换不到凭证；请先配置后再发起授权");
            return "redirect:/system/petstore";
        }
        PetStoreAuthorizeService.AuthorizeStart start = authorizeService.start(operatorId(request));
        auditService.log("PET_STORE_AUTHORIZE_START", "PET_STORE_LINK", null,
                "{\"localCallback\":" + start.isLocalCallback() + "}", null,
                currentUser(request), request.getRemoteAddr());
        ra.addFlashAttribute("okMsg", start.isLocalCallback()
                ? "已在本机准备好回调，点下面的「打开授权页」用浏览器完成授权即可自动连接"
                : "本机回调端口都不可用，请用手机扫描二维码授权，然后把页面上的一次性授权码粘贴回来");
        return "redirect:/system/petstore";
    }

    /** 轮询：当前授权走到哪一步（JSON，不整页刷新） */
    @GetMapping("/system/petstore/authorize/status")
    @ResponseBody
    public Map<String, Object> status(HttpServletRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        PetStoreAuthorizeSession session = authorizeService.current(operatorId(request));
        PetStoreLinkView link = linkService.currentView();
        body.put("linked", link.isConnected());
        body.put("headline", link.getHeadline());
        body.put("state", link.getState().name());
        if (session == null) {
            body.put("active", false);
            body.put("status", "");
            body.put("message", "");
            return body;
        }
        body.put("active", !session.isFinished());
        body.put("status", session.getStatus().name());
        body.put("message", session.getMessage());
        body.put("token", session.getToken());
        if (session.getStatus() == PetStoreAuthorizeSession.Status.SUCCESS) {
            // 成功那句话以本地实际状态为准（握手可能已把它改写成「服务不可达」）
            body.put("message", link.isConnected() ? link.getHeadline() : session.getMessage());
        }
        return body;
    }

    /** 扫码降级路径：粘贴一次性授权码，本机立刻兑换（60 秒内有效） */
    @PostMapping("/system/petstore/authorize/exchange")
    public String exchange(@RequestParam(required = false) String token,
                           @RequestParam(required = false) String code,
                           HttpServletRequest request, RedirectAttributes ra) {
        String trimmed = code == null ? "" : code.trim();
        if (trimmed.isEmpty()) {
            ra.addFlashAttribute("errMsg", "请填写授权码（绒宠社授权页上显示的那一串，60 秒内有效）");
            return "redirect:/system/petstore";
        }
        ExchangeOutcome outcome = authorizeService.exchangePastedCode(token, trimmed);
        auditService.log("PET_STORE_AUTHORIZE_EXCHANGE", "PET_STORE_LINK", null,
                "{\"codeLength\":" + trimmed.length() + "}", "{\"success\":" + outcome.isSuccess()
                        + ",\"errorCode\":" + outcome.getErrorCode() + "}",
                currentUser(request), request.getRemoteAddr());
        if (outcome.isSuccess()) {
            PetStoreLinkView link = linkService.currentView();
            ra.addFlashAttribute("okMsg", link.getHeadline());
        } else if (outcome.isCodeRejected()) {
            ra.addFlashAttribute("errMsg", "授权码无效或已过期（60 秒内只能兑换一次，可能已被别人抢先兑换），"
                    + "请重新发起授权");
        } else {
            ra.addFlashAttribute("errMsg", "兑换凭证失败：" + outcome.getMessage()
                    + "。本地仍是未关联，收银不受影响，可以重新发起授权");
        }
        return "redirect:/system/petstore";
    }

    /** 取消：会话作废、本机监听关掉；页面回到「未关联」（本来就是未关联，什么都没丢） */
    @PostMapping("/system/petstore/authorize/cancel")
    public String cancel(@RequestParam(required = false) String token, HttpServletRequest request,
                         RedirectAttributes ra) {
        PetStoreAuthorizeSession session = authorizeService.sessionByState(token);
        authorizeService.cancel(session);
        auditService.log("PET_STORE_AUTHORIZE_CANCEL", "PET_STORE_LINK", null, null, null,
                currentUser(request), request.getRemoteAddr());
        ra.addFlashAttribute("okMsg", "已取消授权，本机仍是「未关联」，收银不受影响");
        return "redirect:/system/petstore";
    }

    /** 页面显示授权面板（由 {@link PetStoreLinkController#page} 组装，这里提供拼装逻辑） */
    PetStoreAuthorizeView panel(long operatorId) {
        PetStoreAuthorizeView view = new PetStoreAuthorizeView();
        view.setPageConfigured(properties.isAuthorizeConfigured());
        PetStoreAuthorizeSession session = authorizeService.current(operatorId);
        if (session == null) {
            return view;
        }
        view.setToken(session.getToken());
        view.setStatus(session.getStatus().name());
        view.setMessage(session.getMessage());
        view.setExchanging(session.getStatus() == PetStoreAuthorizeSession.Status.EXCHANGING);
        view.setActive(!session.isFinished());
        if (!session.isFinished()) {
            String redirectUri = session.getRedirectUri();
            view.setAuthorizeUrl(authorizeService.buildAuthorizeUrl(redirectUri, session.getToken()));
            view.setScanUrl(authorizeService.buildAuthorizeUrl(null, session.getToken()));
            view.setQrDataUri(QrSvg.toDataUri(view.getQrContent(), 4, 4));
            view.setCallbackHint(redirectUri == null
                    ? "本机回调端口不可用，请用手机扫码授权后把页面上的一次性授权码粘贴回来"
                    : "浏览器授权完成后会自动跳回（" + redirectUri + "）并完成连接，不需要手工复制授权码");
        }
        return view;
    }

    /**
     * 外网回调：只有配置了 {@code app.pet-store-api.authorize-callback-base-url}（演示环境）才会被访问到。
     *
     * <p>正式门店走本机回跳（{@link PetStoreAuthorizeListener}），不经过这里。这条路**不要求登录**——
     * 回跳发生在浏览器里，会话未必还在；安全靠「state 只在发起人与单店之间传递」和「授权码 60 秒一次性」，
     * 和本机回跳等价。</p>
     */
    @GetMapping(PetStoreAuthorizeListener.CALLBACK_PATH)
    public ResponseEntity<String> callback(@RequestParam(required = false) String state,
                                           @RequestParam(required = false) String code,
                                           @RequestParam(required = false) String error) {
        PetStoreAuthorizeListener.CallbackResult result = authorizeService.onCallback(state, code, error);
        return ResponseEntity.status(result.getHttpStatus())
                .contentType(MediaType.TEXT_HTML)
                .body(result.toHtml());
    }

    private static long operatorId(HttpServletRequest request) {
        SessionUser user = currentUser(request);
        return user == null ? 0L : user.getId();
    }

    private static SessionUser currentUser(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        return session == null ? null : (SessionUser) session.getAttribute("sessionUser");
    }

    /** 供 {@link PetStoreLinkController} 注入 model 用 */
    public void fill(Model model, HttpServletRequest request) {
        model.addAttribute("authorize", panel(operatorId(request)));
    }
}
