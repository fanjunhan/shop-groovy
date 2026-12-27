package com.acme.shop.error

import groovy.transform.CompileStatic
import org.slf4j.LoggerFactory

import java.sql.SQLException
import java.util.Locale

/**
 * JDBC / PostgreSQL 事务错误分类器。
 *
 * <p>PostgreSQL 的关键语义：<b>事务内任意一条 SQL 失败后，整个事务立即进入 aborted 状态
 * （SQLSTATE 25P02），此后所有 SQL 只会返回「current transaction is aborted」，COMMIT 也会退化为
 * ROLLBACK</b>。因此回调收据插入冲突绝不能在事务内 catch 后直接 return / 继续写台账：
 * <ul>
 *   <li>若是唯一键冲突（23505/23000）：只能通过抛 {@link DuplicateKeySignal} 立即退出事务块，
 *       由事务框架回滚本事务，再向外返回「重复通知」；对方已提交的收据不受影响。</li>
 *   <li>若是 25P02 或其他非唯一键异常：必须原样重抛，交给渠道重投，绝不能伪造成幂等成功。</li>
 * </ul>
 */
@CompileStatic
final class JdbcErrorClassifier {

    private static final log = LoggerFactory.getLogger(JdbcErrorClassifier)

    private JdbcErrorClassifier() {}

    /** 事务是否已被数据库标记为中止（PG 25P02 / 25P01）；此时任何后续 SQL 都不可用。 */
    static boolean isAbortedTransaction(Throwable e) {
        Throwable c = e
        while (c != null) {
            String state = sqlStateOf(c)
            if (state == '25P02' || state == '25P01') return true
            String msg = c.message?.toLowerCase(Locale.ROOT)
            if (msg != null && (msg.contains('current transaction is aborted') ||
                    msg.contains('transaction is aborted'))) return true
            c = c.cause
        }
        false
    }

    /**
     * 是否为唯一键/唯一约束冲突。先排除 aborted 事务，避免把「事务已废」误判为重复键。
     * 外键违规（23503）等非唯一约束错误不会命中。
     */
    static boolean isDuplicateKey(Throwable e) {
        if (isAbortedTransaction(e)) return false
        Throwable c = e
        while (c != null) {
            String state = sqlStateOf(c)
            String msg = c.message?.toLowerCase(Locale.ROOT)
            if (state == '23505') return true
            if (state == '23000' && msg != null && (msg.contains('unique') || msg.contains('duplicate'))) return true
            String name = c.getClass().simpleName
            if (name.contains('DuplicateKey')) return true
            if (msg != null && (msg.contains('unique constraint') || msg.contains('duplicate key') ||
                    msg.contains('unique index'))) return true
            if (name.contains('IntegrityConstraintViolation') || name.contains('ConstraintViolation')) {
                // 仅凭类名不足以区分唯一键与外键，必须配合 SQLState 或消息上述关键词
                return false
            }
            c = c.cause
        }
        false
    }

    /**
     * 事务内唯一键冲突的控制流信号：抛出后由事务框架回滚，外层据此映射为幂等 ACK。
     * 不生成堆栈以减轻高并发重复回调下的开销。
     */
    static final class DuplicateKeySignal extends RuntimeException {
        DuplicateKeySignal() {
            super(null, null, false, false)
        }
    }

    /** 把事务内捕获的收据插入异常翻译为「继续抛出」或「重复键信号」。 */
    static void rethrowUnlessDuplicateKey(Throwable e, String context, Object... args) {
        if (isAbortedTransaction(e)) {
            log.error('{}: transaction aborted, must roll back and retry: {}',
                    String.format(context, args as Object[]), e.message)
            throw e
        }
        if (isDuplicateKey(e)) {
            throw new DuplicateKeySignal()
        }
        throw e
    }

    private static String sqlStateOf(Throwable t) {
        t instanceof SQLException ? ((SQLException) t).getSQLState() : null
    }
}
