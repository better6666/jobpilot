package com.jobpilot.browser;

import com.jobpilot.delivery.RunCoordinator;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.options.Cookie;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public final class PlatformBrowsersSmoke {
    private static final List<String> PLATFORMS = List.of("boss", "liepin", "zhilian");
    private static final String FIXTURE = "https://jobpilot.test/";

    private PlatformBrowsersSmoke() {}

    public static void run() throws Exception {
        Path directory = Files.createTempDirectory("jobpilot-parallel-browsers");
        var properties = new BrowserManager.BrowserProperties();
        properties.setChannel("bundled");
        properties.setHeadless(true);
        properties.setSlowMoMs(0);
        var browsers = new ArrayList<BrowserManager>();
        var tasks = new ArrayList<Future<?>>();
        var entered = new CountDownLatch(PLATFORMS.size());
        var release = new CountDownLatch(1);
        var coordinator = new RunCoordinator();
        try {
            for (String platform : PLATFORMS) {
                BrowserManager browser = new BrowserManager(properties, platform) {
                    @Override Path platformDataDir(Path dataDir) {
                        return super.platformDataDir(directory);
                    }
                };
                browsers.add(browser);
                check(coordinator.acquireDelivery(platform) == null, "start " + platform);
                tasks.add(browser.submitAsync(() -> {
                    var context = browser.context();
                    context.route("**/*", route -> route.fulfill(new Route.FulfillOptions().setBody("Test")));
                    check(context.cookies(FIXTURE).isEmpty(), "initial profile cookie for " + platform);
                    context.addCookies(List.of(new Cookie("platform", platform).setUrl(FIXTURE)));
                    var page = context.newPage();
                    page.navigate(FIXTURE);
                    entered.countDown();
                    try {
                        check(release.await(30, TimeUnit.SECONDS), "test release");
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(error);
                    } finally {
                        coordinator.release(platform);
                    }
                }));
            }
            check(entered.await(30, TimeUnit.SECONDS), "three independent browser tasks active at once");
            check(coordinator.activePlatforms().equals(PLATFORMS), "all three platforms listed");
            check(coordinator.acquireDelivery("boss").equals("boss"), "same platform cannot run twice");
            check(coordinator.acquire("update").equals("boss"), "update waits for active delivery");
            coordinator.release("boss");
            check(coordinator.activePlatforms().equals(List.of("liepin", "zhilian")), "releasing BOSS leaves both others active");
            release.countDown();
            for (Future<?> task : tasks) task.get(10, TimeUnit.SECONDS);
            browsers.getFirst().resetContext();
            for (int i = 1; i < browsers.size(); i++) {
                BrowserManager browser = browsers.get(i);
                String expected = PLATFORMS.get(i);
                var cookies = browser.submit(() -> browser.context().cookies(FIXTURE), Duration.ofSeconds(5));
                check(cookies.size() == 1 && cookies.getFirst().value.equals(expected), "separate login for " + expected);
            }
            check(coordinator.acquire("update") == null, "update available again");
            System.out.println("PASS three simultaneous Chromium contexts, separate login profiles and isolated release");
        } finally {
            release.countDown();
            browsers.forEach(BrowserManager::shutdown);
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
