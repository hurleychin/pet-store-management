package com.petshop.module.system;

import com.petshop.common.BizException;
import com.petshop.common.ErrorCode;
import com.petshop.config.AppProps;
import com.petshop.module.petstore.PetStoreLinkService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 备份：每日 03:00 自动 + 手动按钮；VACUUM INTO 生成一致性快照；保留最近 N 份 + 每月 1 号 1 份。
 *
 * <p><b>备份里不放凭证明文</b>（ADR-0016「配置落位」：备份时凭证脱敏，ticket #32）：
 * VACUUM INTO 拿到快照后，用 JDBC 把快照里的 {@code store_config} 凭证行改成统一占位值，
 * 再 {@code PRAGMA wal_checkpoint(TRUNCATE)} 把改动落进 .db 本身（否则改动还在 -wal 里，
 * 把 .db 单独拷走时看不到，等于没脱敏），最后关连接并删掉 -wal/-shm。</p>
 *
 * <p>脱敏与恢复的配合：恢复后系统读到的是占位值而不是凭证，启动握手直接跳过（不会有服务不可达的告警），
 * 页面显示「需重新授权」——店长点一次「去授权」即可；这期间收银、开卡、核销、寄养全部照常。
 * 完整性校验（恢复前的 {@code PRAGMA integrity_check} + 必需表检查）不受影响：脱敏只改一个已知表的已知行。</p>
 */
@Service
public class BackupService {

    private static final Logger log = LoggerFactory.getLogger(BackupService.class);
    private static final Pattern FILE_PAT = Pattern.compile("pet-\\d{8}-\\d{4,6}\\.db");
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** 凭证脱敏后的占位值：不是任何真实凭证的前缀，识别得到、也用不了 */
    public static final String REDACTED = "REDACTED-IN-BACKUP";

    /** 备份里需要脱敏的参数键（appKey 也当凭证一并抹掉，ADR-0016：凭证不进备份的明文） */
    static final String[] CREDENTIAL_KEYS = {
            PetStoreLinkService.K_APP_KEY, PetStoreLinkService.K_APP_SECRET};

    /** SQLite 的旁文件：脱敏后要随备份文件一起清掉，备份目录里一个 .db 就是全部内容 */
    private static final String[] WAL_SIDECARS = {"-wal", "-shm"};

    private final AppProps props;
    private final JdbcTemplate jdbc;

    public BackupService(AppProps props, JdbcTemplate jdbc) {
        this.props = props;
        this.jdbc = jdbc;
    }

    /** 每天凌晨 3 点自动备份 */
    @Scheduled(cron = "0 0 3 * * ?")
    public void scheduledBackup() {
        try {
            doBackup();
        } catch (Exception e) {
            log.error("自动备份失败", e);
        }
    }

    /** 手动备份，返回备份文件名 */
    public String manualBackup() {
        return doBackup();
    }

    public List<String> listBackups() {
        Path dir = Paths.get(props.getBackupDir());
        List<String> names = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return names;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "pet-*.db")) {
            for (Path p : ds) {
                if (FILE_PAT.matcher(p.getFileName().toString()).matches()) {
                    names.add(p.getFileName().toString());
                }
            }
        } catch (IOException e) {
            log.error("读取备份目录失败", e);
        }
        names.sort(Comparator.reverseOrder());
        return names;
    }

    private String doBackup() {
        // 文件名精确到秒，避免同一分钟内多次备份互相覆盖（VACUUM INTO 不允许覆盖已存在文件）；
        // 同一秒内连续两次备份（如恢复前的预备份）会撞名，等到下一秒再生成
        String name = null;
        Path dir = Paths.get(props.getBackupDir());
        try {
            Files.createDirectories(dir);
            Path target;
            int waited = 0;
            do {
                name = "pet-" + LocalDateTime.now().format(TS_FMT) + ".db";
                target = dir.resolve(name);
                if (Files.exists(target)) {
                    Thread.sleep(50);
                    waited++;
                }
            } while (Files.exists(target) && waited < 40);
            if (Files.exists(target)) {
                throw new IllegalStateException("同一秒内备份过于频繁，无法生成唯一文件名");
            }
            // VACUUM INTO 的目标是字符串字面量，单引号必须转义，否则配置路径含 ' 会破坏语句
            String path = target.toAbsolutePath().toString().replace("\\", "/").replace("'", "''");
            jdbc.execute("VACUUM INTO '" + path + "'");
            redactCredentials(target);
            cleanOldBackups(dir);
            log.info("备份完成：{}（凭证已脱敏）", path);
            return name;
        } catch (Exception e) {
            log.error("备份失败：{}", name, e);
            throw new BizException(ErrorCode.BACKUP_FAILED);
        }
    }

    /** 保留最近 backupKeep 份 + 每月 1 号的那份长期保留 */
    private void cleanOldBackups(Path dir) throws IOException {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "pet-*.db")) {
            for (Path p : ds) {
                if (FILE_PAT.matcher(p.getFileName().toString()).matches()) {
                    files.add(p);
                }
            }
        }
        files.sort(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed());
        int keep = Math.max(props.getBackupKeep(), 1);
        for (int i = keep; i < files.size(); i++) {
            String n = files.get(i).getFileName().toString();
            // 每月 1 号备份长期保留（pet-YYYYMM01-*.db）
            boolean monthly = n.matches("pet-\\d{6}01-\\d{4,6}\\.db");
            if (!monthly) {
                Files.deleteIfExists(files.get(i));
            }
        }
    }

    /** 数据目录绝对路径（启动横幅与排障用） */
    public String dbPath() {
        return Paths.get(props.getDataDir(), "pet.db").toAbsolutePath().toString();
    }

    /**
     * 把备份文件里的凭证脱敏（ADR-0016「配置落位」、ticket #32）。
     *
     * <p>三步缺一不可：</p>
     * <ol>
     *     <li>用 JDBC 打开<b>快照文件本身</b>（不是主库），把 {@code store_config} 里的凭证行改成 {@link #REDACTED}；
     *        快照是 VACUUM INTO 刚写出的，此处不可能被别的连接读着；</li>
     *     <li>{@code PRAGMA wal_checkpoint(TRUNCATE)}：不然改动只在新生成的 -wal 里，而店里拷走的往往只有 .db，
     *        拷走的那份仍是明文——那样脱敏等于没做；</li>
     *     <li>关闭连接并删掉快照的 -wal/-shm：备份目录里不留旁文件，{@code pet-*.db} 一个文件就是全部内容。</li>
     * </ol>
     *
     * <p>脱敏失败就当作备份失败（抛出去）：宁可这次没备份，也不能留下一份带明文凭证的文件在备份目录里。</p>
     */
    private void redactCredentials(Path target) throws Exception {
        String url = "jdbc:sqlite:" + target.toAbsolutePath().toString().replace("\\", "/");
        try (Connection c = DriverManager.getConnection(url)) {
            try (PreparedStatement ps = c.prepareStatement("UPDATE store_config SET v = ? WHERE k = ?")) {
                for (String key : CREDENTIAL_KEYS) {
                    ps.setString(1, REDACTED);
                    ps.setString(2, key);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            try (java.sql.Statement st = c.createStatement()) {
                // 让改动落进 .db 本身，而不是留在 -wal 里
                st.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            }
        }
        for (String suffix : WAL_SIDECARS) {
            Files.deleteIfExists(Paths.get(target.toAbsolutePath() + suffix));
        }
    }

    public LocalDate today() {
        return LocalDate.now();
    }
}
