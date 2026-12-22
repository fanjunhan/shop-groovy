package com.acme.shop.carrier

import com.acme.shop.error.ApiException
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.util.concurrent.ConcurrentHashMap

/**
 * 承运商路由。按承运商标识取 Bean，未注册的承运商直接返回 null 让调用方跳过。
 */
@CompileStatic
@Singleton
class CarrierRouter {

    private static final log = LoggerFactory.getLogger(CarrierRouter)

    private final Map<String, TrackingCarrier> carriers = new ConcurrentHashMap<>()

    CarrierRouter(List<TrackingCarrier> beans) {
        beans.each { carriers.put(it.name().toUpperCase(Locale.ROOT), it) }
        log.info('carriers registered={}', carriers.keySet())
    }

    /** 按 name 查找承运商，未注册返回 null（不抛异常，让定时任务跳过）。 */
    TrackingCarrier route(@Nullable String name) {
        if (!name) return null
        carriers.get(name.toUpperCase(Locale.ROOT))
    }

    List<String> available() { carriers.keySet().toList() }
}
