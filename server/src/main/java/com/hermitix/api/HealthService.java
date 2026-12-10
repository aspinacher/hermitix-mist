package com.hermitix.api;

import com.hermitix.domain.TxTemplate;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 健康探活服务（M0，TASK-006，20 §4.6 契约）。
 *
 * <p>契约硬口径：无失败码——组件异常以 status=degraded + 组件 status 表达；
 * 聚合 MySQL（SELECT 1 探活+延迟实测）与 RustFS（StorageProbe 插槽）。
 * M0：RustFS 探针未接线（TASK-007），按「未就绪=degraded」上报且 latency_ms=null（未测），
 * 接入真实探针后由 ApiRouting 换绑，契约结构不变。
 */
public final class HealthService {

    private static final Logger LOG = LoggerFactory.getLogger(HealthService.class);

    /** 组件探活结果（status 字典码 up/degraded；latency 空=未测）。 */
    public record ComponentHealth(String status, Long latencyMs) {
        public static ComponentHealth up(long latencyMs) {
            return new ComponentHealth("up", latencyMs);
        }

        public static ComponentHealth degraded() {
            return new ComponentHealth("degraded", null);
        }

        public boolean isUp() {
            return "up".equals(status);
        }
    }

    /** 组件探针插槽（mysql 内建；storage 可换绑——TASK-007 接入真实 RustFS 探针）。 */
    public interface ComponentProbe {
        ComponentHealth probe() throws Exception;
    }

    private final TxTemplate tx;
    private final ComponentProbe storageProbe;

    public HealthService(TxTemplate tx, ComponentProbe storageProbe) {
        this.tx = tx;
        this.storageProbe = storageProbe;
    }

    public Map<String, Object> health() {
        Map<String, Object> data = new LinkedHashMap<>();
        ComponentHealth mysql = probeMysql();
        ComponentHealth storage = probeStorage();
        data.put("status", (mysql.isUp() && storage.isUp()) ? "up" : "degraded");
        Map<String, Object> components = new LinkedHashMap<>();
        components.put("mysql", componentJson(mysql));
        components.put("storage", componentJson(storage));
        data.put("components", components);
        data.put("server_time", LocalDateTime.now());
        return data;
    }

    private ComponentHealth probeMysql() {
        long t0 = System.nanoTime();
        try {
            tx.inTxVoid(session -> {
                try {
                    try (Statement st = session.getConnection().createStatement()) {
                        st.execute("SELECT 1");
                    }
                } catch (java.sql.SQLException sqle) {
                    throw new IllegalStateException(sqle);
                }
            });
            return ComponentHealth.up((System.nanoTime() - t0) / 1_000_000);
        } catch (RuntimeException ex) {
            LOG.warn("health: MySQL 探活失败: {}", ex.toString());
            return ComponentHealth.degraded();
        }
    }

    private ComponentHealth probeStorage() {
        try {
            return storageProbe.probe();
        } catch (Exception ex) {
            LOG.warn("health: storage 探活失败: {}", ex.toString());
            return ComponentHealth.degraded();
        }
    }

    private static Map<String, Object> componentJson(ComponentHealth h) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", h.status());
        m.put("latency_ms", h.latencyMs() == null ? null : h.latencyMs());
        return m;
    }


}