package com.jobpilot.delivery;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.jobpilot.ai.GreetingService;
import com.jobpilot.browser.BrowserManager;
import com.jobpilot.browser.HumanVerification;
import com.jobpilot.license.LicenseService;
import com.jobpilot.system.IdleSleepGuard;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.impl.TargetClosedError;
import com.microsoft.playwright.options.WaitUntilState;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 投递编排的公共部分：登录 → 逐关键词采集 → 过滤 → 投递 → 落库 → 状态机。
 *
 * <p>平台相关的一切都抽成抽象方法，由各平台的 Service 提供：
 * <pre>
 *   platform()          平台标识（落库用）
 *   config()            当前配置
 *   validate()          启动前的配置校验（城市认不认得出来）
 *   collect()           采集一个关键词（每张卡片回调一次）
 *   filter()            打分 + 过滤判定
 *   deliver()           投递一个岗位
 *   limitReachedOnPage() 页面是否提示今日上限
 * </pre>
 *
 * <p>为什么值得抽这一层：四个平台的采集和投递机制完全不同（Boss 拦详情接口 +
 * 聊天，猎聘拦搜索接口 + IM overlay，51job 列表页直接点投递，智联点卡片出详情
 * 面板再投），但"跑批是一个提交给单线程 dispatcher 的异步任务、状态机 + 计数器
 * 暴露给管理页、停止是协作式的、按 (platform, jobId, bossId) 去重后落库"这套
 * 骨架一模一样。抄四遍的代价不是写的时候，是以后改一处要记得改四处。
 *
 * <p>线程模型：整个跑批跑在 BrowserManager 的 dispatcher 线程上（单线程），
 * 所以抽象方法里可以随便摸 page，不用担心并发。
 */
@Slf4j
public abstract class DeliveryService<C extends JobCard> {

    private static final int MAX_LOG_LINES = 200;

    private final DeliveryMapper mapper;
    private final BrowserManager browserManager;
    private final RunCoordinator coordinator;
    private final GreetingService greetingService;
    private final LicenseService licenseService;
    private final com.jobpilot.license.EntitlementService entitlementService;

    private volatile RunStatus status = RunStatus.idle();
    private final AtomicBoolean browserRequested = new AtomicBoolean();
    private final ProgressListener progress = new ProgressListener() {
        @Override
        public void onProgress(String message) { reportProgress(message); }

        @Override
        public void waitingForBrowser(boolean waiting) {
            synchronized (DeliveryService.this) {
                status.setWaitingForBrowser(waiting);
                if (!waiting) browserRequested.set(false);
            }
        }

        @Override
        public boolean takeBrowserRequest() { return browserRequested.getAndSet(false); }

        @Override
        public void loginRequired() {
            status.setLoggedIn(false);
            if (browserManager.isHeadless()) throw new HumanVerification.BrowserRequired(null);
        }

        @Override
        public void verificationRequired(String pageUrl, boolean afterAction) {
            if (browserManager.isHeadless()) {
                var request = new HumanVerification.BrowserRequired(pageUrl);
                throw afterAction ? request.afterAction() : request;
            }
        }
    };
    private volatile boolean stopRequested;
    /** 已经因为"卡密不能用"停过一次了，避免每张卡片都打一行日志 */
    private volatile boolean stoppedForLicense;
    /** 已经因为"当日投递额度用完"停过一次 */
    private volatile boolean stoppedForQuota;
    /**
     * 连着失败了几次。登录态掉了、被风控、页面改版时每张卡都会失败，
     * 不拦的话会一路失败到跑完，日志刷满还白白暴露机器特征
     */
    private volatile int consecutiveFailures;
    /** 连续失败到这个数就停：偶发失败（弹窗、超时）很少连着出现这么多次 */
    public static final int MAX_CONSECUTIVE_FAILURES = 8;
    /** 各平台驱动在收到停止指令、还没动手投时返回的失败原因 */
    private static final String STOPPED = "已停止";
    private Future<?> currentRun;
    private long lastDeliveryAttemptFinished;

    protected DeliveryService(DeliveryMapper mapper, BrowserManager browserManager,
                              RunCoordinator coordinator, GreetingService greetingService,
                              LicenseService licenseService,
                              com.jobpilot.license.EntitlementService entitlementService) {
        this.mapper = mapper;
        this.browserManager = browserManager;
        this.coordinator = coordinator;
        this.greetingService = greetingService;
        this.licenseService = licenseService;
        this.entitlementService = entitlementService;
    }

    // ------------------------------------------------------------------
    // 子类必须提供
    // ------------------------------------------------------------------

    /** 平台标识，落 deliveries.platform 列：boss / liepin / job51 / zhilian / shixiseng */
    protected abstract String platform();

    /** 平台展示名，日志和管理页标题用 */
    protected abstract String displayName();

    protected abstract PlatformConfig config();

