package com.jobpilot.boss;

import com.jobpilot.browser.BrowserManager;
import com.jobpilot.delivery.Delivery;
import com.jobpilot.delivery.DeliveryMapper;
import com.jobpilot.ai.AiProperties;
import com.jobpilot.ai.AiService;
import com.jobpilot.ai.GreetingService;
import com.jobpilot.license.LicenseProperties;
import com.jobpilot.license.LicenseService;
import com.jobpilot.delivery.DeliveryOutcome;
import com.jobpilot.delivery.DeliveryStatus;
import com.jobpilot.delivery.RunCoordinator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.quality.Strictness;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 去重与落库路径：预演不能挡住后续真实投递，已投递必须挡住。
 * deliver 被 mock 掉，不碰浏览器。
 *
 * 这条用例同时覆盖共享内核 DeliveryService：另外三个平台复用同一套
 * processCard/去重/落库逻辑，改内核时先跑这里。
 */
@ExtendWith(MockitoExtension.class)
@org.mockito.junit.jupiter.MockitoSettings(strictness = Strictness.LENIENT)
class BossServiceDedupTest {

    @Mock
    private BossProperties properties;

    @Mock
    private BossDriver driver;

    @Mock
    private DeliveryMapper deliveryMapper;

    @Mock
    private com.jobpilot.system.ConfigService configService;

    @Mock
    private BrowserManager browserManager;

    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper =
            new com.fasterxml.jackson.databind.ObjectMapper();

    @Mock
    private LicenseService licenseService;

    private BossService service;

    @BeforeEach
    void setUp() {
        BossProperties.BossConfig config = new BossProperties.BossConfig();
        config.setSayHi("您好");
        config.setDryRun(true);
        when(properties.get()).thenReturn(config);
        // mock 的 getJson 默认返回 null（不是 defaultValue），AI 配置得显式给一份关闭态的
        doReturn(new com.jobpilot.ai.AiConfig()).when(configService)
                .getJson(anyString(), eq(com.jobpilot.ai.AiConfig.class), any(com.jobpilot.ai.AiConfig.class));
        BossOptions options = new BossOptions(objectMapper);
        options.load();
        service = new BossService(properties, driver, deliveryMapper, browserManager, options,
                new RunCoordinator(),
                new GreetingService(new AiProperties(configService), new AiService(objectMapper), deliveryMapper,
                        licenseService, new LicenseProperties(), null),
                licenseService, null);
    }

    private BossJobCard card() {
        BossJobCard card = new BossJobCard();
        card.setEncryptId("enc-1");
        card.setEncryptUserId("boss-1");
        card.setJobName("新媒体运营");
        card.setBrandName("某品牌");
        return card;
    }

    private Delivery existing(String status) {
        Delivery delivery = new Delivery();
        delivery.setId(1L);
        delivery.setDeliveryStatus(status);
        return delivery;
    }

    @Test
    void 已投递的岗位直接跳过不再碰浏览器() {
        when(deliveryMapper.selectOne(any())).thenReturn(existing("已投递"));

        service.processCardForTest(card(), "新媒体运营", properties.get(), null);

        verify(driver, never()).deliver(any(), any(), any(), anyBoolean(), any(), any());
        verify(deliveryMapper, never()).insert(any(Delivery.class));
        verify(deliveryMapper, never()).updateById(any(Delivery.class));
        assertEquals(1, service.status().getSkipped());
    }

    @Test
    void 旧记录缺失或更换HR时仍以已投递岗位为准(@TempDir Path dataDir) {
        var dataSource = new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:sqlite:" + dataDir.resolve("test.db"));
        try (var paths = mockStatic(com.jobpilot.system.SystemPaths.class)) {
            paths.when(com.jobpilot.system.SystemPaths::dataDir).thenReturn(dataDir);
            new com.jobpilot.system.SchemaInitializer(new org.springframework.jdbc.core.JdbcTemplate(dataSource)).init();
        }
        var config = new com.baomidou.mybatisplus.core.MybatisConfiguration();
        config.setEnvironment(new org.apache.ibatis.mapping.Environment("test",
                new org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory(), dataSource));
        config.addMapper(DeliveryMapper.class);
        try (var session = new com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder().build(config).openSession()) {
            var mapper = session.getMapper(DeliveryMapper.class);
            mapper.insert(history("boss", "previous-hr", "已投递"));
            mapper.insert(history("boss", "boss-1", "投递失败"));
            mapper.insert(history("zhilian", "boss-1", "待核对"));
            BossService persisted = new BossService(properties, driver, mapper, browserManager,
                    new BossOptions(objectMapper), new RunCoordinator(), null, licenseService, null);
            var card = card();
            persisted.processCardForTest(card, "新媒体运营", properties.get(), null);
            card.setEncryptUserId(null);
            persisted.processCardForTest(card, "新媒体运营", properties.get(), null);
            verifyNoInteractions(driver);
            assertEquals(2, persisted.status().getSkipped());
        }
    }

