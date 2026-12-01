package com.example.grouppurchase.operations.infrastructure.web;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Runs before MVC and Spring Security; a service trusts only its own Gateway credential. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE+20)
public final class OperationsBoundary extends OncePerRequestFilter implements org.springframework.web.servlet.HandlerInterceptor {
    public static final String ACTOR="operations.actor";
    private final String credential;
    public OperationsBoundary(Environment env){credential=env.getProperty("app.auth.internal-credential","");}
    @Override protected boolean shouldNotFilter(HttpServletRequest r){return !r.getRequestURI().startsWith("/api/operations");}
    @Override protected void doFilterInternal(HttpServletRequest r,HttpServletResponse response,FilterChain chain)throws ServletException,IOException {
        if(authorize(r,response))chain.doFilter(r,response);
    }
    /** Selected handler type is the final boundary, including decoded paths and dispatches. */
    @Override public boolean preHandle(HttpServletRequest r,HttpServletResponse response,Object handler)throws IOException {
        Object mapping=r.getAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if(mapping==null || !mapping.toString().startsWith("/api/operations/"))return true;
        if(r.getAttribute(ACTOR) instanceof UUID)return true;
        return authorize(r,response);
    }
    private boolean authorize(HttpServletRequest r,HttpServletResponse response)throws IOException {
        response.setHeader("Cache-Control","no-store");
        String secret=single(r,"X-Internal-Credential");
        if(credential.length()<32 || !"api-gateway".equals(single(r,"X-Internal-Caller")) || secret==null
                || !MessageDigest.isEqual(credential.getBytes(StandardCharsets.UTF_8),secret.getBytes(StandardCharsets.UTF_8))) {error(response,403,"INTERNAL_CALLER_DENIED");return false;}
        try {
            String member=single(r,"X-Authenticated-Member-Id"),roles=single(r,"X-Authenticated-Roles");
            if(member==null || roles==null)throw new IllegalArgumentException();
            UUID id=UUID.fromString(member);if(!id.toString().equalsIgnoreCase(member))throw new IllegalArgumentException();
            var list=List.of(roles.split(",",-1));if(new HashSet<>(list).size()!=list.size() || !Set.of("BUYER","SELLER","OPERATOR").containsAll(list))throw new IllegalArgumentException();
            if(!list.contains("OPERATOR")){error(response,403,"OPERATOR_ROLE_REQUIRED");return false;}
            if(!r.getRequestURI().startsWith("/api/operations/group-purchase/")){error(response,404,"NOT_FOUND");return false;}
            r.setAttribute(ACTOR,id);
        }catch(IllegalArgumentException e){error(response,400,"INVALID_IDENTITY");return false;}
        return true;
    }
    private static String single(HttpServletRequest r,String name){var v=Collections.list(r.getHeaders(name));return v.size()==1?v.getFirst():null;}
    public static void error(HttpServletResponse response,int status,String code)throws IOException {
        response.setStatus(status);response.setContentType("application/json");response.getWriter().write("{\"code\":\""+code+"\"}");
    }
    @org.springframework.context.annotation.Configuration(proxyBeanMethods=false)
    static class Registration {
        @org.springframework.context.annotation.Bean
        org.springframework.web.servlet.handler.MappedInterceptor operationsIdentity(OperationsBoundary boundary){
            return new org.springframework.web.servlet.handler.MappedInterceptor(null,boundary);
        }
    }
}
