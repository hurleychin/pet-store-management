package com.petshop.module.petstore;

import com.petshop.module.petstore.PetStoreApiClient.HandshakeOutcome;
import com.petshop.module.system.ConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 绒宠社关联（ADR-0016）：凭证与关联状态都存本地 SQLite 的 {@code store_config}。
 *
 * 三条规矩：
 * <ul>
 *     <li>保存凭证当场握手一次，握手结果决定状态——「保存成功」就等于「已经知道连没连上」；</li>
 *     <li>握手只改状态与门店名，**绝不阻塞**登录、开卡、核销、寄养（那些流程根本不调这里）；</li>
 *     <li>凭证无效（被撤销 / appKey 不认）时保留本地凭证但标记「凭证无效」，让管理员看到「请重新授权」。</li>
 * </ul>
 *
 * store_config 里的键（塞进现有的键值表，不为这一功能加表）：
 * {@code petstore_app_key / petstore_app_secret / petstore_link_state / petstore_store_name /
 * petstore_store_org_id / petstore_tenant_name / petstore_last_check_at / petstore_last_detail}
 */
@Service
public class PetStoreLinkService {

    private static final Logger log = LoggerFactory.getLogger(PetStoreLinkService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    public static final String K_APP_KEY = "petstore_app_key";
    public static final String K_APP_SECRET = "petstore_app_secret";
    public static final String K_STATE = "petstore_link_state";
    public static final String K_STORE_NAME = "petstore_store_name";
    public static final String K_STORE_ORG_ID = "petstore_store_org_id";
    public static final String K_TENANT_NAME = "petstore_tenant_name";
    public static final String K_LAST_CHECK_AT = "petstore_last_check_at";
    public static final String K_LAST_DETAIL = "petstore_last_detail";

    private final ConfigService configService;
    private final PetStoreLinkProperties properties;
    private final PetStoreApiClient apiClient;

    public PetStoreLinkService(ConfigService configService, PetStoreLinkProperties properties,
                               PetStoreApiClient apiClient) {
        this.configService = configService;
        this.properties = properties;
        this.apiClient = apiClient;
    }

    /** 页面要显示的一切：状态、门店名、appKey 与两个掩码、上次检查时间 */
    public PetStoreLinkView currentView() {
        PetStoreCredential credential = currentCredential();
        PetStoreLinkView view = new PetStoreLinkView();
        view.setState(credential.isBlank() ? PetStoreLinkState.UNLINKED
                : PetStoreLinkState.of(configService.get(K_STATE, "")));
        view.setStoreName(configService.get(K_STORE_NAME, ""));
        view.setTenantName(configService.get(K_TENANT_NAME, ""));
        view.setStoreOrgId(configService.get(K_STORE_ORG_ID, ""));
        view.setAppKey(credential.getAppKey());
        view.setAppKeyMasked(credential.getAppKeyMasked());
        view.setAppSecretMasked(credential.getAppSecretMasked());
        view.setLastCheckAt(configService.get(K_LAST_CHECK_AT, ""));
        view.setLastDetail(configService.get(K_LAST_DETAIL, ""));
        view.setBaseUrl(properties.normalizedBaseUrl());
        return view;
    }

    public PetStoreCredential currentCredential() {
        return new PetStoreCredential(configService.get(K_APP_KEY, ""), configService.get(K_APP_SECRET, ""));
    }

    /**
     * 手工填写凭证（扫码授权失败时的兜底路径，ADR-0016「关联方式」第 4 条）。
     *
     * 保存后立刻握手：连上就记「已连接 + 门店名」；连不上就记「服务不可达」，凭证照样留在本地等下次重试。
     * appSecret 传空表示「不改 secret」——页面只显示掩码，用户没法把原值贴回来。
     *
     * @return 握手结果，页面据此直接显示状态
     */
    public HandshakeOutcome saveCredential(String appKey, String appSecret) {
        String secret = appSecret == null || appSecret.trim().isEmpty()
                ? currentCredential().getAppSecret() : appSecret.trim();
        PetStoreCredential credential = new PetStoreCredential(appKey, secret);

        Map<String, String> kv = new LinkedHashMap<>();
        kv.put(K_APP_KEY, credential.getAppKey());
        kv.put(K_APP_SECRET, credential.getAppSecret());
        // 新凭证先清掉旧门店信息，免得页面残留上一个门店的「已连接 XX 门店」
        kv.put(K_STORE_NAME, "");
        kv.put(K_STORE_ORG_ID, "");
        kv.put(K_TENANT_NAME, "");
        configService.save(kv);

        return verify();
    }

    /**
     * 门店授权成功后写入凭证（授权页路径）。
     *
     * <p>与 {@link #saveCredential} 的区别：授权码兑换的响应里已经带了门店名、门店机构编号、租户名，
     * 直接落下来就是「已连接 XX 门店」，不必再等握手；随后再握一次手作为兜底确认（握不上不影响本次
     * 授权成功的事实——凭证确实刚发下来，只是网络一时不通，页面会显示服务不可达）。</p>
     *
     * <p>整对覆盖：重复授权就是换新凭证（旧 appKey 绒宠社侧已作废），本地不在新旧之间做任何合并。</p>
     */
    public SavedCredential saveAuthorizedCredential(PetStoreCredential credential, String storeName,
                                                    Long storeOrgId, String tenantName, String authorizeUserName) {
        Map<String, String> kv = new LinkedHashMap<>();
        kv.put(K_APP_KEY, credential.getAppKey());
        kv.put(K_APP_SECRET, credential.getAppSecret());
        kv.put(K_STATE, PetStoreLinkState.CONNECTED.name());
        kv.put(K_STORE_NAME, storeName == null ? "" : storeName);
        kv.put(K_STORE_ORG_ID, storeOrgId == null ? "" : String.valueOf(storeOrgId));
        kv.put(K_TENANT_NAME, tenantName == null ? "" : tenantName);
        kv.put(K_LAST_CHECK_AT, LocalDateTime.now().format(TS));
        kv.put(K_LAST_DETAIL, authorizeUserName == null ? "门店授权成功" : "门店授权成功（授权人 " + authorizeUserName + "）");
        configService.save(kv);

        SavedCredential saved = new SavedCredential(storeName, storeOrgId, tenantName);
        // 兜底握手：只为了把「服务不可达」提前暴露出来，不改变本次授权的成功与否
        try {
            PetStoreApiClient.HandshakeOutcome outcome = apiClient.handshake(credential);
            if (outcome.isConnected()) {
                if (outcome.getStoreName() != null && !outcome.getStoreName().isEmpty()) {
                    saved.storeName = outcome.getStoreName();
                    kv.clear();
                    kv.put(K_STORE_NAME, outcome.getStoreName());
                    kv.put(K_TENANT_NAME, outcome.getTenantName() == null ? "" : outcome.getTenantName());
                    kv.put(K_STORE_ORG_ID, outcome.getStoreOrgId() == null ? "" : String.valueOf(outcome.getStoreOrgId()));
                    kv.put(K_LAST_DETAIL, "门店授权成功，握手已确认");
                    configService.save(kv);
                }
            } else if (outcome.getState() == PetStoreLinkState.INVALID) {
                kv.clear();
                kv.put(K_STATE, PetStoreLinkState.INVALID.name());
                kv.put(K_STORE_NAME, "");
                kv.put(K_LAST_DETAIL, outcome.getDetail());
                configService.save(kv);
            } else {
                kv.clear();
                kv.put(K_LAST_DETAIL, "门店授权成功，但暂时连不上绒宠社（" + outcome.getDetail() + "）");
                configService.save(kv);
            }
        } catch (RuntimeException e) {
            log.warn("授权后握手异常（已忽略，不影响凭证已保存）：{}", e.getMessage());
        }
        log.info("已保存授权得到的凭证：门店 {}（appKey {}）", saved.storeName, credential.getAppKeyMasked());
        return saved;
    }

    /** 授权写入后的门店信息（握手成功时用绒宠社回的刷新一遍） */
    public static final class SavedCredential {
        private String storeName;
        private final Long storeOrgId;
        private final String tenantName;

        SavedCredential(String storeName, Long storeOrgId, String tenantName) {
            this.storeName = storeName;
            this.storeOrgId = storeOrgId;
            this.tenantName = tenantName;
        }

        public String getStoreName() {
            return storeName;
        }

        public Long getStoreOrgId() {
            return storeOrgId;
        }

        public String getTenantName() {
            return tenantName;
        }
    }

    /**
     * 「测试连接」：用本地已保存的凭证再握一次手，并把结果落成页面状态。
     * 这是把「凭证无效」「服务不可达」同步到本地的唯一入口（撤销后靠它自动变为需重新授权）。
     */
    public HandshakeOutcome verify() {
        PetStoreCredential credential = currentCredential();
        if (credential.isBlank()) {
            applyState(PetStoreLinkState.UNLINKED, null, null, null, "未填写凭证");
            return HandshakeOutcome.unlinked();
        }
        if (!properties.isConfigured()) {
            // 地址没配（内网自测机器）：不算凭证问题，按「服务不可达」提示去改 config/application.yml
            applyState(PetStoreLinkState.UNREACHABLE, null, null, null, "未配置 app.pet-store-api.base-url");
            return HandshakeOutcome.unreachable("未配置 app.pet-store-api.base-url");
        }
        HandshakeOutcome outcome = apiClient.handshake(credential);
        switch (outcome.getState()) {
            case CONNECTED:
                applyState(PetStoreLinkState.CONNECTED, outcome.getStoreName(),
                        outcome.getStoreOrgId() == null ? null : String.valueOf(outcome.getStoreOrgId()),
                        outcome.getTenantName(), outcome.getDetail());
                log.info("握手成功：已连接 {}（{}）", outcome.getStoreName(), properties.normalizedBaseUrl());
                break;
            case INVALID:
                // 凭证被撤销 / appKey 不认：置为「凭证无效」，提示重新授权；本地凭证先留着，管理员换新的再覆盖
                applyState(PetStoreLinkState.INVALID, null, null, null, outcome.getDetail());
                log.warn("握手被拒：凭证无效（{}）", outcome.getDetail());
                break;
            default:
                // 服务不可达：只更新时间与原因，不动已有的门店信息，避免一次网络抖动就把「已连接」抹掉
                applyState(PetStoreLinkState.UNREACHABLE,
                        configService.get(K_STORE_NAME, ""), configService.get(K_STORE_ORG_ID, ""),
                        configService.get(K_TENANT_NAME, ""), outcome.getDetail());
                log.warn("握手失败：服务不可达（{}）", outcome.getDetail());
                break;
        }
        return outcome;
    }

    /** 启动时静默检查一次：只在「本地有凭证」时握手，失败也只写状态，不抛异常、不拖慢启动 */
    public void verifyOnStartupQuietly() {
        try {
            if (!currentCredential().isBlank()) {
                verify();
            }
        } catch (Exception e) {
            log.warn("启动时握手异常（已忽略，不影响登录与收银）：{}", e.getMessage());
        }
    }

    /** 本地解除关联：只清本地，不调用绒宠社（ADR-0016「撤销」：本地解除是本地行为） */
    public void unlinkLocally() {
        Map<String, String> kv = new LinkedHashMap<>();
        kv.put(K_APP_KEY, "");
        kv.put(K_APP_SECRET, "");
        kv.put(K_STATE, PetStoreLinkState.UNLINKED.name());
        kv.put(K_STORE_NAME, "");
        kv.put(K_STORE_ORG_ID, "");
        kv.put(K_TENANT_NAME, "");
        kv.put(K_LAST_CHECK_AT, "");
        kv.put(K_LAST_DETAIL, "");
        configService.save(kv);
        log.info("本地解除绒宠社关联（未调用绒宠社接口）");
    }

    private void applyState(PetStoreLinkState state, String storeName, String storeOrgId,
                            String tenantName, String detail) {
        Map<String, String> kv = new LinkedHashMap<>();
        kv.put(K_STATE, state.name());
        kv.put(K_STORE_NAME, storeName == null ? "" : storeName);
        kv.put(K_STORE_ORG_ID, storeOrgId == null ? "" : storeOrgId);
        kv.put(K_TENANT_NAME, tenantName == null ? "" : tenantName);
        kv.put(K_LAST_CHECK_AT, LocalDateTime.now().format(TS));
        kv.put(K_LAST_DETAIL, detail == null ? "" : detail);
        configService.save(kv);
    }

}
