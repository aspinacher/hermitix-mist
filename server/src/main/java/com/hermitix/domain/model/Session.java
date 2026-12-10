package com.hermitix.domain.model;

import java.time.LocalDateTime;

/**
 * session 实体（19 §4.2 字段级，M0 登录链路子集）。
 *
 * <p>token=不透明随机串（64 hex，非 JWT）；user_id 有物理 FK（R1：用户禁用删会话）；
 * expire_at 查询层判定有效期（T11 登出/清理边界）。
 */
public final class Session {

    private Long id;
    private String token;
    private Long userId;
    private LocalDateTime expireAt;
    private String clientInfo;
    private LocalDateTime createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public LocalDateTime getExpireAt() {
        return expireAt;
    }

    public void setExpireAt(LocalDateTime expireAt) {
        this.expireAt = expireAt;
    }

    public String getClientInfo() {
        return clientInfo;
    }

    public void setClientInfo(String clientInfo) {
        this.clientInfo = clientInfo;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}