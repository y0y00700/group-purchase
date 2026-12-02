package com.example.grouppurchase.observation.infrastructure;
import com.example.grouppurchase.observation.application.*;
import com.zaxxer.hikari.*;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
@Configuration(proxyBeanMethods=false)
public class WorkObservationConfiguration {
    @Bean(initMethod="start",destroyMethod="close")
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="spring.datasource.url")
    ObservationCollector dbObservation(Environment e,MeterRegistry meters) {
        var c=new HikariConfig();c.setJdbcUrl(e.getRequiredProperty("spring.datasource.url"));
        c.setUsername(e.getRequiredProperty("spring.datasource.username"));c.setPassword(e.getProperty("spring.datasource.password",""));
        c.setPoolName("observation-db");c.setMaximumPoolSize(1);c.setMinimumIdle(0);c.setConnectionTimeout(500);c.setInitializationFailTimeout(-1);
        c.addDataSourceProperty("connectTimeout","1");c.addDataSourceProperty("socketTimeout","3");
        c.setMetricsTrackerFactory(new com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory(meters));
        var pool=new HikariDataSource(c);
        return new ObservationCollector(new JdbcWorkObservation(pool),meters,java.time.Clock.systemUTC()) {
            @Override public void close(){super.close();pool.close();}
        };
    }
    @Bean(initMethod="start",destroyMethod="close") KafkaObservationCollector kafkaObservation(Environment e,MeterRegistry meters) {
        java.util.function.Supplier<org.apache.kafka.clients.admin.Admin> factory=()->org.apache.kafka.clients.admin.Admin.create(java.util.Map.of(
            "bootstrap.servers",e.getProperty("app.messaging.kafka.bootstrap-servers","localhost:9092"),
            "client.id","group-purchase-observation","default.api.timeout.ms",2800,"request.timeout.ms",2500));
        return new KafkaObservationCollector(factory,"group-purchase-service.payment-results.v1","gp.payment.results.v1",3,meters);
    }
}
