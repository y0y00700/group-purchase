package com.example.grouppurchase;
import com.example.grouppurchase.operations.interfaces.*;
import com.example.grouppurchase.operations.application.RecoveryOperations;
import com.example.grouppurchase.operations.infrastructure.web.OperationsBoundary;
import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.springframework.core.env.*;
import org.springframework.mock.web.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class OperationsHttpTests {
    static final String SECRET="isolated-group-purchase-operations-credential";
    RecoveryOperations store;MockMvc mvc;
    @BeforeEach void setup(){
        store=mock(RecoveryOperations.class);var env=new StandardEnvironment();env.getPropertySources().addFirst(new MapPropertySource("test",Map.of("app.auth.internal-credential",SECRET)));
        var boundary=new OperationsBoundary(env);mvc=MockMvcBuilders.standaloneSetup(new OperationsController(store)).addFilters(boundary).addInterceptors(boundary).build();
    }
    MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder b){return b.header("X-Internal-Caller","api-gateway").header("X-Internal-Credential",SECRET).header("X-Authenticated-Member-Id",UUID.randomUUID().toString()).header("X-Authenticated-Roles","OPERATOR");}
    @Test void directForgedCrossServiceAndDuplicateCredentialsAreDenied() throws Exception {
        assertEquals(403,mvc.perform(get("/api/operations/group-purchase/partitions")).andReturn().getResponse().getStatus());
        for(String secret:List.of("forged","isolated-other-service-operations-credential"))assertEquals(403,mvc.perform(get("/api/operations/group-purchase/partitions").header("X-Internal-Caller","api-gateway").header("X-Internal-Credential",secret)).andReturn().getResponse().getStatus());
        assertEquals(403,mvc.perform(auth(get("/api/operations/group-purchase/partitions")).header("X-Internal-Credential","duplicate")).andReturn().getResponse().getStatus());verifyNoInteractions(store);
    }
    @Test void buyerSellerDuplicateIdentityAndUnknownRoleAreDenied() throws Exception {
        for(String roles:List.of("BUYER","SELLER","OPERATOR,OPERATOR","ADMIN")) {
            var b=get("/api/operations/group-purchase/partitions").header("X-Internal-Caller","api-gateway").header("X-Internal-Credential",SECRET).header("X-Authenticated-Member-Id",UUID.randomUUID().toString()).header("X-Authenticated-Roles",roles);
            assertTrue(mvc.perform(b).andReturn().getResponse().getStatus()>=400);
        }verifyNoInteractions(store);
    }
    @Test void validOperatorCanReadAndResponseDisablesCaching() throws Exception {
        var response=mvc.perform(auth(get("/api/operations/group-purchase/partitions"))).andReturn().getResponse();
        assertEquals(200,response.getStatus());assertEquals("no-store",response.getHeader("Cache-Control"));verify(store).list("partitions",null,null,null,20,null);
    }
    @Test void duplicateKeysUnknownFieldsTrailingDocumentsAndBodyLimitAreRejected() throws Exception {
        // Errors resolver is registered separately because it is not controller advice.
        for(String body:List.of("{\"action\":\"RESUME_DLT\",\"action\":\"REPROCESS_SOURCE\"}","{\"unknown\":true}","{} {}","x".repeat(32769))) {
            try{mvc.perform(auth(post("/api/operations/group-purchase/requests")).contentType("application/json").header("Idempotency-Key","test").content(body));fail("must reject invalid body");}
            catch(jakarta.servlet.ServletException e){assertTrue(e.getCause() instanceof com.example.grouppurchase.operations.domain.RecoveryCommand.Problem);}
        }verifyNoInteractions(store);
    }

    @Test void encodedOperationAliasesCannotBypassTheServiceIdentityBoundary() throws Exception {
        for(String path:List.of("/api/oper%61tions/group-purchase/partitions","/api/%6fperations/group-purchase/partitions")) {
            var response=mvc.perform(get(java.net.URI.create(path))).andReturn().getResponse();
            assertTrue(response.getStatus()>=400,"encoded operation alias reached protected controller: "+path);
        }
        verifyNoInteractions(store);
    }
}
