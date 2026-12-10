package com.hermitix.storage;

import java.io.InputStream;
import java.util.Optional;

/**
 * 对象存储抽象（TASK-018 上传链路）：RustFsClient 实现，测试用内存替身。
 *
 * <p>键组织规则（19 §四 file_blob 注释）：最终对象 key = sha256（hash 组织，分段规则外置）；
 * 分块 staging 键 = uploads/{taskId}/{index:05d}。
 */
public interface BlobStore {

    /** bucket 不存在则创建（RustFS 部署自愈；TASK-018 部署前置）。 */
    void ensureBucket();

    /** 写入对象（覆盖语义）。 */
    void putObject(String key, byte[] data);

    /** 读取对象字节（不存在返回 Optional.empty）。 */
    Optional<byte[]> getObject(String key);

    /** 对象是否存在。 */
    boolean objectExists(String key);

    /** 删除对象（不存在也返回 true——幂等）。 */
    boolean deleteObject(String key);

    /** 对象字节数（不存在返回 -1）。 */
    long statSize(String key);

    /** 关闭底层客户端。 */
    default void close() {
    }
}