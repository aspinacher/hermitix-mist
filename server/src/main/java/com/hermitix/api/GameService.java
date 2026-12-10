package com.hermitix.api;

import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.ApiKeyMapper;
import com.hermitix.domain.mapper.GameMapper;
import com.hermitix.domain.model.ApiKey;
import com.hermitix.domain.model.Game;
import com.hermitix.net.AuthContext;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 游戏接入领域服务（TASK-024，M2 F2.7/M6 F6.9；20 §5.5）。
 *
 * <p>game 1:1 绑定项目（R23，uk_game_code/uk_game_project 双唯一）；api_key 明文
 * 仅签发/轮换响应返回一次（SHA-256 散列落库，uk 碰撞即拒签）；轮换=旧密钥即时吊销+新签；
 * 吊销即时生效（A7 status+expire_at 查询层双判定）。全族系统管理员（1006）；写审计。
 * <p>错误码：1006 / 2001 / 3001 业务（game_code 占用等）/ 4005 用户 / 4007 游戏不存在。
 */
public final class GameService {

    private static final Logger LOG = LoggerFactory.getLogger(GameService.class);

    public static final String ERR_FORBIDDEN = "1006";
    public static final String ERR_BAD_REQUEST = "2001";
    public static final String ERR_BUSINESS = "3001";
    public static final String ERR_GAME_NOT_FOUND = "4007";

    private static final SecureRandom RNG = new SecureRandom();

    public static final class GameException extends RuntimeException {
        private final String code;

        public GameException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private final TxTemplate tx;
    private final Supplier<AuthService.AuditRecorder> auditRecorder;

    public GameService(TxTemplate tx, Supplier<AuthService.AuditRecorder> auditRecorder) {
        this.tx = tx;
        this.auditRecorder = auditRecorder;
    }

    // ---------------- game 管理 ----------------

    public Map<String, Object> createGame(AuthContext ctx, String gameCode, String name,
                                          long projectId, String remark) {
        requireSysAdmin(ctx);
        if (gameCode == null || gameCode.isBlank() || name == null || name.isBlank()) {
            throw new GameException(ERR_BAD_REQUEST, "game_code/name 必填");
        }
        return tx.inTx(session -> {
            GameMapper games = session.getMapper(GameMapper.class);
            if (games.selectByCode(gameCode.trim()) != null) {
                throw new GameException(ERR_BUSINESS, "game_code 已被占用: " + gameCode.trim());
            }
            if (games.selectByProject(projectId) != null) {
                throw new GameException(ERR_BUSINESS, "该项目已绑定游戏（1:1，R23）");
            }
            if (session.getMapper(com.hermitix.domain.mapper.ProjectMapper.class)
                    .selectById(projectId) == null) {
                throw new GameException(ERR_BUSINESS, "目标项目不存在");
            }
            Game g = new Game();
            g.setGameCode(gameCode.trim());
            g.setName(name.trim());
            g.setProjectId(projectId);
            g.setStatus("ACTIVE");
            g.setRemark(remark == null ? null : remark.trim());
            g.setCreatedBy(ctx.identity().userId());
            games.insert(g);
            auditRecorder.get().record(session, ctx.identity().userId(), "GAME_CREATE", "GAME",
                    g.getId(),
                    projectId, "code=" + g.getGameCode());
            return gameRow(g);
        });
    }

