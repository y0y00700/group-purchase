package com.example.grouppurchase.observation.infrastructure;
import io.micrometer.prometheusmetrics.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
class ScrapeBoundaryTests {
    @Test void dedicatedExactGetNeverEntersSessionOrBusinessChain()throws Exception {
        String token="a".repeat(32);var registry=new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);registry.counter("test.counter").increment();
        var filter=new ScrapeConfiguration().prometheusBoundary(registry,new MockEnvironment().withProperty("app.observation.scrape-credential",token)).getFilter();
        var request=new MockHttpServletRequest("GET","/actuator/prometheus");request.addHeader("Authorization","Bearer "+token);request.addHeader("Cookie","GP_SESSION=untrusted");
        var response=new MockHttpServletResponse();filter.doFilter(request,response,(a,b)->{throw new AssertionError("Session/business chain invoked");});
        assertThat(response.getStatus()).isEqualTo(200);assertThat(response.getContentAsString()).contains("test_counter_total");assertThat(response.getHeader("Set-Cookie")).isNull();
        for(String path:java.util.List.of("/actuator/%70rometheus","/actuator/prometheus/","/actuator/prometheus;x=1")) {
            response=new MockHttpServletResponse();filter.doFilter(new MockHttpServletRequest("GET",path),response,(a,b)->{throw new AssertionError("Alias bypass");});assertThat(response.getStatus()).isEqualTo(404);
        }
        response=new MockHttpServletResponse();filter.doFilter(new MockHttpServletRequest("POST","/actuator/prometheus"),response,(a,b)->{throw new AssertionError();});assertThat(response.getStatus()).isEqualTo(405);
        response=new MockHttpServletResponse();filter.doFilter(new MockHttpServletRequest("GET","/actuator/prometheus"),response,(a,b)->{throw new AssertionError();});assertThat(response.getStatus()).isEqualTo(401);
    }
}
