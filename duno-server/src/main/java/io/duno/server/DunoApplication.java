package io.duno.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication(scanBasePackages = "io.duno")
public class DunoApplication {
    public static void main(String[] args) {
        SpringApplication.run(DunoApplication.class, args);
    }
}
