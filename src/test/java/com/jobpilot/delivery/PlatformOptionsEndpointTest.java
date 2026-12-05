package com.jobpilot.delivery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobpilot.boss.BossController;
import com.jobpilot.boss.BossOptions;
import com.jobpilot.boss.BossService;
import com.jobpilot.job51.Job51Controller;
import com.jobpilot.job51.Job51Options;
import com.jobpilot.job51.Job51Service;
import com.jobpilot.liepin.LiepinController;
import com.jobpilot.liepin.LiepinOptions;
import com.jobpilot.liepin.LiepinService;
import com.jobpilot.license.LicenseService;
import com.jobpilot.zhilian.ZhilianController;
import com.jobpilot.zhilian.ZhilianOptions;
import com.jobpilot.zhilian.ZhilianService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 四个平台的 /options 接口冒烟。
 *
 * 这条用例抓的是一个真实发生过的 bug：job51-options.json 的顶层键写成 jobArea，
 * 而 PlatformOptions.cities() 按 city 取——管理页城市下拉整个空了，而单个平台
 * 的码表单测发现不了（它只测自己文件里的常量）。这里把四个 /options 全打一遍，
 * 任何平台的码表键名、码位数写错都会红。
 */
@WebMvcTest({
        LiepinController.class, Job51Controller.class, ZhilianController.class, BossController.class
})
@Import({LiepinOptions.class, Job51Options.class, ZhilianOptions.class, BossOptions.class})
class PlatformOptionsEndpointTest {

    @TestConfiguration
    static class RealOptionsConfig {
        @Bean
        LiepinOptions liepinOptions(ObjectMapper om) { return new LiepinOptions(om); }

        @Bean
        Job51Options job51Options(ObjectMapper om) { return new Job51Options(om); }

        @Bean
        ZhilianOptions zhilianOptions(ObjectMapper om) { return new ZhilianOptions(om); }

        @Bean
        BossOptions bossOptions(ObjectMapper om) { return new BossOptions(om); }
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private LiepinService liepinService;

    @MockitoBean
    private Job51Service job51Service;

    @MockitoBean
    private ZhilianService zhilianService;

    @MockitoBean
    private BossService bossService;

    @MockitoBean
    private LicenseService licenseService;

    private Map<String, Object> data(String platform) throws Exception {
        String body = mvc.perform(get("/api/" + platform + "/options"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return (Map<String, Object>) objectMapper.readValue(body, Map.class).get("data");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, String>> cities(String platform) throws Exception {
        Map<String, Object> data = data(platform);
        assertNotNull(data, platform + " 的 /options 没有 data");
        return (List<Map<String, String>>) data.get("cities");
    }

    @Test
    void 四个平台的城市码表都非空且条目完整唯一() throws Exception {
        for (String platform : List.of("boss", "liepin", "job51", "zhilian")) {
            List<Map<String, String>> list = cities(platform);
            assertFalse(list.isEmpty(), platform + " 城市码表是空的");
            for (Map<String, String> c : list) {
                assertFalse(c.get("name").isBlank(), platform + " 有条目名为空");
                assertFalse(c.get("code").isBlank(), platform + " 有条目码为空");
            }
            long distinct = list.stream().map(c -> c.get("code")).distinct().count();
            assertEquals(list.size(), distinct, platform + " 城市码有重复，管理页下拉会选串");
        }
    }

    @Test
    void 每个平台都有一个不限全国的入口() throws Exception {
        // Boss/51job/智联叫"不限"，猎聘叫"全国"——没有这个入口用户就没法搜全国
        assertTrue(cities("boss").stream().anyMatch(c -> "不限".equals(c.get("name"))));
        assertTrue(cities("liepin").stream().anyMatch(c -> "全国".equals(c.get("name"))));
        assertTrue(cities("job51").stream().anyMatch(c -> "不限".equals(c.get("name"))));
        assertTrue(cities("zhilian").stream().anyMatch(c -> "不限".equals(c.get("name"))));
    }

    @Test
    void 猎聘和51job还带薪资码表智联不带() throws Exception {
        // 智联的薪资是原始金额区间，管理页渲染成文本框，所以 /options 里没有 salary 组
        assertTrue(data("liepin").containsKey("salary"));
        assertTrue(data("job51").containsKey("salary"));
        assertFalse(data("zhilian").containsKey("salary"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void 学历和工作年限码表必须经options暴露() throws Exception {
        // 管理页的下拉是按键名从 /options 取的：码表只写进 job51-options.json 而控制器
        // 不吐这个键，下拉框就是空的，用户只能靠 PUT /config 设学历（1.0.10 实测踩过）
        Map<String, Object> job51 = data("job51");
        for (String type : List.of("degree", "experience")) {
            List<Map<String, String>> list = (List<Map<String, String>>) job51.get(type);
            assertNotNull(list, type + " 没出现在 /options/job51 里，管理页下拉会是空的");
            assertFalse(list.isEmpty(), type + " 码表是空的");
            for (Map<String, String> item : list) {
                assertFalse(item.get("name").isBlank(), type + " 有条目名为空");
                assertFalse(item.get("code").isBlank(), type + " 有条目码为空");
            }
            long distinct = list.stream().map(item -> item.get("code")).distinct().count();
            assertEquals(list.size(), distinct, type + " 码表有重复");
        }
    }

    @Test
    void 各平台城市码位数符合平台自己的约定() throws Exception {
        // Boss 9 位、51job 6 位。智联常规城市码为 3 位，部分直辖地区为 5 位。
        assertDigits("boss", 9);
        assertDigits("job51", 6);
        for (Map<String, String> city : cities("zhilian")) {
            assertTrue(city.get("code").matches("0|\\d{3}|\\d{5}"), city.toString());
        }
    }

    @Test
    void 猎聘和智联的新增城市在工作台选项接口中可用() throws Exception {
        List<Map<String, String>> liepin = cities("liepin");
        assertTrue(liepin.size() > 50);
        assertTrue(liepin.contains(Map.of("name", "郑州", "code", "150020")));
        assertTrue(liepin.contains(Map.of("name", "合肥", "code", "080020")));

        List<Map<String, String>> zhilian = cities("zhilian");
        assertTrue(zhilian.size() > 300);
        assertTrue(zhilian.contains(Map.of("name", "保定", "code", "570")));
        assertTrue(zhilian.contains(Map.of("name", "济源", "code", "10044")));
    }

    @Test
    void 猎聘和智联的粤东城市在工作台可选() throws Exception {
        List<String> expected = List.of("汕头", "揭阳", "潮州", "汕尾", "梅州", "惠州");
        for (String platform : List.of("liepin", "zhilian")) {
            List<String> names = cities(platform).stream().map(city -> city.get("name")).toList();
            assertTrue(names.containsAll(expected), platform);
        }
    }

    private void assertDigits(String platform, int expected) throws Exception {
        for (Map<String, String> c : cities(platform)) {
            if (!"0".equals(c.get("code"))) {
                assertEquals(expected, c.get("code").length(),
                        platform + " 码 " + c.get("code") + " 不是 " + expected + " 位");
            }
        }
    }
}
