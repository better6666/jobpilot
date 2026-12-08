package com.jobpilot.license;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobpilot.common.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 卡密门禁（路由级）。
 *
 * <p>{@code WebConfig} 把拦截器挂在 {@code /api/**} 上，再由本类判断是否为投递
 * 入口。不能只挂 {@code /api/**}{@code /start}：Spring 的 PathPattern 匹配拦截器
 * 时不解码百分号转义，{@code /api/boss/%73tart} 会直接漏过去（已实测 200）。
 * 所以匹配范围放大到整个 API，路径解码与矩阵参数剥离都在这里做。
 *
 * <p>只拦投递入口；配置读取、激活、健康检查一律放行，保证卡密失效时
 * 用户仍能打开激活页看剩余天数、换卡、解绑。
 */
@Component
@RequiredArgsConstructor
public class LicenseGateInterceptor implements HandlerInterceptor {

    private final LicenseService licenseService;
    private final ObjectMapper objectMapper;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        if (!isDeliveryStart(request)) {
            return true;
        }
        if (licenseService.isAllowed()) {
            return true;
        }
        response.setStatus(HttpStatus.PAYMENT_REQUIRED.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(objectMapper.writeValueAsString(
                ApiResponse.fail("卡密未激活或已失效，请先激活", licenseService.status())));
        return false;
    }

    /**
     * 投递入口判定。URI 先按 UTF-8 解码、再去掉每段里的矩阵参数，
     * 让 {@code %73tart} 与 {@code start;jsessionid=x} 都还原成 {@code start}。
     */
    static boolean isDeliveryStart(HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            path = UriUtils.decode(path, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ignored) {
            // 非法百分号转义容器一般直接 400，这里保留原文继续判断
        }
        path = MATRIX_PARAMS.matcher(path).replaceAll("");
        return path.endsWith("/start");
    }

    private static final java.util.regex.Pattern MATRIX_PARAMS =
            java.util.regex.Pattern.compile(";[^/]*");
}
