package com.example.apigateway;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@Component
final class AuthRouteFilter implements GlobalFilter, Ordered {
    private final MemberAuthClient member;
    private final String groupCredential;
    private final java.util.Map<String,String> operationCredentials;

    @org.springframework.beans.factory.annotation.Autowired
    AuthRouteFilter(MemberAuthClient member,
            @Value("${app.auth.member-internal-credential}") String memberCredential,
            @Value("${app.auth.group-purchase-internal-credential}") String groupCredential,
            @Value("${app.auth.payment-internal-credential:}") String paymentCredential,
            @Value("${app.auth.notification-internal-credential:}") String notificationCredential) {
        this.operationCredentials=java.util.Map.of("group-purchase",groupCredential,"payment",paymentCredential,"notification",notificationCredential);
        var supplied=new java.util.ArrayList<String>();supplied.add(memberCredential);supplied.add(groupCredential);
        for(var v:java.util.List.of(paymentCredential,notificationCredential))if(!v.isEmpty())supplied.add(MemberAuthClient.requireCredential(v));
        if(new java.util.HashSet<>(supplied).size()!=supplied.size())throw new IllegalArgumentException("Internal credentials must be distinct");
        this.member = member;
        this.groupCredential = MemberAuthClient.requireCredential(groupCredential);
        if (groupCredential.equals(memberCredential)) {
            throw new IllegalArgumentException("Internal credentials must be distinct");
        }
    }

    AuthRouteFilter(MemberAuthClient member,String memberCredential,String groupCredential) {this(member,memberCredential,groupCredential,"","");}

    @Override
    public int getOrder() {
        return -100;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        Route route = exchange.getRequiredAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        Object policy = route.getMetadata().get("auth-policy");
        exchange.getResponse().beforeCommit(() -> {
            HttpHeaders headers = exchange.getResponse().getHeaders();
            if (!"member".equals(policy)) {
                headers.remove(HttpHeaders.SET_COOKIE);
                headers.remove("Set-Cookie2");
            }
            if ("member".equals(policy) || "protected".equals(policy) || "public-purchase".equals(policy)) {
                headers.setCacheControl("no-store");
            }
            return Mono.empty();
        });
        if ("protected".equals(policy)) {
            Object role=route.getMetadata().get("required-role");
            String service=(String)route.getMetadata().get("operation-service");
            if("OPERATOR".equals(role) && !allowedOperation(exchange,service))return Mono.error(new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND));
            String credential=service==null?groupCredential:operationCredentials.get(service);
            if(credential==null || credential.isEmpty())return Mono.error(AuthCheckFailure.AUTHENTICATION_UNAVAILABLE.exception());
            return forwardAuthenticated(exchange, chain, role,credential);
        }
        if ("public-purchase".equals(policy)) {
            var request = exchange.getRequest().mutate().headers(AuthRouteFilter::removeClientCredentials).build();
            return chain.filter(exchange.mutate().request(request).build());
        }
        return chain.filter(exchange);
    }

    private Mono<Void> forwardAuthenticated(ServerWebExchange exchange, GatewayFilterChain chain, Object role,String credential) {
        AuthCheckFailure denied = missingRoleFailure(role);
        if (denied == AuthCheckFailure.INVALID_ROUTE_POLICY) return Mono.error(denied.exception());
        return member.check(exchange.getRequest(), RequestIdWebFilter.requestId(exchange)).flatMap(identity -> {
            if (!identity.roles().contains(role)) return Mono.error(denied.exception());
            var request = exchange.getRequest().mutate().headers(headers -> {
                removeClientCredentials(headers);
                headers.set(MemberAuthClient.CALLER_HEADER, MemberAuthClient.CALLER);
                headers.set(MemberAuthClient.CREDENTIAL_HEADER, credential);
                headers.set("X-Authenticated-Member-Id", identity.memberId().toString());
                headers.set("X-Authenticated-Roles", String.join(",", identity.roles()));
            }).build();
            return chain.filter(exchange.mutate().request(request).build());
        });
    }

    private static boolean allowedOperation(ServerWebExchange exchange,String service) {
        if(!java.util.Set.of("group-purchase","payment","notification").contains(java.util.Objects.toString(service,"")))return false;
        String root="/api/operations/"+service;
        String path=exchange.getRequest().getURI().getRawPath();String method=exchange.getRequest().getMethod().name();
        String uuid="[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";
        if(method.equals("GET"))return path.matches(root+"/(work-items|partitions|requests)") || path.matches(root+"/requests/"+uuid)
            || path.matches(root+"/failures/"+uuid+"(/source)?") || path.matches(root+"/work-items/(OUTBOX|DLT|PAYMENT|SAGA|NOTIFICATION)/"+uuid);
        return method.equals("POST") && (path.equals(root+"/requests") || path.matches(root+"/requests/"+uuid+"/(resumptions|withdrawals)"));
    }
    private static AuthCheckFailure missingRoleFailure(Object role) {
        if ("SELLER".equals(role)) return AuthCheckFailure.SELLER_ROLE_REQUIRED;
        if ("OPERATOR".equals(role)) return AuthCheckFailure.OPERATOR_ROLE_REQUIRED;
        if ("BUYER".equals(role)) return AuthCheckFailure.BUYER_ROLE_REQUIRED;
        return AuthCheckFailure.INVALID_ROUTE_POLICY;
    }

    private static void removeClientCredentials(HttpHeaders headers) {
        headers.remove(HttpHeaders.COOKIE);
        headers.remove(HttpHeaders.AUTHORIZATION);
        headers.remove(MemberAuthClient.CSRF_HEADER);
    }
}
