package com.petshop.module.system;

import com.petshop.module.petstore.PetStoreLinkService;
import com.petshop.module.petstore.PetStoreLinkState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 备份脱敏（ticket #32，ADR-0016「配置落位」：备份时凭证脱敏）。
 *
 * <p>验收的核心是三件事，缺一都不算做完：</p>
 * <ol>
 *     <li><b>备份文件里没有明文凭证</b>：每日备份与手动备份都是 {@code VACUUM INTO} 出来的 .db，
 *         这里直接读那个文件（字节级搜 appSecret 原文），并在 SQLite 里查 {@code store_config} 的两行；</li>
 *     <li><b>备份文件本身仍然完整可用</b>：{@code PRAGMA integrity_check} 是 ok、必需表齐全，
 *         也就是说恢复前的校验不会被脱敏破坏；</li>
 *     <li><b>恢复脱敏备份后系统仍能工作</b>：凭证已不在，页面显示「需重新授权」而不是「服务不可达」，
 *         登录、客户、开单照常——店长点一次「去授权」即可。</li>
 * </ol>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:sqlite:./target/backup-redact-test.db",
        "app.data-dir=./target/backup-redact-data",
        "app.backup-dir=./target/backup-redact-data/backup",
        // 指向一个没人监听的端口：这里只关心凭证有没有被脱敏，不需要真的连上绒宠社
        "app.pet-store-api.base-url=http://127.0.0.1:1",
        "app.pet-store-api.max-attempts=1",
        "app.pet-store-api.retry-backoff-ms=10",
        "app.pet-store-api.connect-timeout-ms=200",
        "app.pet-store-api.read-timeout-ms=200"
})
@AutoConfigureMockMvc
class BackupRedactionIntegrationTest {

    /** 假的凭证：故意做得不像 UUID，才能在备份文件字节里一搜就中 */
    private static final String APP_KEY = "redact-test-app-key-8f3c1d";
    private static final String APP_SECRET = "redact-test-app-secret-2b9e4a7c";
    private static final String RETIRED_STORE = "宠宝之家";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private BackupService backupService;

    @Autowired
    private PetStoreLinkService linkService;

    @Autowired
    private ConfigService configService;

    private MockHttpSession session;

    @BeforeEach
    void setUp() throws Exception {
        // 主库里放一对真实凭证（脱敏只针对备份文件，主库照旧）
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_app_key', ?)", APP_KEY);
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_app_secret', ?)", APP_SECRET);
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_link_state', 'CONNECTED')");
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_store_name', ?)", RETIRED_STORE);
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_last_store_name', '')");
        jdbc.update("INSERT OR REPLACE INTO store_config(k, v) VALUES('petstore_store_org_id', '137')");
        reloadConfig();

        session = new MockHttpSession();
        mockMvc.perform(post("/login").session(session)
                .param("username", "admin").param("password", "123456")).andReturn();
    }

    // ==================== 验收③：备份文件不含明文 appSecret ====================

    /** 手动备份（页面上点「立即备份」走的就是这条）：备份文件里凭证是占位值，字节里搜不到原文 */
    @Test
    void testManualBackup_containsNoPlaintextCredential() throws Exception {
        // 从页面触发，验证的是店长真会走的那条路径
        List<String> before = backupService.listBackups();
        mockMvc.perform(post("/system/backup").session(session)).andReturn();
        Path file = newBackupSince(before);
        assertTrue(Files.size(file) > 0, "备份文件不应为空");

        // 1) 字节级：整份文件里搜不到凭证原文（appKey 与 appSecret 都算凭证）
        String raw = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
        assertFalse(raw.contains(APP_SECRET), "备份文件里不能出现明文 appSecret");
        assertFalse(raw.contains(APP_KEY), "备份文件里不能出现明文 appKey");

        // 2) SQLite 层：两行都变成了占位值
        assertEquals(BackupService.REDACTED, backupValue(file, PetStoreLinkService.K_APP_SECRET));
        assertEquals(BackupService.REDACTED, backupValue(file, PetStoreLinkService.K_APP_KEY));

        // 3) 主库不受影响：当前会话里的凭证仍是原文（脱敏只动备份文件）
        assertEquals(APP_SECRET, configService.get(PetStoreLinkService.K_APP_SECRET, ""));
    }

