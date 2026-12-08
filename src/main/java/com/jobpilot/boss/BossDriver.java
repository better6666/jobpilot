package com.jobpilot.boss;

import com.jobpilot.browser.BrowserManager;
import com.jobpilot.browser.HumanVerification;
import com.jobpilot.delivery.CardConsumer;
import com.jobpilot.delivery.DeliveryOutcome;
import com.jobpilot.delivery.DeliveryStatus;
import com.jobpilot.delivery.LoginResult;
import com.jobpilot.delivery.ProgressListener;
import com.jobpilot.delivery.PlatformConfig;
import com.jobpilot.resume.ResumeAttachmentService;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.impl.TargetClosedError;
import com.microsoft.playwright.options.WaitUntilState;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Boss 直聘浏览器操作层。
 * <p>
 * <b>线程约束：所有方法都必须在 BrowserManager 的 dispatcher 线程里调用</b>
 * （即 submit/submitAsync 的任务体内）。Playwright 客户端非线程安全，
 * 且跨线程持有 page 句柄会随机抛 frame detached。
 * <p>
 * 已知 Boss 的坑（都来自实测，改这段代码前先读）：
 * <ul>
 *   <li>列表页在受控标签页会长时间转圈：每个 evaluate/locator 都必须显式超时，
 *       导航用 DOMCONTENTLOADED 而不是 LOAD/NETWORKIDLE（SPA + WebSocket 永远不 idle）</li>
 *   <li>列表第一个卡片默认就是选中态，点它不触发详情接口：先点第二个再切回第一个</li>
 *   <li>滚动加载靠"卡片数连续多轮不变"判定结束，中途 frame 失效是常态，要容错</li>
 *   <li>沟通按钮对未聊过的岗位显示"立即沟通"、聊过的显示"继续沟通"；
 *       点立即沟通会弹"已向BOSS发送消息"确认框，框里真正的"继续沟通"是
 *       A.btn-startchat（自身文本精确匹配），点完跳 /web/geek/chat，
 *       输入框是 div#chat-input.chat-input[contenteditable]。
 *       对话框文字会渗进页面大容器 div，包含匹配会点到遮罩上，必须按自身文本点</li>
 *   <li>发送判定：输入框被清空才算发出去；只按回车不一定发得出去</li>
 * </ul>
 */
@Slf4j
@Component
public class BossDriver {

    private final BrowserManager browserManager;
    private final ResumeAttachmentService resumes;
    private final BossWechatExchange wechat;

