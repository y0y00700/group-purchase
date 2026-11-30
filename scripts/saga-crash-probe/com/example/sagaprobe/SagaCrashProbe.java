package com.example.sagaprobe;

import com.example.grouppurchase.config.InboxSettings;
import com.example.grouppurchase.inbox.application.*;
import com.example.grouppurchase.infrastructure.messaging.InboxDecoder;
import com.example.grouppurchase.outbox.infrastructure.JdbcOutbox;
import com.example.grouppurchase.saga.infrastructure.JdbcSaga;
import java.lang.reflect.*;
import java.nio.file.*;
import java.sql.Connection;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

/** Disposable verification JVM only. Abrupt halt at an actual JDBC commit; no product hook exists. */
public final class SagaCrashProbe {
    public static void main(String[] args) throws Exception {
        String mode=args[0], point=args[1]; Path marker=Path.of(args[2]);
        var base=new DriverManagerDataSource(System.getenv("SAGA_DB_URL"),System.getenv("SAGA_DB_USER"),System.getenv("SAGA_DB_PASSWORD"));
        String match=switch(mode) {
            case "request" -> "INSERT INTO app.saga_payment_attempts(";
            case "result" -> "UPDATE app.saga_payment_attempts SET result=";
            case "decision" -> "decided_at=clock_timestamp()";
            case "cleanup" -> "UPDATE app.participations SET status=";
            default -> throw new IllegalArgumentException(mode);
        };
        DataSource ds=new AbstractDataSource() {
            public Connection getConnection() throws java.sql.SQLException { return wrap(base.getConnection()); }
            public Connection getConnection(String user,String password) throws java.sql.SQLException { return wrap(base.getConnection(user,password)); }
            Connection wrap(Connection connection) {
                boolean[] selected={false};
                return (Connection)Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class[]{Connection.class},(proxy,method,values)->{
                    if(method.getName().equals("prepareStatement") && ((String)values[0]).contains(match))selected[0]=true;
                    if(method.getName().equals("commit") && selected[0] && point.equals("before"))halt();
                    Object result;
                    try { result=method.invoke(connection,values); } catch(InvocationTargetException e) { throw e.getCause(); }
                    if(method.getName().equals("commit") && selected[0] && point.equals("after"))halt();
                    return result;
                });
            }
            void halt() throws java.io.IOException { Files.writeString(marker,mode+":"+point); Runtime.getRuntime().halt(86); }
        };
        var sql=new JdbcTemplate(ds);var tm=new DataSourceTransactionManager(ds);var tx=new TransactionTemplate(tm);
        var saga=new JdbcSaga(sql,tm,new JdbcOutbox(sql,tm),new InboxSettings(true,"localhost:9092","gp.payment.results.v1","probe","probe","from-origin","probe",3,1));
        if(mode.equals("request"))tx.executeWithoutResult(s->saga.request(UUID.fromString(System.getenv("SAGA_BUYER")),UUID.fromString(System.getenv("SAGA_PART")),System.getenv("SAGA_KEY")));
        else if(mode.equals("result")) {
            var decoder=new InboxDecoder(Map.of("gp.payment.results.v1","gp.payment.results.v1"),List.of(new IncomingMessageHandler() {
                public String messageType(){return "PaymentApprovalResultReported";} public String topic(){return "gp.payment.results.v1";}
                public void handle(IncomingMessage m){saga.result(m);}
            }));
            byte[] raw=Files.readAllBytes(Path.of(System.getenv("SAGA_RESULT_PATH")));
            var node=tools.jackson.databind.json.JsonMapper.builder().build().readTree(raw);
            byte[] key=node.get("context").get("paymentAttemptId").asString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var m=decoder.decode(new IncomingRecord("gp.payment.results.v1","probe",0,0,key,raw,List.of(),0L,"CREATE_TIME",0));
            tx.executeWithoutResult(s->saga.result(m));
        } else saga.recover();
        throw new IllegalStateException("Barrier was not reached");
    }
}
