package com.jobpilot.delivery;

import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 每个平台独立占用投递运行权。软件更新、简历管理和分析仍需独占。
 */
@Component
public class RunCoordinator {

    private final Set<String> deliveries = new LinkedHashSet<>();
    private String exclusive;

    public synchronized String acquire(String operation) {
        String holder = current();
        if (holder != null) return holder;
        exclusive = operation;
        return null;
    }

    public synchronized String acquireDelivery(String platform) {
        if (exclusive != null) return exclusive;
        return deliveries.add(platform) ? null : platform;
    }

    public synchronized void release(String operation) {
        if (operation.equals(exclusive)) exclusive = null;
        else deliveries.remove(operation);
    }

    public synchronized String current() {
        return exclusive != null ? exclusive : deliveries.stream().findFirst().orElse(null);
    }

    public synchronized List<String> activePlatforms() {
        return List.copyOf(deliveries);
    }
}
