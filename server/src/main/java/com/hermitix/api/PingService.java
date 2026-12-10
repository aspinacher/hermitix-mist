package com.hermitix.api;

import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.SessionMapper;
import com.hermitix.domain.model.Session;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 保活服务（M0，TASK-006，20 §4.4 契约）。
 *
 * <p>职责：Bearer Token 校验（1004/1005）→ **每次成功调用顺延 expire_at**（Token 续期）→
 * 返回 server_time/token_expire_at/heartbeat_interval（心跳间隔读配置，反硬编码 R4）。
 * 续期与失败计数的区别：续期是幂等正向操作，走正常提交路径（无回滚冲突）。
 */
public final class PingService {

    private static final Logger LOG = LoggerFactory.getLogger(PingService.class);

    private final TxTemplate tx;
    private final int sessionExpireHours;
    private final int heartbeatInterval;

    public PingService(ConfigLoader config, TxTemplate tx) {
        this.tx = tx;
        this.sessionExpireHours = config.getInt("session.expire-hours");
        this.heartbeatInterval = config.getInt("server.heartbeat-interval");
    }

    /** 成功返回续期后的信封数据；Token 无效/过期抛 AuthException（1004/1005）。 */
    public Map<String, Object> ping(String token) {
        if (token == null || token.isBlank()) {
            throw new AuthService.AuthException(AuthService.ERR_TOKEN_MISSING, "缺少 Bearer Token");
        }
        return tx.inTx(session -> {
            SessionMapper sessions = session.getMapper(SessionMapper.class);
            Session ses = sessions.selectByToken(token);
            if (ses == null) {
                throw new AuthService.AuthException(AuthService.ERR_TOKEN_INVALID, "Token 无效");
            }
            LocalDateTime now = LocalDateTime.now();
            if (ses.getExpireAt().isBefore(now)) {
                throw new AuthService.AuthException(AuthService.ERR_TOKEN_INVALID, "Token 已过期");
            }
            LocalDateTime newExpire = now.plusHours(sessionExpireHours);
            sessions.updateExpireAt(ses.getId(), newExpire);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("server_time", now);
            data.put("token_expire_at", newExpire);
            data.put("heartbeat_interval", heartbeatInterval);
            return data;
        });
    }
}