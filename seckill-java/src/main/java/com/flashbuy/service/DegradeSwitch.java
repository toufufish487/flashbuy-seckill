package com.flashbuy.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 降级开关（E3 演示用）。
 *
 * 只存在内存里、不持久化：进程重启即恢复 normal，避免"演练完忘了关"导致系统一直降级。
 */
@Component
public class DegradeSwitch {

    private static final Logger log = LoggerFactory.getLogger(DegradeSwitch.class);

    public enum Mode {
        NONE, REDIS_DOWN, MONGO_DOWN, KAFKA_DOWN
    }

    private final AtomicReference<Mode> mode = new AtomicReference<>(Mode.NONE);
    private volatile long switchedAt = 0L;

    public Mode current() {
        return mode.get();
    }

    public void switchTo(Mode target) {
        Mode old = mode.getAndSet(target);
        switchedAt = System.currentTimeMillis();
        log.warn("[DEGRADE][{}->{}] 降级开关切换，生效时间={}", old, target, switchedAt);
    }

    public boolean is(Mode target) {
        return mode.get() == target;
    }

    public long switchedAt() {
        return switchedAt;
    }
}
