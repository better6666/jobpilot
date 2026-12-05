package com.jobpilot.liepin;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LiepinSearchUrlTest {

    private LiepinOptions options;

    @BeforeEach
    void setUp() throws Exception {
        options = new LiepinOptions(new com.fasterxml.jackson.databind.ObjectMapper());
        options.load();
    }

    private LiepinProperties.LiepinConfig config() {
        return new LiepinProperties.LiepinConfig();
    }

    @Test
    void 城市和dq双写() {
        String url = LiepinSearchUrl.build("060080", "新媒体运营", config());
        // 只写 city 大区筛选不生效，两个参数必须同值
        assertEquals("https://www.liepin.com/zhaopin/?city=060080&dq=060080&currentPage=0"
                + "&key=%E6%96%B0%E5%AA%92%E4%BD%93%E8%BF%90%E8%90%A5", url);
    }

    @Test
    void 城市留空时两个参数整个省略() {
        String url = LiepinSearchUrl.build("", "新媒体运营", config());
        assertFalse(url.contains("city"), url);
        assertFalse(url.contains("dq"), url);
        assertEquals("https://www.liepin.com/zhaopin/?currentPage=0"
                + "&key=%E6%96%B0%E5%AA%92%E4%BD%93%E8%BF%90%E8%90%A5", url);
    }

    @Test
    void 城市码是null时同样省略() {
        String url = LiepinSearchUrl.build(null, "设计", config());
        assertFalse(url.contains("city"), url);
        assertFalse(url.contains("dq="), url);
    }

    @Test
    void 关键词被URL编码() {
        String url = LiepinSearchUrl.build("010", "AI 运营&增长", config());
        // URLEncoder 把空格编成 +，和浏览器地址栏一致
        assertTrue(url.contains("key=AI+%E8%BF%90%E8%90%A5%26%E5%A2%9E%E9%95%BF"), url);
    }

    @Test
    void 关键词为空时只带currentPage() {
        String url = LiepinSearchUrl.build("020", "  ", config());
        assertEquals("https://www.liepin.com/zhaopin/?city=020&dq=020&currentPage=0", url);
    }

    @Test
    void 薪资留空或为0时省略() {
        LiepinProperties.LiepinConfig config = config();
        config.setSalary("");
        assertEquals("https://www.liepin.com/zhaopin/?city=010&dq=010&currentPage=0&key=%E8%AE%BE%E8%AE%A1",
                LiepinSearchUrl.build("010", "设计", config));

        config.setSalary("0");
        assertFalse(LiepinSearchUrl.build("010", "设计", config).contains("salary"));
    }

    @Test
    void 薪资有值时带上() {
        LiepinProperties.LiepinConfig config = config();
        config.setSalary("5$10");
        String url = LiepinSearchUrl.build("070020", "新媒体运营", config);
        // 参数名是 salaryCode、取值带 $（2026-10-17 真站实测）；参数顺序固定：city, dq, salaryCode, currentPage, key
        assertEquals("https://www.liepin.com/zhaopin/?city=070020&dq=070020&salaryCode=5%2410&currentPage=0"
                + "&key=%E6%96%B0%E5%AA%92%E4%BD%93%E8%BF%90%E8%90%A5", url);
    }

    @Test
    void 旧配置的薪资码换算成官方区间_不认识的不筛() {
        // 旧码表发的 salary=15 猎聘不认，这里按原来的档位名换到最接近的官方区间
        assertEquals("5$10", LiepinSearchUrl.salaryCode("15"));
        assertEquals("10$20", LiepinSearchUrl.salaryCode("20"));
        assertEquals("3$5", LiepinSearchUrl.salaryCode("10"));
        assertNull(LiepinSearchUrl.salaryCode("0"));
        assertNull(LiepinSearchUrl.salaryCode(""));
        assertNull(LiepinSearchUrl.salaryCode("99"));
        LiepinProperties.LiepinConfig config = config();
        config.setSalary("15");
        assertTrue(LiepinSearchUrl.build("070020", "运营", config).contains("salaryCode=5%2410"));
    }

    @Test
    void 城市码原样返回() {
        assertEquals("060080", LiepinSearchUrl.resolveCityCode(options, "060080"));
        assertEquals("410", LiepinSearchUrl.resolveCityCode(options, " 410 "));
    }

    @Test
    void 城市名查码表() {
        assertEquals("060080", LiepinSearchUrl.resolveCityCode(options, "苏州"));
        assertEquals("010", LiepinSearchUrl.resolveCityCode(options, "北京"));
    }

    @Test
    void 新增城市正确填入本平台的两个地区参数() {
        String zhengzhou = LiepinSearchUrl.resolveCityCode(options, "郑州");
        String hefei = LiepinSearchUrl.resolveCityCode(options, "合肥");
        assertEquals("150020", zhengzhou);
        assertEquals("080020", hefei);
        assertTrue(LiepinSearchUrl.build(zhengzhou, "x", config()).contains("?city=150020&dq=150020&"));
        assertTrue(LiepinSearchUrl.build(hefei, "x", config()).contains("?city=080020&dq=080020&"));
    }

    @Test
    void 粤东城市使用猎聘官网的地区编号() {
        Map<String, String> codes = Map.of(
                "汕头", "050080", "揭阳", "050220", "潮州", "050030",
                "汕尾", "050200", "梅州", "050190", "惠州", "050060");
        codes.forEach((name, code) -> {
            String resolved = LiepinSearchUrl.resolveCityCode(options, name);
            assertEquals(code, resolved, name);
            String url = LiepinSearchUrl.build(resolved, "工程师", config());
            assertTrue(url.contains("?city=" + code + "&dq=" + code + "&"), url);
        });
    }

    @Test
    void 不存在的城市返回null() {
        assertNull(LiepinSearchUrl.resolveCityCode(options, "月球基地"));
        assertNull(LiepinSearchUrl.resolveCityCode(options, ""));
        assertNull(LiepinSearchUrl.resolveCityCode(options, null));
    }

    @Test
    void 七位以上的数字不当成城市码() {
        // Boss 的 9 位码粘到这里必须查码表而不是原样透传
        assertNull(LiepinSearchUrl.resolveCityCode(options, "101020100"));
    }
}
