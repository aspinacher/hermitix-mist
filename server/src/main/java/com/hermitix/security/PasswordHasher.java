package com.hermitix.security;

import org.mindrot.jbcrypt.BCrypt;

/**
 * 口令散列器（M0，TASK-005）。
 *
 * <p>选型：BCrypt（jBCrypt，01 §6.2 已定稿）——自适应慢哈希，
 * 强度（log rounds）外置配置，代码不写死（反硬编码 R4）。M1 F1.2 改密链路复用同一器。
 */
public final class PasswordHasher {

    private final int logRounds;

    public PasswordHasher(int logRounds) {
        if (logRounds < 4 || logRounds > 31) {
            throw new IllegalArgumentException("BCrypt logRounds 越界: " + logRounds + "（合法 4~31）");
        }
        this.logRounds = logRounds;
    }

    /** 生成散列（含盐，格式 $2a$）。 */
    public String hash(String plain) {
        return BCrypt.hashpw(plain, BCrypt.gensalt(logRounds));
    }

    /** 校验明文与散列（常数时间比较由 jBCrypt 保证）。 */
    public boolean matches(String plain, String hashed) {
        if (plain == null || hashed == null) {
            return false;
        }
        return BCrypt.checkpw(plain, hashed);
    }
}