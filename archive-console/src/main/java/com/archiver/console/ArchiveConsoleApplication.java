package com.archiver.console;

import com.archiver.console.service.ArchiveService;
import com.archiver.core.engine.ArchiveEngine;
import com.archiver.storage.sqlite.SqliteArchiveStore;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.nio.file.Path;

/**
 * 归档控制台启动类。
 *
 * <p><b>部署形态</b>：独立部署为<b>单实例</b>服务。归档元数据存于本地 SQLite，
 * SQLite 无法被多实例共享，因此不能把本服务嵌入各业务应用。
 *
 * <p><b>不使用 Spring 数据源</b>：目标库连接由归档引擎按任务配置动态建立，
 * 元数据库也由 {@link SqliteArchiveStore} 自己管理，
 * 因此排除 Spring Boot 的 DataSource 自动配置（否则会因缺少 spring.datasource.url 而启动失败）。
 */
@SpringBootApplication(exclude = org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration.class)
@EnableConfigurationProperties(ArchiveProperties.class)
@EnableScheduling
public class ArchiveConsoleApplication {

    public static void main(String[] args) {
        SpringApplication.run(ArchiveConsoleApplication.class, args);
    }

    @Bean
    public SqliteArchiveStore archiveStore(ArchiveProperties props) {
        return new SqliteArchiveStore(Path.of(props.getStorage().getPath()),
                props.getStorage().getSecretKey());
    }

    @Bean
    public ArchiveEngine archiveEngine(SqliteArchiveStore store) {
        return new ArchiveEngine(store);
    }

    @Bean
    public ArchiveService archiveService(SqliteArchiveStore store, ArchiveEngine engine,
                                         ArchiveProperties props) {
        return new ArchiveService(store, engine, props);
    }
}
