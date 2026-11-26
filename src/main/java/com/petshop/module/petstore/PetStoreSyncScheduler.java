package com.petshop.module.petstore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 会员建档的后台补发线程（ADR-0016「离线」）。
 *
 * <p>为什么是「自己的单线程」而不是 {@code @Scheduled(fixedDelay)}：后者默认与整个应用共用一个调度线程，
 * 一次断网把超时等满（默认连接 3 秒 + 读取 5 秒 × 一批 20 条）就会连带拖慢每日待办、备份等定时任务。
 * 这里起一个独立的守护线程，且用一个「上一轮还没跑完就不再起下一轮」的开关防止堆积。</p>
 *
 * <p>节奏：每 10 秒看一次队列，只挑出 {@code next_retry_at} 已到期的记录，所以真正的重试间隔由
 * {@link PetStoreSyncService} 的退避表决定（15s → 30s → 60s → 120s → 300s 封顶，之后一直按 5 分钟重试，
 * 不自动放弃）。绒宠社一直不可达时，这里只是一直连不上、一直留着待同步，收银、开卡、核销、寄养都走不到它。</p>
 */
@Component
public class PetStoreSyncScheduler implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(PetStoreSyncScheduler.class);

    /** 轮询间隔（秒）：比最短的退避间隔（15 秒）小，才能按时补发 */
    private static final int POLL_SECONDS = 10;

    private final PetStoreSyncService syncService;
    private ScheduledExecutorService executor;
    private final AtomicBoolean running = new AtomicBoolean(false);
    /** 连续失败次数：只用于日志降噪（一直连不上时不必每 10 秒喊一次） */
    private volatile int consecutiveBarren = 0;

    public PetStoreSyncScheduler(PetStoreSyncService syncService) {
        this.syncService = syncService;
    }

    /** 应用启动后立刻开跑（启动时的第一轮就是「上次没发完的补发」） */
    @Scheduled(initialDelay = 5_000, fixedDelay = Long.MAX_VALUE)
    public void start() {
        ensureStarted();
    }

    /** 幂等：重复调用只启动一次（测试里也可以直接调它把线程拉起来） */
    public synchronized void ensureStarted() {
        if (executor != null && !executor.isShutdown()) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "petstore-member-assure");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::tickQuietly, 0, POLL_SECONDS, TimeUnit.SECONDS);
        log.info("会员建档补发线程已启动（每 {} 秒扫描一次队列）", POLL_SECONDS);
    }

    /** 跑一轮；线程池里不抛异常（抛了就再也不会被调度） */
    private void tickQuietly() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            int ok = syncService.drainDue();
            if (ok > 0) {
                consecutiveBarren = 0;
                log.info("会员建档补发：本轮成功 {} 条", ok);
            } else {
                consecutiveBarren++;
                if (consecutiveBarren == 1 || consecutiveBarren % 30 == 0) {
                    log.info("会员建档补发：本轮没有可发/成功的记录（连续 {} 轮）", consecutiveBarren);
                }
            }
        } catch (Exception e) {
            // 队列库被锁、解析异常……都是本机问题：记日志，下一轮接着试
            log.warn("会员建档补发轮次异常（已忽略，下一轮继续）：{}", e.getMessage());
        } finally {
            running.set(false);
        }
    }

    /** 测试/关停时立即跑一轮并等它跑完（不等轮询间隔） */
    public void runOnceNow() {
        tickQuietly();
    }

    public boolean isRunningTask() {
        return running.get();
    }

    @Override
    public void destroy() {
        synchronized (this) {
            if (executor != null) {
                executor.shutdownNow();
                executor = null;
            }
        }
    }
}
