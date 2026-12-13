package com.acme.shop.controller

import com.acme.shop.domain.Product
import com.acme.shop.dto.ProductView
import com.acme.shop.service.CatalogService
import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.*
import io.micronaut.security.annotation.Secured
import io.micronaut.security.rules.SecurityRule
import io.micronaut.validation.Validated

import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank

@CompileStatic
@Validated
@Controller('/api/catalog')
@Secured(SecurityRule.IS_ANONYMOUS)
class CatalogController {

    private final CatalogService catalog
    private final TenantContext tenantContext

    CatalogController(CatalogService catalog, TenantContext tenantContext) {
        this.catalog = catalog
        this.tenantContext = tenantContext
    }

    @Get
    List<ProductView> list() { catalog.listActive() }

    @Get('/{id}')
    ProductView get(long id) { catalog.get(id) }

    @Post
    HttpResponse<Product> create(@NotBlank String sku, @NotBlank String name, @Min(1L) long priceCents) {
        HttpResponse.created(catalog.create(sku, name, priceCents))
    }
}
