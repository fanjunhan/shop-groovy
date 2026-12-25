package com.acme.shop.service

import groovy.transform.CompileStatic
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * 本地进程锁（v4.13 P1-10，注意：<b>并非跨实例分布式锁</b>）。
 *
 * <p>仅用于<b>单实例</b>环境或实例内并发保护；多实例部署下必须替换为 Redis SET NX PX 等实现，
 * 调用方不得把它当作跨实例互斥屏障（TTL 自动过期也未提供，临界区必须在 try-with-resources 内 close）。
 *
 * <p>内部采用固定 256 桶条带锁（不同 key 哈希同桶时共享一把锁，仅影响并发度不影响正确性），
 * 避免无界 Map 随订单号等高基数 key 持续膨胀。
 *
 * <p>用法（第三个参数是<b>获取锁的最长等待毫秒数</b>，不是锁的持有 TTL）：
 * <pre>
 * def handle = lockService.tryLock("t-shop", "order:" + orderId, 5000)
 * if (handle != null) {
 *     try { doCriticalWork() } finally { handle.close() }
 * }
 * </pre>
 */
@CompileStatic
@Singleton
class DistributedLockService {

    private static final log = LoggerFactory.getLogger(DistributedLockService)
    private static final int STRIPE_COUNT = 256

    private final ReentrantLock[] stripes = new ReentrantLock[STRIPE_COUNT]

    DistributedLockService() {
        for (int i = 0; i < STRIPE_COUNT; i++) {
            stripes[i] = new ReentrantLock()
        }
    }

    /**
     * 尝试获取锁，返回 AutoCloseable（close 时释放）。
     *
     * @param waitMillis 获取锁的最长等待毫秒数（超时仍拿不到返回 null）；锁本身不设自动过期
     */
    LockHandle tryLock(String tenantId, String key, long waitMillis) {
        String fullKey = "${tenantId}:${key}"
        ReentrantLock lock = stripes[Math.floorMod(fullKey.hashCode(), STRIPE_COUNT)]
        boolean acquired
        try {
            acquired = lock.tryLock(Math.max(0L, waitMillis), TimeUnit.MILLISECONDS)
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt()
            return null
        }
        if (!acquired) {
            log.warn('lock acquire failed key={}', fullKey)
            return null
        }
        log.debug('lock acquired key={}', fullKey)
        return new LockHandle(lock, fullKey)
    }

    static class LockHandle implements AutoCloseable {
        private final ReentrantLock lock
        private final String key

        LockHandle(ReentrantLock lock, String key) {
            this.lock = lock
            this.key = key
        }

        @Override
        void close() {
            try {
                lock.unlock()
                log.debug('lock released key={}', key)
            } catch (Exception e) {
                log.warn('lock release error key={}: {}', key, e.message)
            }
        }
    }
}
