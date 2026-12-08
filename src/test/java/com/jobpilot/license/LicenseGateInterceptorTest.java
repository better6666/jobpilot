package com.jobpilot.license;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * 门禁拦截器测试。
 *
 * <p>路径匹配（{@code /api/**}{@code /start}）由 WebConfig 注册，真实的编码/矩阵
 * 参数绕过由集成测试覆盖；这里只验证拦截器本身的放行/拦截语义。
 */
@ExtendWith(MockitoExtension.class)
class LicenseGateInterceptorTest {

    @Mock
    private LicenseService licenseService;

    private LicenseGateInterceptor interceptor;
    private MockHttpServletResponse response;

    @BeforeEach
    void setUp() {
        interceptor = new LicenseGateInterceptor(licenseService, new ObjectMapper());
        response = new MockHttpServletResponse();
    }

    @Test
    void 未激活时返回402且不进入控制器() throws Exception {
        when(licenseService.isAllowed()).thenReturn(false);
        when(licenseService.status()).thenReturn(statusOf(LicenseState.UNACTIVATED));

        boolean proceed = interceptor.preHandle(
                new MockHttpServletRequest("POST", "/api/boss/start"), response, new Object());

        assertFalse(proceed);
        assertEquals(402, response.getStatus());
        assertTrue(response.getContentType().contains("application/json"));
        assertTrue(response.getContentAsString().contains("卡密未激活或已失效"));
    }

    @Test
    void 未激活时百分号编码的start也被拦() throws Exception {
        when(licenseService.isAllowed()).thenReturn(false);
        when(licenseService.status()).thenReturn(statusOf(LicenseState.UNACTIVATED));

        boolean proceed = interceptor.preHandle(
                new MockHttpServletRequest("POST", "/api/boss/%73tart"), response, new Object());

        assertFalse(proceed);
        assertEquals(402, response.getStatus());
    }

    @Test
    void 未激活时带矩阵参数的start也被拦() throws Exception {
        when(licenseService.isAllowed()).thenReturn(false);
        when(licenseService.status()).thenReturn(statusOf(LicenseState.UNACTIVATED));

        boolean proceed = interceptor.preHandle(
                new MockHttpServletRequest("POST", "/api/boss/start;jsessionid=x"),
                response, new Object());

        assertFalse(proceed);
        assertEquals(402, response.getStatus());
    }

    @Test
    void 非投递入口不受门禁影响() throws Exception {
        boolean proceed = interceptor.preHandle(
                new MockHttpServletRequest("GET", "/api/license/status"), response, new Object());

        assertTrue(proceed);
    }

    @Test
    void 已激活时放行() throws Exception {
        when(licenseService.isAllowed()).thenReturn(true);

        boolean proceed = interceptor.preHandle(
                new MockHttpServletRequest("POST", "/api/boss/start"), response, new Object());

        assertTrue(proceed);
        assertEquals(200, response.getStatus());
    }

    @Test
    void 发布构建必须强制校验() {
        assertTrue(LicenseBuild.ENFORCEMENT,
                "发布包不能通过配置关掉卡密校验（LicenseBuild.ENFORCEMENT 必须为 true）");
    }

    private LicenseStatus statusOf(LicenseState state) {
        LicenseStatus status = new LicenseStatus();
        status.setEnabled(true);
        status.setState(state);
        status.setAllowed(false);
        status.setMessage("测试状态");
        return status;
    }
}
