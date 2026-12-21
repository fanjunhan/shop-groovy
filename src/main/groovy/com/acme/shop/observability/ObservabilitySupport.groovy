package com.acme.shop.observability

import groovy.transform.CompileStatic
import io.micrometer.core.instrument.MeterRegistry
import io.micronaut.context.annotation.Property
import io.micronaut.core.annotation.Nullable
import jakarta.inject.Singleton
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.util.concurrent.ConcurrentHashMap

/**
 * 指标门面（修复项 4）：统一收敛「哪些维度可以进指标」。
 *
 * <p>背景：CloudWatch 自定义指标按「指标名 × 维度组合」计费（约 $0.30/月/组合）。
 * 若把 tenantId 直接做成维度，1000 租户 × 10 个指标 ≈ $3000/月，且指标量本身也会撞配额。
 * 因此约定：
 * <ul>
 *   <li><b>低基数指标</b>（走 MeterRegistry → CloudWatch EMF）：只带 outcome / status / type 这类有限枚举；</li>
 *   <li><b>租户维度</b>：改写 EMF 结构化日志，由日志侧聚合查询，存储成本约低两个数量级；</li>
 *   <li><b>白名单租户</b>（大客户 SLA 报表）：走独立的 by_tenant 指标，数量受配置项约束。</li>
 * </ul>
 */
@CompileStatic
@Singleton
class ObservabilitySupport {

    private static final Logger TENANT_LOG = LoggerFactory.getLogger('TENANT_METRIC')

    /** EMF 命名空间，与 CloudWatch 控制台一致 */
    static final String NAMESPACE = 'ShopSaaS/Tenant'

    private final MeterRegistry registry
    private final Set<String> whitelist
    private final boolean tenantMetricEnabled
    private final Set<String> warned = ConcurrentHashMap.newKeySet()

    ObservabilitySupport(MeterRegistry registry,
                         @Nullable @Property(name = 'shop.metrics.tenant-whitelist') List<String> whitelist,
                         @Property(name = 'shop.metrics.tenant-metrics-enabled', defaultValue = 'true') boolean enabled) {
        this.registry = registry
        this.whitelist = (whitelist ?: []).findAll { it }.toSet()
        this.tenantMetricEnabled = enabled
    }

    // ---------- 低基数指标：随便用，维度取值必须可枚举 ----------

    /** 下单结果。outcome ∈ {SUCCESS, INSUFFICIENT_STOCK, EMPTY_CART, ERROR} */
    void orderPlaced(String outcome) {
        counter('shop.order.placed', 'outcome', outcome)
    }

    /** 幂等判定结果。outcome ∈ {ACQUIRED, REPLAY, IN_PROGRESS, KEY_REUSED} */
    void idempotency(String outcome) {
        counter('shop.idempotency.claim', 'outcome', outcome)
    }

    /** outbox 投递结果。outcome ∈ {SENT, RETRY, DEAD} */
    void outboxDelivered(String outcome) {
        counter('shop.outbox.deliver', 'outcome', outcome)
    }

    /** 事件消费结果。outcome ∈ {HANDLED, DUPLICATE} */
    void eventConsumed(String outcome) {
        counter('shop.event.consumed', 'outcome', outcome)
    }

    /** 对账释放结果。outcome ∈ {RELEASED, SKIPPED, FAILED} */
    void reconciliation(String outcome) {
        counter('shop.reconciliation.release', 'outcome', outcome)
    }

    /** 自动确认收货结果。outcome ∈ {COMPLETED, SKIPPED, DRY_RUN, FAILED} */
    void orderAutoCompleted(String outcome) {
        counter('shop.order.auto_complete', 'outcome', outcome)
    }

    /** 库存不足等业务冲突，带 reason 便于看板区分。 */
    void inventoryShortage(String reason) {
        counter('shop.inventory.shortage', 'reason', reason)
    }

    void counter(String name, String tagKey, String tagValue) {
        registry.counter(name, tagKey, sanitize(tagValue)).increment()
    }

    void timer(String name, long millis, String tagKey, String tagValue) {
        registry.timer(name, tagKey, sanitize(tagValue)).record(millis, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    // ---------- 租户维度：白名单进指标，其余进 EMF 日志 ----------

    /**
     * 租户维度计数。
     * 白名单租户额外打一条带 tenant 维度的指标（供大客户 SLA 报表）；
     * 所有租户都写 EMF 日志（供按租户的临时排查与聚合）。
     */
    void tenantCount(String metricName, String tenantId, double value, String outcome) {
        if (!tenantMetricEnabled || !tenantId) return

        // EMF：CloudWatch 日志组配置 TargetMembers 后自动成为指标，无需 PutMetricData 调用
        def doc = [
                _aws: [
                        Timestamp         : System.currentTimeMillis(),
                        CloudWatchMetrics : [[
                                                    Namespace : NAMESPACE,
                                                    Dimensions: [['tenantId', 'outcome']],
                                                    Metrics   : [[Name: metricName, Unit: 'Count']]
                                            ]]
                ],
                tenantId: tenantId,
                outcome : sanitize(outcome ?: 'UNKNOWN'),
                (metricName): value
        ]
        TENANT_LOG.info(writeJson(doc))

        if (whitelist.contains(tenantId)) {
            registry.counter("${metricName}.by_tenant", 'tenant', tenantId, 'outcome', sanitize(outcome ?: 'UNKNOWN'))
                    .increment(value)
        } else if (whitelist.size() >= 50 && warned.add(tenantId)) {
            // 防止有人把全量租户塞进白名单导致指标爆炸
            TENANT_LOG.warn('tenant {} not in metrics whitelist (size={}), only EMF logged',
                    tenantId, whitelist.size())
        }
    }

    /** 当前生效的白名单快照，供 /admin 端点自查。 */
    Set<String> whitelistedTenants() { Collections.unmodifiableSet(whitelist) }

    /** 值域防爆：维度值截断并清洗非法字符，避免日志注入与维度基数失控。 */
    private static String sanitize(String v) {
        if (!v) return 'UNKNOWN'
        def s = v.replaceAll('[\\r\\n\\t]', ' ').trim()
        s.length() > 64 ? s.substring(0, 64) : s
    }

    /** 极简 JSON 序列化，避免为一条日志引入额外依赖；失败降级为单行文本。 */
    private static String writeJson(Map doc) {
        try {
            def sb = new StringBuilder(256)
            sb.append('{')
            doc.eachWithIndex { k, v, i ->
                if (i > 0) sb.append(',')
                sb.append('"').append(k).append('":"').append(String.valueOf(v)).append('"')
            }
            sb.append('}')
            sb.toString()
        } catch (Exception ignored) {
            "{\"fallback\":\"${doc.get('tenantId')}\"}"
        }
    }
}
