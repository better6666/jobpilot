package com.jobpilot.system;

import com.jobpilot.license.LicenseGateInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Web 层配置：把卡密门禁挂在投递入口的路由模式上。
 *
 * <p>拦截器挂在 {@code /api/**} 上而不是 {@code /api/**}{@code /start}：
 * Spring 的 PathPattern 匹配时不解码百分号转义，只挂后者会让
 * {@code /api/boss/%73tart} 绕过（已实测）。是否是投递入口由拦截器
 * 对解码后的路径判定，新增平台控制器只要沿用
 * {@code /api/<platform>/start} 就自动被覆盖。
 */
@Configuration
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {

    private final LicenseGateInterceptor licenseGateInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(licenseGateInterceptor)
                .addPathPatterns("/api/**");
    }
}
