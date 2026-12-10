package com.hermitix.domain;

import org.apache.ibatis.exceptions.PersistenceException;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Function;

/**
 * 编程式事务模板（M0，TASK-009）。
 *
 * <p>口径（19 §六）：同一本地事务 = 单 SqlSession（autoCommit=false）+ commit/rollback；
 * 隔离级别走 MySQL 默认 REPEATABLE READ（连接 URL 参数外置于 mysql.url）。
 * 事务边界即「一致性机制」列的落点：T1~T15 跨聚合用例均在此模板内编排。
 */
public final class TxTemplate {

    private static final Logger LOG = LoggerFactory.getLogger(TxTemplate.class);

    private final SqlSessionFactory factory;

    public TxTemplate(SqlSessionFactory factory) {
        this.factory = factory;
    }

    /** 暴露底层工厂（测试直连只读查询；生产代码不应绕过事务模板）。 */
    public SqlSessionFactory factory() {
        return factory;
    }

    /**
     * 在一本地事务内执行（成功提交、异常回滚、结束关闭）。
     *
     * @param work 事务体（SqlSession 已开、autoCommit=false）
     * @return 事务体返回值
     * @throws PersistenceException 业务异常原样抛出（回滚后）
     */
    public <T> T inTx(Function<SqlSession, T> work) {
        try (SqlSession session = factory.openSession(ExecutorType.SIMPLE, false)) {
            try {
                T result = work.apply(session);
                session.commit();
                return result;
            } catch (RuntimeException ex) {
                session.rollback();
                LOG.warn("事务回滚: {}", ex.toString());
                throw ex;
            }
        }
    }

    /** 无返回值重载（写操作）。 */
    public void inTxVoid(java.util.function.Consumer<SqlSession> work) {
        inTx(session -> {
            work.accept(session);
            return null;
        });
    }
}