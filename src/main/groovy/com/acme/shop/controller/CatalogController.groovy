package com.acme.shop.controller

import com.acme.shop.domain.Product
import com.acme.shop.dto.ProductView
import com.acme.shop.service.CatalogService
import com.acme.shop.tenancy.AccessControl
import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.*
import io.micronaut.validation.Validated

import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank

@CompileStatic
@Validated
@Controller('/api/catalog')
class CatalogController {

    private final CatalogService catalog
    private final TenantContext tenantContext
    private final AccessControl access

    CatalogController(CatalogService catalog, TenantContext tenantContext, AccessControl access) {
        this.catalog = catalog
        this.tenantContext = tenantContext
        this.access = access
    }

    @Get
    List<ProductView> list() { catalog.listActive() }

    @Get('/{id}')
    ProductView get(long id) { catalog.get(id) }

    @Post
    HttpResponse<Product> create(@QueryValue @NotBlank String sku,
                                  @QueryValue @NotBlank String name,
                                  @QueryValue @Min(1L) long priceCents) {
        access.requireAdmin()
        HttpResponse.created(catalog.create(sku, name, priceCents))
    }
}
