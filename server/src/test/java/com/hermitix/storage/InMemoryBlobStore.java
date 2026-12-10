package com.hermitix.storage;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 内存 BlobStore 测试替身（TASK-018 单测；不落盘、不走网络）。
 *
 * <p>与 RustFsClient 同接口：put/get/exists/delete/statSize + ensureBucket 幂等。
 * 供 UploadServiceTest 在不依赖 RustFS 的环境下验证秒传/分块/合并/校验全链路。
 */
public final class InMemoryBlobStore implements BlobStore {

    private final Map<String, byte[]> objects = new LinkedHashMap<>();
    private int ensureCalls;

    @Override
    public void ensureBucket() {
        ensureCalls++;
    }

    @Override
    public void putObject(String key, byte[] data) {
        objects.put(key, data == null ? new byte[0] : data.clone());
    }

    @Override
    public java.util.Optional<byte[]> getObject(String key) {
        byte[] v = objects.get(key);
        return v == null ? java.util.Optional.empty() : java.util.Optional.of(v.clone());
    }

    @Override
    public boolean objectExists(String key) {
        return objects.containsKey(key);
    }

    @Override
    public boolean deleteObject(String key) {
        return objects.remove(key) != null;
    }

    @Override
    public long statSize(String key) {
        byte[] v = objects.get(key);
        return v == null ? -1L : v.length;
    }

    public int ensureCalls() {
        return ensureCalls;
    }

    public int size() {
        return objects.size();
    }
}