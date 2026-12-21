package com.tomato.dispatch.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;

@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI tomatoDispatchOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("Tomato Dispatch API")
                        .version("0.1.0")
                        .description("""
                                Backend for a 50k-orders-per-day food delivery marketplace.

                                Authentication: call `/api/auth/login`, then send
                                `Authorization: Bearer <token>` on protected endpoints.
                                """))
                .components(new Components().addSecuritySchemes("bearerAuth",
                        new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT")))
                .addSecurityItem(new SecurityRequirement().addList("bearerAuth"));
    }
}
