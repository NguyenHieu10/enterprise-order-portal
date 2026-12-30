package com.enterprise.portal.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.enterprise.portal.security.JwtTokenProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * Verifies Secure-by-Default (Fail-Closed) configuration invariants across base {@code application.yml},
 * local-only {@code application-dev.yml}, and {@link JwtTokenProvider} startup key validation.
 */
class SecureDefaultsConfigTest {

    private final YamlPropertySourceLoader yamlLoader = new YamlPropertySourceLoader();

    @Test
    @DisplayName("Base application.yml must fail-closed with no fallback JWT secret, local passwords, demo seed, or Swagger")
    void baseApplicationYml_shouldEnforceFailClosedDefaults() throws IOException {
        PropertySource<?> base = loadSingleYaml("application.yml");

        // Không cho phép fallback JWT_SECRET trong cấu hình gốc để tránh giả mạo token khi thiếu biến môi trường
        assertThat(base.getProperty("app.security.jwt.secret")).isEqualTo("${JWT_SECRET}");
        assertThat(base.getProperty("spring.datasource.url")).isEqualTo("${SPRING_DATASOURCE_URL}");
        assertThat(base.getProperty("spring.datasource.username")).isEqualTo("${SPRING_DATASOURCE_USERNAME}");
        assertThat(base.getProperty("spring.datasource.password")).isEqualTo("${SPRING_DATASOURCE_PASSWORD}");
        assertThat(base.getProperty("spring.mongodb.uri")).isEqualTo("${SPRING_MONGODB_URI}");
        assertThat(base.getProperty("spring.data.redis.host")).isEqualTo("${SPRING_DATA_REDIS_HOST}");

        assertThat(String.valueOf(base.getProperty("spring.flyway.locations"))).isEqualTo("classpath:db/migration");
        assertThat(base.getProperty("spring.jpa.show-sql")).isEqualTo(Boolean.FALSE);
        assertThat(base.getProperty("springdoc.api-docs.enabled")).isEqualTo(Boolean.FALSE);
        assertThat(base.getProperty("springdoc.swagger-ui.enabled")).isEqualTo(Boolean.FALSE);
    }

    @Test
    @DisplayName("Local application-dev.yml enables local-seed and Swagger but must never hardcode JWT_SECRET")
    void devApplicationYml_shouldEnableLocalSeedWithoutJwtFallback() throws IOException {
        PropertySource<?> dev = loadSingleYaml("application-dev.yml");

        assertThat(dev.containsProperty("app.security.jwt.secret")).isFalse();
        assertThat(String.valueOf(dev.getProperty("spring.flyway.locations")))
                .contains("classpath:db/migration")
                .contains("classpath:db/local-seed");
        assertThat(dev.getProperty("springdoc.api-docs.enabled")).isEqualTo(Boolean.TRUE);
        assertThat(dev.getProperty("springdoc.swagger-ui.enabled")).isEqualTo(Boolean.TRUE);
    }

    @Test
    @DisplayName("JwtTokenProvider fails fast on blank, invalid Base64, or weak (< 256-bit) HS256 secrets")
    void jwtTokenProvider_shouldRejectMissingMalformedOrWeakSecretsAtStartup() {
        assertThatThrownBy(() -> new JwtTokenProvider(new JwtProperties("   ", 900_000L, 604_800_000L, "portal")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("blank");

        assertThatThrownBy(() -> new JwtTokenProvider(new JwtProperties("not-valid-base64!!!", 900_000L, 604_800_000L, "portal")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Base64");

        String weakSecret = Base64.getEncoder().encodeToString("short-secret-16b".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> new JwtTokenProvider(new JwtProperties(weakSecret, 900_000L, 604_800_000L, "portal")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32 bytes");
    }

    private PropertySource<?> loadSingleYaml(String classpathLocation) throws IOException {
        ClassPathResource resource = new ClassPathResource(classpathLocation);
        assertThat(resource.exists()).as("Expected classpath resource %s", classpathLocation).isTrue();
        List<PropertySource<?>> sources = yamlLoader.load(classpathLocation, resource);
        assertThat(sources).hasSize(1);
        return sources.get(0);
    }
}
