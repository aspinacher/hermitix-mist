package com.hermitix.net;

import io.netty.util.AttributeKey;

// 鉴权上下文（TASK-014：M1 写端点横切鉴权）。
// 
// <p>由 {@link AuthFilter} 在路由分发前解析并挂到 channel 属性；handler 层经
// {@link #current(io.netty.channel.ChannelHandlerContext)} 取用——业务端点不再各自解析
// Authorization 头（M0 ping/logout 的局部解析保留，逐步收敛）。
// 
// <p>双通道（20 §3.1）：
// <ul>
// <li>SESSION：Bearer session.token → user 身份（userId/username/displayName/globalRole）</li>
// <li>API_KEY：Bearer hk_<key> → 只读端点族放行（写端点 1009 拒绝；吊销/过期校验随
// TASK-024 api_key 查询层落地，本期只做形状与读写判定）</li>
// </ul>
// project_id 隔离（01 §5.4）：requiresProject 路由强制 X-Project-Id 头（2001），
// 解析值挂 projectId，域层查询必须携带（M1 端点族开工时逐族启用该标志）。
public final class AuthContext {

    /** 鉴权通道（20 §3.1 错误码字典的双语义）。 */
    public enum Channel {
        SESSION,
        API_KEY
    }

    /** channel 属性键（每连接一个鉴权上下文）。 */
    public static final AttributeKey<AuthContext> ATTR =
            AttributeKey.valueOf("hermitix.authContext");

    /** 会话身份（SessionResolver 返回值；不透明 token 失效时返回 null）。 */
    public record SessionIdentity(long userId, String username, String displayName,
                                  String globalRole) {
    }

    /** Token→会话身份解析（生产实现走 session 表 + user 表；测试可注入桩）。 */
    public interface SessionUserResolver {
        /**
         * @return 身份；Token 不存在/已登出/过期返回 null（调用方按 1004 拒绝）
         */
        SessionIdentity resolve(String token);
    }

    private final Channel channel;
    private final String token;
    private final SessionIdentity identity;
    private final Long projectId;

    AuthContext(Channel channel, String token, SessionIdentity identity, Long projectId) {
        this.channel = channel;
        this.token = token;
        this.identity = identity;
        this.projectId = projectId;
    }

    /** 会话通道上下文（完整身份）。 */
    public static AuthContext session(String token, SessionIdentity identity, Long projectId) {
        return new AuthContext(Channel.SESSION, token, identity, projectId);
    }

    /** 密钥通道上下文（无 user 身份——api_key 只代表受控读权限）。 */
    public static AuthContext apiKey(String token, Long projectId) {
        return new AuthContext(Channel.API_KEY, token, null, projectId);
    }

    public Channel channel() {
        return channel;
    }

    public String token() {
        return token;
    }

    /** 会话身份；api_key 通道为 null（调用方先判 channel）。 */
    public SessionIdentity identity() {
        return identity;
    }

    public Long projectId() {
        return projectId;
    }

    /** handler 侧取用（未鉴权路由不得调用）。 */
    public static AuthContext current(io.netty.channel.ChannelHandlerContext ctx) {
        return ctx.channel().attr(ATTR).get();
    }
}