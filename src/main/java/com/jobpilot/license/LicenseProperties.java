package com.jobpilot.license;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 卡密校验配置，对应 application.yaml 的 license.* 段。
 *
 * <p>这里刻意<b>没有</b> {@code enabled} / {@code fail-open} 之类的开关：
 * 它们一旦绑到配置上，就能被命令行、环境变量或外置配置文件覆盖，
 * 等于把授权体系做成一行可关。强制与否由编译期常量
 * {@link LicenseBuild#ENFORCEMENT} 决定。
 */
@Data
@ConfigurationProperties(prefix = "license")
public class LicenseProperties {

    /** 卡密服务端地址，例如 https://jobpilot-license.xxx.workers.dev */
    private String apiBase = "";

    /** 预置卡密（也可在激活页填写，填写后以数据库为准） */
    private String cardKey = "";

    /** 心跳间隔（分钟） */
    private int verifyIntervalMinutes = 10;
}