    /** 启动前的配置校验。返回 null = 通过；返回非 null = 错误信息，直接返回给用户 */
    protected abstract String validate(PlatformConfig config);

    /** 城市码；配置里城市为空返回 null（全国） */
    protected abstract PlatformOptions cityOptions();

    protected abstract String cityCode(String city);

    /** 搜索页 URL */
    protected abstract String searchUrl(String cityCode, String keyword, PlatformConfig config);

    protected abstract LoginResult ensureLogin(PlatformConfig config, ProgressListener listener,
                                               java.util.function.BooleanSupplier stop);

    protected boolean readyAfterVerification(Page page, PlatformConfig config, ProgressListener listener,
                                             java.util.function.BooleanSupplier stop, boolean checkingLogin) {
        return !checkingLogin || ensureLogin(config, listener, stop) == LoginResult.LOGGED_IN;
    }

    protected boolean keepBrowserAfterManualAction() {
        return false;
    }

    /** 采集一个关键词：进搜索页 → 翻页/滚动 → 每张卡片回调一次 */
    protected abstract void collect(String keyword, String searchUrl, DeliveryCity city, PlatformConfig config, int maxCards,
                                    ProgressListener listener, java.util.function.BooleanSupplier stop,
                                    CardConsumer<C> consumer);

    /** 打分 + 过滤判定 */
    protected abstract FilterResult filter(C card, PlatformConfig config);

    /** 投递一个岗位。单个岗位失败不抛异常，返回 FAILED 让编排层继续 */
    protected abstract DeliveryOutcome deliver(C card, Page listPage, PlatformConfig config,
                                               ProgressListener listener,
                                               java.util.function.BooleanSupplier stop);

    /** 页面是否提示今日投递/沟通上限：命中就必须停，继续点只会全量失败 */
    protected boolean limitReachedOnPage(Page page) {
        return false;
    }

    // ------------------------------------------------------------------
    // 话术
    // ------------------------------------------------------------------

    /**
     * 一个岗位要发的话术：AI 开着就按 JD 现生成，否则用配置里的固定话术。
     *
     * <p>放在基类而不是各平台的 deliver() 里，是因为"人设 / 中转站地址 /
     * 去重 / 兜底"这套逻辑四平台共用，抄四遍的后果是以后改一处忘三处。
     * 现在只有 Boss（打招呼语）和猎聘（IM 追问）真会用到。
     */
    protected GreetingService.Greeting greetingFor(C card, PlatformConfig config) {
        return greetingService.compose(card, config.getSayHi(), displayName(), config.getAiGreeting());
    }

    /** 猎聘 IM 里的追问句 */
    protected GreetingService.Greeting followUpFor(C card, PlatformConfig config) {
        return greetingService.composeFollowUp(card, config.getSayHi(), config.getAiGreeting());
    }

    // ------------------------------------------------------------------
    // 对外 API
    // ------------------------------------------------------------------

    /** 启动跑批。配置不合法直接返回错误信息，不进浏览器。 */
    public synchronized String start() {
        if (status.getState() == RunStatus.RunState.RUNNING
                || status.getState() == RunStatus.RunState.STOPPING) {
            return "已有投递任务在运行";
        }
        PlatformConfig config = config();
        List<String> keywords = normalizeKeywords(config.getKeywords());
        if (keywords.isEmpty()) {
            return "请先配置至少一个搜索关键词";
        }
        if (config.getMinCompanySize() < 0 || config.getMaxCompanySize() < 0
                || (config.getMaxCompanySize() > 0 && config.getMaxCompanySize() < config.getMinCompanySize())) {
            return "企业规模人数范围无效，最多人数应大于或等于最少人数（0 表示不限）";
        }
        List<DeliveryCity> cities;
        try {
            cities = DeliveryCity.resolve(config, cityOptions(), this::cityCode);
        } catch (IllegalArgumentException error) {
            return error.getMessage();
        }
        String error = validate(config);
        if (error != null) {
            return error;
        }
        // 额度已经用完时别进浏览器：以前会照常打开、登录态检测、扫到第一个岗位
        // 才静默停下，最后的日志是"已手动停止。本次共投递 0 个岗位"，
        // 用户读到的是"登录了却不投"。
        String quotaError = quotaPreCheck(config);
        if (quotaError != null) {
            return quotaError;
        }
        String greetingError = greetingPreCheck(config);
        if (greetingError != null) {
            return greetingError;
        }
        // 次数卡用完时启动也是白跑
        if (licenseService.exhausted()) {
            return "卡密已不能使用（次数已用完或已到期），请重新激活后再投递";
        }
        String holder = coordinator.acquireDelivery(platform());
        if (holder != null) {
            return "「" + holder + "」正在投递，请先等它结束";
        }
        stopRequested = false;
        browserRequested.set(false);
        stoppedForLicense = false;
        stoppedForQuota = false;
        consecutiveFailures = 0;
        status = RunStatus.running(keywords.size() * cities.size(), config.isDryRun(), displayName());
        appendLog("投递任务启动：" + String.join("、", keywords)
                + (config.isDryRun() ? "（预演模式，不会真发消息）" : ""));
        if (!config.isDryRun()) appendLog("正式投递间隔至少 " + config.effectiveWaitSeconds() + " 秒，筛选和历史跳过无需等此间隔");
        try {
            currentRun = browserManager.submitAsync(() -> {
                try (IdleSleepGuard awake = IdleSleepGuard.acquire()) {
                    if (awake.active()) appendLog("投递期间电脑保持唤醒，屏幕可以正常熄灭");
                    runJob(keywords, cities, config);
                } finally {
                    try {
                        browserManager.releaseBackground();
                    } finally {
                        coordinator.release(platform());
                    }
                }
            }, () -> {
                try {
                    finish("浏览器启动失败。请重新解压完整软件包，或确认 Chrome / Edge 能正常打开后重试。");
                } finally {
                    coordinator.release(platform());
                }
            });
        } catch (Exception e) {
            coordinator.release(platform());
            status = RunStatus.idle();
            log.error("启动跑批失败", e);
            return "启动失败: " + e.getMessage();
        }
        return null;
    }

