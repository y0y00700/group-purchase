package com.example.pgmock.observation.infrastructure;
import com.example.pgmock.observation.application.*;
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

}
