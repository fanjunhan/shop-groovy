package com.acme.shop.web

import com.acme.shop.error.ApiException
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable

import java.time.Instant
import java.util.Locale

/**
 * 列表查询参数解析工具：时间（ISO-8601 / 毫秒时间戳）、枚举（大小写不敏感）、
 * LIKE 包含匹配转义（转义 \ % _ 并统一按上限校验长度）。
 * 错误统一映射为 400 ApiException.BadRequest，错误码由调用方指定。
 */
@CompileStatic
final class QueryParams {

    private QueryParams() {}

    /** 接受 ISO-8601（如 2026-12-19T00:00:00Z）或毫秒时间戳；空返回 null。 */
    @Nullable
    static Instant parseTime(@Nullable String raw, String field) {
        String s = raw?.trim()
        if (!s) return null
        try {
            if (s ==~ /-?\d+/) {
                return Instant.ofEpochMilli(Long.parseLong(s))
            }
            return Instant.parse(s)
        } catch (Exception ignored) {
            throw new ApiException.BadRequest("$field 时间格式非法，需为 ISO-8601 或毫秒时间戳", 'INVALID_TIME_FORMAT')
        }
    }

    /** 枚举参数解析（大小写不敏感）；空返回 null，非法值抛 400。 */
    @Nullable
    static <E extends Enum<E>> E parseEnum(@Nullable String raw, Class<E> type, String errorCode, String label) {
        String s = raw?.trim()
        if (!s) return null
        try {
            return Enum.valueOf(type, s.toUpperCase(Locale.ROOT))
        } catch (IllegalArgumentException ignored) {
            throw new ApiException.BadRequest("不支持的${label}: $s", errorCode)
        }
    }

    /** 精确匹配参数：空串返回 null；超长抛 400；返回去空白后的值。 */
    @Nullable
    static String exact(@Nullable String raw, int maxLength, String tooLongCode, String label) {
        String trimmed = raw?.trim()
        if (!trimmed) return null
        if (trimmed.length() > maxLength) {
            throw new ApiException.BadRequest("${label}不能超过 ${maxLength} 个字符", tooLongCode)
        }
        trimmed
    }

    /**
     * 单号包含匹配模式：空串返回 null；超长抛 400；转义 LIKE 通配符并转大写。
     * 系统生成的订单号/支付单号/退款单号/退货单号均为大写 ASCII，
     * 因此 SQL 侧可直接写 {@code col LIKE :pattern} 而无需 LOWER(col)，
     * 让 (tenant_id, order_no) 等索引可被前缀或 trigram 扫描利用。
     */
    @Nullable
    static String likeContains(@Nullable String raw, int maxLength, String tooLongCode, String label) {
        String trimmed = raw?.trim()
        if (!trimmed) return null
        if (trimmed.length() > maxLength) {
            throw new ApiException.BadRequest("${label}不能超过 ${maxLength} 个字符", tooLongCode)
        }
        String escaped = trimmed.toUpperCase(Locale.ROOT)
                .replace('\\', '\\\\')
                .replace('%', '\\%')
                .replace('_', '\\_')
        "%${escaped}%"
    }
}