    public synchronized void stop() {
        if (status.getState() != RunStatus.RunState.RUNNING) {
            return;
        }
        stopRequested = true;
        status.setState(RunStatus.RunState.STOPPING);
        appendLog("收到停止指令，将在当前动作完成后退出");
    }

    public synchronized boolean requestBrowser() {
        if (!status.isWaitingForBrowser() || stopRequested) return false;
        browserRequested.set(true);
        return true;
    }

    public RunStatus status() {
        // 额度是"登录了却不投"最容易误判的一环，管理页每次轮询都带回本平台的真实余量
        RunStatus current = status;
        if (entitlementService != null) {
            current.setQuotaLimit(entitlementService.current().quota("max_daily_apply"));
            current.setQuotaUsed(entitlementService.usedToday(applyCounterKey()));
        }
        return current;
    }

    public List<Delivery> recentDeliveries(int limit) {
        try {
            return mapper.selectList(new LambdaQueryWrapper<Delivery>()
                    .eq(Delivery::getPlatform, platform())
                    .orderByDesc(Delivery::getId)
                    .last("LIMIT " + Math.min(Math.max(limit, 1), 200)));
        } catch (Exception e) {
            log.warn("读取投递记录失败: {}", e.getMessage());
            return List.of();
        }
    }

    /** 清空本平台的投递记录（用户改完规则想重跑时用） */
    public int clearDeliveries() {
        try {
            return mapper.delete(new LambdaQueryWrapper<Delivery>()
                    .eq(Delivery::getPlatform, platform()));
        } catch (Exception e) {
            log.warn("清空投递记录失败: {}", e.getMessage());
            return 0;
        }
    }

    // ------------------------------------------------------------------
    // 跑批主流程（跑在浏览器 dispatcher 线程上）
    // ------------------------------------------------------------------

    /**
     * 关键词归一化：把一行里用顿号/逗号隔开的多个词拆成独立关键词。
     *
     * <p>客户习惯把"销售工程师、大客户经理、销售经理"写在同一行。前端以前只按
     * 换行拆（{@code split('\n')}），整串会被当成<b>一个</b>搜索词送进平台，
     * 搜出来只有一页 20 个，跑完就显示"全部关键词处理完成"。拆开之后才是
     * 每个词各搜一遍，量级才对得上。
     *
     * <p>不拆空格和斜杠：{@code Java 开发}、{@code C/C++} 这类词拆了就废了。
     */
    private static List<String> normalizeKeywords(List<String> raw) {
        if (raw == null) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (String item : raw) {
            if (item == null) {
                continue;
            }
            for (String part : item.split("[\\n\\r、,，;；]+")) {
                String keyword = part.trim();
                if (!keyword.isBlank() && !result.contains(keyword)) {
                    result.add(keyword);
                }
            }
        }
        return result;
    }

