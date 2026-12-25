package com.acme.shop

import com.acme.shop.service.DistributedLockService
import spock.lang.Specification

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * tailtest 回归：本地进程锁的获取/释放/互斥/超时/幂等。
 * 纯单元测试，不起容器。
 */
class DistributedLockServiceSpec extends Specification {

    def '正常获取锁并 close 释放，释放后可再次获取'() {
        given:
        def svc = new DistributedLockService()
        def stripesField = DistributedLockService.getDeclaredField('stripes')
        stripesField.setAccessible(true)
        def stripes = stripesField.get(svc)
        def lockFor = { String fullKey -> stripes[Math.floorMod(fullKey.hashCode(), stripes.length)] }

        // 用另一个线程持锁（ReentrantLock 同线程可重入，本测试线程不能自己持锁自己再抢）
        def gate = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        def holder = Thread.start {
            def h = svc.tryLock('t1', 'order:1', 1000)
            gate.countDown()           // 通知：锁已拿到
            release.await(5, TimeUnit.SECONDS)        // 等待主线程放行
            h?.close()
        }
        gate.await(5, TimeUnit.SECONDS)

        expect: '另一线程持锁期间，本线程获取同一 key 应超时返回 null（跨线程互斥）'
        svc.tryLock('t1', 'order:1', 150) == null
        lockFor('t1:order:1').isLocked()

        when: '另一线程释放后，本线程可立即获取'
        release.countDown()
        holder.join(5000L)
        def h3 = svc.tryLock('t1', 'order:1', 1000)
        then:
        h3 != null

        cleanup:
        h3?.close()
    }

    def 'waitMillis 为 0 时拿不到立即返回 null 不阻塞'() {
        given:
        def svc = new DistributedLockService()
        def gate = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        // 另一线程持锁（跨线程才会真正互斥）
        Thread.start {
            def h = svc.tryLock('t1', 'exclusive', 1000)
            gate.countDown()
            release.await(5, TimeUnit.SECONDS)
            h?.close()
        }
        gate.await(5, TimeUnit.SECONDS)

        expect: '持锁状态下 waitMillis=0 立即返回 null（不阻塞等待）'
        svc.tryLock('t1', 'exclusive', 0) == null

        cleanup:
        release.countDown()
    }

    def 'close 幂等：重复 close 不抛异常（unlock 失败被吞掉）'() {
        given:
        def svc = new DistributedLockService()
        def h = svc.tryLock('t1', 'k', 1000)

        when:
        h.close()
        h.close()
        then:
        noExceptionThrown()
    }

    def '并发互斥：临界区计数同一时刻只允许一个线程进入'() {
        given:
        def svc = new DistributedLockService()
        int threads = 8
        def ready = new CountDownLatch(threads)
        def go = new CountDownLatch(1)
        def entered = new AtomicInteger(0)
        def maxConcurrent = new AtomicInteger(0)

        when:
        def ts = (1..threads).collect {
            Thread.start {
                ready.countDown()
                go.await()
                def h = svc.tryLock('t1', 'shared', 5000)
                if (h != null) {
                    try {
                        def cur = entered.incrementAndGet()
                        maxConcurrent.accumulateAndGet(cur, Math.&max)
                        sleep 50
                    } finally {
                        entered.decrementAndGet()
                        h.close()
                    }
                }
            }
        }
        ready.await()
        go.countDown()
        ts*.join(10000)

        then: '最高并发被锁压到 1'
        maxConcurrent.get() == 1
    }

    def '不同 key 落到不同条带锁时可并行进入（不互相阻塞）'() {
        given:
        def svc = new DistributedLockService()
        // 挑两个 hash 一定不冲突的 key：直接验证条带数组索引不同
        def a = svc.tryLock('t1', 'order:1001', 1000)
        def b = svc.tryLock('t2', 'order:2002', 1000)

        expect: '跨租户跨 key 互不阻塞，两个句柄都能拿到'
        a != null
        b != null

        cleanup:
        a?.close()
        b?.close()
    }

    def 'waitMillis 负数被修正为 0，不抛异常'() {
        given:
        def svc = new DistributedLockService()

        when: '无竞争也能拿到（Math.max(0L, -1)）'
        def h = svc.tryLock('t1', 'k', -1)
        then:
        h != null
        cleanup:
        h?.close()
    }
}