    private Delivery history(String platform, String hr, String status) {
        Delivery row = new Delivery();
        row.setPlatform(platform);
        row.setEncryptId("enc-1");
        row.setEncryptUserId(hr);
        row.setDeliveryStatus(status);
        return row;
    }

    @Test
    void 全国范围在BOSS使用明确的全国城市码() {
        assertTrue(service.searchUrl(null, "工程师", properties.get()).contains("city=100010000"));
    }

    @Test
    void 多选城市只处理符合范围的岗位() {
        var config = properties.get();
        config.setCities(List.of("北京", "上海"));
        config.setDryRun(false);
        BossJobCard outside = card();
        outside.setLocationName("深圳");
        BossJobCard unknown = card();
        BossJobCard inside = card();
        inside.setLocationName("上海市");
        when(driver.deliver(any(), eq(inside), any(), anyBoolean(), any(), any()))
                .thenReturn(DeliveryOutcome.delivered("您好"));

        service.processCardForTest(outside, "新媒体运营", config, null);
        service.processCardForTest(unknown, "新媒体运营", config, null);
        service.processCardForTest(inside, "新媒体运营", config, null);

        verify(driver).deliver(any(), eq(inside), any(), anyBoolean(), any(), any());
        verifyNoMoreInteractions(driver);
        assertEquals(2, service.status().getFiltered());
        assertEquals(1, service.status().getDelivered());
    }

    @Test
    void 平台已沟通过的岗位计为跳过且不消耗次数() {
        when(driver.deliver(any(), any(), any(), anyBoolean(), any(), any()))
                .thenReturn(DeliveryOutcome.alreadyApplied("BOSS 显示已沟通，本次已跳过"));
        service.processCardForTest(card(), "新媒体运营", properties.get(), null);
        ArgumentCaptor<Delivery> saved = ArgumentCaptor.forClass(Delivery.class);
        verify(deliveryMapper).insert(saved.capture());
        assertEquals("已投递", saved.getValue().getDeliveryStatus());
        assertEquals(1, service.status().getSkipped());
        assertEquals(0, service.status().getDelivered());
        verify(licenseService, never()).reportUsage(anyInt());
    }

    @Test
    void 验证打断沟通后保留待核对并跳过再次投递() {
        when(driver.deliver(any(), any(), any(), anyBoolean(), any(), any()))
                .thenReturn(DeliveryOutcome.unconfirmed("验证打断沟通，请核对结果"));
        service.processCardForTest(card(), "新媒体运营", properties.get(), null);

        ArgumentCaptor<Delivery> saved = ArgumentCaptor.forClass(Delivery.class);
        verify(deliveryMapper).insert(saved.capture());
        assertEquals("待核对", saved.getValue().getDeliveryStatus());
        assertEquals(0, service.status().getFailed());
        assertEquals(0, service.status().getDelivered());
        verify(licenseService, never()).reportUsage(anyInt());

        when(deliveryMapper.selectOne(any())).thenReturn(saved.getValue());
        service.processCardForTest(card(), "新媒体运营", properties.get(), null);
        verify(driver, times(1)).deliver(any(), any(), any(), anyBoolean(), any(), any());
    }

    @Test
    void 旧版过短间隔按正式最低二十秒并保留较长设置() {
        var config = properties.get();
        config.setDryRun(false);
        config.setWaitSeconds(1);
        assertEquals(20, config.effectiveWaitSeconds());
        config.setWaitSeconds(45);
        assertEquals(45, config.effectiveWaitSeconds());
    }

    @Test
    void 企业规模超出范围时在沟通前过滤() {
        properties.get().setMinCompanySize(100);
        properties.get().setMaxCompanySize(499);
        BossJobCard card = card();
        card.setBrandScaleName("20-99人");

        service.processCardForTest(card, "新媒体运营", properties.get(), null);

        verifyNoInteractions(driver);
        assertEquals(1, service.status().getFiltered());
        ArgumentCaptor<Delivery> saved = ArgumentCaptor.forClass(Delivery.class);
        verify(deliveryMapper).insert(saved.capture());
        assertEquals("已过滤", saved.getValue().getDeliveryStatus());
        assertTrue(saved.getValue().getFailReason().contains("企业规模"));
    }

    @Test
    void 预演过的岗位真实投递时不被挡住() {
        when(deliveryMapper.selectOne(any())).thenReturn(existing("预演"));
        when(driver.deliver(any(), any(), any(), anyBoolean(), any(), any()))
                .thenReturn(DeliveryOutcome.delivered("您好"));

        service.processCardForTest(card(), "新媒体运营", properties.get(), null);

        verify(driver).deliver(any(), any(), any(), anyBoolean(), any(), any());
        verify(deliveryMapper).updateById(any(Delivery.class));
        verify(deliveryMapper, never()).insert(any(Delivery.class));
        assertEquals(1, service.status().getDelivered());
        assertEquals(0, service.status().getSkipped());
    }

