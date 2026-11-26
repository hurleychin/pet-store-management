package com.petshop.module.petstore;

import com.petshop.common.SessionUser;
import com.petshop.module.audit.AuditService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;
import java.util.ArrayList;
import java.util.List;

/**
 * 系统设置 → 绒宠社关联 → 会员建档队列（ADR-0016，ticket #31）。
 *
 * <p>这一页只做一件事：让本地管理员看到「哪些客户还没在绒宠社建档、失败的原因是什么」，
 * 并提供**重试**与**忽略**两个动作（ADR-0016：不自动放弃，由管理员处理）。</p>
 *
 * <p>动作都是同步的：点「重试」当场发一次请求（超时上限就是收银能接受的级别，
 * 页面上是一个显式的按钮，不是收银流程的必经之路）。</p>
 */
@Controller
public class PetStoreSyncController {

    private final PetStoreSyncService syncService;
    private final AuditService auditService;

    public PetStoreSyncController(PetStoreSyncService syncService, AuditService auditService) {
        this.syncService = syncService;
        this.auditService = auditService;
    }

    @GetMapping("/system/petstore/sync")
    public String queue(@RequestParam(required = false) Boolean all, Model model) {
        int limit = Boolean.TRUE.equals(all) ? 200 : 50;
        List<PetStoreSync> rows = syncService.attentionList(limit);
        model.addAttribute("rows", rows != null ? rows : new ArrayList<PetStoreSync>());
        model.addAttribute("groups", syncService.failureGroups());
        model.addAttribute("count", syncService.countAttention());
        return "system/petstore-sync";
    }

    @PostMapping("/system/petstore/sync/{id}/retry")
    public String retry(@PathVariable Long id, HttpServletRequest request, RedirectAttributes ra) {
        PetStoreSync row = syncService.mustFind(id);
        boolean ok = syncService.retry(id);
        auditService.log("PET_STORE_SYNC_RETRY", "PET_STORE_SYNC", id, null,
                "{\"customerId\":" + row.getCustomerId() + ",\"ok\":" + ok + "}",
                currentUser(request), request.getRemoteAddr());
        ra.addFlashAttribute(ok ? "okMsg" : "errMsg",
                ok ? "已同步到绒宠社" : "这次没有同步成功，稍后会自动重试，也可以再点一次「重试」");
        return "redirect:/system/petstore/sync";
    }

    @PostMapping("/system/petstore/sync/{id}/ignore")
    public String ignore(@PathVariable Long id, HttpServletRequest request, RedirectAttributes ra) {
        PetStoreSync row = syncService.mustFind(id);
        syncService.ignore(id);
        auditService.log("PET_STORE_SYNC_IGNORE", "PET_STORE_SYNC", id, null,
                "{\"customerId\":" + row.getCustomerId() + "}",
                currentUser(request), request.getRemoteAddr());
        ra.addFlashAttribute("okMsg", "已忽略：这条不再自动重试（客户档案与收银不受影响）");
        return "redirect:/system/petstore/sync";
    }

    @PostMapping("/system/petstore/sync/retry-all")
    public String retryAll(HttpServletRequest request, RedirectAttributes ra) {
        int ok = syncService.retryAll();
        auditService.log("PET_STORE_SYNC_RETRY_ALL", "PET_STORE_SYNC", null, null,
                "{\"ok\":" + ok + "}", currentUser(request), request.getRemoteAddr());
        ra.addFlashAttribute(ok > 0 ? "okMsg" : "errMsg",
                ok > 0 ? "本轮同步成功 " + ok + " 条" : "这次没有同步成功的记录（未关联或绒宠社仍不可达）");
        return "redirect:/system/petstore/sync";
    }

    private SessionUser currentUser(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        return session == null ? null : (SessionUser) session.getAttribute("sessionUser");
    }
}
