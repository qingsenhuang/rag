package com.huang.aiagent.mysql;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * MySQL 独立连接池与 JdbcTemplate 提供者
 * 注意：这里不注册 DataSource 类型的 Bean，避免影响 Spring Boot 为 PostgreSQL（PGVector）自动配置的主数据源；
 * MySQL 连接池只通过本组件按需暴露 JdbcTemplate，供候选人表与通用问答表共用
 */
@Component
@Slf4j
public class MysqlJdbcProvider {

    private final HikariDataSource dataSource;
    private final JdbcTemplate jdbcTemplate;

    public MysqlJdbcProvider(@Value("${app.mysql.url}") String url,
                             @Value("${app.mysql.username}") String username,
                             @Value("${app.mysql.password}") String password) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        config.setDriverClassName("com.mysql.cj.jdbc.Driver");
        config.setPoolName("mysql-candidate-pool");
        // 连接失败时不立即让应用启动失败，延迟到首次查询时再报错
        config.setInitializationFailTimeout(-1);
        this.dataSource = new HikariDataSource(config);
        this.jdbcTemplate = new JdbcTemplate(dataSource);
    }

    public JdbcTemplate jdbcTemplate() {
        return jdbcTemplate;
    }

    /**
     * 连接检测，供调试接口统计使用
     */
    public boolean ping() {
        try {
            jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            return true;
        } catch (Exception e) {
            log.warn("[MySQL] 连接检测失败: {}", e.getMessage());
            return false;
        }
    }

    @PreDestroy
    public void destroy() {
        if (dataSource != null) {
            dataSource.close();
        }
    }
}
