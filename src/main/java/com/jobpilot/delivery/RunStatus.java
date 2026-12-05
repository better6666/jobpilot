package com.jobpilot.delivery;

import lombok.Data;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 跑批状态。管理页每 3 秒轮询一次，字段名和前端是对好的，别改。
 */
@Data
public class RunStatus {

    public enum RunState {
        IDLE, RUNNING, STOPPING, FINISHED
    }

    private volatile RunState state = RunState.IDLE;
    private String message = "";
    /** 平台展示名，管理页标题用 */
    private String platform = "";
    private String currentKeyword = "";
    private String currentCity = "";
    private int keywordIndex;
    private int totalKeywords;
    private boolean dryRun;
    private volatile boolean loggedIn;
    private volatile boolean waitingForBrowser;
    private volatile boolean waitingForVerificationConfirmation;
    private int scanned;
    private int delivered;
    private int filtered;
    private int failed;
    private int previewed;
    private int skipped;
    private String startedAt;
    private String finishedAt;
    /** 本平台今日已投数（额度按平台各算一份，不跨平台共用） */
    private int quotaUsed;
    /** 每平台每日额度；<=0 表示不限（自用模式或后台配成不限） */
    private int quotaLimit;
    private final List<String> logs = Collections.synchronizedList(new ArrayList<>());

    public static RunStatus idle() {
        RunStatus status = new RunStatus();
        status.setMessage("空闲");
        return status;
    }

    public static RunStatus running(int totalKeywords, boolean dryRun, String platform) {
        RunStatus status = new RunStatus();
        status.setState(RunState.RUNNING);
        status.setMessage("运行中");
        status.setTotalKeywords(totalKeywords);
        status.setDryRun(dryRun);
        status.setPlatform(platform);
        status.setStartedAt(Instant.now().toString());
        return status;
    }
}
