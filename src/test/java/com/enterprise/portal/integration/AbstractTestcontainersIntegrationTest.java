package com.enterprise.portal.integration;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Shared Singleton Testcontainers 2.0.5 base class provisioning ephemeral MySQL 8.0,
 * MongoDB 7.0, and Redis 7.2 containers so integration tests run in full isolation
 * from local Docker Compose instances while reusing a single Spring {@code ApplicationContext}.
 */
@SpringBootTest
@AutoConfigureMockMvc
public abstract class AbstractTestcontainersIntegrationTest {

    // Dùng package Testcontainers 2.x chuẩn (org.testcontainers.mysql / org.testcontainers.mongodb) để sạch 0 deprecation
    protected static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.0"))
            .withDatabaseName("order_portal_tc_db")
            .withUsername("portal_tc")
            .withPassword("portal_tc_pass");

    protected static final MongoDBContainer MONGO = new MongoDBContainer(DockerImageName.parse("mongo:7.0"));

    protected static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.2-alpine"))
                    .withExposedPorts(6379);

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        // Khởi động song song cả 3 container đúng 1 lần cho toàn JVM để tái sử dụng Spring Test Context Cache
        Startables.deepStart(MYSQL, MONGO, REDIS).join();

        String baseJdbcUrl = MYSQL.getJdbcUrl();
        String separator = baseJdbcUrl.contains("?") ? "&" : "?";
        String jdbcUrl = baseJdbcUrl + separator
                + "useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Ho_Chi_Minh&rewriteBatchedStatements=true";

        registry.add("spring.datasource.url", () -> jdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        // Thu gọn pool cho context test cô lập để tránh chiếm nhiều kết nối MySQL container
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> 5);
        registry.add("spring.datasource.hikari.minimum-idle", () -> 5);

        // Spring Boot 4.x ánh xạ MongoDB URI qua khóa spring.mongodb.uri
        String mongoBase = MONGO.getConnectionString();
        String normalizedMongoBase = mongoBase.endsWith("/")
                ? mongoBase.substring(0, mongoBase.length() - 1)
                : mongoBase;
        registry.add("spring.mongodb.uri", () -> normalizedMongoBase + "/order_portal_tc_logs");

        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }
}
