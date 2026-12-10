package com.hermitix.domain;

import com.hermitix.config.ConfigLoader;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.logging.slf4j.Slf4jImpl;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;

/**
 * 域层 MyBatis 装配（M0，TASK-009）。
 *
 * <p>职责：由 ConfigLoader 的 mysql.* 键（01 §11.5 + 连接池扩充键）构建
 * Hikari 连接池 + MyBatis SqlSessionFactory（事务边界 = 默认 JDBC，19 §六口径）。
 * 生产 MySQL 与测试 H2 经同一构建入口（测试用 overload 直传 DataSource，mapper 注册一致）。
 * 设置集中在代码单点（mapUnderscoreToCamelCase 等），不用外部 mybatis-config.xml——避免双配置源。
 */
public final class DomainDataSource {

    private static final Logger LOG = LoggerFactory.getLogger(DomainDataSource.class);

    private DomainDataSource() {
    }

    /** 生产入口：mysql.url/user/password 经 env 注入，连接池参数外置（TASK-009 卡 DoD）。 */
    public static SqlSessionFactory build(ConfigLoader config) {
        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl(config.getString("mysql.url"));
        hikari.setUsername(config.getString("mysql.user"));
        hikari.setPassword(config.getString("mysql.password"));
        hikari.setPoolName("mist-mysql-pool");
        hikari.setMaximumPoolSize(config.getInt("mysql.pool.maximum-pool-size"));
        hikari.setMinimumIdle(config.getInt("mysql.pool.minimum-idle"));
        hikari.setConnectionTimeout(config.getLong("mysql.pool.connection-timeout-ms"));
        hikari.setMaxLifetime(config.getLong("mysql.pool.max-lifetime-ms"));
        return build(new HikariDataSource(hikari));
    }

    /** 测试入口：直传 DataSource（H2 内存库），mapper 注册与生产完全一致。 */
    public static SqlSessionFactory build(DataSource dataSource) {
        Environment env = new Environment("mist-domain", new JdbcTransactionFactory(), dataSource);
        Configuration cfg = new Configuration(env);
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.setLogImpl(Slf4jImpl.class);
        cfg.addMappers("com.hermitix.domain.mapper");
        SqlSessionFactory factory = new SqlSessionFactoryBuilder().build(cfg);
        LOG.info("MyBatis SqlSessionFactory 装配完成（mapper 包扫描: com.hermitix.domain.mapper）");
        return factory;
    }
}