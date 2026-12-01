package com.example.notification.config;

import org.springframework.context.annotation.*;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods=false)
public class SecurityConfiguration {
    @Bean org.springframework.security.core.userdetails.UserDetailsService noLogin() {
        return name->{throw new org.springframework.security.core.userdetails.UsernameNotFoundException("No payment HTTP login");};
    }
    @Bean SecurityFilterChain boundary(HttpSecurity http) throws Exception {
        http.csrf(c->c.disable()).securityContext(c->c.disable()).requestCache(c->c.disable()).logout(c->c.disable())
            .sessionManagement(c->c.sessionCreationPolicy(org.springframework.security.config.http.SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(c->c.requestMatchers("/actuator/health","/actuator/health/liveness","/actuator/health/readiness","/actuator/info","/actuator/metrics","/actuator/metrics/**").permitAll().requestMatchers("/api/operations/notification/**").permitAll().anyRequest().denyAll());
        return http.build();
    }
}
