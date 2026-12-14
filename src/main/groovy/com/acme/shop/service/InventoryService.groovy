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
 * 全部桶都不足 → 409，不产生超卖。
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

    /** 扣减成功返回命中的桶号；失败抛 409。 */
    @Timed('inventory.reserve')
    int reserve(String tenantId, Long productId, int qty) {
        if (qty <= 0) throw new ApiException.BadRequest('数量必须大于 0', 'QTY_INVALID')
        if (!oversellProtection) return 0

        int start = ThreadLocalRandom.current().nextInt(buckets)
        for (int attempt = 0; attempt < Math.min(MAX_BUCKET_RETRIES, buckets); attempt++) {
            int bucket = (start + attempt) % buckets
            if (repo.tryReserve(tenantId, productId, bucket, qty) == 1) {
                log.debug('reserved tenant={} product={} bucket={} qty={}', tenantId, productId, bucket, qty)
                return bucket
            }
        }
        // 兜底：从 0 号桶顺序再扫一遍，覆盖前面随机起点都撞空的情况
        for (int bucket = 0; bucket < buckets; bucket++) {
            if (repo.tryReserve(tenantId, productId, bucket, qty) == 1) return bucket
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
