package com.example.grouppurchase;
import com.example.grouppurchase.observation.infrastructure.JdbcWorkObservation;
import com.example.grouppurchase.observation.application.WorkObservation.Key;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.assertj.core.api.Assertions.*;
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ObservationIntegrationTests {
    SagaIntegrationTests fixture=new SagaIntegrationTests();JdbcWorkObservation reader;
    @BeforeAll void start()throws Exception{fixture.start();reader=new JdbcWorkObservation(new DriverManagerDataSource(fixture.db.url(),"group_purchase_app",fixture.db.password()));}
    @BeforeEach void clear(){fixture.clear();}
    @AfterAll void close()throws Exception{fixture.close();}
    double value(Map<Key,Double> s,String m,String k,String state){return s.get(new Key(m,k,state));}
    @Test void sqlDenseZeroNoSampleRealProductResultDuplicateRollbackAndRestartTiming() {
        var zero=reader.readSnapshot();assertThat(zero.keySet()).isEqualTo(reader.keys());
        assertThat(value(zero,"work.items","OUTBOX","READY")).isZero();
        assertThat(value(zero,"work.latency.p95.seconds","PAYMENT","APPROVED")).isNaN();
        var seed=fixture.seed(12);UUID a=fixture.request(seed,0);var m=fixture.message(a,"APPROVED",fixture.deadline(a).minusNanos(1000));
        fixture.tx.execute(s->{fixture.saga.result(m);s.setRollbackOnly();return null;});
        assertThat(fixture.sql.queryForObject("SELECT result_applied_at FROM app.saga_payment_attempts WHERE id=?",Timestamp.class,a)).isNull();
        fixture.result(m);var first=fixture.sql.queryForObject("SELECT result_applied_at FROM app.saga_payment_attempts WHERE id=?",Timestamp.class,a);
        assertThat(first).isNotNull();fixture.result(m);
        assertThat(fixture.sql.queryForObject("SELECT result_applied_at FROM app.saga_payment_attempts WHERE id=?",Timestamp.class,a)).isEqualTo(first);
        var after=reader.readSnapshot();assertThat(value(after,"work.completed.count","PAYMENT","APPROVED")).isEqualTo(1);
        assertThat(value(after,"work.latency.samples","PAYMENT","APPROVED")).isEqualTo(1);
        double sql=fixture.sql.queryForObject("SELECT extract(epoch FROM result_applied_at-accepted_at) FROM app.saga_payment_attempts WHERE id=?",Double.class,a);
        assertThat(value(after,"work.latency.p95.seconds","PAYMENT","APPROVED")).isEqualTo(sql);
        var restarted=new JdbcWorkObservation(new DriverManagerDataSource(fixture.db.url(),"group_purchase_app",fixture.db.password()));
        assertThat(value(restarted.readSnapshot(),"work.latency.p99.seconds","PAYMENT","APPROVED")).isEqualTo(sql);
        fixture.sql.update("UPDATE app.saga_payment_attempts SET result_applied_at=NULL WHERE id=?",a);
        var legacy=reader.readSnapshot();assertThat(value(legacy,"work.completed.timing.unknown","PAYMENT","APPROVED")).isEqualTo(1);
        assertThat(value(legacy,"work.latency.samples","PAYMENT","APPROVED")).isZero();
    }
    @Test void controlledWindowQuantilesOldestAndUnknownMatchOwnerSql() {
        var seed=fixture.seed(12);UUID a=fixture.request(seed,0),b=fixture.request(seed,1),c=fixture.request(seed,2);
        fixture.approve(a);fixture.approve(b);
        fixture.sql.update("UPDATE app.saga_payment_attempts SET accepted_at=result_applied_at-interval '10 seconds' WHERE id=?",a);
        fixture.sql.update("UPDATE app.saga_payment_attempts SET accepted_at=result_applied_at-interval '20 seconds' WHERE id=?",b);
        fixture.sql.update("UPDATE app.saga_payment_attempts SET accepted_at=clock_timestamp()-interval '6 minutes' WHERE id=?",c);
        var data=reader.readSnapshot();assertThat(value(data,"work.latency.p95.seconds","PAYMENT","APPROVED")).isEqualTo(19.5);
        assertThat(value(data,"work.latency.p99.seconds","PAYMENT","APPROVED")).isEqualTo(19.9);
        assertThat(value(data,"work.oldest.seconds","SAGA_PAYMENT","IN_PROGRESS")).isBetween(360.0,365.0);
        fixture.sql.update("UPDATE app.saga_payment_attempts SET result_applied_at=clock_timestamp()-interval '16 minutes',accepted_at=clock_timestamp()-interval '17 minutes' WHERE id=?",a);
        assertThat(value(reader.readSnapshot(),"work.latency.samples","PAYMENT","APPROVED")).isEqualTo(1);
    }
    @Test void sqlLockTimeoutRejectsWholeSnapshotAndPreservesTransactions()throws Exception {
        try(var lock=fixture.sql.getDataSource().getConnection()) {
            lock.setAutoCommit(false);lock.createStatement().execute("LOCK TABLE app.outbox_messages IN ACCESS EXCLUSIVE MODE");
            long started=System.nanoTime();assertThatThrownBy(reader::readSnapshot).isInstanceOf(IllegalStateException.class);
            assertThat(Duration.ofNanos(System.nanoTime()-started).toMillis()).isLessThan(3600);lock.rollback();
        }
        assertThat(reader.readSnapshot().keySet()).isEqualTo(reader.keys());
    }
    @Test void refundRequestAndResultTimesAreAtomicFirstOnlyAndTaskCreationIsDurable() {
        var seed=fixture.seed(12);UUID attempt=fixture.request(seed,0);fixture.approve(attempt);fixture.cancel(seed,0);
        var requested=fixture.sql.queryForObject("SELECT requested_at FROM app.saga_refunds WHERE payment_attempt_id=?",Timestamp.class,attempt);
        assertThat(requested).isNotNull();var result=fixture.refunded(attempt,"REFUNDED");
        fixture.tx.execute(s->{fixture.saga.result(result);s.setRollbackOnly();return null;});
        assertThat(fixture.sql.queryForObject("SELECT result_applied_at FROM app.saga_refunds WHERE payment_attempt_id=?",Timestamp.class,attempt)).isNull();
        fixture.result(result);var applied=fixture.sql.queryForObject("SELECT result_applied_at FROM app.saga_refunds WHERE payment_attempt_id=?",Timestamp.class,attempt);
        fixture.result(result);assertThat(fixture.sql.queryForObject("SELECT result_applied_at FROM app.saga_refunds WHERE payment_attempt_id=?",Timestamp.class,attempt)).isEqualTo(applied);
        assertThat(applied).isAfterOrEqualTo(requested);
        assertThat(value(reader.readSnapshot(),"work.latency.samples","REFUND","REFUNDED")).isEqualTo(1);
    }
    @Test void v9UpgradeKeepsUnknownLegacyTimesInsteadOfMigrationTime()throws Exception {
        try(var db=new PostgresFixture()) {
            var ds=new DriverManagerDataSource(db.url(),"group_purchase_app",db.password());var sql=new org.springframework.jdbc.core.JdbcTemplate(ds);
            org.flywaydb.core.Flyway.configure().dataSource(ds).schemas("app").target("5").load().migrate();
            UUID g=new SagaMigrationTests().legacy(sql,1,false);
            org.flywaydb.core.Flyway.configure().dataSource(ds).schemas("app").target("8").load().migrate();
            sql.update("INSERT INTO app.saga_tasks(id,group_purchase_id,round_id,kind) VALUES (?,?,?,'EXPIRE')",UUID.randomUUID(),g,g);
            org.flywaydb.core.Flyway.configure().dataSource(ds).schemas("app").load().migrate();
            assertThat(sql.queryForObject("SELECT created_at FROM app.saga_tasks",Timestamp.class)).isNull();
            var data=new JdbcWorkObservation(ds).readSnapshot();
            assertThat(value(data,"work.timing.unknown","SAGA_EXPIRE","READY")).isEqualTo(1);
            sql.update("INSERT INTO app.saga_tasks(id,group_purchase_id,round_id,kind) VALUES (?,?,?,'CLOSE')",UUID.randomUUID(),g,g);
            assertThat(sql.queryForObject("SELECT created_at FROM app.saga_tasks WHERE kind='CLOSE'",Timestamp.class)).isNotNull();
        }
    }
}
