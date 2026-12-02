package com.bnpl.bki;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class BkiGatewayApplication {
    public static void main(String[] args) {
        SpringApplication.run(BkiGatewayApplication.class, args);
    }
}
