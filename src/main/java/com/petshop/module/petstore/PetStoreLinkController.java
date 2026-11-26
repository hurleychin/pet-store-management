package com.petshop.module.petstore;

import com.petshop.common.SessionUser;
import com.petshop.module.audit.AuditService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;

/**
 * 系统设置 → 绒宠社关联（ADR-0016，ticket #27）
 *
 * 页面显示三种状态之一：已连接 XX 门店 / 凭证无效 / 服务不可达；凭证只显示 appKey 与掩码。
 * 手工填 appKey/appSecret 是扫码授权路径失败时的兜底，两种入口产出的都是同一对门店凭证。
 * 保存与「测试连接」都会握手一次——绒宠社不可达时只是这里慢几秒，收银与登录走不到这条路径。
 */
@Controller
public class PetStoreLinkController {

    private final PetStoreLinkService linkService;
    private final PetStoreAuthorizeController authorizeController;
    private final AuditService auditService;
    private final com.petshop.module.petstore.PetStoreSyncService syncService;

    public PetStoreLinkController(PetStoreLinkService linkService,
                                  PetStoreAuthorizeController authorizeController,
                                  AuditService auditService,
                                  com.petshop.module.petstore.PetStoreSyncService syncService) {
        this.linkService = linkService;
        this.authorizeController = authorizeController;
        this.auditService = auditService;
        this.syncService = syncService;
    }

    @GetMapping("/system/petstore")
    public String page(Model model, HttpServletRequest request) {
        model.addAttribute("link", linkService.currentView());
        // 「门店授权」面板：进行中的授权、授权页地址与二维码、粘贴授权码入口（ticket #29）
        authorizeController.fill(model, request);
        // 会员建档队列（ticket #31）：失败条数与原因，详细列表在 /system/petstore/sync
        model.addAttribute("syncCount", syncService.countAttention());
        model.addAttribute("syncGroups", syncService.failureGroups());
        return "system/petstore";
    }

    @PostMapping("/system/petstore/credential")
    public String saveCredential(@RequestParam(required = false) String appKey,
                                 @RequestParam(required = false) String appSecret,
                                 HttpServletRequest request, RedirectAttributes ra) {
        String key = appKey == null ? "" : appKey.trim();
        if (key.isEmpty()) {
            ra.addFlashAttribute("errMsg", "请填写 appKey（绒宠社门店「关联单店系统」里生成的 appKey）");
            return "redirect:/system/petstore";
        }
        boolean secretKept = appSecret == null || appSecret.trim().isEmpty();
        if (secretKept && linkService.currentCredential().getAppSecret().isEmpty()) {
            ra.addFlashAttribute("errMsg", "请填写 appSecret（只在生成时显示一次，丢了就让绒宠社重新授权）");
            return "redirect:/system/petstore";
        }
        PetStoreApiClient.HandshakeOutcome outcome = linkService.saveCredential(key, appSecret);
        auditService.log("PET_STORE_LINK_SAVE", "PET_STORE_LINK", null, null,
                "{\"appKey\":\"" + key + "\",\"secretKept\":" + secretKept + ",\"state\":\""
                        + outcome.getState().name() + "\"}", currentUser(request), request.getRemoteAddr());
        ra.addFlashAttribute(outcome.isConnected() ? "okMsg" : "errMsg", messageOf(outcome));
        return "redirect:/system/petstore";
    }

    @PostMapping("/system/petstore/verify")
    public String verify(HttpServletRequest request, RedirectAttributes ra) {
        PetStoreApiClient.HandshakeOutcome outcome = linkService.verify();
        ra.addFlashAttribute(outcome.isConnected() ? "okMsg" : "errMsg", messageOf(outcome));
        return "redirect:/system/petstore";
    }

    @PostMapping("/system/petstore/unlink")
    public String unlink(HttpServletRequest request, RedirectAttributes ra) {
        String before = linkService.currentView().getStoreName();
        linkService.unlinkLocally();
        auditService.log("PET_STORE_LINK_UNLINK", "PET_STORE_LINK", null,
                "{\"storeName\":\"" + before + "\"}", null, currentUser(request), request.getRemoteAddr());
        ra.addFlashAttribute("okMsg", "已在本机解除关联（绒宠社侧的关联记录仍需要运营在门店管理页撤销）");
        return "redirect:/system/petstore";
    }

    private static String messageOf(PetStoreApiClient.HandshakeOutcome outcome) {
        if (outcome.isConnected()) {
            String name = outcome.getStoreName() == null ? "绒宠社门店" : outcome.getStoreName();
            return "已连接 " + name;
        }
        return outcome.getState().getLabel() + "：" + outcome.getState().getHint()
                + (outcome.getDetail() == null || outcome.getDetail().isEmpty() ? "" : "（" + outcome.getDetail() + "）");
    }

    private SessionUser currentUser(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        return session == null ? null : (SessionUser) session.getAttribute("sessionUser");
    }

}
