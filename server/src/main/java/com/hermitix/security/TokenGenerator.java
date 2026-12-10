package com.hermitix.security;

import java.security.SecureRandom;

/**
 * 会话令牌生成器（M0，TASK-005）。
 *
 * <p>不透明随机串（64 hex = 256 bit，19 §4.2 口径：非 JWT、无 payload 可解、
 * 吊销即 DELETE 生效）。SecureRandom 实例每生成一 token（防共享竞态）。
 */
public final class TokenGenerator {

    private static final int BYTES = 32;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private final SecureRandom random;

    public TokenGenerator() {
        this.random = new SecureRandom();
    }

    /** 生成 64 位十六进制 token（uk_token 兜底并发碰撞——碰撞即重试由调用方处理）。 */
    public String nextToken() {
        byte[] raw = new byte[BYTES];
        random.nextBytes(raw);
        char[] out = new char[BYTES * 2];
        for (int i = 0; i < BYTES; i++) {
            out[2 * i] = HEX[(raw[i] >> 4) & 0x0F];
            out[2 * i + 1] = HEX[raw[i] & 0x0F];
        }
        return new String(out);
    }
}