package com.jobpilot.license;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobpilot.system.WebConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.handler.MappedInterceptor;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 门禁的<b>路由层</b>行为：注册模式 + 真实请求路径匹配。
 *
 * <p>这组用例存在的唯一理由，是把当初把 Filter 换成 Interceptor 的那个洞钉死：
 * Spring 的 PathPattern 在匹配时<b>不解码</b>百分号转义，所以只挂
 * {@code /api/**}{@code /start} 会让 {@code POST /api/boss/%73tart} 直接落到
 * 控制器（实测 200）。现在挂在 {@code /api/**} 上、由拦截器自己解码判定，
 * 这里验证它真的拦得住，而不是"理论上应该拦得住"。
 *
 * <p>{@link #门禁挂在整个API前缀上而不是只挂start()} 是防回退的护栏：
 * 谁把模式收窄回 {@code /api/*}{@code /start}，这个测试立刻红。
 */
class LicenseGateRoutingTest {

    private final LicenseService licenseService = mock(LicenseService.class);
    private HandlerInterceptor interceptor;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        interceptor = new LicenseGateInterceptor(licenseService, new ObjectMapper());
        mvc = MockMvcBuilders.standaloneSetup(new DummyDeliveryController())
                .addMappedInterceptors(registeredPatterns(), interceptor)
                .build();
        DummyDeliveryController.starts.set(0);
    }

    @Test
    void 未激活时百分号编码的start进不到控制器() throws Exception {
        givenUnactivated();

        // 必须用 URI 重载：传字符串时 MockMvc 会把 %73 再编码成 %2573，
        // 请求根本匹配不到 /start，测出来的是假象（实测 URI 变成 /api/boss/%2573tart）
        mvc.perform(post(URI.create("/api/boss/%73tart")))
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.success").value(false));

        assertEquals(0, DummyDeliveryController.starts.get());
    }

    @Test
    void 未激活时矩阵参数绕不过门禁() throws Exception {
        givenUnactivated();

        mvc.perform(post("/api/boss/start;jsessionid=abc"))
                .andExpect(status().isPaymentRequired());

        assertEquals(0, DummyDeliveryController.starts.get());
    }

    @Test
    void 已激活时start正常进入控制器() throws Exception {
        when(licenseService.isAllowed()).thenReturn(true);

        mvc.perform(post("/api/boss/start"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        assertEquals(1, DummyDeliveryController.starts.get());
    }

    @Test
    void 配置与状态接口一律放行() throws Exception {
        givenUnactivated();

        mvc.perform(get("/api/license/status"))
                .andExpect(status().isOk());
    }

    @Test
    void 门禁挂在整个API前缀上而不是只挂start() {
        // 收窄成 /api/*/start 就会重新打开 %73tart 这个洞
        assertArrayEquals(new String[]{"/api/**"}, registeredPatterns());
    }

    /** 从真实的 WebConfig 里读出注册模式，避免测试自己另写一份 */
    private String[] registeredPatterns() {
        InterceptorRegistry registry = new ExposedRegistry();
        new WebConfig(new LicenseGateInterceptor(licenseService, new ObjectMapper()))
                .addInterceptors(registry);
        MappedInterceptor mapped = (MappedInterceptor) ((ExposedRegistry) registry).interceptors().get(0);
        return mapped.getPathPatterns();
    }

    /** getInterceptors() 是 protected，只能靠子类读出来 */
    private static class ExposedRegistry extends InterceptorRegistry {
        java.util.List<Object> interceptors() {
            return getInterceptors();
        }
    }

    private void givenUnactivated() {
        when(licenseService.isAllowed()).thenReturn(false);
        LicenseStatus status = new LicenseStatus();
        status.setState(LicenseState.UNACTIVATED);
        status.setAllowed(false);
        when(licenseService.status()).thenReturn(status);
    }

    @RestController
    static class DummyDeliveryController {

        static final AtomicInteger starts = new AtomicInteger();

        @PostMapping("/api/boss/start")
        Map<String, Object> start() {
            starts.incrementAndGet();
            return Map.of("success", true);
        }

        @GetMapping("/api/license/status")
        Map<String, Object> status() {
            return Map.of("success", true);
        }
    }
}