    private void runJob(List<String> keywords, List<DeliveryCity> cities, PlatformConfig config) {
        try {
            appendLog("正在检查平台登录状态…");
            LoginResult login = login(config);
            if (login != LoginResult.LOGGED_IN) {
                finish("登录超时或已取消，请重试（扫码要在 " + config.getLoginTimeoutMinutes() + " 分钟内完成）");
                return;
            }
            status.setLoggedIn(true);
            appendLog("登录态就绪，开始采集岗位");
            String ai = greetingService.describe(config.getAiGreeting());
            if (ai != null) {
                appendLog(ai);
            }

            for (String keyword : keywords) {
                if (shouldStop()) break;
                status.setCurrentKeyword(keyword);
                int beforeKeyword = status.getScanned();
                for (int index = 0; index < cities.size(); index++) {
                    if (shouldStop()) break;
                    int remaining = config.getMaxJobsPerKeyword() - (status.getScanned() - beforeKeyword);
                    if (remaining <= 0) {
                        appendLog("【" + keyword + "】已达处理上限，其余城市留待下次搜索");
                        break;
                    }
                    DeliveryCity city = cities.get(index);
                    int limit = Math.ceilDiv(remaining, cities.size() - index);
                    status.setCurrentCity(city.name().isEmpty() ? "全国" : city.name());
                    status.setKeywordIndex(status.getKeywordIndex() + 1);
                    String searchUrl = searchUrl(city.code(), keyword, config);
                    appendLog("【" + status.getCurrentCity() + " · " + keyword + "】打开搜索页");
                    collectWithBrowserHandoff(keyword, searchUrl, city, config, limit, cities);
                }
            }
            if (stoppedForQuota) {
                // 额度闸停机时已经把原因写进日志和 message 了，别再覆盖成"已手动停止"
                finishState();
            } else if (stopRequested) {
                finish("已手动停止。本次共投递 " + status.getDelivered() + " 个岗位");
            } else if (status.getScanned() == 0) {
                finish("未读取到可处理的岗位，本次没有投递。请检查关键词、平台登录态和招聘网站页面");
            } else {
                finish("全部关键词处理完成。共扫描 " + status.getScanned()
                        + " 个，投递 " + status.getDelivered() + " 个，预演 "
                        + status.getPreviewed() + " 个，过滤 " + status.getFiltered()
                        + " 个，失败 " + status.getFailed() + " 个");
            }
        } catch (HumanVerification.PausedRun e) {
            finish(e.getMessage());
        } catch (TargetClosedError e) {
            log.info("投递任务因浏览器窗口或标签页关闭而结束", e);
            finish("浏览器窗口或标签页已关闭。请重新点击「开始投递」。");
        } catch (Exception e) {
            log.error("投递任务异常终止", e);
            finish("任务异常终止: " + e.getMessage());
        }
    }

    private LoginResult login(PlatformConfig config) {
        if (shouldStop()) return LoginResult.TIMEOUT;
        try {
            return ensureLogin(config, progress, this::shouldStop);
        } catch (HumanVerification.BrowserRequired request) {
            if (request.verificationUrl() == null) {
                // 扫码登录必须人来操作，直接把窗口弹出来。以前这里要先等用户点
                // 「打开浏览器处理」，客户看到"已暂停"却不知道要点，会以为软件没反应。
                reportProgress("需要登录「" + platform() + "」，正在打开浏览器，请扫码…");
                return loginInVisibleWindow(config);
            }
            if (!waitForBrowserClick(request)) return LoginResult.TIMEOUT;
            return verifyInVisibleWindow(request.verificationUrl(), config, true)
                    ? LoginResult.LOGGED_IN : LoginResult.TIMEOUT;
        }
    }

    private record VisitedJob(String jobId, String recruiterId) { }

    private void collectWithBrowserHandoff(String keyword, String searchUrl, DeliveryCity city,
                                           PlatformConfig config, int limit, List<DeliveryCity> cities) {
        Set<VisitedJob> visited = new HashSet<>();
        int initialScanned = status.getScanned();
        while (!shouldStop() && status.getScanned() - initialScanned < limit) {
            Set<VisitedJob> beforeReopening = Set.copyOf(visited);
            try {
                collect(keyword, searchUrl, city, config, limit + visited.size(), progress,
                        () -> shouldStop() || status.getScanned() - initialScanned >= limit, (card, listPage) -> {
                            if (shouldStop() || status.getScanned() - initialScanned >= limit) return;
                            var identity = new VisitedJob(card.getJobId(), card.getBossId());
                            if (identity.jobId() != null && !identity.jobId().isBlank()) {
                                if (beforeReopening.contains(identity)) return;
                                visited.add(identity);
                            }
                            try {
                                processCard(card, keyword, config, listPage, cities, true);
                            } catch (HumanVerification.BrowserRequired request) {
                                if (!request.actionUnconfirmed()) visited.remove(identity);
                                throw request;
                            } catch (HumanVerification.PausedRun | TargetClosedError e) {
                                throw e;
                            } catch (Exception e) {
                                status.setFailed(status.getFailed() + 1);
                                appendLog("处理岗位失败 | " + brief(card) + " | " + e.getMessage());
                                log.warn("[{}] 处理岗位失败", platform(), e);
                            }
                            waitUntil(System.nanoTime() + TimeUnit.SECONDS.toNanos(1));
                        });
                return;
            } catch (HumanVerification.BrowserRequired request) {
                if (request.verificationUrl() == null) {
                    // 投递中途登录态掉了：同样直接弹窗。停在一个没人注意的按钮上，
                    // 客户只会觉得"卡住了"。
                    reportProgress("登录状态已失效，正在打开浏览器，请重新登录「" + platform() + "」…");
                    if (loginInVisibleWindow(config) != LoginResult.LOGGED_IN) {
                        throw new HumanVerification.PausedRun("登录未完成，请重新开始该平台任务");
                    }
                } else {
                    if (!waitForBrowserClick(request)) return;
                    if (!verifyInVisibleWindow(request.verificationUrl(), config, false)) {
                        if (!shouldStop()) throw new HumanVerification.PausedRun("登录未完成，请重新开始该平台任务");
                        return;
                    }
                }
                status.setLoggedIn(true);
                if (!keepBrowserAfterManualAction()) reportProgress("已返回后台，继续处理当前搜索条件");
            }
        }
    }

