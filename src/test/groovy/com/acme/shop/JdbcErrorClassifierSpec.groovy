package com.acme.shop

import com.acme.shop.error.JdbcErrorClassifier
import spock.lang.Specification

import java.sql.SQLException

/**
 * PG 事务错误分类回归：唯一键冲突可被翻译成幂等 ACK，
 * 但 aborted transaction（25P02）与非唯一键错误绝不能被吞成幂等成功。
 */
class JdbcErrorClassifierSpec extends Specification {

    def '唯一键冲突 23505 / 23000 被识别为重复键'() {
        expect:
        JdbcErrorClassifier.isDuplicateKey(new SQLException('duplicate key value violates unique constraint', '23505'))
        JdbcErrorClassifier.isDuplicateKey(new SQLException('Unique constraint violation', '23000'))
        JdbcErrorClassifier.isDuplicateKey(new RuntimeException('wrapper', new SQLException('uk conflict', '23505')))
        !JdbcErrorClassifier.isAbortedTransaction(new SQLException('duplicate key value violates unique constraint', '23505'))
    }

    def 'PG 25P02 aborted 事务绝不误判为重复键'() {
        given:
        def aborted = new SQLException('current transaction is aborted, commands ignored until end of transaction block', '25P02')
        // 即便外层包装异常文本包含 duplicate key，仍须以 25P02 为准
        def wrapped = new RuntimeException('duplicate key during aborted tx', aborted)

        expect:
        JdbcErrorClassifier.isAbortedTransaction(aborted)
        JdbcErrorClassifier.isAbortedTransaction(wrapped)
        !JdbcErrorClassifier.isDuplicateKey(aborted)
        !JdbcErrorClassifier.isDuplicateKey(wrapped)
    }

    def '外键违规与普通 SQL 异常不误判为唯一键冲突'() {
        expect:
        !JdbcErrorClassifier.isDuplicateKey(new SQLException('violates foreign key constraint', '23503'))
        !JdbcErrorClassifier.isDuplicateKey(new SQLException('integrity constraint violation', '23000'))
        !JdbcErrorClassifier.isDuplicateKey(new SQLException('connection reset', '08006'))
        !JdbcErrorClassifier.isDuplicateKey(new IllegalStateException('boom'))
    }

    def 'rethrowUnlessDuplicateKey 对唯一键发信号、对 aborted 原样重抛'() {
        when:
        JdbcErrorClassifier.rethrowUnlessDuplicateKey(new SQLException('uk', '23505'), 'callback %s', 'evt-1')

        then:
        thrown(JdbcErrorClassifier.DuplicateKeySignal)

        when:
        JdbcErrorClassifier.rethrowUnlessDuplicateKey(
                new SQLException('current transaction is aborted', '25P02'), 'callback %s', 'evt-1')

        then:
        def e = thrown(SQLException)
        e.getSQLState() == '25P02'
    }
}
