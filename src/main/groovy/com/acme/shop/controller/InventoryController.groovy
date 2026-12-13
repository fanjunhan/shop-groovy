package com.acme.shop.controller

import com.acme.shop.service.InventoryService
import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micronaut.http.annotation.*
import io.micronaut.security.annotation.Secured
import io.micronaut.security.rules.SecurityRule

import jakarta.validation.constraints.Min

@CompileStatic
@Controller('/api/inventory')
@Secured(SecurityRule.IS_ANONYMOUS)
class InventoryController {

    private final InventoryService inventory
    private final TenantContext tenantContext

    InventoryController(InventoryService inventory, TenantContext tenantContext) {
        this.inventory = inventory
        this.tenantContext = tenantContext
    }

    @Get('/{productId}')
    Map<String, Object> available(long productId) {
        [tenantId: tenantContext.require(), productId: productId,
         available: inventory.available(tenantContext.require(), productId)]
    }

    /** 测试/压测辅助：初始化库存。 */
    @Post('/{productId}/seed')
    Map<String, Object> seed(long productId, @Min(0L) int total) {
        inventory.seed(tenantContext.require(), productId, total)
        available(productId)
    }
}
