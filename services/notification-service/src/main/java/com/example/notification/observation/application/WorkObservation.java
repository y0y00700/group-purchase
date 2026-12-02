package com.example.notification.observation.application;
import java.util.Map;
public interface WorkObservation {
    record Key(String metric,String kind,String state) {}
    Map<Key,Double> readSnapshot();
    java.util.Set<Key> keys();
}
