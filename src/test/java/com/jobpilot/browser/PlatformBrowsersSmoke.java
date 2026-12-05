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
    private static final List<String> PLATFORMS = List.of("boss", "liepin", "zhilian", "job51",
            "shixiseng", "nowcoder", "wuba", "yingjiesheng");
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
                    check(browser.isHeadless() && context.cookies(FIXTURE).isEmpty(), "initial headless profile " + platform);
                    context.addCookies(List.of(new Cookie("platform", platform).setUrl(FIXTURE)));
                    var page = context.newPage();
                    page.navigate(FIXTURE);
                    entered.countDown();
                    try {
                        check(release.await(75, TimeUnit.SECONDS), "test release");
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(error);
                    } finally {
                        coordinator.release(platform);
                    }
                }));
            }
            check(entered.await(65, TimeUnit.SECONDS), "all eight platform browsers active at once");
            check(coordinator.activePlatforms().equals(PLATFORMS), "all eight platforms listed");
            check(coordinator.acquireDelivery("boss").equals("boss"), "same platform cannot run twice");
            check(coordinator.acquire("update").equals("boss"), "update waits for active delivery");
            coordinator.release("boss");
            check(coordinator.activePlatforms().equals(PLATFORMS.subList(1, PLATFORMS.size())),
                    "releasing BOSS leaves every other platform active");
            release.countDown();
            for (Future<?> task : tasks) task.get(10, TimeUnit.SECONDS);
            verifyVisibleHandoff(browsers);
            for (int i = 1; i < browsers.size(); i++) {
                BrowserManager browser = browsers.get(i);
                String expected = PLATFORMS.get(i);
                var cookies = browser.submit(() -> browser.context().cookies(FIXTURE), Duration.ofSeconds(5));
                check(cookies.size() == 1 && cookies.getFirst().value.equals(expected), "separate login for " + expected);
            }
            verifyRetainedSearchPage(browsers.get(2));
            check(coordinator.acquire("update") == null, "update available again");
            System.out.println("PASS eight simultaneous headless browser contexts, visible handoff, session continuity and isolated release");
        } finally {
            release.countDown();
            browsers.forEach(BrowserManager::shutdown);
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private static void verifyRetainedSearchPage(BrowserManager browser) {
        browser.submit(() -> {
            String searchUrl = FIXTURE + "jobs/?city=530&kw=%E6%B5%8B%E8%AF%95";
            var page = browser.withVisibleWindow(() -> {
                var visiblePage = browser.context().pages().getFirst();
                browser.context().route("**/*", route -> route.fulfill(new Route.FulfillOptions().setBody("Verified search")));
                visiblePage.navigate(searchUrl);
                browser.retainVerifiedWindow(visiblePage);
                return visiblePage;
            });
            check(!browser.isHeadless() && page.context() == browser.context() && !page.isClosed(),
                    "manual verification reuses the browser and does not start a headless replacement");
            check(browser.takeVerifiedSearchPage(searchUrl) == page && browser.takeVerifiedSearchPage(searchUrl) == null,
                    "resume the verified search tab once without opening a new tab");
            browser.retainVerifiedWindow(page);
            check(browser.takeVerifiedSearchPage(searchUrl.replace("530", "551")) == null,
                    "another search city does not reuse the verified results");
            page.close();
            return null;
        }, Duration.ofSeconds(30));
        check(browser.submit(browser::isHeadless, Duration.ofSeconds(20)),
                "closing a retained window restores background mode for future tasks");
    }

    private static void verifyVisibleHandoff(List<BrowserManager> browsers) throws Exception {
        BrowserManager selected = browsers.getFirst();
        var visible = new CountDownLatch(1);
        var done = new CountDownLatch(1);
        Future<?> handoff = selected.submitAsync(() -> selected.withVisibleWindow(() -> {
            check(!selected.isHeadless(), "manual action uses a visible browser");
            check(selected.context().cookies(FIXTURE).stream().anyMatch(cookie -> cookie.value.equals("boss")),
                    "visible browser keeps the background session");
            selected.context().addCookies(List.of(new Cookie("manual-login", "completed").setUrl(FIXTURE)));
            visible.countDown();
            try {
                check(done.await(35, TimeUnit.SECONDS), "manual browser released");
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError(error);
            }
            return null;
        }));
        try {
            check(visible.await(35, TimeUnit.SECONDS), "visible browser launched");
            for (BrowserManager other : browsers.subList(1, browsers.size())) {
                check(other.submit(other::isHeadless, Duration.ofSeconds(6)),
                        "other platforms remain runnable in the background during manual action");
            }
        } finally {
            done.countDown();
        }
        handoff.get(35, TimeUnit.SECONDS);
        selected.submit(() -> {
            selected.releaseBackground();
            check(!selected.isContextAlive(), "idle background process released");
            return null;
        }, Duration.ofSeconds(10));
        check(selected.submit(() -> selected.isHeadless() && selected.context().cookies(FIXTURE).stream()
                .anyMatch(cookie -> "manual-login".equals(cookie.name)), Duration.ofSeconds(6)),
                "background resumes with login completed in visible window");
    }

    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
