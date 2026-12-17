package com.acme.shop.repo

import com.acme.shop.domain.EventConsumeRecord
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

/**
 * 事件消费去重记录仓储。
 *
 * <p>实体注册到 Micronaut Data 后，本地 create-drop 会自动建表；
 * 生产仍需通过 schema.sql / 迁移流程建表。
 */
@JdbcRepository(dialect = Dialect.ANSI)
interface EventConsumeRecordRepository extends CrudRepository<EventConsumeRecord, String> {

    List<EventConsumeRecord> findByTenantIdOrderByConsumedAtDesc(String tenantId)
}
