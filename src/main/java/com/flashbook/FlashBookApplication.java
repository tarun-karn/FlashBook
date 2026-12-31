package com.flashbook;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.TimeZone;

@SpringBootApplication
public class FlashBookApplication {
    public static void main(String[] args) {
        // pgJDBC sends the JVM zone during connection setup, before Hibernate starts.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(FlashBookApplication.class, args);
    }
}
