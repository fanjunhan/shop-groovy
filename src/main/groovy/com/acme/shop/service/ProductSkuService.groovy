package com.acme.shop.service

import com.acme.shop.domain.Product
import com.acme.shop.domain.ProductSku
import com.acme.shop.error.ApiException
import com.acme.shop.repo.ProductRepository
import com.acme.shop.repo.ProductSkuRepository
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.time.Instant

/**
 * 商品 SKU 管理（v4.12 P0-3）。
 *
 * <p>SPU（Product）下挂多个 SKU（ProductSku），每个 SKU 有独立规格与定价。
 * 旧商品（无 SKU）保持 product_id 维度兼容；新商品可通过 createSku 添加规格。
 */
@CompileStatic
@Singleton
class ProductSkuService {

    private static final log = LoggerFactory.getLogger(ProductSkuService)

    private final ProductSkuRepository skuRepo
    private final ProductRepository productRepo

    ProductSkuService(ProductSkuRepository skuRepo, ProductRepository productRepo) {
        this.skuRepo = skuRepo
        this.productRepo = productRepo
    }

    /** 查询某 SPU 下所有活跃 SKU。 */
    List<ProductSku> listSkus(String tenantId, Long productId) {
        skuRepo.findActiveByProductId(tenantId, productId, 100)
    }
    /** 按 skuCode 查 SKU（下单/购物车用）。 */
    ProductSku requireBySkuCode(String tenantId, String skuCode) {
        skuRepo.findActiveBySkuCode(tenantId, skuCode).orElseThrow {
            new ApiException.NotFound("SKU $skuCode 不存在或已下架", 'SKU_NOT_FOUND')
        }
    }

    /**
     * 创建 SKU。priceCents 为 null 时继承 SPU 定价。
     */
    ProductSku create(String tenantId, Long productId, String skuCode, String skuName,
                      @Nullable Long priceCents, @Nullable String attributes) {
        Product spu = productRepo.findByTenantIdAndId(tenantId, productId).orElseThrow {
            new ApiException.NotFound("商品 $productId 不存在", 'PRODUCT_NOT_FOUND')
        }
        // 检查 skuCode 唯一（快速路径，避免每次都撞数据库唯一约束）
        def existing = skuRepo.findActiveBySkuCode(tenantId, skuCode)
        if (existing.present) {
            throw new ApiException.Conflict("SKU 编码 $skuCode 已存在", 'SKU_CODE_DUPLICATE')
        }
        long price = priceCents != null ? priceCents : spu.priceCents
        // 一次 save 完成所有字段（避免先 save 再 update 的两次写入）
        ProductSku sku = new ProductSku(tenantId, productId, skuCode, skuName, price)
        sku.attributes = attributes
        try {
            sku = skuRepo.save(sku)
        } catch (Exception e) {
            // 并发竞态：两个请求同时通过 findActiveBySkuCode 检查，撞数据库唯一约束
            // H2/PG 都会在消息中包含 unique/duplicate/violation 等关键词
            String msg = e.message ?: ''
            if (msg.toLowerCase().contains('duplicate') || msg.toLowerCase().contains('unique')
                    || msg.toLowerCase().contains('violation') || msg.toLowerCase().contains('constraint')) {
                throw new ApiException.Conflict("SKU 编码 $skuCode 已存在", 'SKU_CODE_DUPLICATE')
            }
            throw e
        }
        log.info('sku created tenant={} productId={} skuCode={} price={}', tenantId, productId, skuCode, price)
        sku
    }

    /** 下架 SKU。 */
    void deactivate(String tenantId, Long skuId) {
        ProductSku sku = skuRepo.findByTenantAndId(tenantId, skuId).orElseThrow {
            new ApiException.NotFound("SKU $skuId 不存在", 'SKU_NOT_FOUND')
        }
        sku.active = false
        skuRepo.update(sku)
        log.info('sku deactivated tenant={} skuId={}', tenantId, skuId)
    }
}