    /** 脱敏不能破坏备份完整性：恢复前的 PRAGMA integrity_check 与必需表校验都要照常通过 */
    @Test
    void testBackup_stillPassesRestoreValidation() throws Exception {
        String name = backupService.manualBackup();
        Path file = Paths.get("./target/backup-redact-data/backup").resolve(name);
        assertTrue(Files.isRegularFile(file));

        try (Connection c = DriverManager.getConnection(jdbcUrl(file));
             Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("PRAGMA integrity_check")) {
                assertTrue(rs.next());
                assertEquals("ok", rs.getString(1).toLowerCase(), "脱敏后备份文件仍必须通过完整性校验");
            }
            // 恢复前校验的必需表（OpsController#validateDb）
            for (String table : new String[]{"bill", "customer", "product", "sys_user", "product_batch"}) {
                try (ResultSet rs = st.executeQuery(
                        "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='" + table + "'")) {
                    assertTrue(rs.next());
                    assertEquals(1, rs.getInt(1), "备份文件应仍包含必需表：" + table);
                }
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sys_user WHERE role='ADMIN' AND is_active=1")) {
                assertTrue(rs.next());
                assertTrue(rs.getInt(1) >= 1, "备份文件里应仍有可用管理员");
            }
        }
    }

    /** 备份目录里不留 -wal / -shm 旁文件：店里拷走的往往只有那个 .db，旁文件容易漏拷 */
    @Test
    void testBackup_leavesNoWalSidecarFiles() throws Exception {
        Path file = freshBackup();
        assertFalse(Files.exists(Paths.get(file + "-wal")), "备份不应留下 -wal（否则明文可能还在里面）");
        assertFalse(Files.exists(Paths.get(file + "-shm")), "备份不应留下 -shm");
    }

    /**
     * 恢复脱敏备份后系统仍能工作（ADR-0016「换机恢复」）。
     *
     * <p>模拟「换机恢复」：把主库的凭证换成备份里的占位值（恢复就是把备份文件拷回 data/），
     * 清缓存后走一次启动检查，页面应显示「需重新授权」，并且登录、客户、开单都不受影响。</p>
     */
    @Test
    void testRestoreRedactedBackup_showsReauthorizeAndSystemStillWorks() throws Exception {
        // 取这次刚做的那份，不依赖「最新一份」：整批运行时备份目录里可能还有别的用例留下的旧文件
        Path file = freshBackup();

        // 用备份文件里的值覆盖主库（等价于「恢复」这个动作对 store_config 的影响）
        String backupKey = backupValue(file, PetStoreLinkService.K_APP_KEY);
        String backupSecret = backupValue(file, PetStoreLinkService.K_APP_SECRET);
        assertEquals(BackupService.REDACTED, backupSecret);
        jdbc.update("UPDATE store_config SET v = ? WHERE k = 'petstore_app_key'", backupKey);
        jdbc.update("UPDATE store_config SET v = ? WHERE k = 'petstore_app_secret'", backupSecret);
        reloadConfig();

        // 启动时的静默检查：不握手（没凭证），把状态置成「需重新授权」
        linkService.verifyOnStartupQuietly();
        assertEquals(PetStoreLinkState.INVALID, linkService.currentView().getState());
        assertNotEquals("CONNECTED", configValue(PetStoreLinkService.K_STATE));

        String page = mockMvc.perform(get("/system/petstore").session(session))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(headline(page).startsWith("需重新授权"), "恢复后应显示需重新授权，实际：" + headline(page));
        assertTrue(page.contains("备份里不含凭证"), "页面应说明为什么需要重新授权");
        assertTrue(page.contains("需重新授权（原门店 " + RETIRED_STORE + "）"),
                "恢复后应说清是原门店、而不是「已不认本机凭证」：" + headline(page));
        assertFalse(page.contains("已不认本机凭证"), "恢复脱敏备份不是被绒宠社拒绝，措辞不能写成拒绝");
        assertFalse(page.contains("REDACTED"), "占位值本身不该露在页面上");
        assertFalse(page.contains(PetStoreLinkState.UNREACHABLE.getHint()),
                "不应把「凭证已不在」误报成服务不可达");

        // 收银照常
        mockMvc.perform(get("/").session(session)).andReturn();
        mockMvc.perform(get("/customers").session(session)).andReturn();
        mockMvc.perform(get("/bills/new").session(session)).andReturn();
    }

    /**
     * 真实路径的回归：直接改库（模拟恢复把备份里的值写回来）后，**不调启动检查**也要认得出占位值。
     *
     * <p>换机恢复时用户不一定会重启（也不一定点了「测试连接」），页面一定要直接显示需重新授权，
     * 而不是拿占位值去签名然后报「服务不可达」。</p>
     */
    @Test
    void testRedactedCredentialInDb_isNeverUsedForSignature() throws Exception {
        jdbc.update("UPDATE store_config SET v = ? WHERE k = 'petstore_app_key'", BackupService.REDACTED);
        jdbc.update("UPDATE store_config SET v = ? WHERE k = 'petstore_app_secret'", BackupService.REDACTED);
        reloadConfig();

        assertTrue(linkService.currentCredential().isBlank(), "占位值不能当成真凭证");
        assertTrue(linkService.isRedactedBackupRestore());
        assertEquals(PetStoreLinkState.INVALID, linkService.currentView().getState(), "直接读页面就该是需重新授权");
    }

    // ==================== 辅助 ====================

    /** 手动做一次备份，按返回的文件名取文件（不猜「最新一份」：目录里可能还有别的用例留下的备份） */
    private Path freshBackup() throws Exception {
        Path file = backupDir.resolve(backupService.manualBackup());
        assertTrue(Files.exists(file), "手动备份应生成文件：" + file);
        return file;
    }

    private final Path backupDir = Paths.get("./target/backup-redact-data/backup");

    /** 页面触发备份拿不到文件名：取「备份前没有、现在最新的那份」 */
    private Path newBackupSince(List<String> before) {
        for (String name : backupService.listBackups()) {
            if (!before.contains(name)) {
                return backupDir.resolve(name);
            }
        }
        throw new AssertionError("页面点备份后应多出一份新备份，备份前：" + before);
    }

    private static String jdbcUrl(Path file) {
        return "jdbc:sqlite:" + file.toAbsolutePath().toString().replace("\\", "/");
    }

    /** 直接查备份文件（不是主库）里某个 store_config 的值 */
    private String backupValue(Path file, String key) throws Exception {
        try (Connection c = DriverManager.getConnection(jdbcUrl(file));
             java.sql.PreparedStatement ps = c.prepareStatement("SELECT v FROM store_config WHERE k = ?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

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

    private void reloadConfig() {
        try {
            java.lang.reflect.Field f = configService.getClass().getDeclaredField("cache");
            f.setAccessible(true);
            ((java.util.Map<?, ?>) f.get(configService)).clear();
        } catch (Exception e) {
            throw new IllegalStateException("清 ConfigService 缓存失败", e);
        }
    }
}
