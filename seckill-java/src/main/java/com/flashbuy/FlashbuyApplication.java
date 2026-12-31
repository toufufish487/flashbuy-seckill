package com.flashbuy;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 秒杀系统启动类。
 * EnableScheduling 用于对账定时任务（A-6）。
 */
@SpringBootApplication
@EnableScheduling
public class FlashbuyApplication {
    public static void main(String[] args) {
        SpringApplication.run(FlashbuyApplication.class, args);
    }
}
