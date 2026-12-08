package com.jobpilot.license;

import lombok.Data;

import java.time.Instant;

/**
 * 落库的卡密运行时状态（config 表 license 键）。
 */
@Data
public class LicenseRecord {

    private String cardKey;

    private String token;

    private String deviceId;

    /** 最近一次服务端确认有效的时间（仅用于展示，不再作为宽限依据） */
    private Instant lastVerifyOkAt;

    /** 服务端签发的当前时间；仅供展示，判定一律回到签名载荷里取 */
    private Instant serverTime;

    /** 服务端签发的宽限截止时间；仅供展示，判定见 {@link #signedPayload} */
    private Instant graceUntil;

    /**
     * 最近一次成功响应的签名信封原文（base64url JSON）与签名。
     *
     * <p><b>宽限期只认这里</b>：上面那些时间字段落在用户自己机器的 SQLite 里，
     * 想改就改。离线放行前重新验一次签名，改过的载荷验不过，宽限自然拿不到。
     */
    private String signedPayload;

    /** {@link #signedPayload} 的 Ed25519 签名（base64url） */
    private String signedSig;

    private String type;

    private String expiresAt;

    private Long remainingDays;

    private Long quotaTotal;

    private Long quotaRemaining;

    /** 次数卡已用次数，来自 /report 的响应；时长卡恒为 null */
    private Long quotaUsed;
}