    private boolean waitForBrowserClick(HumanVerification.BrowserRequired request) {
        if (request.verificationUrl() == null) status.setLoggedIn(false);
        String purpose = request.verificationUrl() == null ? "登录" : "完成平台验证";
        progress.waitingForBrowser(true);
        if (HumanVerification.bossAccessDenied(request.verificationUrl())) {
            reportProgress("BOSS 官网拒绝访问（403）。请点“打开浏览器处理”，在官网核对访问状态");
        } else {
            reportProgress("本平台已暂停，请点“打开浏览器处理”" + purpose);
        }
        browserManager.releaseBackground();
        while (!shouldStop() && !progress.takeBrowserRequest()) {
            waitUntil(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200));
        }
        progress.waitingForBrowser(false);
        return !shouldStop();
    }

    private LoginResult loginInVisibleWindow(PlatformConfig config) {
        return browserManager.withVisibleWindow(() -> {
            bringBrowserToFront();
            LoginResult result = ensureLogin(config, progress, this::shouldStop);
            if (result == LoginResult.LOGGED_IN && keepBrowserAfterManualAction()) {
                browserManager.retainVerifiedWindow(null);
                reportProgress("已登录，继续使用当前浏览器。可以最小化窗口");
            }
            return result;
        });
    }

    /**
     * 自动弹出的窗口要显式置前。
     *
     * <p>原来只有用户点「打开浏览器处理」才会 bringToFront（驱动里的
     * {@code listener.takeBrowserRequest()} 分支）。改成自动弹窗后没有人点按钮，
     * 窗口可能开在后台，客户照样看不见，所以这里自己置前。
     */
    private void bringBrowserToFront() {
        try {
            var pages = browserManager.context().pages();
            if (!pages.isEmpty()) pages.getFirst().bringToFront();
        } catch (Exception e) {
            log.debug("浏览器窗口置前失败: {}", e.getMessage());
        }
    }

    private boolean verifyInVisibleWindow(String url, PlatformConfig config, boolean checkingLogin) {
        URI target = URI.create(url);
        if (!"https".equalsIgnoreCase(target.getScheme()) && !"http".equalsIgnoreCase(target.getScheme())) {
            throw new HumanVerification.PausedRun("平台验证页面无法打开，请在官网核对账号状态后重新开始");
        }
        boolean accessDenied = HumanVerification.bossAccessDenied(url);
        boolean verified = browserManager.withVisibleWindow(() -> {
            Page page = keepBrowserAfterManualAction() ? browserManager.context().newPage()
                    : browserManager.context().pages().getFirst();
            page.navigate(url, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            if (accessDenied) {
                reportProgress("BOSS 官网拒绝访问（403）。请在当前窗口确认能正常搜索岗位，再点“已完成验证，继续”");
            } else {
                reportProgress("请在浏览器里完成验证。如果官网页面已恢复，可以点“已完成验证，继续”");
            }
            status.setWaitingForVerificationConfirmation(true);
            progress.waitingForBrowser(true);
            boolean cleared;
            try {
                cleared = HumanVerification.waitInVisibleWindow(page, progress, this::shouldStop, accessDenied);
            } finally {
                progress.waitingForBrowser(false);
                status.setWaitingForVerificationConfirmation(false);
            }
            if (!cleared || shouldStop()
                    || !readyAfterVerification(page, config, progress, this::shouldStop, checkingLogin)) return false;
            if (keepBrowserAfterManualAction()) {
                browserManager.retainVerifiedWindow(checkingLogin ? null : page);
            }
            return true;
        });
        if (verified) {
            reportProgress(keepBrowserAfterManualAction()
                    ? "已确认官网恢复，等待 " + PlatformConfig.MIN_DELIVERY_WAIT_SECONDS + " 秒后沿用当前浏览器。可以最小化窗口"
                    : "核对平台状态后稍等 " + PlatformConfig.MIN_DELIVERY_WAIT_SECONDS + " 秒，再继续后台投递");
            waitUntil(System.nanoTime() + TimeUnit.SECONDS.toNanos(PlatformConfig.MIN_DELIVERY_WAIT_SECONDS));
        }
        return verified && !shouldStop();
    }

    /**
     * 当日投递额度的计数键：一个平台一个键。
     *
     * <p>原来五平台共用 {@code apply} 一个计数器，结果是 Boss 一家就能把进阶版的
     * 300 吃满，猎聘/智联当天再怎么登录都是空跑——用户看到的就是"投不了简历"。
     * 招聘平台的风控本来就是按平台各算一套，额度口径跟着按平台分才讲得通。
     */
    private String applyCounterKey() {
        return "apply:" + platform();
    }

    /**
     * 处理一个岗位：去重 → 过滤/打分 → 投递 → 落库。
     * 包成 protected 是为了能单测：mock 掉 mapper 和适配器，不碰浏览器。
     */
    protected void processCard(C card, String keyword, PlatformConfig config, Page listPage) {
        processCard(card, keyword, config, listPage, DeliveryCity.resolve(config, cityOptions(), this::cityCode), false);
    }

    protected boolean canRecheckHistory(C card, Page listPage, Delivery existing, PlatformConfig config) {
        return false;
    }

    private void processCard(C card, String keyword, PlatformConfig config, Page listPage,
                             List<DeliveryCity> cities, boolean paceDelivery) {
        if (shouldStop()) return;
        // 当日投递额度是硬闸：用完了必须停。不然体验版用户能靠反复点开始无限投，
        // 档位差别就成了摆设。自用模式和配额<=0（后台配成不限）时直接放行。
        if (!config.isDryRun() && remainingDailyApply() <= 0) {
            stopRequested = true;
            if (!stoppedForQuota) {
                stoppedForQuota = true;
                appendLog(quotaExhaustedMessage());
                // 状态里带上，前端会员页/卡密条能据此提示升级
                publishQuotaNotice();
            }
            return;
        }

        // 次数卡在投递过程中用完（上报后服务端确认剩余为 0）就得停：
        // 继续发就是免费帮客户投，卖卡的那一方白亏
        if (licenseService.exhausted()) {
            stopRequested = true;
            if (!stoppedForLicense) {
                stoppedForLicense = true;
                appendLog("卡密已不能使用（次数已用完或已到期），本次任务停止");
            }
            return;
        }
        String target = brief(card);
        status.setScanned(status.getScanned() + 1);
        try {
            Delivery existing = findExisting(card);
            if (existing != null && "待核对".equals(existing.getDeliveryStatus())) {
                status.setSkipped(status.getSkipped() + 1);
                appendLog("待核对 | " + target + " | 上次结果未确认，请在招聘平台查看");
                return;
            }
            if (existing != null && "已投递".equals(existing.getDeliveryStatus())
                    && !canRecheckHistory(card, listPage, existing, config)) {
                status.setSkipped(status.getSkipped() + 1);
                appendLog("跳过 | " + target + " | 本机已有历史记录（" + existing.getDisplayStatus() + "）");
                return;
            }

            // "我的条件"是硬门槛，排在打分前面：够不着的岗位不该占打分名额，
            // 也不该因为用户没配规则（threshold=0 全放行）就被投出去。
            String beyondReach = DeliveryCity.reject(cities, card.getCityName());
            if (beyondReach == null) beyondReach = RequirementFilter.reject(card, config);
            if (beyondReach != null) {
                record(card, keyword, "已过滤", beyondReach, null, null, existing);
                status.setFiltered(status.getFiltered() + 1);
                appendLog("过滤 | " + target + " | " + beyondReach);
                return;
            }

            FilterResult verdict = filter(card, config);
            if (verdict.rejectReason() != null) {
                record(card, keyword, "已过滤", verdict.rejectReason(), verdict.score(), null, existing);
                status.setFiltered(status.getFiltered() + 1);
                appendLog("过滤 | " + target + " | " + verdict.rejectReason());
                return;
            }

            Integer score = verdict.score();
            if (paceDelivery && !config.isDryRun() && lastDeliveryAttemptFinished != 0) {
                waitUntil(lastDeliveryAttemptFinished + TimeUnit.SECONDS.toNanos(config.effectiveWaitSeconds()));
            }
            if (shouldStop()) return;
            appendLog("投递中 | " + target + (score != null ? " | 得分 " + score : ""));
            DeliveryOutcome outcome;
            try {
                outcome = deliver(card, listPage, config, progress, this::shouldStop);
            } finally {
                if (paceDelivery && !config.isDryRun()) lastDeliveryAttemptFinished = System.nanoTime();
            }

            switch (outcome.status()) {
                case DELIVERED -> {
                    record(card, keyword, "已投递", outcome.failReason(), score, outcome.greeting(), existing);
                    status.setDelivered(status.getDelivered() + 1);
                    consecutiveFailures = 0;
                    if (entitlementService != null) {
                        entitlementService.recordUse(applyCounterKey());
                    }
                    // 次数卡扣减。异步发、失败不打断投递，见 LicenseService.reportUsage
                    licenseService.reportUsage(1);
                }
                case ALREADY_APPLIED -> {
                    record(card, keyword, "已投递", Delivery.PLATFORM_HISTORY_PREFIX + outcome.failReason(), score, null, existing);
                    status.setSkipped(status.getSkipped() + 1);
                    consecutiveFailures = 0;
                    appendLog("跳过 | " + target + " | " + outcome.failReason());
                }
                case PREVIEW -> {
                    record(card, keyword, "预演", null, score, outcome.greeting(), existing);
                    status.setPreviewed(status.getPreviewed() + 1);
                }
                case LIMIT -> {
                    record(card, keyword, "投递失败", "触发每日投递上限", score, null, existing);
                    status.setFailed(status.getFailed() + 1);
                    appendLog("触发每日投递上限，任务停止"
                            + (outcome.failReason() != null ? "（" + outcome.failReason() + "）" : "")
                            + "。明天再跑，或先切到别的平台");
                    stopRequested = true;
                }
                case UNCONFIRMED -> {
                    record(card, keyword, "待核对", outcome.failReason(), score, null, existing);
                    status.setSkipped(status.getSkipped() + 1);
                    appendLog("待核对 | " + target + " | " + outcome.failReason());
                }
                case FAILED -> {
                    if (stopRequested && STOPPED.equals(outcome.failReason())) {
                        // 用户点了停止、这个岗位压根没投：记成"投递失败"会污染统计，还会误触发熔断
                        appendLog("已停止，未投 | " + target);
                        return;
                    }
                    String reason = FailReasons.clean(outcome.failReason());
                    record(card, keyword, "投递失败", reason, score, null, existing);
                    status.setFailed(status.getFailed() + 1);
                    appendLog("投递失败 | " + target + " | " + reason);
                    // 这个钩子以前定义了却从没调用过：平台在列表页提示上限时，接着点只会全量失败
                    if (listPage != null && limitReachedOnPage(listPage)) {
                        appendLog("页面提示已达今日上限，任务停止");
                        stopRequested = true;
                        return;
                    }
                    if (++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                        appendLog("连续 " + consecutiveFailures + " 个岗位投递失败，任务停止。"
                                + "多半是登录失效、被平台限制或页面改版，请检查浏览器窗口后重新登录");
                        stopRequested = true;
                    }
                }
            }
        } catch (HumanVerification.PausedRun e) {
            if (!(e instanceof HumanVerification.BrowserRequired)) stopRequested = true;
            if (e.actionUnconfirmed()) {
                try {
                    record(card, keyword, "待核对", e.getMessage(), null, null, findExisting(card));
                    status.setSkipped(status.getSkipped() + 1);
                } catch (RuntimeException error) {
                    log.warn("待核对记录保存失败 | {}", target, error);
                }
            } else if (e instanceof HumanVerification.BrowserRequired) {
                status.setScanned(status.getScanned() - 1);
            }
            throw e;
        } catch (TargetClosedError e) {
            throw e;
        } catch (Exception e) {
            log.warn("处理岗位异常 | {}: {}", target, e.getMessage());
            status.setFailed(status.getFailed() + 1);
        }
    }

    /** 今天还能投几个。测试缝没注入 entitlement 时视为不限，别把单测打崩 */
    private int remainingDailyApply() {
        return entitlementService == null ? Integer.MAX_VALUE
                : entitlementService.remainingToday(applyCounterKey(), "max_daily_apply");
    }

    /** 启动前查额度：预演模式不发消息、不计数，所以额度用完也允许进来看效果 */
    private String quotaPreCheck(PlatformConfig config) {
        if (config.isDryRun() || remainingDailyApply() > 0) {
            return null;
        }
        return quotaExhaustedMessage();
    }

    /**
     * 本平台是否必须有一句自己的话术。只有"由我们把话术打进聊天框"的平台需要
     * （Boss），猎聘点"聊一聊"时平台自己发默认招呼语、51job/智联/实习僧走投递
     * 按钮压根不发消息，空着 sayHi 也照样能投。
     */
    protected boolean greetingRequired() {
        return false;
    }

    /**
     * 启动前查话术。AI 那条路走不通（没开、没填人设、接口没配全）时，
     * 唯一能发的就是配置里的固定话术；固定话术也是空的，真投出去就是给 HR
     * 发一条空白消息，白白烧掉一个额度还容易被举报，所以直接拦住。
     */
    private String greetingPreCheck(PlatformConfig config) {
        if (config.isDryRun() || !greetingRequired() || greetingService.aiUsable(config.getAiGreeting())) {
            return null;
        }
        String sayHi = config.getSayHi();
        if (sayHi != null && !sayHi.isBlank()) {
            return null;
        }
        if (Boolean.FALSE.equals(config.getAiGreeting())) {
            return "已选择固定话术，请先填写打招呼内容再开始投递";
        }
        return "还没法真投：AI 话术当前不可用（没开启／没填求职者背景／接口没配全），"
                + "而这个平台的固定打招呼语是空的。请先在上方填一句打招呼语，"
                + "或到「AI 话术」页把接口配好。";
    }

    /** 额度用完的说明。带着平台名，否则用户以为整个软件都停了 */
    private String quotaExhaustedMessage() {
        int quota = entitlementService == null ? 0
                : entitlementService.current().quota("max_daily_apply");
        return "「" + displayName() + "」今日投递额度已用完（每平台 " + quota + " 个）。"
                + "明天 0 点后自动恢复，升级套餐可提高额度，也可以先切别的平台投。";
    }

    /** 额度用尽时把提示写进运行状态，前端据此引导升级而不是让用户干看 */
    private void publishQuotaNotice() {
        status.setMessage(quotaExhaustedMessage());
    }

    private void waitUntil(long deadline) {
        while (!shouldStop()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) break;
            sleep(Math.min(TimeUnit.NANOSECONDS.toMillis(remaining) + 1, 250));
        }
    }

    private boolean shouldStop() {
        return stopRequested || Thread.currentThread().isInterrupted();
    }

    private void reportProgress(String message) {
        if (!shouldStop()) status.setMessage(message);
        appendLog(message);
    }

    protected boolean usesStableJobId() { return false; }

    protected Delivery findExisting(C card) {
        if (usesStableJobId() && card.getJobId() != null && !card.getJobId().isBlank()) {
            return mapper.selectOne(new LambdaQueryWrapper<Delivery>()
                    .eq(Delivery::getPlatform, platform())
                    .eq(Delivery::getEncryptId, card.getJobId())
                    .last("ORDER BY CASE delivery_status WHEN '已投递' THEN 0 WHEN '待核对' THEN 1 ELSE 2 END, id DESC LIMIT 1"));
        }
        return mapper.selectOne(new LambdaQueryWrapper<Delivery>()
                .eq(Delivery::getPlatform, platform())
                .eq(Delivery::getEncryptId, card.getJobId())
                .eq(card.getBossId() != null, Delivery::getEncryptUserId, card.getBossId())
                .isNull(card.getBossId() == null, Delivery::getEncryptUserId)
                .last("LIMIT 1"));
    }

    /**
     * 落库。同一岗位重复出现时更新原记录而不是插新的——
     * (platform, encrypt_id, encrypt_user_id) 上有唯一索引，插第二条会直接冲突。
     */
    protected Delivery record(C card, String keyword, String deliveryStatus,
                              String failReason, Integer score, String greeting, Delivery existing) {
        Delivery record = existing != null ? existing : new Delivery();
        boolean isNew = existing == null;
        record.setPlatform(platform());
        record.setKeyword(keyword);
        if (isNew) {
            record.setEncryptId(card.getJobId());
            record.setEncryptUserId(card.getBossId());
        }
        record.setJobName(card.getJobName());
        record.setBrandName(card.getBrandName());
        record.setSalaryDesc(card.getSalaryDesc());
        record.setCityName(card.getCityName());
        record.setAreaDistrict(card.getAreaDistrict());
        record.setJobExperience(card.getJobExperience());
        record.setJobDegree(card.getJobDegree());
        record.setBossName(card.getBossName());
        record.setBossTitle(card.getBossTitle());
        record.setJobUrl(card.getJobUrl());
        record.setDeliveryStatus(deliveryStatus);
        record.setFailReason(failReason);
        record.setScore(score);
        record.setGreeting(greeting);
        record.setUpdatedAt(Instant.now().toString());
        if (isNew) {
            record.setCreatedAt(record.getUpdatedAt());
            mapper.insert(record);
        } else {
            mapper.updateById(record);
        }
        return record;
    }

    private void finish(String message) {
        status.setMessage(message);
        appendLog(message);
        finishState();
    }

    private void finishState() {
        progress.waitingForBrowser(false);
        status.setState(RunStatus.RunState.FINISHED);
        status.setFinishedAt(Instant.now().toString());
    }

    protected void appendLog(String message) {
        String line = Instant.now().toString().substring(11, 19) + " " + message;
        status.getLogs().add(line);
        while (status.getLogs().size() > MAX_LOG_LINES) {
            status.getLogs().remove(0);
        }
        log.info("[{}] {}", platform(), message);
    }

    protected static String brief(JobCard card) {
        return (card.getBrandName() != null ? card.getBrandName() : "?")
                + " | " + (card.getJobName() != null ? card.getJobName() : "?")
                + (card.getSalaryDesc() != null ? " | " + card.getSalaryDesc() : "");
    }

    protected static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @PreDestroy
    public void shutdown() {
        stopRequested = true;
    }
}
