package com.jobpilot.liepin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobpilot.ai.AiConfig;
import com.jobpilot.ai.AiProperties;
import com.jobpilot.ai.AiService;
import com.jobpilot.ai.GreetingService;
import com.jobpilot.boss.BossController;
import com.jobpilot.boss.BossDriver;
import com.jobpilot.boss.BossJobCard;
import com.jobpilot.boss.BossOptions;
import com.jobpilot.boss.BossProperties;
import com.jobpilot.boss.BossService;
import com.jobpilot.browser.BrowserManager;
import com.jobpilot.delivery.DeliveryMapper;
import com.jobpilot.delivery.CardConsumer;
import com.jobpilot.delivery.Delivery;
import com.jobpilot.delivery.DeliveryOutcome;
import com.jobpilot.delivery.LoginResult;
import com.jobpilot.delivery.RunCoordinator;
import com.jobpilot.delivery.RunStatus;
import com.jobpilot.license.Entitlement;
import com.jobpilot.license.EntitlementService;
import com.jobpilot.license.LicenseProperties;
import com.jobpilot.license.LicenseService;
import com.microsoft.playwright.impl.TargetClosedError;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.Map;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 当日投递额度的计数口径与启动前预检。
 *
 * <p>真实事故：额度曾是五平台共用的一个 {@code apply} 计数器，Boss 一家把进阶版的
 * 150 吃满后，猎聘/智联点"开始"会在第一个岗位就被闸停掉，收尾日志还写着
 * "已手动停止。本次共投递 0 个岗位"——用户看到的就是"明明登录了却不投简历"。
 * 这里钉住两件事：计数按平台分开、额度用完压根不进浏览器。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class LiepinQuotaPrecheckTest {

    @Mock
    private LiepinProperties liepinProperties;

    @Mock
    private LiepinDriver liepinDriver;

    @Mock
    private BossProperties bossProperties;

    @Mock
    private BossDriver bossDriver;

    @Mock
    private DeliveryMapper deliveryMapper;

    @Mock
    private com.jobpilot.system.ConfigService configService;

    @Mock
    private BrowserManager browserManager;

    @Mock
    private LicenseService licenseService;

    @Mock
    private EntitlementService entitlementService;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        Entitlement entitlement = new Entitlement();
        entitlement.setUsable(true);
        entitlement.setQuotas(Map.of("max_daily_apply", 150));
        when(entitlementService.current()).thenReturn(entitlement);
        when(entitlementService.usedToday(anyString())).thenReturn(0);
        when(entitlementService.remainingToday(anyString(), anyString())).thenReturn(150);

        // 出厂是预演 + 关键词和城市全空，这里统一收成"真投 + 全国 + 有词"，
        // 让每个用例只表达自己要测的那一件事
        LiepinProperties.LiepinConfig liepin = new LiepinProperties.LiepinConfig();
        liepin.setDryRun(false);
        liepin.setCity("");
        liepin.setKeywords(List.of("视觉设计"));
        when(liepinProperties.get()).thenReturn(liepin);

        BossProperties.BossConfig boss = new BossProperties.BossConfig();
        boss.setDryRun(false);
        boss.setCity("");
        boss.setSayHi("您好");
        boss.setKeywords(List.of("新媒体运营"));
        when(bossProperties.get()).thenReturn(boss);

        // mock 的 getJson 默认返回 null（不是 defaultValue），AI 配置显式给一份关闭态的
        doReturn(new AiConfig()).when(configService)
                .getJson(anyString(), eq(AiConfig.class), any(AiConfig.class));
    }

    private LiepinService liepinService() {
        return new LiepinService(liepinProperties, liepinDriver, deliveryMapper, browserManager,
                new LiepinOptions(objectMapper), new RunCoordinator(), greetingService(),
                licenseService, entitlementService);
    }

    private BossService bossService() {
        return new BossService(bossProperties, bossDriver, deliveryMapper, browserManager,
                new BossOptions(objectMapper), new RunCoordinator(), greetingService(),
                licenseService, entitlementService);
    }

    private GreetingService greetingService() {
        return new GreetingService(new AiProperties(configService), new AiService(objectMapper),
                deliveryMapper, licenseService, new LicenseProperties(), entitlementService);
    }

    private LiepinJobCard card() {
        LiepinJobCard card = new LiepinJobCard();
        card.setJobId("9001");
        card.setRecruiterId("hr-1");
        card.setJobName("新媒体运营");
        card.setBrandName("某服饰");
        return card;
    }

    // ------------------------------------------------------------------
    // 计数口径
    // ------------------------------------------------------------------

    @Test
    void 投递成功只记本平台自己的额度计数器() {
        when(deliveryMapper.selectOne(any())).thenReturn(null);
        when(liepinDriver.deliver(any(), any(), any(), any(), any(), any()))
                .thenReturn(DeliveryOutcome.delivered("已沟通"));
        LiepinService service = liepinService();

        service.processCardForTest(card(), "新媒体运营", liepinProperties.get(), null);

        verify(entitlementService).recordUse("apply:liepin");
        verify(entitlementService, never()).recordUse("apply");
    }

    @Test
    void 状态里的今日用量按本平台读() {
        when(entitlementService.usedToday("apply:liepin")).thenReturn(30);
        LiepinService service = liepinService();

        RunStatus status = service.status();

        assertEquals(30, status.getQuotaUsed());
        assertEquals(150, status.getQuotaLimit());
    }

    // ------------------------------------------------------------------
    // 启动前预检
    // ------------------------------------------------------------------

    @Test
    void 本平台额度用完时压根不进浏览器且说明是哪个平台() {
        when(entitlementService.remainingToday("apply:liepin", "max_daily_apply")).thenReturn(0);

        String error = liepinService().start();

        assertEquals("「猎聘」今日投递额度已用完（每平台 150 个）。"
                + "明天 0 点后自动恢复，升级套餐可提高额度，也可以先切别的平台投。", error);
        verify(browserManager, never()).submitAsync(any(), any());
    }

    /** 额度按平台各算一份：Boss 用满了不影响猎聘照常起 */
    @Test
    void 一个平台用完不影响另一个平台() {
        when(entitlementService.remainingToday("apply:boss", "max_daily_apply")).thenReturn(0);
        when(entitlementService.remainingToday("apply:liepin", "max_daily_apply")).thenReturn(150);

        assertTrue(bossService().start().contains("额度已用完"));
        assertNull(liepinService().start());
        verify(browserManager).submitAsync(any(), any());
    }

    @Test
    void 通过两个平台的启动入口并行处理各自的预演() throws Exception {
        var coordinator = new RunCoordinator();
        var bossOptions = new BossOptions(objectMapper);
        var liepinOptions = new LiepinOptions(objectMapper);
        liepinOptions.load();
        var boss = new BossService(bossProperties, bossDriver, deliveryMapper, browserManager,
                bossOptions, coordinator, greetingService(), licenseService, entitlementService);
        var liepin = new LiepinService(liepinProperties, liepinDriver, deliveryMapper, browserManager,
                liepinOptions, coordinator, greetingService(), licenseService, entitlementService);
        bossProperties.get().setDryRun(true);
        liepinProperties.get().setDryRun(true);
        liepinProperties.get().setCities(List.of("合肥"));
        when(bossDriver.ensureLogin(anyInt(), any(), any())).thenReturn(LoginResult.LOGGED_IN);
        when(liepinDriver.ensureLogin(anyInt(), any(), any())).thenReturn(LoginResult.LOGGED_IN);
        when(bossDriver.deliver(any(), any(), any(), eq(true), any(), any()))
                .thenReturn(DeliveryOutcome.preview(null));
        when(liepinDriver.deliver(any(), any(), any(), any(), any(), any()))
                .thenReturn(DeliveryOutcome.preview(null));

        var bothSearching = new CountDownLatch(2);
        var releaseCards = new CountDownLatch(1);
        doAnswer(call -> {
            bothSearching.countDown();
            assertTrue(releaseCards.await(8, TimeUnit.SECONDS));
            BossJobCard job = new BossJobCard();
            job.setEncryptId("boss-preview");
            job.setJobName("BOSS 预演岗位");
            CardConsumer<BossJobCard> consumer = call.getArgument(5);
            consumer.accept(job, null);
            return null;
        }).when(bossDriver).processKeyword(anyString(), anyString(), anyInt(), any(), any(), any());
        doAnswer(call -> {
            bothSearching.countDown();
            assertTrue(releaseCards.await(8, TimeUnit.SECONDS));
            CardConsumer<LiepinJobCard> consumer = call.getArgument(6);
            LiepinJobCard matching = card();
            matching.setCityName("合肥");
            consumer.accept(matching, null);
            LiepinJobCard outside = card();
            outside.setJobId("9002");
            outside.setCityName("芜湖");
            consumer.accept(outside, null);
            return null;
        }).when(liepinDriver).processKeyword(anyString(), anyString(), any(), anyInt(), any(), any(), any());

        try (var workers = Executors.newFixedThreadPool(2)) {
            List<Future<?>> tasks = new ArrayList<>();
            doAnswer(call -> {
                Future<?> task = workers.submit(call.getArgument(0, Runnable.class));
                tasks.add(task);
                return task;
            }).when(browserManager).submitAsync(any(), any());
            try {
                assertTrue(new BossController(boss, bossOptions, licenseService).start().isSuccess());
                assertTrue(new LiepinController(liepin, liepinOptions, licenseService).start().isSuccess());
                assertTrue(bothSearching.await(8, TimeUnit.SECONDS));
                assertEquals(List.of("boss", "liepin"), coordinator.activePlatforms());
            } finally {
                releaseCards.countDown();
            }
            for (Future<?> task : tasks) task.get(8, TimeUnit.SECONDS);
        }

        assertEquals(1, boss.status().getPreviewed());
        assertEquals(1, liepin.status().getPreviewed());
        assertEquals(1, liepin.status().getFiltered());
        assertTrue(coordinator.activePlatforms().isEmpty());
        verify(licenseService, never()).reportUsage(anyInt());
    }

    @Test
    void 预演模式不受额度闸限制() {
        when(entitlementService.remainingToday("apply:liepin", "max_daily_apply")).thenReturn(0);
        LiepinProperties.LiepinConfig config = liepinProperties.get();
        config.setDryRun(true);

        assertNull(liepinService().start());
        verify(browserManager).submitAsync(any(), any());
    }

    @Test
    void AI不可用又没有固定打招呼语时不允许真投Boss() {
        bossProperties.get().setSayHi("");

        String error = bossService().start();

        assertTrue(error.contains("打招呼语"), error);
        verify(browserManager, never()).submitAsync(any(), any());
    }

    @Test
    void 浏览器启动失败后结束任务并允许重新开始() {
        BossService service = bossService();
        doAnswer(call -> {
            call.getArgument(1, Runnable.class).run();
            return null;
        }).when(browserManager).submitAsync(any(), any());

        assertNull(service.start());
        assertEquals(RunStatus.RunState.FINISHED, service.status().getState());
        assertTrue(service.status().getMessage().contains("浏览器启动失败"));
        assertNull(service.start());
    }

    @Test
    void 登录时关闭浏览器后提示重新开始() {
        BossService service = bossService();
        doAnswer(call -> {
            call.getArgument(0, Runnable.class).run();
            return null;
        }).when(browserManager).submitAsync(any(), any());
        when(bossDriver.ensureLogin(anyInt(), any(), any())).thenThrow(new TargetClosedError());

        assertNull(service.start());
        assertEquals(RunStatus.RunState.FINISHED, service.status().getState());
        assertTrue(service.status().getMessage().contains("浏览器窗口或标签页已关闭"));
        assertNull(service.start());
    }

    // ------------------------------------------------------------------
    // 投递速度：内置上限已撤，只剩日额度这道闸
    // ------------------------------------------------------------------

    /**
     * 产品口径：不内置每小时密度上限，速度只由用户设的间隔秒数决定。
     * 小时桶里就算写着 999 也不该拦投递——拦人的只有日额度。
     */
    @Test
    void 历史跳过和行业过滤不占用正式投递间隔() {
        liepinProperties.get().setIndustryInclude("软件");
        var prior = new Delivery();
        prior.setDeliveryStatus("已投递");
        var outside = card();
        outside.setIndustryName("餐饮");
        var matching = card();
        matching.setIndustryName("计算机软件");
        when(deliveryMapper.selectOne(any())).thenReturn(prior, null, null);
        when(liepinDriver.ensureLogin(anyInt(), any(), any())).thenReturn(LoginResult.LOGGED_IN);
        when(liepinDriver.deliver(any(), any(), any(), any(), any(), any()))
                .thenReturn(DeliveryOutcome.delivered("已沟通"));
        doAnswer(call -> {
            CardConsumer<LiepinJobCard> consumer = call.getArgument(6);
            consumer.accept(card(), null);
            consumer.accept(outside, null);
            consumer.accept(matching, null);
            return null;
        }).when(liepinDriver).processKeyword(anyString(), anyString(), any(), anyInt(), any(), any(), any());
        doAnswer(call -> {
            call.getArgument(0, Runnable.class).run();
            return null;
        }).when(browserManager).submitAsync(any(), any());

        var service = liepinService();
        assertNull(assertTimeout(Duration.ofSeconds(12), () -> service.start()));
        assertEquals(1, service.status().getSkipped());
        assertEquals(1, service.status().getFiltered());
        assertEquals(1, service.status().getDelivered());
    }

    @Test
    void 每小时上限已撤掉投得再密也照投() {
        when(entitlementService.usedToday(startsWith("apply:liepin:2026"))).thenReturn(999);
        when(deliveryMapper.selectOne(any())).thenReturn(null);
        when(liepinDriver.deliver(any(), any(), any(), any(), any(), any()))
                .thenReturn(DeliveryOutcome.delivered("已沟通"));

        liepinService().processCardForTest(card(), "新媒体运营", liepinProperties.get(), null);

        verify(liepinDriver).deliver(any(), any(), any(), any(), any(), any());
    }

    /** 撤了小时闸之后，一次真投只该记日额度一个桶，不该再写小时桶 */
    @Test
    void 真投只记日额度一个桶() {
        when(deliveryMapper.selectOne(any())).thenReturn(null);
        when(liepinDriver.deliver(any(), any(), any(), any(), any(), any()))
                .thenReturn(DeliveryOutcome.delivered("已沟通"));

        liepinService().processCardForTest(card(), "新媒体运营", liepinProperties.get(), null);

        verify(entitlementService).recordUse("apply:liepin");
        verify(entitlementService, never()).recordUse(startsWith("apply:liepin:2026"));
    }

    @Test
    void 预演模式不检查打招呼语() {
        BossProperties.BossConfig config = bossProperties.get();
        config.setSayHi("");
        config.setDryRun(true);

        assertNull(bossService().start());
    }

    /** 猎聘/51job/智联/实习僧不自己发话术，sayHi 空着也照样能投 */
    @Test
    void 不发话术的平台不因sayHi为空被拦住() {
        liepinProperties.get().setSayHi("");

        assertNull(liepinService().start());
    }
}
