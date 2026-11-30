package com.example.payment;

import com.example.payment.config.ConfigurationIdentity;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(ConfigurationIdentity.class)
public class PaymentApplication {
    public static void main(String[] args) { SpringApplication.run(PaymentApplication.class,args); }
}
