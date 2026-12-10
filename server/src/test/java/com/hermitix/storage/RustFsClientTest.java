package com.hermitix.storage;

import com.hermitix.api.HealthService;
import com.hermitix.config.ConfigLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RustFsClient 离线测试（TASK-007）。
 *
 * <p>边界（诚实口径）：RustFS 连通性自检（bucketExists）真实执行须 RustFS 实例——
 * 本机 Docker 按规则 11 不用于服务端部署测试，实例在远端测试机 → 该用例标注「待远端验证」。
 * 本类覆盖可离线验证的部分：① S3 客户端装配不炸（endpoint/credentials/path-style 解析，不发请求）；
 * ② 探活降级路径（指向不可达端口→连接拒绝→degraded，真实网络栈行为，非 mock）。
 */
class RustFsClientTest {

    private static ConfigLoader loadFixture() throws Exception {
        Path p = Files.createTempFile("mist-rustfs", ".yml");
        // 文本块转义层在本工具链有丢失史（第 4 次事故）——一律 string 拼接构造夹具
        String full = Files.readString(Path.of("src/test/resources/fixture-auth-config.yml"));
        full = full.replace("endpoint: http://127.0.0.1:9000",
                "endpoint: http://127.0.0.1:19000");
        Files.writeString(p, full);
        return ConfigLoader.load(p);
    }

    @Test
    @DisplayName("S3 客户端装配：不抛异常（endpoint/凭证解析+path-style 不发请求）")
    void clientConstruction() throws Exception {
        RustFsClient client = new RustFsClient(loadFixture());
        assertEquals("http://127.0.0.1:19000", client.endpoint());
        assertEquals("mist-assets", client.bucket());
        client.close();
    }

    @Test
    @DisplayName("探活降级：不可达 endpoint → degraded（真实连接拒绝，非 mock）")
    void probeDegradedOnUnreachable() throws Exception {
        RustFsClient client = new RustFsClient(loadFixture());
        HealthService.ComponentHealth h = client.probe();
        assertEquals("degraded", h.status(), "19000 端口无监听 → 连接拒绝 → degraded");
        assertNull(h.latencyMs(), "失败路径不产出 lateness");
        assertFalse(client.bucketExists(), "不可达时 bucket 自检为 false");
        client.close();
    }
}