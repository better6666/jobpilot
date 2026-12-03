package com.jobpilot.zhilian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobpilot.delivery.PlatformOptions;
import org.springframework.stereotype.Component;

/**
 * 智联筛选项码表（城市）。
 * <p>
 * 城市使用智联公开选择器的地区码，例如北京 530、苏州 639、济源 10044。
 * <p>
 * 薪资没有码表：智联的 sl 参数吃原始金额区间，见
 * {@link ZhilianSearchUrl#salaryRange}。
 */
@Component
public class ZhilianOptions extends PlatformOptions {

    public ZhilianOptions(ObjectMapper objectMapper) {
        super("zhilian-options.json", objectMapper);
    }
}
