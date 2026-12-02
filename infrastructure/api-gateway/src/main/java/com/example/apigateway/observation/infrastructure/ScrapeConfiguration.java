package com.example.apigateway.observation.infrastructure;

import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.core.annotation.Order;
import org.springframework.web.server.WebFilter;
import org.springframework.http.*;
import reactor.core.publisher.Mono;

@Configuration(proxyBeanMethods=false)
public class ScrapeConfiguration {
    @Bean io.micrometer.core.instrument.config.MeterFilter boundedHttpRoutes() {
        return io.micrometer.core.instrument.config.MeterFilter.maximumAllowableTags("http.server.requests","uri",100,io.micrometer.core.instrument.config.MeterFilter.deny());
    }

    @Bean @Order(Integer.MIN_VALUE) WebFilter prometheusBoundary(PrometheusMeterRegistry registry,Environment env) {
        String secret=env.getProperty("app.observation.scrape-credential","");
        if(!secret.isEmpty() && !secret.matches("[A-Za-z0-9_-]{32,128}"))throw new IllegalArgumentException("Invalid scrape credential");
        for(String key:java.util.List.of("app.auth.internal-credential","app.auth.api-credential","app.auth.control-credential","app.auth.member-internal-credential","app.auth.group-purchase-internal-credential","app.pg.api-credential"))
            if(!secret.isEmpty() && secret.equals(env.getProperty(key)))throw new IllegalArgumentException("Scrape credential must be distinct");

        int port=env.getProperty("management.server.port",Integer.class,9000);
        return (exchange,chain)->{
            String raw=exchange.getRequest().getURI().getRawPath();
            String decoded=java.net.URLDecoder.decode(raw,StandardCharsets.UTF_8);
            if(!decoded.toLowerCase(java.util.Locale.ROOT).contains("prometheus"))return chain.filter(exchange);
            var response=exchange.getResponse();response.getHeaders().setCacheControl("no-store");
            HttpStatus denied=null;
            if(!raw.equals("/actuator/prometheus") || exchange.getRequest().getLocalAddress().getPort()!=port)denied=HttpStatus.NOT_FOUND;
            else if(exchange.getRequest().getMethod()!=HttpMethod.GET)denied=HttpStatus.METHOD_NOT_ALLOWED;
            else if(secret.isEmpty())denied=HttpStatus.SERVICE_UNAVAILABLE;
            else {
                var values=exchange.getRequest().getHeaders().getOrEmpty("Authorization");
                if(values.size()!=1 || !MessageDigest.isEqual(("Bearer "+secret).getBytes(StandardCharsets.UTF_8),values.getFirst().getBytes(StandardCharsets.UTF_8)))denied=HttpStatus.UNAUTHORIZED;
            }
            if(denied!=null){response.setStatusCode(denied);return response.setComplete();}
            response.getHeaders().setContentType(MediaType.parseMediaType("text/plain; version=0.0.4; charset=utf-8"));
            return response.writeWith(Mono.just(response.bufferFactory().wrap(registry.scrape().getBytes(StandardCharsets.UTF_8))));
        };
    }
}
