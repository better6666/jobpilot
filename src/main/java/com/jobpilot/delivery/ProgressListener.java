package com.jobpilot.delivery;

/** 进度回调：消息走日志 + 管理页。实现方只做轻量的事，别在这里摸浏览器 */
public interface ProgressListener {
    void onProgress(String message);

    default void waitingForBrowser(boolean waiting) { }

    default boolean takeBrowserRequest() { return false; }

    default void loginRequired() { }

    default void verificationRequired(String pageUrl) { verificationRequired(pageUrl, false); }

    default void verificationRequired(String pageUrl, boolean afterAction) { }
}