    public BossDriver(BrowserManager browserManager) {
        this(browserManager, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public BossDriver(BrowserManager browserManager, ResumeAttachmentService resumes, BossWechatExchange wechat) {
        this.browserManager = browserManager;
        this.resumes = resumes;
        this.wechat = wechat;
    }

    public String validateResume(PlatformConfig config) {
        return !config.isSendResume() ? null : resumes == null ? "当前运行未启用简历附件模块" : resumes.validate(config);
    }

    private static final String BOSS_DOMAIN = "https://www.zhipin.com";
    private static final String JOBS_URL = BOSS_DOMAIN + "/web/geek/jobs";
    private static final String LOGIN_URL = BOSS_DOMAIN + "/web/user/";
    private static final String LOGIN_COOKIE = "bst";
    private static final String CARD_XPATH =
            "//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]";
    private static final String DETAIL_API = "/wapi/zpgeek/job/detail.json";
    private static final int NAV_TIMEOUT_MS = 45_000;
    private static final int ACTION_TIMEOUT_MS = 10_000;
    /** 拦截卡片详情接口的等待：刚启动的浏览器首屏慢，比普通操作放宽 */
    private static final int CARD_CAPTURE_TIMEOUT_MS = 20_000;

    // ------------------------------------------------------------------
    // 登录
    // ------------------------------------------------------------------

    /** 打开列表页并等待可用的登录状态。 */
    public LoginResult ensureLogin(int timeoutMinutes, ProgressListener listener, BooleanSupplier stop) {
        Set<Page> existing = Set.copyOf(browserManager.context().pages());
        Page page = browserManager.isHeadless() ? browserManager.newBackgroundPage() : browserManager.context().newPage();
        return awaitLogin(page, existing, true, timeoutMinutes, listener, stop);
    }

    boolean isLoginPage(Page page) {
        return sameBossPath(page.url(), LOGIN_URL) || sameBossPath(page.url(), BOSS_DOMAIN + "/web/user");
    }

    LoginResult continueLogin(Page page, int timeoutMinutes, ProgressListener listener, BooleanSupplier stop) {
        Set<Page> existing = new HashSet<>(browserManager.context().pages());
        existing.remove(page);
        return awaitLogin(page, existing, !isLoginPage(page) && !readyJobsPage(page), timeoutMinutes, listener, stop);
    }

    private LoginResult awaitLogin(Page page, Set<Page> existing, boolean navigateToJobs, int timeoutMinutes,
                                   ProgressListener listener, BooleanSupplier stop) {
        configureTimeouts(page);
        boolean keepPage = false;
        try {
            if (navigateToJobs) navigate(page, JOBS_URL, listener);
            checkVerification(existing, listener, stop);
            if (!stop.getAsBoolean() && readyJobsPage(page)) {
                listener.onProgress("已检测到登录态，直接进入岗位列表");
                return LoginResult.LOGGED_IN;
            }
            if (stop.getAsBoolean()) return LoginResult.TIMEOUT;
            listener.loginRequired();
            if (!isLoginPage(page)) {
                navigate(page, LOGIN_URL + "?ka=header-login", listener);
            }
            listener.waitingForBrowser(true);
            listener.onProgress("请在浏览器扫码登录 BOSS（等待 " + timeoutMinutes + " 分钟）");
            long deadline = System.currentTimeMillis() + timeoutMinutes * 60_000L;
            while (System.currentTimeMillis() < deadline && !stop.getAsBoolean()) {
                if (listener.takeBrowserRequest()) page.bringToFront();
                page.waitForTimeout(2000);
                if (page.isClosed()) {
                    throw new TargetClosedError();
                }
                checkVerification(existing, listener, stop);
                if (!stop.getAsBoolean() && readyJobsPage(page)) {
                    listener.onProgress("扫码登录成功");
                    return LoginResult.LOGGED_IN;
                }
                listener.waitingForBrowser(true);
            }
            // 主动停止和等超时对调用方是同一件事：没登上，后面没得跑
            keepPage = true;
            return LoginResult.TIMEOUT;
        } catch (HumanVerification.PausedRun e) {
            keepPage = true;
            throw e;
        } finally {
            listener.waitingForBrowser(false);
            if (!keepPage) closeQuietly(page);
        }
    }

    private boolean readyJobsPage(Page page) {
        return sameBossPath(page.url(), JOBS_URL) && !needsLogin(page);
    }

    boolean needsLogin(Page page) {
        return isLoginPage(page) || showsLoginEntry(page) || !hasLoginCookie();
    }

    private static boolean showsLoginEntry(Page page) {
        return page.getByText("登录/注册", new Page.GetByTextOptions().setExact(true))
                .filter(new Locator.FilterOptions().setVisible(true)).count() > 0;
    }

    /** 当前 profile 是否已登录 Boss */
    public boolean hasLoginCookie() {
        try {
            return browserManager.context().cookies(BOSS_DOMAIN).stream()
                    .anyMatch(cookie -> LOGIN_COOKIE.equals(cookie.name) && !isBlank(cookie.value));
        } catch (Exception e) {
            return false;
        }
    }

    /** 登录后的 cookie 快照（诊断用：确认 profile 里的登录态字段） */
    public List<String> loginCookieNames() {
        try {
            return browserManager.context().cookies(BOSS_DOMAIN).stream()
                    .map(cookie -> cookie.name).sorted().toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    // ------------------------------------------------------------------
    // 岗位采集
    // ------------------------------------------------------------------

    /**
     * 处理一个关键词：进搜索页 → 滚动加载完 → 逐个点击卡片读详情 →
     * 每读到一个岗位就回调 CardCallback（页面保持该卡片选中，回调里可以投递）。
     * <p>
     * 为什么采集和投递必须交错：立即沟通按钮只在完整详情页有，而旧工程实测
     * "从列表页新开标签页点立即沟通"走不通，必须先点列表卡片的"查看更多"链接——
     * 那个链接属于当前选中卡片的详情面板，所以投递时列表页必须还开着且停在该卡片上。
     */
    public void processKeyword(String searchUrl, String keyword, int maxCards,
                               ProgressListener listener, BooleanSupplier stop,
                               CardConsumer<BossJobCard> callback) {
        Set<Page> existing = new HashSet<>(browserManager.context().pages());
        Page verifiedSearch = browserManager.takeVerifiedSearchPage(searchUrl);
        Page page = verifiedSearch == null ? browserManager.newBackgroundPage() : verifiedSearch;
        existing.remove(page);
        configureTimeouts(page);
        boolean keepPage = false;
        try {
            if (verifiedSearch == null) navigate(page, searchUrl, listener);
            checkVerification(existing, listener, stop);
            if (needsLogin(page)) {
                listener.loginRequired();
                throw new HumanVerification.PausedRun("BOSS 官网未登录，当前窗口已保留。请登录后再开始");
            }
            if (stop.getAsBoolean()) {
                return;
            }

            int loaded = scrollToLoadAll(page, maxCards, () -> checkVerification(existing, listener, stop), stop);
            if (stop.getAsBoolean()) return;
            listener.onProgress("【" + keyword + "】岗位加载完成，共 " + loaded + " 个，开始逐个处理");
            page.evaluate("window.scrollTo(0, 0)");
            sleep(1000);

            int count = Math.min(loaded, maxCards);
            for (int i = 0; i < count; i++) {
                if (stop.getAsBoolean()) {
                    listener.onProgress("收到停止指令，中断处理（已处理到第 " + i + " 个）");
                    break;
                }
                try {
                    checkVerification(existing, listener, stop);
                    // 每轮重新定位：虚拟滚动会让之前的 element handle 失效
                    Locator cardLocator = page.locator(CARD_XPATH);
                    if (i >= cardLocator.count()) {
                        break;
                    }
                    BossJobCard card = clickCardAndCapture(page, cardLocator, i,
                            () -> checkVerification(existing, listener, stop), stop);
                    if (stop.getAsBoolean()) break;
                    if (card == null || card.getEncryptId() == null) {
                        log.debug("【{}】第 {} 个卡片没拦到详情数据，跳过", keyword, i + 1);
                        continue;
                    }
                    if ((i + 1) % 10 == 0) {
                        listener.onProgress("【" + keyword + "】进度 " + (i + 1) + "/" + count);
                    }
                    callback.accept(card, page);
                } catch (HumanVerification.PausedRun | TargetClosedError e) {
                    throw e;
                } catch (Exception e) {
                    checkVerification(existing, listener, stop);
                    log.debug("【{}】处理第 {} 个卡片异常: {}", keyword, i + 1, e.getMessage());
                }
            }
            listener.onProgress("【" + keyword + "】处理完成");
        } catch (HumanVerification.PausedRun e) {
            keepPage = true;
            throw e;
        } finally {
            if (!keepPage && verifiedSearch == null) closeQuietly(page);
        }
    }

    /**
     * 每个岗位的处理回调由编排层提供（{@link CardConsumer}），在 dispatcher
     * 线程内同步调用，页面保持该卡片选中，回调里可以投递。
     */

    /**
     * 点击第 i 个卡片并拦截 detail.json。
     * 第一个卡片页面加载后就是选中态，点它不发请求：先点第二个再切回第一个。
     */
    private BossJobCard clickCardAndCapture(Page page, Locator cardLocator, int index,
                                           BooleanSupplier verification, BooleanSupplier stop) {
        // 列表第一个卡片默认就是选中态，直接点它不触发详情接口：
        // 先点第二个把选中态挪走，再点回目标卡片，接口才会重新请求。
        // 注意与 total 无关——只跑 1 个岗位时同样要先热身，否则必然超时
        boolean needWarmup = index == 0 && cardLocator.count() > 1;
        for (int attempt = 1; attempt <= 2 && !stop.getAsBoolean(); attempt++) {
            try {
                if (needWarmup) {
                    try {
                        cardLocator.nth(1).click(new Locator.ClickOptions().setTimeout(ACTION_TIMEOUT_MS));
                        sleep(800);
                    } catch (Exception ignore) {
                        // 第二个点不动不影响主流程，继续尝试第一个
                    }
                }
                Response response = page.waitForResponse(
                        BossDriver::isDetailResponse,
                        new Page.WaitForResponseOptions().setTimeout(CARD_CAPTURE_TIMEOUT_MS),
                        () -> clickQuietly(cardLocator.nth(index)));
                sleep(500);
                if (verification.getAsBoolean()) continue;
                if (response != null) {
                    try {
                        return BossJobCard.parse(response.text());
                    } catch (Exception e) {
                        log.warn("读取详情响应体失败: {}", e.getMessage());
                        return null;
                    }
                }
            } catch (HumanVerification.PausedRun | TargetClosedError e) {
                throw e;
            } catch (Exception e) {
                verification.getAsBoolean();
                // 刚启动的浏览器首屏渲染慢，点击可能整轮超时；重试一次再放弃这个卡片
                log.debug("第 {} 个卡片第 {}/2 次拦截详情失败: {}", index + 1, attempt, e.getMessage());
            }
            sleep(1000);
        }
        return null;
    }

    private static boolean isDetailResponse(Response response) {
        try {
            return response.url() != null && response.url().contains(DETAIL_API)
                    && "GET".equalsIgnoreCase(response.request().method());
        } catch (Exception e) {
            return false;
        }
    }

    private static void clickQuietly(Locator locator) {
        try {
            locator.click(new Locator.ClickOptions().setTimeout(ACTION_TIMEOUT_MS));
        } catch (Exception ignore) {
            // waitForResponse 会因超时返回 null，由调用方处理
        }
    }

    /** 滚动到列表底部：卡片数连续 3 轮不变认为加载完（Boss 没有可靠的分页信号） */
    private int scrollToLoadAll(Page page, int maxCards, BooleanSupplier verification, BooleanSupplier stop) {
        int lastCount = -1;
        int stableRounds = 0;
        for (int round = 0; round < 300; round++) {
            if (stop.getAsBoolean()) {
                break;
            }
            verification.getAsBoolean();
            if (safeCardCount(page) >= maxCards) break;
            try {
                page.evaluate("window.scrollBy(0, Math.round(window.innerHeight * 1.5))");
            } catch (Exception e) {
                log.debug("滚动执行失败（frame 可能已失效）: {}", e.getMessage());
                break;
            }
            page.waitForTimeout(2000);
            verification.getAsBoolean();
            int count = safeCardCount(page);
            if (count < 0) {
                break;
            }
            if (count == lastCount) {
                if (++stableRounds >= 3) {
                    break;
                }
            } else {
                stableRounds = 0;
                lastCount = count;
            }
        }
        return safeCardCount(page);
    }

    private int safeCardCount(Page page) {
        try {
            return page.locator(CARD_XPATH).count();
        } catch (Exception e) {
            return -1;
        }
    }

    // ------------------------------------------------------------------
    // 投递
    // ------------------------------------------------------------------

    /**
     * 投递一个岗位：从列表页打开详情页 → 立即沟通 → 弹窗处理 → 输入话术 → 发送。
     * 返回结果由调用方落库；单个岗位失败不抛异常，返回 FAILED 让调用方继续。
     */
    public DeliveryOutcome deliver(Page listPage, BossJobCard card, String greeting,
                                   boolean dryRun, ProgressListener listener, BooleanSupplier stop) {
        return deliverInternal(listPage, card, greeting, dryRun, listener, stop, null);
    }

    public DeliveryOutcome deliver(Page listPage, BossJobCard card, String greeting,
                                   BossProperties.BossConfig config, ProgressListener listener, BooleanSupplier stop) {
        return deliverInternal(listPage, card, greeting, config.isDryRun(), listener, stop, config);
    }

    private DeliveryOutcome deliverInternal(Page listPage, BossJobCard card, String greeting,
                                            boolean dryRun, ProgressListener listener, BooleanSupplier stop,
                                            BossProperties.BossConfig config) {
        String target = (card.getBrandName() != null ? card.getBrandName() : "?")
                + " | " + (card.getJobName() != null ? card.getJobName() : "?");
        if (dryRun) {
            listener.onProgress("预演：跳过真实发送 | " + target);
            return new DeliveryOutcome(DeliveryStatus.PREVIEW, null, greeting);
        }
        if (stop.getAsBoolean()) {
            return new DeliveryOutcome(DeliveryStatus.FAILED, "已停止", greeting);
        }
        Page detailPage = null;
        Page ownedChatPage = null;
        Set<Page> existing = Set.copyOf(browserManager.context().pages());
        boolean contactStarted = false;
        boolean greetingConfirmed = false;
        boolean keepPages = false;
        Supplier<List<Page>> relatedPages = () -> browserManager.context().pages().stream()
                .filter(page -> page == listPage || !existing.contains(page)).toList();
        try {
            if (awaitVerification(() -> List.of(listPage), listener, stop)) {
                return DeliveryOutcome.failed("列表在验证期间已恢复，请核对当前岗位后重试");
            }
            // 1. 从列表页详情面板拿"查看更多"链接（Boss 的立即沟通按钮只在完整详情页有）
            Locator moreBtn = listPage.locator("a.more-job-btn");
            if (moreBtn.count() == 0) {
                return new DeliveryOutcome(DeliveryStatus.FAILED, "未找到更多详情按钮", greeting);
            }
            String href = moreBtn.first().getAttribute("href");
            String detailUrl = BOSS_DOMAIN + href;
            if (href == null || !href.startsWith("/job_detail/") || !sameBossPath(detailUrl, card.getJobUrl())) {
                return DeliveryOutcome.failed("详情页与当前岗位不一致，已跳过本次操作");
            }

            // 2. 新开标签页打开详情页（不动列表页，回来还能继续点下一个卡片）
            detailPage = browserManager.newBackgroundPage();
            configureTimeouts(detailPage);
            navigate(detailPage, detailUrl, listener);
            awaitVerification(relatedPages, listener, stop);
            if (!sameBossPath(detailPage.url(), detailUrl)) {
                return DeliveryOutcome.failed("详情页已跳转，请核对当前岗位后重试");
            }

            // 3. 列表接口没拦住 JD 时从详情页 DOM 兜底
            if (isBlank(card.getPostDescription())) {
                String jd = firstInnerText(detailPage,
                        "div.job-sec-text", ".job-detail-section", ".job-detail-box", ".desc");
                if (!isBlank(jd)) {
                    card.setPostDescription(jd.trim());
                }
            }

            // 已有沟通记录的岗位只记为跳过。
            Locator chatBtn = detailPage.locator("a.btn-startchat, a.op-btn-chat");
            Locator chatButton = null;
            for (int i = 0; i < 5 && !stop.getAsBoolean(); i++) {
                awaitVerification(relatedPages, listener, stop);
                if (!sameBossPath(detailPage.url(), detailUrl)) {
                    return DeliveryOutcome.failed("详情页已跳转，请核对当前岗位后重试");
                }
                for (int j = 0; j < chatBtn.count(); j++) {
                    Locator candidate = chatBtn.nth(j);
                    try {
                        if (!candidate.isVisible()) {
                            continue;
                        }
                        String text = candidate.innerText(new Locator.InnerTextOptions().setTimeout(ACTION_TIMEOUT_MS)).strip();
                        if ("继续沟通".equals(text)) {
                            return DeliveryOutcome.alreadyApplied("BOSS 显示已沟通，本次已跳过");
                        }
                        if ("立即沟通".equals(text)) {
                            chatButton = candidate;
                        }
                    } catch (Exception ignore) {
                        // 元素可能刚被页面重绘替换，接着找下一个
                    }
                }
                if (chatButton != null) {
                    break;
                }
                sleep(1000);
            }
            if (stop.getAsBoolean()) return DeliveryOutcome.failed("已停止");
            if (chatButton == null) {
                return new DeliveryOutcome(DeliveryStatus.FAILED, "未找到沟通按钮", greeting);
            }
            Set<Page> beforeChat = Set.copyOf(browserManager.context().pages());
            contactStarted = true;
            chatButton.click(new Locator.ClickOptions().setTimeout(ACTION_TIMEOUT_MS));
            detailPage.waitForTimeout(1500);

            // 5. "已向BOSS发送消息"确认框与聊天输入框合并轮询：
            // 输入框没出现就点一次"继续沟通"（对话框可能比固定等待出现得晚），
            // 点了继续沟通页面会跳到 /web/geek/chat，输入框就在那里
            Page chatPage = detailPage;
            Locator input = null;
            boolean continued = false;
            for (int i = 0; i < 20 && !stop.getAsBoolean(); i++) {
                if (awaitVerification(relatedPages, listener, stop)) {
                    return DeliveryOutcome.unconfirmed("验证打断沟通，请在平台核对本岗位结果");
                }
                input = findChatInput(detailPage);
                if (input != null) {
                    chatPage = detailPage;
                    break;
                }
                // 立即沟通可能把聊天开到了新标签页
                for (Page candidate : browserManager.context().pages()) {
                    if (candidate != detailPage && candidate != listPage && !beforeChat.contains(candidate)) {
                        Locator candidateInput = findChatInput(candidate);
                        if (candidateInput != null) {
                            chatPage = candidate;
                            ownedChatPage = candidate;
                            input = candidateInput;
                            break;
                        }
                    }
                }
                if (input != null) {
                    break;
                }
                // 今日沟通上限的提示就弹在这一页上。以前只在列表页找（而且那个检查从没被调用过），
                // 2026-10-12 晚上触发上限后连续 60 多个岗位全记成"未找到聊天输入框"，空跑了两个半小时
                String notice = visibleDialogText(detailPage);
                if (isLimitNotice(notice)) {
                    return DeliveryOutcome.limit("Boss 提示：" + notice);
                }
                if (!continued) continued = clickContinueChat(detailPage);
                detailPage.waitForTimeout(1000);
            }
            if (stop.getAsBoolean()) throw new HumanVerification.PausedRun("已停止");
            if (input == null) {
                String notice = visibleDialogText(detailPage);
                if (isLimitNotice(notice)) {
                    return DeliveryOutcome.limit("Boss 提示：" + notice);
                }
                // 把挡路的弹窗原话带上
                return DeliveryOutcome.unconfirmed(notice != null
                        ? "沟通后未找到聊天输入框（页面提示：" + notice + "），请到平台核对"
                        : "沟通后未找到聊天输入框，请到平台核对");
            }

            // 7. 输入话术并发送
            if (awaitVerification(relatedPages, listener, stop)) return DeliveryOutcome.unconfirmed("验证打断聊天，请核对沟通结果");
            if (stop.getAsBoolean()) throw new HumanVerification.PausedRun("已停止");
            input.first().click();
            sleep(300);
            // 超时要按字数放宽：逐字 60ms，一百来字的话术光打字就要 6~8 秒，
            // 套默认 10 秒超时时长话术会被打到一半判超时（10-13 实测 14 次）
            input.first().pressSequentially(greeting, new Locator.PressSequentiallyOptions()
                    .setDelay(TYPE_DELAY_MS)
                    .setTimeout(typingTimeoutMs(greeting)));
            sleep(800);
            if (awaitVerification(relatedPages, listener, stop)) return DeliveryOutcome.unconfirmed("验证打断聊天，请核对沟通结果");
            if (stop.getAsBoolean()) throw new HumanVerification.PausedRun("已停止");

            Locator sendButton = chatPage.locator("button:text-is('发送'), div.btn-send:text-is('发送'), div.send-message:text-is('发送')").first();
            if (sendButton.isVisible() && sendButton.isEnabled()) {
                sendButton.click(new Locator.ClickOptions().setTimeout(ACTION_TIMEOUT_MS));
            } else {
                input.first().press("Enter");
            }
            chatPage.waitForTimeout(1500);
            if (awaitVerification(relatedPages, listener, stop)) return DeliveryOutcome.unconfirmed("发送后出现验证，请在聊天中核对结果");
            if (stop.getAsBoolean()) throw new HumanVerification.PausedRun("已停止");
            if (!isInputCleared(input.first())) {
                return DeliveryOutcome.unconfirmed("消息发送结果未确认，请到平台核对");
            }
            greetingConfirmed = true;
            listener.onProgress("已发送打招呼语 | " + target);
            String note = config != null && config.isSendResume()
                    ? resumes.send("boss", chatPage, config, card, stop) : null;
            if (note != null) listener.onProgress(note + " | " + target);
            String exchangeNote = config != null && wechat != null ? wechat.request(chatPage, card, config, stop) : null;
            if (exchangeNote != null) listener.onProgress(exchangeNote + " | " + target);
            if (exchangeNote != null) note = note == null ? exchangeNote : note + "。" + exchangeNote;
            return new DeliveryOutcome(DeliveryStatus.DELIVERED, note, greeting);
        } catch (HumanVerification.PausedRun e) {
            keepPages = true;
            throw contactStarted && !greetingConfirmed ? e.afterAction() : e;
        } catch (TargetClosedError e) {
            if (contactStarted && !greetingConfirmed) throw new HumanVerification.PausedRun("沟通窗口已关闭").afterAction();
            throw e;
        } catch (Exception e) {
            try {
                if (awaitVerification(relatedPages, listener, stop) && contactStarted && !greetingConfirmed) {
                    return DeliveryOutcome.unconfirmed("验证打断沟通，请在平台核对结果");
                }
            } catch (HumanVerification.PausedRun interrupted) {
                keepPages = true;
                throw contactStarted && !greetingConfirmed ? interrupted.afterAction() : interrupted;
            }
            log.warn("投递过程异常 | {}: {}", target, e.getMessage());
            if (greetingConfirmed) return new DeliveryOutcome(DeliveryStatus.DELIVERED, "打招呼语已发出，请核对附件状态", greeting);
            if (contactStarted) return DeliveryOutcome.unconfirmed("沟通结果未确认，请到平台核对");
            return new DeliveryOutcome(DeliveryStatus.FAILED, e.getMessage(), greeting);
        } finally {
            if (!keepPages) {
                closeQuietly(ownedChatPage);
                closeQuietly(detailPage);
            }
        }
    }

    /** 页面提示今日沟通上限：必须停，继续点只会全量失败 */
    public boolean limitReachedOnPage(Page page) {
        try {
            String text = page.locator("body").innerText(
                    new Locator.InnerTextOptions().setTimeout(ACTION_TIMEOUT_MS));
            return text != null && text.contains("上限") && text.contains("今日");
        } catch (Exception e) {
            return false;
        }
    }

    /** 逐字输入的间隔，模拟真人打字 */
    private static final int TYPE_DELAY_MS = 60;

    static double typingTimeoutMs(String text) {
        int len = text == null ? 0 : text.length();
        return len * (TYPE_DELAY_MS + 40.0) + 15_000;
    }

    /**
     * 当前页面上可见弹窗/提示条里的文字，没有就 null。
     * 点"立即沟通"之后 Boss 的各种拦截（今日上限、需要完善简历、对方不接收消息）都是这么弹的
     */
    String visibleDialogText(Page page) {
        try {
            Object text = page.evaluate("() => {"
                    + "  const sels = ['.dialog-container', '.dialog-wrap', '.boss-dialog', '.boss-popup__wrapper',"
                    + "    '[class*=\"dialog\"]', '[class*=\"popup\"]', '[class*=\"toast\"]', '[role=\"dialog\"]'];"
                    + "  for (const sel of sels) {"
                    + "    for (const el of document.querySelectorAll(sel)) {"
                    + "      if (el.offsetParent === null) continue;"
                    + "      const t = (el.innerText || '').replace(/\\s+/g, ' ').trim();"
                    + "      if (t.length >= 4 && t.length <= 200) return t;"
                    + "    }"
                    + "  }"
                    + "  return null;"
                    + "}");
            return text == null ? null : String.valueOf(text);
        } catch (Exception e) {
            return null;
        }
    }

    /** 弹窗文字是不是"今天聊够了"那一类 */
    static boolean isLimitNotice(String text) {
        if (text == null) {
            return false;
        }
        boolean today = text.contains("今日") || text.contains("今天") || text.contains("明天") || text.contains("明日");
        return (text.contains("上限") && today) || text.contains("明天再来") || text.contains("明日再来")
                || (text.contains("沟通") && text.contains("休息一下"));
    }

    private Locator findChatInput(Page page) {
        try {
            Locator locator = page.locator(
                    "div#chat-input.chat-input[contenteditable='true'], textarea.input-area");
            if (locator.count() > 0 && locator.first().isVisible()) {
                return locator;
            }
        } catch (Exception ignore) {
        }
        return null;
    }

    /**
     * 点掉"已向BOSS发送消息"确认框里的"继续沟通"。
     *
     * 必须按"自身文本"精确匹配：对话框文字会渗进页面上的大容器 div
     * （job-banner、info-primary 等的 innerText 都含"继续沟通"），
     * 用 :has-text 之类包含匹配会先点到容器，点遮罩把对话框关掉但聊天页没打开。
     */
    private boolean clickContinueChat(Page page) {
        try {
            return Boolean.TRUE.equals(page.evaluate("""
                    () => {
                      const dialogs = document.querySelectorAll('[role="dialog"], [class*="dialog"], [class*="popup"]');
                      for (const dialog of dialogs) {
                        if (!dialog.getClientRects().length || !/已向\\s*BOSS\\s*发送消息/.test(dialog.innerText)) continue;
                        const button = [...dialog.querySelectorAll('button, a, span')]
                          .find(el => el.getClientRects().length && getComputedStyle(el).visibility === 'visible'
                            && el.innerText.trim() === '继续沟通');
                        if (button) { button.click(); return true; }
                      }
                      return false;
                    }
                    """));
        } catch (Exception ignore) {
            return false;
        }
    }

    private boolean isInputCleared(Locator input) {
        try {
            String tag = input.evaluate("el => el.tagName.toLowerCase()").toString();
            if ("textarea".equals(tag) || "input".equals(tag)) {
                String value = input.inputValue();
                return value == null || value.isBlank();
            }
            Object text = input.evaluate("el => el.innerText");
            return text == null || text.toString().isBlank();
        } catch (Exception e) {
            // 输入框可能已随页面关闭，保守判为未发送，让上层记录失败人工复核
            return false;
        }
    }

    private String firstInnerText(Page page, String... selectors) {
        for (String selector : selectors) {
            try {
                Locator locator = page.locator(selector);
                if (locator.count() > 0) {
                    String text = locator.first().innerText(
                            new Locator.InnerTextOptions().setTimeout(ACTION_TIMEOUT_MS));
                    if (!isBlank(text)) {
                        return text;
                    }
                }
            } catch (Exception ignore) {
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 基础设施
    // ------------------------------------------------------------------

    private static boolean sameBossPath(String url, String expected) {
        if (url == null || expected == null) return false;
        try {
            var actual = java.net.URI.create(url);
            var canonical = java.net.URI.create(expected);
            return "https".equals(actual.getScheme()) && "www.zhipin.com".equals(actual.getHost())
                    && actual.getPort() == -1 && canonical.getPath().equals(actual.getPath());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private boolean checkVerification(Set<Page> existing, ProgressListener listener, BooleanSupplier stop) {
        return awaitVerification(() -> browserManager.context().pages().stream()
                .filter(page -> !existing.contains(page)).toList(), listener, stop);
    }

    private static boolean awaitVerification(Supplier<List<Page>> pages,
                                             ProgressListener listener, BooleanSupplier stop) {
        return HumanVerification.waitForUser(pages, "BOSS 直聘", listener, stop);
    }

    private void navigate(Page page, String url, ProgressListener listener) {
        try {
            page.navigate(url, new Page.NavigateOptions()
                    .setTimeout(NAV_TIMEOUT_MS)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            sleep(1500);
        } catch (TargetClosedError e) {
            throw e;
        } catch (Exception e) {
            // SPA 的 DOMCONTENTLOADED 也可能抛超时（长连接阻塞），页面往往已经可用
            log.warn("导航 {} 超时或异常（{}），按已加载页面继续", url, e.getMessage());
            if (listener != null) {
                listener.onProgress("页面加载较慢，继续等待内容渲染");
            }
            sleep(2000);
        }
    }

    private void configureTimeouts(Page page) {
        page.setDefaultTimeout(ACTION_TIMEOUT_MS);
        page.setDefaultNavigationTimeout(NAV_TIMEOUT_MS);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(Page page) {
        if (page == null) {
            return;
        }
        try {
            page.close();
        } catch (Exception ignore) {
        }
    }

    /** 调试截图：跑到关键节点存一张，出问题时能回放现场 */
    @SuppressWarnings("unused")
    public Path screenshot(Page page, String name) {
        try {
            Path dir = com.jobpilot.system.SystemPaths.dataDir().resolve("screenshots");
            java.nio.file.Files.createDirectories(dir);
            Path target = dir.resolve(name + "-" + Instant.now().toString().replace(":", "-") + ".png");
            page.screenshot(new Page.ScreenshotOptions().setPath(target).setFullPage(false));
            return target;
        } catch (Exception e) {
            log.warn("截图失败: {}", e.getMessage());
            return null;
        }
    }

    static String lower(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }
}
