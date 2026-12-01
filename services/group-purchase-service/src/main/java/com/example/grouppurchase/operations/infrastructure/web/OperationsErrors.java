package com.example.grouppurchase.operations.infrastructure.web;
import com.example.grouppurchase.operations.domain.RecoveryCommand.Problem;
import jakarta.servlet.http.*;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.*;

@Component
public final class OperationsErrors implements HandlerExceptionResolver,Ordered {
    public int getOrder(){return Ordered.HIGHEST_PRECEDENCE;}
    public ModelAndView resolveException(HttpServletRequest request,HttpServletResponse response,Object handler,Exception failure){
        if(!request.getRequestURI().startsWith("/api/operations/"))return null;
        int status=500;String code="OPERATIONS_FAILED";
        if(failure instanceof Problem p){status=switch(p.kind){case INVALID_INPUT->400;case NOT_FOUND->404;case CONFLICT->409;case DEPENDENCY_UNAVAILABLE->503;};code=p.code;}
        else if(failure instanceof org.springframework.dao.DuplicateKeyException){status=409;code="TARGET_HAS_OPEN_REQUEST";}
        else if(failure instanceof org.springframework.dao.DataAccessException || failure instanceof org.springframework.transaction.TransactionException){status=503;code="DATABASE_UNAVAILABLE";}
        else if(failure instanceof org.springframework.web.ErrorResponse e){status=e.getStatusCode().value();code="INVALID_REQUEST";}
        else if(failure instanceof IllegalArgumentException){status=400;code="INVALID_REQUEST";}
        try{OperationsBoundary.error(response,status,code);return new ModelAndView();}catch(IOException e){return new ModelAndView();}
    }
}
