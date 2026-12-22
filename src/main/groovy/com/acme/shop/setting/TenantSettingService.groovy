package com.acme.shop.setting

import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import jakarta.inject.Singleton

import java.time.Instant

/**
 * 租户级配置服务（v4.8）。提供类型化的读/写接口，缺省时退回全局配置。
 *
 * <p>约定的 settingKey：
 * <ul>
 *   <li>{@code auto_complete.enabled} — 是否启用自动确认收货（默认 true，跟随全局配置）</li>
 *   <li>{@code auto_complete.after} — 发货后多少秒自动确认（默认 7 天）</li>
 * </ul>
 */
@CompileStatic
@Singleton
class TenantSettingService {

    static final String KEY_AUTO_COMPLETE_ENABLED = 'auto_complete.enabled'
    static final String KEY_AUTO_COMPLETE_AFTER = 'auto_complete.after'

    private final TenantSettingRepository repo

    TenantSettingService(TenantSettingRepository repo) {
        this.repo = repo
    }

    /** 读取布尔型配置，key 不存在或非法时返回 defaultValue。 */
    boolean getBoolean(String tenantId, String key, boolean defaultValue) {
        repo.findByTenantIdAndSettingKey(tenantId, key)
                .map { it.settingValue?.toBoolean() ?: defaultValue }
                .orElse(defaultValue)
    }

    /** 读取字符串型配置，key 不存在时返回 defaultValue。 */
    @Nullable
    String getString(String tenantId, String key, @Nullable String defaultValue = null) {
        repo.findByTenantIdAndSettingKey(tenantId, key)
                .map { it.settingValue }
                .orElse(defaultValue)
    }

    /** upsert：设置租户级配置值（先查再存，兼容 H2/PG）。 */
    void put(String tenantId, String key, String value, @Nullable String description = null) {
        repo.findByTenantIdAndSettingKey(tenantId, key).ifPresentOrElse({ existing ->
            existing.settingValue = value
            existing.description = description
            existing.updatedAt = Instant.now()
            repo.update(existing)
        }, {
            repo.save(new TenantSetting(tenantId, key, value, description))
        })
    }

    /** 删除租户级配置（恢复全局默认）。 */
    void delete(String tenantId, String key) {
        repo.findByTenantIdAndSettingKey(tenantId, key).ifPresent { repo.delete(it) }
    }

    /** 列出某租户的所有配置。 */
    List<TenantSetting> list(String tenantId) {
        repo.findByTenantIdOrderById(tenantId)
    }

    // ========== 类型化便捷方法 ==========

    /** 是否启用自动确认收货（租户级）。 */
    boolean isAutoCompleteEnabled(String tenantId, boolean globalDefault = true) {
        getBoolean(tenantId, KEY_AUTO_COMPLETE_ENABLED, globalDefault)
    }

    /** 自动确认收货时长（租户级），返回秒数。 */
    long getAutoCompleteAfterSeconds(String tenantId, long globalDefaultSeconds = 7L * 24 * 3600L) {
        def raw = getString(tenantId, KEY_AUTO_COMPLETE_AFTER, null)
        if (!raw) return globalDefaultSeconds
        // 解析格式复用 OrderAutoCompleteJob.parseSeconds
        try {
            return OrderAutoCompleteJob.parseSeconds(raw, globalDefaultSeconds)
        } catch (Exception ignored) {
            return globalDefaultSeconds
        }
    }
}
