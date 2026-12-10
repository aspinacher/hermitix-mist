package com.hermitix.api;

import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.SystemConfigMapper;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 版本上报服务（M0，TASK-006，20 §4.5 契约）。
 *
 * <p>契约硬口径：**值全部读 system_config 表**（键名登记 01 §11.5：release.current-version/
 * release.min-compatible-version/release.dist-base-url），响应不硬编码版本信息（R4 反硬编码）；
 * checksum 为可选键（release.dist-checksum，缺省不输出）。读配置失败→5001。
 */
public final class VersionService {

    private static final Logger LOG = LoggerFactory.getLogger(VersionService.class);

    public static final String ERR_CONFIG_READ = "5001";

    private final TxTemplate tx;

    public VersionService(TxTemplate tx) {
        this.tx = tx;
    }

    public Map<String, Object> version() {
        return tx.inTx(session -> {
            SystemConfigMapper cfg = session.getMapper(SystemConfigMapper.class);
            Map<String, Object> data = new LinkedHashMap<>();
            try {
                data.put("current_version", require(cfg, "release.current-version"));
                data.put("min_compatible_version", require(cfg, "release.min-compatible-version"));
                data.put("download_url", require(cfg, "release.dist-base-url"));
                String checksum = cfg.selectValue("release.dist-checksum");
                if (checksum != null && !checksum.isBlank()) {
                    data.put("checksum", checksum);
                }
                return data;
            } catch (IllegalStateException ex) {
                throw new AuthService.AuthException(ERR_CONFIG_READ, "版本配置读取失败: " + ex.getMessage());
            }
        });
    }

    private static String require(SystemConfigMapper cfg, String key) {
        String v = cfg.selectValue(key);
        if (v == null || v.isBlank()) {
            throw new IllegalStateException("缺少必填版本配置键: " + key);
        }
        return v;
    }
}