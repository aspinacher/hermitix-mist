package com.hermitix.net;

import com.hermitix.config.ConfigLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.jmdns.JmDNS;
import javax.jmdns.ServiceInfo;
import java.util.HashMap;
import java.util.Map;

/**
 * mDNS 服务注册器（M0，TASK-008）。
 *
 * <p>契约（01 §5.3.1/§6.3 要点 1）：启动时经 JmDNS 注册 `_hermitix._tcp.local.`，
 * 端口与 TXT 记录（实例名、版本）来自配置；进程退出（含 kill 钩子）时注销。
 * 服务名 `_hermitix._tcp` 为协议约定**代码常量**（双端字面一致，不配置化）——
 * 常量单源在 ConfigLoader.MDNS_SERVICE_TYPE，本类拼 .local. 后缀成 JmDNS 类型。
 *
 * <p>降级路径纪律：注册失败不阻断服务端启动——register() 返回布尔，
 * 调用方（MistServer）告警后续航；mDNS 不可达时自动发现失效但直连可用（§6.3 要点 4）。
 */
public final class MdnsRegistrar {

    private static final Logger LOG = LoggerFactory.getLogger(MdnsRegistrar.class);

    /** JmDNS 服务类型 = 协议常量 + .local. 后缀（服务名不配置化，§6.3 要点 5）。 */
    public static String serviceType() {
        return ConfigLoader.MDNS_SERVICE_TYPE + ".local.";
    }

    private final String instanceName;
    private final String version;
    private final int port;

    private JmDNS jmdns;
    private ServiceInfo serviceInfo;

    public MdnsRegistrar(ConfigLoader config) {
        this.instanceName = config.getString("mdns.txt.instance");
        this.version = config.getString("release.current-version");
        this.port = config.getInt("server.port");
    }

    /**
     * 注册服务（启动调用）。
     *
     * @return true=注册成功；false=注册失败（调用方告警降级，不抛异常阻断启动）
     */
    public boolean register() {
        try {
            jmdns = JmDNS.create();
            Map<String, String> txt = new HashMap<>();
            txt.put("instance", instanceName);
            txt.put("version", version);
            serviceInfo = ServiceInfo.create(serviceType(), instanceName, port, 0, 0, txt);
            jmdns.registerService(serviceInfo);
            LOG.info("mDNS 注册成功: {}:{} instance={} version={}", serviceType(), port, instanceName, version);
            return true;
        } catch (Exception ex) {
            // 含 checked IOException（无可用网络接口）与 RuntimeException；统一降级不抛
            LOG.warn("mDNS 注册失败（降级：自动发现不可用，直连不受影响）: {}", ex.toString());
            cleanupQuietly();
            return false;
        }
    }

    /** 注销服务（退出/kill 钩子调用；幂等——未注册或已注销时空转）。 */
    public void unregister() {
        try {
            if (jmdns != null && serviceInfo != null) {
                jmdns.unregisterService(serviceInfo);
                LOG.info("mDNS 注销完成: {}:{}", serviceType(), port);
            }
        } catch (Exception ex) {
            LOG.warn("mDNS 注销异常（忽略，进程即将退出）: {}", ex.toString());
        } finally {
            cleanupQuietly();
        }
    }

    private void cleanupQuietly() {
        try {
            if (jmdns != null) {
                jmdns.close();
            }
        } catch (Exception ex) {
            LOG.warn("mDNS 关闭异常（忽略）: {}", ex.toString());
        } finally {
            jmdns = null;
            serviceInfo = null;
        }
    }

    /** 当前是否已注册（启动自检/健康探针可复用）。 */
    public boolean isRegistered() {
        return serviceInfo != null && jmdns != null;
    }

    public int port() {
        return port;
    }

    public String instanceName() {
        return instanceName;
    }
}