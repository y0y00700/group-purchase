package com.example.grouppurchase.observation.infrastructure;

import com.example.grouppurchase.observation.application.WorkObservation;
import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;

/** Own database only; one repeatable-read transaction and one DB clock for all aggregates. */
public final class JdbcWorkObservation implements WorkObservation {
    private final DataSource pool;private final String query;private final Set<Key> keys;
    public JdbcWorkObservation(DataSource pool) {
        this.pool=pool;
        try(var stream=getClass().getResourceAsStream("/observation/work.sql")) {
            query=new String(Objects.requireNonNull(stream).readAllBytes(),StandardCharsets.UTF_8);
            var parsed=new HashSet<Key>();
            for(String line:query.split("\n"))if(line.startsWith("-- key ")) {
                String[] fields=line.substring(7).split(" ");parsed.add(new Key(fields[0],fields[1],fields[2]));
            }
            keys=Set.copyOf(parsed);
        } catch(java.io.IOException e){throw new IllegalStateException(e);}
    }
    public Set<Key> keys(){return keys;}
    public Map<Key,Double> readSnapshot() {
         long end=System.nanoTime()+java.time.Duration.ofSeconds(3).toNanos();
         try(var connection=pool.getConnection()) {
             connection.setReadOnly(true);connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);connection.setAutoCommit(false);
             try(var timeout=connection.createStatement()) {
                 long remaining=Math.max(1,java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(end-System.nanoTime()));
                 timeout.execute("SET LOCAL statement_timeout='"+remaining+"ms'");
             }
             var values=new HashMap<Key,Double>();
             try(var statement=connection.createStatement()) {
                 statement.setQueryTimeout(3);
                 try(var rows=statement.executeQuery(query)) {
                     while(rows.next()) {
                         double value=rows.getDouble(4);boolean missing=rows.wasNull();
                         values.put(new Key(rows.getString(1),rows.getString(2),rows.getString(3)),missing?Double.NaN:value);
                     }
                 }
             }
             connection.commit();
             if(System.nanoTime()>end)throw new IllegalStateException("DB observation budget exceeded");
             return Map.copyOf(values);
         } catch(SQLException e){throw new IllegalStateException("DB observation unavailable",e);}
    }
}
