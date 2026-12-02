package com.example.notification.observation.application;
/** Only fixed causes reach time-series labels; raw codes remain in durable detail. */
public final class ObservationLabels {
    private ObservationLabels() {}
    public static String cause(String code) {
         if(code==null || code.equals("ACCEPTED") || code.equals("FOUND"))return "NONE";
         if(code.matches("HTTP_[45][0-9]{2}") || code.matches("HTTP_CONTRACT_[1-5][0-9]{2}"))return "RECEIVER";
         return switch(code) {
             case "DATABASE_UNAVAILABLE", "SQL_TIMEOUT" -> "DATABASE";
             case "KAFKA_UNAVAILABLE", "KAFKA_TIMEOUT" -> "KAFKA";
             case "HTTP_TRANSPORT", "HTTP_INTERRUPTED", "HTTP_NOT_STARTED_BUDGET", "HTTP_BUDGET_OR_STOP", "RECEIVER_UNAVAILABLE", "HTTP_TIMEOUT", "RECEIVER_TIMEOUT", "RECEIVER_5XX", "RECEIVER_RESPONSE_LOST", "RECEIVER_IO" -> "RECEIVER";
             case "INVALID_MESSAGE", "INVALID_JSON", "INVALID_REQUEST", "INVALID_RESPONSE" -> "INVALID_DATA";
             case "RECEIPT_CONTRADICTION", "CONFLICT", "RECEIVER_CONFLICT", "RECEIPT_CONFLICT" -> "CONFLICT";
             default -> "UNKNOWN";
         };
    }
}
