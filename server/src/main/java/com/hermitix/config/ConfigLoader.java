package com.hermitix.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.function.Function;
import java.util.List;
import java.util.Map;

/**
 * 配置装载器（M0，TASK-001）。
 *
 * 口径（01 §11.5 + 反硬编码规则）：
 * - 全部配置键名外部化，值只来自 application.yml 或环境变量覆盖（env 占位符语法 ${VAR:默认展示值}）；
 * - 缺必填项启动显式失败（不兜底默认，错误信息指明缺失键名与候选来源）；
 * - 服务名 _hermitix._tcp 为协议约定代码常量，不配置化（01 §6.3 要点 5）。
 */
public final class ConfigLoader {

    /** mDNS 服务名：协议约定常量（双端字面一致），不配置化。 */
    public static final String MDNS_SERVICE_TYPE = "_hermitix._tcp";

    private static final Logger LOG = LoggerFactory.getLogger(ConfigLoader.class);

    /** M0 必填键名清单（01 §11.5 登记域全量；凭证类经 env 注入亦属必填）。 */
    private static final List<String> REQUIRED_KEYS = List.of(
            "server.host",
            "server.port",
            "server.heartbeat-interval",
            "mdns.txt.instance",
            "lock.expire-hours",
            "upload.chunk-size",
            "upload.max-file-size",
            "upload.task-expire-hours",
            "upload.temp-dir",
            "export.batch-size",
            "export.output-dir",
            "session.expire-hours",
            "session.token-algorithm",
            "auth.login.max-attempts",
            "auth.login.lock-minutes",
            "auth.password.min-length",
            "mysql.url",
            "mysql.user",
            "mysql.password",
            "rustfs.endpoint",
            "rustfs.ak",
            "rustfs.sk",
            "rustfs.bucket.assets",
            "release.current-version",
            "release.min-compatible-version",
            "release.dist-base-url",
            "backup.daily-cron",
            "backup.retention",
            "backup.binlog-retention"
    );

    private final Map<String, String> flat;

    private ConfigLoader(Map<String, String> flat) {
        this.flat = flat;
    }

    /**
     * 从指定 yml 文件装载配置。
     *
     * @param ymlPath application.yml 路径
     * @return 已校验（必填项齐备）的配置装载器
     * @throws ConfigException 文件缺失/解析失败/必填项缺失（启动显式失败）
     */
    public static ConfigLoader load(Path ymlPath) {
        if (!Files.isRegularFile(ymlPath)) {
            throw new ConfigException("配置文件不存在: " + ymlPath + "（路径经 --config 或默认 config/application.yml 提供）");
        }
        final Map<String, String> flat;
        try (InputStream in = Files.newInputStream(ymlPath)) {
            Yaml yaml = new Yaml();
            Object root = yaml.load(in);
            if (root == null) {
                throw new ConfigException("配置文件为空: " + ymlPath);
            }
            if (!(root instanceof Map<?, ?>))
                throw new ConfigException("配置文件根节点必须是映射: " + ymlPath);
                
            flat = new LinkedHashMap<>();
            flatten("", (Map<?, ?>) root, flat);
            resolvePlaceholders(flat, System::getenv);
        } catch (IOException e) {
            throw new ConfigException("配置文件读取失败: " + ymlPath + " -> " + e.getMessage(), e);
        } catch (RuntimeException e) {
            if (e instanceof ConfigException ce) throw ce;
            throw new ConfigException("配置文件解析失败: " + ymlPath + " -> " + e.getMessage(), e);
        }
        validate(flat, ymlPath);
        LOG.info("配置装载成功: {} （键数 {}，含占位符 env 覆盖语法）", ymlPath, flat.size());
        return new ConfigLoader(flat);
    }

    private static void flatten(String prefix, Map<?, ?> node, Map<String, String> out) {
        for (Map.Entry<?, ?> e : node.entrySet()) {
            String key = prefix.isEmpty() ? String.valueOf(e.getKey()) : prefix + "." + e.getKey();
            Object v = e.getValue();
            if (v instanceof Map<?, ?> sub) {
                flatten(key, sub, out);
            } else if (v != null) {
                out.put(key, String.valueOf(v));
            }
        }
    }

