package com.jobpilot.browser;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

@Configuration(proxyBeanMethods = false)
class PlatformBrowsers {
    @Bean
    @Primary
    BrowserManager bossBrowser(BrowserManager.BrowserProperties properties) {
        return new BrowserManager(properties, "boss");
    }

    @Bean
    BrowserManager liepinBrowser(BrowserManager.BrowserProperties properties) {
        return new BrowserManager(properties, "liepin");
    }

    @Bean
    BrowserManager zhilianBrowser(BrowserManager.BrowserProperties properties) {
        return new BrowserManager(properties, "zhilian");
    }

    @Bean
    BrowserManager job51Browser(BrowserManager.BrowserProperties properties) {
        return new BrowserManager(properties, "job51");
    }

    @Bean
    BrowserManager lagouBrowser(BrowserManager.BrowserProperties properties) {
        return new BrowserManager(properties, "lagou");
    }

    @Bean
    BrowserManager shixisengBrowser(BrowserManager.BrowserProperties properties) {
        return new BrowserManager(properties, "shixiseng");
    }

    @Bean
    BrowserManager nowcoderBrowser(BrowserManager.BrowserProperties properties) {
        return new BrowserManager(properties, "nowcoder");
    }

    @Bean
    BrowserManager wubaBrowser(BrowserManager.BrowserProperties properties) {
        return new BrowserManager(properties, "wuba");
    }

    @Bean
    BrowserManager yingjieshengBrowser(BrowserManager.BrowserProperties properties) {
        return new BrowserManager(properties, "yingjiesheng");
    }
}
