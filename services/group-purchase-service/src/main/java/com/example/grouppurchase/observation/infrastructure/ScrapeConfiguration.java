package com.example.grouppurchase.observation.infrastructure;

import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;

/** Dedicated read boundary before Session, Security and PG business authentication. */
@Configuration(proxyBeanMethods=false)
public class ScrapeConfiguration {
    @Bean io.micrometer.core.instrument.config.MeterFilter boundedHttpRoutes() {
        return io.micrometer.core.instrument.config.MeterFilter.maximumAllowableTags("http.server.requests","uri",100,io.micrometer.core.instrument.config.MeterFilter.deny());
    }

    @Bean FilterRegistrationBean<Filter> prometheusBoundary(PrometheusMeterRegistry registry,Environment env) {
        String secret=env.getProperty("app.observation.scrape-credential","");
        if(!secret.isEmpty() && !secret.matches("[A-Za-z0-9_-]{32,128}"))throw new IllegalArgumentException("Invalid scrape credential");
        for(String key:java.util.List.of("app.auth.internal-credential","app.auth.api-credential","app.auth.control-credential","app.auth.member-internal-credential","app.auth.group-purchase-internal-credential","app.pg.api-credential"))
            if(!secret.isEmpty() && secret.equals(env.getProperty(key)))throw new IllegalArgumentException("Scrape credential must be distinct");

        Filter filter=(input,output,chain)->{
            var request=(HttpServletRequest)input;var response=(HttpServletResponse)output;
            String raw=request.getRequestURI();
            String decoded=java.net.URLDecoder.decode(raw,StandardCharsets.UTF_8);
            if(!decoded.toLowerCase(java.util.Locale.ROOT).contains("prometheus")){chain.doFilter(input,output);return;}
            response.setHeader("Cache-Control","no-store");
            if(!raw.equals("/actuator/prometheus")){response.setStatus(404);return;}
            if(!request.getMethod().equals("GET")){response.setHeader("Allow","GET");response.setStatus(405);return;}
            var auth=Collections.list(request.getHeaders("Authorization"));
            if(secret.isEmpty()){response.setStatus(503);return;}
            if(auth.size()!=1 || !MessageDigest.isEqual(("Bearer "+secret).getBytes(StandardCharsets.UTF_8),auth.getFirst().getBytes(StandardCharsets.UTF_8))){response.setStatus(401);return;}
            response.setContentType("text/plain; version=0.0.4; charset=utf-8");
            response.getWriter().write(registry.scrape());
        };
        var bean=new FilterRegistrationBean<>(filter);
        bean.setOrder(Integer.MIN_VALUE);bean.setDispatcherTypes(DispatcherType.REQUEST);return bean;
    }
}
