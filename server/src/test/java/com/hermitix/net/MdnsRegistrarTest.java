package com.hermitix.net;

import com.hermitix.config.ConfigLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MdnsRegistrar 契约测试（TASK-008）。
 *
 * <p>覆盖范围（诚实边界）：① 服务类型常量 = 协议约定（_hermitix._tcp.local.，不配置化）；
 * ② 注册生命周期契约——register() 返回布尔不抛异常（成功 true/无网络接口 false 均为合法终态），
 * unregister() 幂等不抛异常；③ 真实 JmDNS 组播注册的成功路径依赖运行环境组播可达性，
 * 随 TASK-010 远端机实证（规则 11 纪律：不在本机 Docker 凑合，组播实证同机同律）。
 */
class MdnsRegistrarTest {

    private static ConfigLoader loadFixture() throws Exception {
        String full = Files.readString(Path.of("src/test/resources/fixture-auth-config.yml"));
        Path p = Files.createTempFile("mist-mdns", ".yml");
        Files.writeString(p, full);
        return ConfigLoader.load(p);
    }

    @Test
    @DisplayName("服务类型常量：协议约定 _hermitix._tcp.local.（不配置化）")
    void serviceTypeConstant() {
        assertEquals("_hermitix._tcp.local.", MdnsRegistrar.serviceType());
    }

    @Test
    @DisplayName("注册契约：register() 不抛异常；unregister() 幂等不抛异常")
    void lifecycleContract() throws Exception {
        ConfigLoader cfg = loadFixture();
        MdnsRegistrar mdns = new MdnsRegistrar(cfg);
        // 注册：本环境若无组播可达接口则为 false（降级合法终态），有则 true——两种都不抛异常
        boolean ok = mdns.register();
        // 端口/TXT 来自配置（非默认猜测）
        assertEquals(cfg.getInt("server.port"), mdns.port());
        assertNotNull(mdns.instanceName());
        // 注销幂等：注册过/未注册过两次调用均不抛异常
        mdns.unregister();
        mdns.unregister();
        // 注册后再注销（覆盖 register→unregister→unregister 序列）
        mdns.register();
        mdns.unregister();
        assertFalse(mdns.isRegistered(), "注销后不再处于已注册态");
        // 记录本环境注册结果供人工判读（不强制断言真值）
        System.out.println("[mdns] register result this-env: " + ok);
    }
}