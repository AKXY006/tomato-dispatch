package com.tomato.dispatch;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class TomatoDispatchApplication {

    public static void main(String[] args) {
        SpringApplication.run(TomatoDispatchApplication.class, args);
    }
}
