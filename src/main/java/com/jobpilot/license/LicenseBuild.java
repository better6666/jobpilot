package com.jobpilot.license;

/**
 * 发布构建的卡密硬开关。
 *
 * <p><b>刻意做成编译期常量。</b>卡密校验不能由 application.yaml / 环境变量 /
 * 命令行属性关掉——否则在 JobPilot.cfg 里加一行 {@code -Dlicense.enabled=false}
 * 就能白嫖整套软件（已实测）。本地自用调试请直接把这个常量改成 {@code false}
 * 并重新编译，发布产物永远为 {@code true}。
 */
public final class LicenseBuild {

    /** true = 强制卡密校验。发布包必须保持 true。 */
    public static final boolean ENFORCEMENT = true;

    private LicenseBuild() {
    }
}
