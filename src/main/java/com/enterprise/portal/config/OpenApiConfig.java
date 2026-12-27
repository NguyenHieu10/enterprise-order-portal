package com.enterprise.portal.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import java.util.List;
import org.springdoc.core.models.GroupedOpenApi;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * SpringDoc OpenAPI 3 configuration exposing versioned REST API documentation
 * with Bearer JWT authorization support for Swagger UI.
 */
@Configuration
public class OpenApiConfig {

    public static final String BEARER_AUTH_SCHEME = "bearerAuth";

    @Bean
    public OpenAPI portalOpenAPI(@Value("${app.openapi.server-url:/}") String serverUrl) {
        SecurityScheme bearerScheme = new SecurityScheme()
                .name(BEARER_AUTH_SCHEME)
                .type(SecurityScheme.Type.HTTP)
                .scheme("bearer")
                .bearerFormat("JWT")
                .description("Enter a valid JWT access token obtained from POST /api/v1/auth/login");

        String normalizedServerUrl = (serverUrl == null || serverUrl.isBlank()) ? "/" : serverUrl.strip();

        return new OpenAPI()
                .info(new Info()
                        .title("Enterprise Order Portal API")
                        .version("v1")
                        .description("Polyglot enterprise order, inventory, audit, and backoffice APIs "
                                + "backed by MySQL 8.0, MongoDB 7.0, and Redis 7.2.")
                        .contact(new Contact()
                                .name("Enterprise Portal Engineering")
                                .email("backend@enterprise-portal.local")))
                // Mặc định dùng URL tương đối "/" để Try-it-out chạy chuẩn sau Nginx/HTTPS, tránh lỗi CORS/Mixed Content
                .servers(List.of(new Server()
                        .url(normalizedServerUrl)
                        .description("Current Environment Server")))
                .components(new Components().addSecuritySchemes(BEARER_AUTH_SCHEME, bearerScheme))
                // Yêu cầu Bearer JWT mặc định trên mọi endpoint; các API công khai tự ghi đè bằng @SecurityRequirements rỗng
                .addSecurityItem(new SecurityRequirement().addList(BEARER_AUTH_SCHEME));
    }

    @Bean
    public GroupedOpenApi portalV1ApiGroup() {
        return GroupedOpenApi.builder()
                .group("portal-api-v1")
                .pathsToMatch("/api/v1/**")
                .build();
    }
}
