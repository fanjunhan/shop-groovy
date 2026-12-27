package com.acme.shop.service

import com.acme.shop.error.ApiException
import com.acme.shop.repo.InventoryRepository
import groovy.transform.CompileStatic
import io.micrometer.core.annotation.Timed
import io.micronaut.context.annotation.Property
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.util.concurrent.ThreadLocalRandom

/**
 * 库存扣减：分桶 + 条件更新。
 * 每个商品拆成 N 个桶，下单在桶内随机起点轮询；UPDATE ... WHERE available >= :qty
 * 受影响的单行条件更新等价于 DynamoDB UpdateItem + ConditionExpression。
 * 当单桶都不足但总量足够时，自动跨多桶拆分扣减；全部桶总量不足 → 409，不产生超卖。
 */
@CompileStatic
@Singleton
class InventoryService {

    private static final int MAX_BUCKET_RETRIES = 3
    private final InventoryRepository repo
    private final com.acme.shop.tenancy.TenantContext tenantContext
    private final int buckets
    private final boolean oversellProtection
    private final log = LoggerFactory.getLogger(InventoryService)

    InventoryService(InventoryRepository repo,
                     com.acme.shop.tenancy.TenantContext tenantContext,
                     @Property(name = 'shop.inventory.buckets', defaultValue = '10') int buckets,
                     @Property(name = 'shop.inventory.oversell-protection', defaultValue = 'true') boolean oversellProtection) {
        this.repo = repo
        this.tenantContext = tenantContext
        this.buckets = Math.max(1, buckets)
        this.oversellProtection = oversellProtection
    }

    void seed(String tenantId, Long productId, int total) {
        repo.deleteByTenantIdAndProductId(tenantId, productId)
        int base = total.intdiv(buckets)
        int rem = total % buckets
        for (int i = 0; i < buckets; i++) {
            int amount = base + (i < rem ? 1 : 0)
            repo.save(new com.acme.shop.domain.InventoryItem(tenantId, productId, i, amount))
        }
    }

    int available(String tenantId, Long productId) {
        return repo.sumAvailable(tenantId, productId)
    }

    /** 便捷重载：tenant 从当前请求/测试上下文取。 */
    int available(Long productId) {
        return available(tenantContext.require(), productId)
    }

    /** 单个分桶的扣减切片，供调用方按桶写预留与回滚。 */
    static final class Slice {
        final int bucket
        final int qty
        Slice(int bucket, int qty) { this.bucket = bucket; this.qty = qty }
    }

    /** 兼容旧调用方：返回首个命中桶号；业务下单请改用 {@link #reserveBuckets} 以完整记录跨桶切片。 */
    @Timed('inventory.reserve')
    int reserve(String tenantId, Long productId, int qty) {
        reserveBuckets(tenantId, productId, qty).first().bucket
    }

    /**
     * 扣减库存并返回全部命中桶的切片；总量不足抛 409。
     * 先一次读快照评估总量并随机起点轮询；每个桶的条件 UPDATE 以「快照可用量、剩余需求」较小值为准，
     * 最终裁决仍以 UPDATE 受影响行数为准，并发过期时释放本轮已扣切片并重读快照，绝不超卖。
     */
    @Timed('inventory.reserve')
    List<Slice> reserveBuckets(String tenantId, Long productId, int qty) {
        if (qty <= 0) throw new ApiException.BadRequest('数量必须大于 0', 'QTY_INVALID')
        if (!oversellProtection) return [new Slice(0, qty)]

        for (int pass = 0; pass < MAX_BUCKET_RETRIES; pass++) {
            List<com.acme.shop.domain.InventoryItem> items = repo.findByTenantIdAndProductId(tenantId, productId)
            if (items.isEmpty()) {
                throw new ApiException.Conflict("商品 ${productId} 库存不足", 'INSUFFICIENT_STOCK')
            }
            long total = 0L
            for (def it : items) total += it.available
            if (total < qty) {
                throw new ApiException.Conflict("商品 ${productId} 库存不足", 'INSUFFICIENT_STOCK')
            }

            int remaining = qty
            List<Slice> slices = [] as List<Slice>
            int start = ThreadLocalRandom.current().nextInt(items.size())
            for (int i = 0; i < items.size() && remaining > 0; i++) {
                def it = items[(start + i) % items.size()]
                if (it.available <= 0) continue
                int take = Math.min(it.available, remaining)
                if (repo.tryReserve(tenantId, productId, it.bucket, take) == 1) {
                    slices << new Slice(it.bucket, take)
                    remaining -= take
                    log.debug('reserved tenant={} product={} bucket={} qty={} pass={}',
                            tenantId, productId, it.bucket, take, pass)
                }
            }
            if (remaining == 0) return slices
            // 部分桶被并发抢先：回补本轮已扣切片，下一轮重新读快照再判
            for (def s : slices) repo.release(tenantId, productId, s.bucket, s.qty)
        }
        throw new ApiException.Conflict("商品 ${productId} 库存不足", 'INSUFFICIENT_STOCK')
    }

    void release(String tenantId, Long productId, int bucket, int qty) {
        if (qty <= 0) return
        int affected = repo.release(tenantId, productId, bucket, qty)
        if (affected != 1) {
            log.warn('release 未命中: tenant={} product={} bucket={} qty={}', tenantId, productId, bucket, qty)
        }
    }
}