    @Test
    void 新岗位投递成功后insert且带上打招呼语() {
        when(deliveryMapper.selectOne(any())).thenReturn(null);
        when(driver.deliver(any(), any(), any(), anyBoolean(), any(), any()))
                .thenReturn(DeliveryOutcome.delivered("您好"));

        service.processCardForTest(card(), "新媒体运营", properties.get(), null);

        ArgumentCaptor<Delivery> captor = ArgumentCaptor.forClass(Delivery.class);
        verify(deliveryMapper).insert(captor.capture());
        Delivery saved = captor.getValue();
        assertEquals("已投递", saved.getDeliveryStatus());
        assertEquals("您好", saved.getGreeting());
        assertEquals("某品牌", saved.getBrandName());
        assertEquals("新媒体运营", saved.getKeyword());
        assertEquals("boss", saved.getPlatform());
        assertEquals("enc-1", saved.getEncryptId());
        assertEquals("boss-1", saved.getEncryptUserId());
    }

    @Test
    void 投递失败允许重试并记录原因() {
        when(deliveryMapper.selectOne(any())).thenReturn(existing("投递失败"));
        when(driver.deliver(any(), any(), any(), anyBoolean(), any(), any()))
                .thenReturn(DeliveryOutcome.failed("未找到聊天输入框"));

        service.processCardForTest(card(), "新媒体运营", properties.get(), null);

        verify(deliveryMapper).updateById(any(Delivery.class));
        assertEquals(1, service.status().getFailed());
        assertEquals(0, service.status().getSkipped());
    }

    @Test
    void 打分不达标记已过滤并带上分数() {
        BossProperties.BossConfig config = properties.get();
        com.jobpilot.delivery.ScoreRules rules = new com.jobpilot.delivery.ScoreRules();
        rules.setThreshold(50);
        rules.setJobRules(List.of(newScoreRule("新媒体运营", 1)));
        config.setScoreRules(rules);

        service.processCardForTest(card(), "新媒体运营", config, null);

        ArgumentCaptor<Delivery> captor = ArgumentCaptor.forClass(Delivery.class);
        verify(deliveryMapper).insert(captor.capture());
        assertEquals("已过滤", captor.getValue().getDeliveryStatus());
        assertEquals(1, captor.getValue().getScore());
        verify(driver, never()).deliver(any(), any(), any(), anyBoolean(), any(), any());
        assertEquals(1, service.status().getFiltered());
    }

    private static com.jobpilot.delivery.ScoreRules.Rule newScoreRule(String match, int score) {
        com.jobpilot.delivery.ScoreRules.Rule rule = new com.jobpilot.delivery.ScoreRules.Rule();
        rule.setMatch(match);
        rule.setScore(score);
        return rule;
    }

    @Test
    void 触发每日上限时停任务并记失败() {
        when(deliveryMapper.selectOne(any())).thenReturn(null);
        when(driver.deliver(any(), any(), any(), anyBoolean(), any(), any()))
                .thenReturn(new DeliveryOutcome(DeliveryStatus.LIMIT, "今日沟通已达上限", null));

        service.processCardForTest(card(), "新媒体运营", properties.get(), null);

        ArgumentCaptor<Delivery> captor = ArgumentCaptor.forClass(Delivery.class);
        verify(deliveryMapper).insert(captor.capture());
        assertEquals("投递失败", captor.getValue().getDeliveryStatus());
        assertEquals("触发每日投递上限", captor.getValue().getFailReason());
        assertEquals(1, service.status().getFailed());
    }

    @Test
    void 投递成功要上报次数次数卡才扣得动() {
        when(deliveryMapper.selectOne(any())).thenReturn(null);
        when(driver.deliver(any(), any(), any(), anyBoolean(), any(), any()))
                .thenReturn(DeliveryOutcome.delivered("您好"));

        service.processCardForTest(card(), "新媒体运营", properties.get(), null);

        verify(licenseService).reportUsage(1);
    }

    @Test
    void 预演和投递失败都不上报() {
        when(deliveryMapper.selectOne(any())).thenReturn(null);
        when(driver.deliver(any(), any(), any(), anyBoolean(), any(), any()))
                .thenReturn(DeliveryOutcome.failed("未找到聊天输入框"));

        service.processCardForTest(card(), "新媒体运营", properties.get(), null);

        verify(licenseService, never()).reportUsage(anyInt());
    }

    @Test
    void 卡密次数用完时不再投直接停() {
        when(licenseService.exhausted()).thenReturn(true);
        when(deliveryMapper.selectOne(any())).thenReturn(null);

        service.processCardForTest(card(), "新媒体运营", properties.get(), null);

        verify(driver, never()).deliver(any(), any(), any(), anyBoolean(), any(), any());
        verify(deliveryMapper, never()).insert(any(Delivery.class));
        assertEquals(0, service.status().getScanned());
        assertTrue(service.status().getLogs().stream()
                .anyMatch(l -> l.contains("卡密已不能使用")));
    }
}
