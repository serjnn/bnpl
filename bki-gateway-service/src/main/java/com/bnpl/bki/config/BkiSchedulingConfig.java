package com.bnpl.bki.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

@Configuration
public class BkiSchedulingConfig {

    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(name = "bnpl.scheduling.enabled", havingValue = "true", matchIfMissing = true)
    static class SchedulingEnabler {
    }

    @Bean(name = "bkiExportExecutor")
    public Executor bkiExportExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(16);
        executor.setThreadNamePrefix("bki-export-");
        executor.initialize();
        return executor;
    }
}
