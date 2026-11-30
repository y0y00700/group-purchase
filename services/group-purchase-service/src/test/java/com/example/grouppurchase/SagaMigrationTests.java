package com.example.grouppurchase;

import com.example.grouppurchase.config.InboxSettings;
import com.example.grouppurchase.outbox.infrastructure.JdbcOutbox;
import com.example.grouppurchase.saga.infrastructure.JdbcSaga;
import java.time.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;

class SagaMigrationTests {
    UUID legacy(JdbcTemplate sql,int participants,boolean expired) {
        UUID g=UUID.randomUUID();
        sql.update("""
            INSERT INTO app.group_purchases(id,seller_id,status,product_name,product_description,unit_price,base_quantity,
                final_deadline,initial_recruitment_target,draft_version,created_at,updated_at,published_at,recruited_quantity)
            VALUES (?,?,'RECRUITING','legacy','keep',100,100,?,120,1,clock_timestamp()-interval '3h',clock_timestamp()-interval '2h',clock_timestamp()-interval '2h',?)
            """,g,UUID.randomUUID(),(expired?Instant.now().minusSeconds(3600):Instant.parse("2090-01-01T00:00:00Z")).atOffset(ZoneOffset.UTC),participants*10);
        for(int i=0;i<participants;i++)sql.update("""
            INSERT INTO app.participations(id,group_purchase_id,buyer_id,quantity,unit_price,status,applied_at)
            VALUES (?,?,?,10,100,'APPLIED',clock_timestamp()-interval '90 minutes')
            """,UUID.randomUUID(),g,UUID.randomUUID());
        return g;
    }
    @Test void upgradePreservesLegacyRowsAndReceiptsAndRecoveryOpensFullOnlyOnce() throws Exception {
        try(var db=new PostgresFixture()) {
            var ds=new DriverManagerDataSource(db.url(),"group_purchase_app",db.password());var sql=new JdbcTemplate(ds);
            Flyway.configure().dataSource(ds).schemas("app").target("5").load().migrate();
            UUID full=legacy(sql,12,false),expired=legacy(sql,3,true);
            UUID p=sql.queryForObject("SELECT id FROM app.participations WHERE group_purchase_id=? LIMIT 1",UUID.class,full);
            UUID buyer=sql.queryForObject("SELECT buyer_id FROM app.participations WHERE id=?",UUID.class,p);
            String body="{\"id\":\""+p+"\",\"detailPath\":\"/api/participations/mine/"+p+"\"}";
            sql.update("""
                INSERT INTO app.participation_idempotency(buyer_id,operation,idempotency_key,fingerprint_version,fingerprint,
                    participation_id,response_status,response_body,response_location)
                VALUES (?,'APPLY','legacy-key',1,?,?,201,?,?)
                """,buyer,new byte[32],p,body,"/api/participations/mine/"+p);
            var old=sql.queryForList("SELECT * FROM app.participation_idempotency");
            var times=sql.queryForList("SELECT id,created_at,updated_at,published_at,initial_recruitment_target FROM app.group_purchases ORDER BY id");
            Flyway.configure().dataSource(ds).schemas("app").load().migrate();
            assertThat(sql.queryForList("SELECT * FROM app.participation_idempotency")).usingRecursiveComparison().isEqualTo(old);
            assertThat(sql.queryForList("SELECT id,created_at,updated_at,published_at,initial_recruitment_target FROM app.group_purchases ORDER BY id")).isEqualTo(times);
            assertThat(sql.queryForObject("SELECT count(*) FROM app.purchase_rounds WHERE opened_at IS NOT NULL",Integer.class)).isZero();
            var tm=new DataSourceTransactionManager(ds);var saga=new JdbcSaga(sql,tm,new JdbcOutbox(sql,tm),new InboxSettings(true,"localhost:9092","gp.payment.results.v1","test","test","from-origin","test",3,1));
            saga.recover();saga.recover();
            assertThat(sql.queryForObject("SELECT status FROM app.group_purchases WHERE id=?",String.class,full)).isEqualTo("PAYMENT_OPEN");
            assertThat(sql.queryForObject("SELECT status FROM app.group_purchases WHERE id=?",String.class,expired)).isEqualTo("EXPIRED");
            assertThat(sql.queryForObject("SELECT count(*) FROM app.saga_notifications WHERE notification_type='PAYMENT_OPENED'",Integer.class)).isEqualTo(12);
            assertThat(sql.queryForObject("SELECT response_body FROM app.participation_idempotency",String.class)).isEqualTo(body);
        }
    }
    @Test void inconsistentLegacyCountersAbortMigrationWithoutRepairOrDataLoss() throws Exception {
        try(var db=new PostgresFixture()) {
            var ds=new DriverManagerDataSource(db.url(),"group_purchase_app",db.password());var sql=new JdbcTemplate(ds);
            Flyway.configure().dataSource(ds).schemas("app").target("5").load().migrate();UUID g=legacy(sql,1,false);
            sql.update("UPDATE app.group_purchases SET recruited_quantity=0 WHERE id=?",g);
            assertThatThrownBy(()->Flyway.configure().dataSource(ds).schemas("app").load().migrate()).hasStackTraceContaining("Legacy recruitment counter mismatch");
            assertThat(sql.queryForObject("SELECT count(*) FROM app.participations",Integer.class)).isEqualTo(1);
            assertThat(sql.queryForObject("SELECT recruited_quantity FROM app.group_purchases WHERE id=?",Integer.class,g)).isZero();
            assertThat(sql.queryForObject("SELECT to_regclass('app.saga_tasks') IS NULL",Boolean.class)).isTrue();
        }
    }
}
