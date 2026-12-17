package com.acme.shop.controller

import com.acme.shop.service.InventoryService
import com.acme.shop.tenancy.AccessControl
import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micronaut.http.annotation.*

import jakarta.validation.constraints.Min

@CompileStatic
@Controller('/api/inventory')
class InventoryController {

    private final InventoryService inventory
    private final TenantContext tenantContext
    private final AccessControl access

    InventoryController(InventoryService inventory, TenantContext tenantContext, AccessControl access) {
        this.inventory = inventory
        this.tenantContext = tenantContext
        this.access = access
    }

    @Get('/{productId}')
    Map<String, Object> available(long productId) {
        [tenantId: tenantContext.require(), productId: productId,
         available: inventory.available(tenantContext.require(), productId)]
    }

    /** 测试/压测辅助：初始化库存。仅 ADMIN 可操作。 */
    @Post('/{productId}/seed')
    Map<String, Object> seed(long productId, @Min(0L) int total) {
        access.requireAdmin()
        inventory.seed(tenantContext.require(), productId, total)
        available(productId)
    }
}
