package com.worker1.worker1;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.web.config.EnableSpringDataWebSupport;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;


import java.time.Clock;

@SpringBootApplication(scanBasePackages = "com.worker1.ranking.shared", exclude = DataSourceAutoConfiguration.class)
@EnableScheduling
public class ImageExhibitionApplication {

    public static void main(String[] args) {
        SpringApplication.run(ImageExhibitionApplication.class, args);
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Configuration(proxyBeanMethods = false)
    @Profile("!worker")
    @ComponentScan({"com.worker1.worker1.config", "com.worker1.worker1.controller", "com.worker1.worker1.service"})
    @EnableAsync
    @EnableSpringDataWebSupport(pageSerializationMode = EnableSpringDataWebSupport.PageSerializationMode.VIA_DTO)
    static class ApiConfiguration {}

    @Configuration(proxyBeanMethods = false)
    @Profile("worker")
    @ComponentScan("com.worker1.ranking.worker")
    static class WorkerConfiguration {}
}