    public Map<String, Object> listGames(AuthContext ctx) {
        requireSysAdmin(ctx);
        return tx.inTx(session -> {
            List<Game> rows = session.getMapper(GameMapper.class).selectAll();
            List<Map<String, Object>> items = new ArrayList<>();
            for (Game g : rows) {
                Map<String, Object> m = gameRow(g);
                m.put("api_key_count", session.getMapper(ApiKeyMapper.class)
                        .selectByGame(g.getId()).size());
                items.add(m);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("list", items);
            data.put("total", items.size());
            return data;
        });
    }

    // ---------------- api_key 生命周期 ----------------

    /** 签发密钥（明文仅本响应返回一次）。 */
    public Map<String, Object> issueKey(AuthContext ctx, long gameId, String remark,
                                        LocalDateTime expireAt) {
        requireSysAdmin(ctx);
        return tx.inTx(session -> {
            Game g = requireGame(session, gameId);
            String plain = generatePlain();
            ApiKey k = new ApiKey();
            k.setGameId(g.getId());
            k.setKeyHash(sha256Hex(plain));
            k.setKeyPrefix(plain.substring(0, 8));
            k.setStatus("ACTIVE");
            k.setExpireAt(expireAt);
            k.setRemark(remark);
            k.setCreatedBy(ctx.identity().userId());
            session.getMapper(ApiKeyMapper.class).insert(k);
            auditRecorder.get().record(session, ctx.identity().userId(), "API_KEY_ISSUE", "GAME",
                    g.getId(),
                    g.getProjectId(), "key_id=" + k.getId() + " prefix=" + k.getKeyPrefix());
            return keyOut(k, plain);
        });
    }

    /** 轮换：旧密钥即时吊销 + 新签（一次响应返回新明文）。 */
    public Map<String, Object> rotateKey(AuthContext ctx, long keyId) {
        requireSysAdmin(ctx);
        return tx.inTx(session -> {
            ApiKey old = session.getMapper(ApiKeyMapper.class).selectById(keyId);
            if (old == null) {
                throw new GameException(ERR_GAME_NOT_FOUND, "密钥不存在: " + keyId);
            }
            if (session.getMapper(ApiKeyMapper.class).revokeForRotate(keyId) == 0) {
                throw new GameException(ERR_BUSINESS, "密钥已吊销，不可轮换（请直接签发新密钥）");
            }
            Game g = requireGame(session, old.getGameId());
            String plain = generatePlain();
            ApiKey k = new ApiKey();
            k.setGameId(g.getId());
            k.setKeyHash(sha256Hex(plain));
            k.setKeyPrefix(plain.substring(0, 8));
            k.setStatus("ACTIVE");
            k.setExpireAt(old.getExpireAt());
            k.setRemark("rotate-of-" + old.getId() + (old.getRemark() == null ? "" : " " + old.getRemark()));
            k.setCreatedBy(ctx.identity().userId());
            session.getMapper(ApiKeyMapper.class).insert(k);
            auditRecorder.get().record(session, ctx.identity().userId(), "API_KEY_ROTATE", "GAME",
                    g.getId(),
                    g.getProjectId(), "old=" + keyId + " new=" + k.getId());
            return keyOut(k, plain);
        });
    }

    public Map<String, Object> listKeys(AuthContext ctx, long gameId) {
        requireSysAdmin(ctx);
        return tx.inTx(session -> {
            requireGame(session, gameId);
            List<ApiKey> rows = session.getMapper(ApiKeyMapper.class).selectByGame(gameId);
            List<Map<String, Object>> items = new ArrayList<>();
            for (ApiKey k : rows) {
                items.add(keyListRow(k));
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("game_id", gameId);
            data.put("list", items);
            data.put("total", items.size());
            return data;
        });
    }

    public Map<String, Object> revokeKey(AuthContext ctx, long keyId) {
        requireSysAdmin(ctx);
        return tx.inTx(session -> {
            ApiKey k = session.getMapper(ApiKeyMapper.class).selectById(keyId);
            if (k == null) {
                throw new GameException(ERR_GAME_NOT_FOUND, "密钥不存在: " + keyId);
            }
            if (session.getMapper(ApiKeyMapper.class).revoke(keyId) == 0) {
                throw new GameException(ERR_BUSINESS, "密钥已是吊销状态");
            }
            Game g = requireGame(session, k.getGameId());
            auditRecorder.get().record(session, ctx.identity().userId(), "API_KEY_REVOKE", "GAME",
                    g.getId(),
                    g.getProjectId(), "key_id=" + keyId + " prefix=" + k.getKeyPrefix());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("key_id", keyId);
            out.put("status", "REVOKED");
            out.put("revoked_at", LocalDateTime.now());
            return out;
        });
    }

    // ---------------- 工具 ----------------

    private static void requireSysAdmin(AuthContext ctx) {
        if (!"SYS_ADMIN".equals(ctx.identity().globalRole())) {
            throw new GameException(ERR_FORBIDDEN, "需系统管理员");
        }
    }

    private static Game requireGame(SqlSession session, long gameId) {
        Game g = session.getMapper(GameMapper.class).selectById(gameId);
        if (g == null) {
            throw new GameException(ERR_GAME_NOT_FOUND, "游戏不存在: " + gameId);
        }
        return g;
    }

    /** 明文形如 hk_<32hex>（SecureRandom；20 §3.1/§5.5）。 */
    private static String generatePlain() {
        byte[] b = new byte[16];
        RNG.nextBytes(b);
        return "hk_" + HexFormat.of().formatHex(b);
    }

    private static String sha256Hex(String plain) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(plain.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Object> gameRow(Game g) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", g.getId());
        m.put("game_code", g.getGameCode());
        m.put("name", g.getName());
        m.put("project_id", g.getProjectId());
        m.put("status", g.getStatus());
        m.put("remark", g.getRemark() == null ? "" : g.getRemark());
        m.put("created_at", g.getCreatedAt());
        return m;
    }

    /** 签发/轮换响应：明文唯一一次返回 + 前缀/状态元数据。 */
    private static Map<String, Object> keyOut(ApiKey k, String plain) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key_id", k.getId());
        m.put("game_id", k.getGameId());
        m.put("key_prefix", k.getKeyPrefix());
        m.put("api_key", plain);
        m.put("status", k.getStatus());
        m.put("expire_at", k.getExpireAt());
        m.put("notice", "明文仅此响应返回一次，请妥善保存");
        return m;
    }

    private static Map<String, Object> keyListRow(ApiKey k) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key_id", k.getId());
        m.put("key_prefix", k.getKeyPrefix());
        m.put("status", k.getStatus());
        m.put("expire_at", k.getExpireAt());
        m.put("last_used_at", k.getLastUsedAt());
        m.put("created_at", k.getCreatedAt());
        m.put("revoked_at", k.getRevokedAt());
        return m;
    }
}