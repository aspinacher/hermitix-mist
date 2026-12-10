package com.hermitix.storage;

import com.hermitix.config.ConfigLoader;
import com.hermitix.api.HealthService;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.Bucket;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.ListBucketsResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.net.URI;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * RustFS（S3 兼容）客户端装配与自检（M0，TASK-007）。
 *
 * <p>契约（20 TASK-007 卡 + 01 §11.3 类职责表）：AWS SDK v2 S3 初始化
 * （endpoint/ak/sk/bucket 全外置，AK/SK 强制 env 注入不进模板默认）、bucket 存在性自检、
 * 连通结果（up/degraded+latency）可供 Health 聚合（HealthService.ComponentProbe 插槽换绑）。
 * path-style 寻址开启（RustFS/S3 兼容服务必需；虚拟主机样式仅在真实 AWS S3 需要）。
 */
public final class RustFsClient implements BlobStore {

    private static final Logger LOG = Logger.getLogger(RustFsClient.class.getName());

    private final String endpoint;
    private final String bucket;
    private final S3Client s3;

    public RustFsClient(ConfigLoader config) {
        this.endpoint = config.getString("rustfs.endpoint");
        this.bucket = config.getString("rustfs.bucket.assets");
        String ak = config.getString("rustfs.ak");
        this.s3 = S3Client.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.US_EAST_1) // S3 兼容服务 region 任意固定值（RustFS 不校验）
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(ak, config.getString("rustfs.sk"))))
                .serviceConfiguration(cfg -> cfg.pathStyleAccessEnabled(true))
                .build();
        LOG.info("RustFsClient 装配完成: endpoint=" + endpoint + " bucket=" + bucket);
    }

    /** bucket 存在性自检（TASK-007 DoD）。 */
    public boolean bucketExists() {
        try {
            s3.headBucket(HeadBucketRequest.builder().bucket(bucket).build());
            return true;
        } catch (S3Exception ex) {
            if (ex.statusCode() == 404) {
                LOG.warning("bucket 不存在: " + bucket + "（HTTP 404）");
                return false;
            }
            LOG.warning("bucket 自检失败: " + bucket + " HTTP " + ex.statusCode());
            return false;
        } catch (RuntimeException ex) {
            LOG.warning("bucket 自检异常（连接失败?）: " + ex.toString());
            return false;
        }
    }

    /** 探活（Health 聚合插槽位）：连通=up+实测延迟；不可用=degraded（无失败码口径）。 */
    public HealthService.ComponentHealth probe() {
        long t0 = System.nanoTime();
        try {
            s3.headBucket(HeadBucketRequest.builder().bucket(bucket).build());
            return HealthService.ComponentHealth.up((System.nanoTime() - t0) / 1_000_000);
        } catch (RuntimeException ex) {
            LOG.warning("storage 探活失败: " + ex.toString());
            return HealthService.ComponentHealth.degraded();
        }
    }

    /** 列出 bucket（连通性粗验证：能列即通）。 */
    public Optional<String> anyBucketName() {
        try {
            ListBucketsResponse resp = s3.listBuckets();
            List<Bucket> buckets = resp.buckets();
        } catch (RuntimeException ex) {
            LOG.warning("listBuckets 失败: " + ex.toString());
        }
        return Optional.empty();
    }

    public String bucket() {
        return bucket;
    }

    public String endpoint() {
        return endpoint;
    }

    /** 装配期资源（进程退出随 JVM；本客户端无其他持久资源）。 */
    public void close() {
        s3.close();
    }

    // ---------- TASK-018 上传链路对象操作 ----------

    @Override
    public void ensureBucket() {
        if (bucketExists()) {
            return;
        }
        try {
            s3.createBucket(b -> b.bucket(bucket));
            LOG.info("bucket 已创建: " + bucket);
        } catch (S3Exception ex) {
            if (ex.statusCode() == 409) {
                LOG.info("bucket 已存在（并发创建）: " + bucket);
                return;
            }
            throw ex;
        }
    }

    @Override
    public void putObject(String key, byte[] data) {
        s3.putObject(b -> b.bucket(bucket).key(key),
                software.amazon.awssdk.core.sync.RequestBody.fromBytes(data));
    }

    @Override
    public Optional<byte[]> getObject(String key) {
        try {
            return Optional.of(s3.getObjectAsBytes(b -> b.bucket(bucket).key(key)).asByteArray());
        } catch (S3Exception ex) {
            if (ex.statusCode() == 404) {
                return Optional.empty();
            }
            throw ex;
        }
    }

    @Override
    public boolean objectExists(String key) {
        try {
            s3.headObject(b -> b.bucket(bucket).key(key));
            return true;
        } catch (S3Exception ex) {
            if (ex.statusCode() == 404) {
                return false;
            }
            throw ex;
        }
    }

    @Override
    public boolean deleteObject(String key) {
        s3.deleteObject(b -> b.bucket(bucket).key(key));
        return true;
    }

    @Override
    public long statSize(String key) {
        try {
            return s3.headObject(b -> b.bucket(bucket).key(key)).contentLength();
        } catch (S3Exception ex) {
            if (ex.statusCode() == 404) {
                return -1L;
            }
            throw ex;
        }
    }
}