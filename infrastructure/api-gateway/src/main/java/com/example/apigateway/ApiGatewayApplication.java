package com.example.apigateway;

import java.time.Duration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
@ConfigurationPropertiesScan
public class ApiGatewayApplication {

    @Bean
    HttpClientCustomizer singleAttemptRouting() {
        // Docker can give a restarted service a new IP. Re-resolve long-lived DNS
        // answers within 30 seconds while honoring any shorter advertised TTL.
        return client -> client.disableRetry(true).followRedirect(false)
                .resolver(resolver -> resolver.cacheMaxTimeToLive(Duration.ofSeconds(30)));
    }

    public static void main(String[] args) {
        var application = new SpringApplication(ApiGatewayApplication.class);
        application.addListeners(new EarlyFailureLogging("api-gateway"));
        application.run(args);
    }
}
