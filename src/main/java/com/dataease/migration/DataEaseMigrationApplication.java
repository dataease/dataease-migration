package com.dataease.migration;

import com.dataease.migration.operations.core.PlatformConsole;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class DataEaseMigrationApplication {

    public static void main(String[] args) {
        PlatformConsole.install();
        SpringApplication.run(DataEaseMigrationApplication.class, args);
    }
}
