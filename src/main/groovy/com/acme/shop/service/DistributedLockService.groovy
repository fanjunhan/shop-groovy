package com.acme.shop.service

import groovy.transform.CompileStatic
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * 分布式锁（v4.13 P1-10）。
 *
 * <p>当前实现为 JVM 内存锁（{@link ReentrantLock}），用于单实例环境。
 * 预留 {@code tryLock(tenantId, key, ttlMillis)} 接口，未来可切换为 Redis SET NX EX 实现
 * （{@code RedisDistributedLock}），无需修改调用方代码。
 *
 * <p>用法：
 * <pre>
 * try (def ignored = lockService.tryLock("t-shop", "order:" + orderId, 5000)) {
 *     // 临界区
 * }
 * </pre>
 */
@CompileStatic
@Singleton
class DistributedLockService {

    private static final log = LoggerFactory.getLogger(DistributedLockService)

    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>()

    /**
     * 尝试获取锁，返回 AutoCloseable（close 时释放）。
     * 获取失败返回 null（调用方应跳过/重试）。
     */
    LockHandle tryLock(String tenantId, String key, long ttlMillis) {
        String fullKey = "${tenantId}:${key}"
        ReentrantLock lock = locks.computeIfAbsent(fullKey, { new ReentrantLock() })
        boolean acquired
        try {
            acquired = lock.tryLock(ttlMillis, TimeUnit.MILLISECONDS)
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
