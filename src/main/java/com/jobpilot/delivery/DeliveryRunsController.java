package com.jobpilot.delivery;

import com.jobpilot.common.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
public class DeliveryRunsController {
    private final RunCoordinator coordinator;
    private final List<DeliveryService<?>> services;

    public DeliveryRunsController(RunCoordinator coordinator, List<DeliveryService<?>> services) {
        this.coordinator = coordinator;
        this.services = services;
    }

    @GetMapping("/api/delivery/running")
    public ApiResponse<List<RunningPlatform>> runningPlatforms() {
        var active = coordinator.activePlatforms();
        return ApiResponse.ok(services.stream().filter(service -> active.contains(service.platform())).map(service -> {
            RunStatus status = service.status();
            return new RunningPlatform(service.platform(), service.displayName(), status.getState(),
                    status.isLoggedIn(), status.isWaitingForBrowser());
        }).toList());
    }

    public record RunningPlatform(String key, String name, RunStatus.RunState state,
                                  boolean loggedIn, boolean waitingForBrowser) {}

    @PostMapping("/api/{platform}/browser/show")
    public ApiResponse<RunStatus> showBrowser(@PathVariable String platform) {
        for (DeliveryService<?> service : services) {
            if (service.platform().equals(platform) && service.requestBrowser()) {
                return ApiResponse.ok(service.status());
            }
        }
        return ApiResponse.fail("当前没有需要手动处理的浏览器页面");
    }
}