    /**
     * 占位符求值（application.yml 的 ${VAR:默认值} 语法，env 优先）：
     * - 整个值为占位符时：env 命中取 env，未命中取模板内默认值（可为空串）；
     * - 凭证类键（mysql.password / rustfs.ak / rustfs.sk）默认值为空，未注入 env 即求值为空 -> 必填校验显式失败；
     * - 非整值占位（混合文本）不在 M0 范围，出现即使原样保留并告警。
     */
    static void resolvePlaceholders(Map<String, String> flat, Function<String, String> env) {
        for (Map.Entry<String, String> e : flat.entrySet()) {
            String raw = e.getValue();
            if (raw == null || raw.isEmpty()) continue;
            if (raw.startsWith("${") && raw.endsWith("}")) {
                String body = raw.substring(2, raw.length() - 1);
                int c = body.indexOf(':');
                String var = c >= 0 ? body.substring(0, c) : body;
                String def = c >= 0 ? body.substring(c + 1) : "";
                String envVal = env.apply(var);
                if (envVal != null) {
                    e.setValue(envVal);
                } else {
                    if (!def.isEmpty()) LOG.debug("配置 {} 未设 env {}，取模板默认值", e.getKey(), var);
                    e.setValue(def);
                }
            } else if (raw.contains("${")) {
                LOG.warn("配置 {} 的值含非整值占位符（M0 不支持混合求值，按原样保留）: {}", e.getKey(), raw);
            }
        }
    }

    private static void validate(Map<String, String> flat, Path src) {
        StringBuilder missing = new StringBuilder();
        for (String k : REQUIRED_KEYS) {
            String v = flat.get(k);
            if (v == null || v.isBlank()) {
                if (!missing.isEmpty()) missing.append(", ");
                missing.append(k);
            }
        }
        if (!missing.isEmpty()) {
            throw new ConfigException("必填配置缺失（启动显式失败，不兜底默认）: " + missing
                    + "（来源: " + src + " 或对应环境变量；凭证类 mysql.password/rustfs.ak/rustfs.sk 仅经 env 注入）");
        }
    }

    /** 按平坦键名取字符串值（调用方负责类型转换与范围校验）。 */
    public String getString(String key) {
        String v = flat.get(key);
        if (v == null) {
            throw new ConfigException("配置键不存在: " + key);
        }
        return v;
    }

    public int getInt(String key) {
        try {
            return Integer.parseInt(getString(key).trim());
        } catch (NumberFormatException e) {
            throw new ConfigException("配置键非整数: " + key + " = " + getString(key), e);
        }
    }
    /**
     * 取整数配置（缺省值版——键缺失或非法时回落，不抛异常）。
     *
     * <p>用于「保留期/调度间隔」这类外置参数：未配置时按缺省口径运行，
     * 不因配置缺失导致启动失败。
     */
    public int getInt(String key, int fallback) {
        try {
            String raw = getString(key);
            if (raw == null || raw.isBlank()) {
                return fallback;
            }
            return Integer.parseInt(raw.trim());
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    public long getLong(String key) {
        try {
            return Long.parseLong(getString(key).trim());
        } catch (NumberFormatException e) {
            throw new ConfigException("配置键非长整数: " + key + " = " + getString(key), e);
        }
    }

    /** 解析 ${VAR:default} 占位符中的 env 变量名（供启动日志提示覆盖来源，不在代码内求值默认业务值）。 */
    public static String placeholderVar(String raw) {
        if (raw == null) return null;
        int s = raw.indexOf("${");
        if (s < 0) return null;
        int e = raw.indexOf('}', s);
        if (e < 0) return null;
        String body = raw.substring(s + 2, e);
        int c = body.indexOf(':');
        return c >= 0 ? body.substring(0, c) : body;
    }

    /** 配置异常：携带可读的缺失/错误键名，启动即失败。 */
    public static final class ConfigException extends RuntimeException {
        public ConfigException(String msg) { super(msg); }
        public ConfigException(String msg, Throwable cause) { super(msg, cause); }
    }
}