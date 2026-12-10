package com.hermitix.api;

import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.AssetMapper;
import com.hermitix.domain.mapper.AssetVersionMapper;
import com.hermitix.domain.mapper.CategoryMapper;
import com.hermitix.domain.mapper.FileBlobMapper;
import com.hermitix.domain.mapper.ProjectMapper;
import com.hermitix.domain.mapper.UploadTaskMapper;
import com.hermitix.domain.model.Asset;
import com.hermitix.domain.model.AssetVersion;
import com.hermitix.domain.model.FileBlob;
import com.hermitix.domain.model.UploadTask;
import com.hermitix.net.AuthContext;
import com.hermitix.storage.BlobStore;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 上传链路领域服务（TASK-018，M3 F3.1；20 §5.3 上传端点）。
 *
 * <p>流程：initiate 预检（哈希命中→秒传；否则建 upload_task）→ putChunk 分块（位图按位 OR 幂等）→
 * getTask 续传位图 → complete（合并+SHA-256 校验+建素材/版本+ref_count+1，单事务）。
 *
 * <p>键组织（19 §四 file_blob 注释）：最终对象 key=sha256；staging 键=uploads/{taskId}/{index:05d}。
 * 合并为服务端拼接（RustFS 无 compose；分块大小/上限外置配置）——大文件性能优化留 M5。
 *
 * <p>错误码：2001 参数缺失/校验失败 / 3001 业务违反（缺块/哈希不符/任务状态）/
 * 3004 名称占用（同项目同目录，含回收站）/ 4002 项目或素材不存在 / 4006 任务不存在 / 1006 无权限。
 */
public final class UploadService {

    private static final Logger LOG = LoggerFactory.getLogger(UploadService.class);

    public static final String ERR_BAD_REQUEST = "2001";
    public static final String ERR_BUSINESS = "3001";
    public static final String ERR_NAME_TAKEN = "3004";
    public static final String ERR_ASSET_NOT_FOUND = "4002";
    public static final String ERR_TASK_NOT_FOUND = "4006";

    public static final class UploadException extends RuntimeException {
        private final String code;

        public UploadException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private final TxTemplate tx;
    private final ProjectAuthz authz;
    private final BlobStore store;
    private final int chunkBytes;
    private final long maxBytes;
    private final int taskExpireHours;
    private final Supplier<AuthService.AuditRecorder> auditRecorder;

    public UploadService(TxTemplate tx, ProjectAuthz authz, BlobStore store,
                        ConfigLoader config,
                        Supplier<AuthService.AuditRecorder> auditRecorder) {
        this.tx = tx;
        this.authz = authz;
        this.store = store;
        // upload.* 为 ConfigLoader REQUIRED_KEYS（缺必填启动显式失败，不兜底默认）
        this.chunkBytes = config.getInt("upload.chunk-size");
        this.maxBytes = config.getLong("upload.max-file-size");
        this.taskExpireHours = config.getInt("upload.task-expire-hours");
        this.auditRecorder = auditRecorder;
    }

    // ---------------- initiate（预检/秒传/建任务） ----------------

    /**
     * 发起上传。哈希命中 file_blob → 秒传（直接建素材+版本）；否则建 upload_task 返回分块参数。
     *
     * @param name   素材名（uk_asset：同项目同目录唯一，含回收站）
     * @param sha256 目标文件 sha256 十六进制（64 字符）
     * @param size   文件总字节数
     */
    public Map<String, Object> initiate(AuthContext ctx, long projectId, long categoryId,
                                        String name, String sha256, long size) {
        authz.requireMemberOrSysAdmin(ctx, projectId);
        if (name == null || name.isBlank()) {
            throw new UploadException(ERR_BAD_REQUEST, "素材名必填");
        }
        if (sha256 == null || !sha256.matches("[0-9a-fA-F]{64}")) {
            throw new UploadException(ERR_BAD_REQUEST, "sha256 须为 64 位十六进制");
        }
        if (size <= 0) {
            throw new UploadException(ERR_BAD_REQUEST, "文件大小须为正");
        }
        if (size > maxBytes) {
            throw new UploadException(ERR_BAD_REQUEST, "文件超过上限 " + maxBytes + " 字节");
        }
        String hash = sha256.toLowerCase(Locale.ROOT);
        String trimmed = name.trim();
        // TASK-027：命名规范校验三连（警告不阻断——素材管理模块 §3 F3.1；09 命名总则）
        java.util.List<String> warnings = new java.util.ArrayList<>();
        java.util.regex.Matcher stem = java.util.regex.Pattern.compile("^(.*?)(?:_v(\\d{2,}))?(?:\\.[^.]+)?$").matcher(trimmed);
        String baseName = stem.matches() ? stem.group(1) : trimmed;
        boolean hasVersionSuffix = stem.matches() && stem.group(2) != null;
        if (!hasVersionSuffix) {
            warnings.add("命名缺版本后缀 _v{NN}（建议补充，规范待整改）");
        }
        java.util.regex.Matcher frame = java.util.regex.Pattern.compile("\\.(\\d{1,})$\\.[^.]+$").matcher(trimmed);
        java.util.regex.Matcher seq = java.util.regex.Pattern.compile("^(.*[^0-9])(\\d{1,4})\\.[^.]+$").matcher(trimmed);
        if (seq.matches() && seq.group(2).length() != 4) {
            warnings.add("序列帧帧号未 4 位补零（建议重命名，规范待整改）");
        }
        long userId = ctx.identity().userId();
        return tx.inTx(session -> {
            if (session.getMapper(ProjectMapper.class).selectById(projectId) == null) {
                throw new UploadException(ERR_ASSET_NOT_FOUND, "项目不存在");
            }
            var cat = session.getMapper(CategoryMapper.class).selectById(categoryId);
            if (cat == null || cat.getProjectId() == null || cat.getProjectId() != projectId) {
                throw new UploadException(ERR_BAD_REQUEST, "目标目录不存在或不属于该项目");
            }
            // TASK-044：同目录同名 = 新版本（契约 §五 3004 注 + 总体方案 D6 + 端侧详设 §3.7）；
            // 回收站素材仍占用名称（软删除不释放名称——S0-02）→ 该情形仍拒绝。
            Asset existingSame = session.getMapper(AssetMapper.class)
                    .selectByUk(projectId, categoryId, trimmed);
            if (existingSame != null && "DELETED".equals(existingSame.getStatus())) {
                throw new UploadException(ERR_NAME_TAKEN, "同项目同目录下已存在同名素材（含回收站）");
            }
            FileBlobMapper blobs = session.getMapper(FileBlobMapper.class);
            FileBlob hit = blobs.selectByHash(hash);
            if (hit != null) {
                // TASK-044：秒传命中同样落「同名=新版本」语义（复用统一落库路径）
                Map<String, Object> hitOut = commitAssetVersion(session, projectId, categoryId,
                        trimmed, userId, hit, hit.getSize());
                hitOut.put("instant", true);
                // TASK-045：秒传路径同样下发重名提醒数据（与常规路径口径一致）
                if (existingSame != null) {
                    Map<String, Object> dup = new LinkedHashMap<>();
                    dup.put("asset_id", existingSame.getId());
                    dup.put("asset_name", existingSame.getName());
                    dup.put("next_version_no", hitOut.get("version_no"));
                    hitOut.put("duplicate", dup);
                }
                if (!warnings.isEmpty()) { hitOut.put("warnings", warnings); }
                return hitOut;
            }
            UploadTask existing = session.getMapper(UploadTaskMapper.class)
                    .selectByShaAndUser(hash, userId);
            if (existing != null && "UPLOADING".equals(existing.getStatus())) {
                Map<String, Object> existOut = taskMap(existing);
                if (!warnings.isEmpty()) { existOut.put("warnings", warnings); }
                return existOut;
            }
            int totalChunks = (int) ((size + chunkBytes - 1) / chunkBytes);
            UploadTask task = new UploadTask();
            task.setSha256(hash);
            task.setProjectId(projectId);
            task.setCategoryId(categoryId);
            task.setName(trimmed);
            task.setUserId(userId);
            task.setSize(size);
            task.setTotalChunks(totalChunks);
            task.setChunkBitmap(new byte[(totalChunks + 7) / 8]);
            task.setStatus("UPLOADING");
            task.setExpireAt(LocalDateTime.now().plusHours(taskExpireHours));
            session.getMapper(UploadTaskMapper.class).insert(task);
            Map<String, Object> taskOut = taskMap(task);
            // TASK-044：重名提醒数据（告知性，不阻断——端侧详设 §3.7；客户端按 P7 开关决定是否展示）
            if (existingSame != null) {
                Map<String, Object> dup = new LinkedHashMap<>();
                dup.put("asset_id", existingSame.getId());
                dup.put("asset_name", existingSame.getName());
                dup.put("next_version_no", session.getMapper(AssetVersionMapper.class)
                        .selectMaxVersionNo(existingSame.getId()) + 1);
                taskOut.put("duplicate", dup);
            }
            if (!warnings.isEmpty()) { taskOut.put("warnings", warnings); }
            return taskOut;
        });
    }

    // ---------------- putChunk（分块上传，位图按位 OR） ----------------

    /** PUT chunks/{index}：块字节直写 staging 对象，位图 OR 记账（重传安全）。 */
    public Map<String, Object> putChunk(AuthContext ctx, long taskId, int index, byte[] data) {
        if (index < 0) {
            throw new UploadException(ERR_BAD_REQUEST, "块序号须为非负");
        }
        long userId = ctx.identity().userId();
        return tx.inTx(session -> {
            UploadTaskMapper tasks = session.getMapper(UploadTaskMapper.class);
            UploadTask task = tasks.selectByIdForUpdate(taskId);
            if (task == null) {
                throw new UploadException(ERR_TASK_NOT_FOUND, "上传任务不存在");
            }
            if (task.getUserId() != userId) {
                throw new UploadException(ERR_TASK_NOT_FOUND, "上传任务不存在或不属于当前用户");
            }
            if (!"UPLOADING".equals(task.getStatus())) {
                throw new UploadException(ERR_BUSINESS, "任务已完成或已过期，不能续传");
            }
            if (task.getExpireAt() != null && task.getExpireAt().isBefore(LocalDateTime.now())) {
                throw new UploadException(ERR_BUSINESS, "任务已过期（续传窗口 " + taskExpireHours + " 小时）");
            }
            if (index >= task.getTotalChunks()) {
                throw new UploadException(ERR_BAD_REQUEST,
                        "块序号越界（总块数 " + task.getTotalChunks() + "）");
            }
            long expected = Math.min((long) chunkBytes, task.getSize() - (long) index * chunkBytes);
            if (data.length != expected) {
                throw new UploadException(ERR_BAD_REQUEST,
                        "块大小不符（期望 " + expected + " 实际 " + data.length + "）");
            }
            store.putObject(stagingKey(taskId, index), data);
            byte[] bitmap = task.getChunkBitmap() == null
                    ? new byte[(task.getTotalChunks() + 7) / 8] : task.getChunkBitmap();
            bitmap[index / 8] = (byte) (bitmap[index / 8] | (1 << (index % 8)));
            tasks.updateBitmap(taskId, bitmap);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("task_id", taskId);
            out.put("index", index);
            out.put("received_chunks", countBits(bitmap, task.getTotalChunks()));
            out.put("total_chunks", task.getTotalChunks());
            return out;
        });
    }

    // ---------------- getTask（续传位图） ----------------

    public Map<String, Object> getTask(AuthContext ctx, long taskId) {
        long userId = ctx.identity().userId();
        return tx.inTx(session -> {
            UploadTask task = session.getMapper(UploadTaskMapper.class).selectById(taskId);
            if (task == null || task.getUserId() != userId) {
                throw new UploadException(ERR_TASK_NOT_FOUND, "上传任务不存在");
            }
            // TASK-029：断点续传态回显——位图 Base64 + 已收块数（客户端按位跳块）
            Map<String, Object> out = taskMap(task);
            byte[] bitmap = task.getChunkBitmap();
            int received = 0;
            if (bitmap != null) {
                for (byte b : bitmap) {
                    received += Integer.bitCount(b & 0xFF);
                }
            }
            out.put("received_chunks", received);
            out.put("chunk_bytes", chunkBytes);
            out.put("chunk_bitmap_b64", java.util.Base64.getEncoder().encodeToString(
                    bitmap == null ? new byte[0] : bitmap));
            return out;
        });
    }

    // ---------------- complete（合并+校验+原子落库） ----------------

    /** 完成上传：位图满 → 合并 → SHA-256 校验 → 建素材+版本+blob ref（单事务）。 */
    public Map<String, Object> complete(AuthContext ctx, long taskId) {
        long userId = ctx.identity().userId();
        return tx.inTx(session -> {
            UploadTaskMapper tasks = session.getMapper(UploadTaskMapper.class);
            UploadTask task = tasks.selectByIdForUpdate(taskId);
            if (task == null || task.getUserId() != userId) {
                throw new UploadException(ERR_TASK_NOT_FOUND, "上传任务不存在");
            }
            if (!"UPLOADING".equals(task.getStatus())) {
                throw new UploadException(ERR_BUSINESS, "任务已完成，不能重复提交");
            }
            int total = task.getTotalChunks();
            byte[] bitmap = task.getChunkBitmap() == null ? new byte[0] : task.getChunkBitmap();
            int received = countBits(bitmap, total);
            if (received < total) {
                throw new UploadException(ERR_BUSINESS, "块未传齐（" + received + "/" + total + "）");
            }
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            for (int i = 0; i < total; i++) {
                var part = store.getObject(stagingKey(taskId, i));
                if (part.isEmpty()) {
                    throw new UploadException(ERR_BUSINESS, "分块对象缺失（index=" + i + "）");
                }
                buf.writeBytes(part.get());
            }
            byte[] all = buf.toByteArray();
            String actual = sha256Hex(all);
            if (!task.getSha256().equals(actual)) {
                throw new UploadException(ERR_BUSINESS, "SHA-256 校验不符（合并内容与申报哈希不一致）");
            }
            if (all.length != task.getSize()) {
                throw new UploadException(ERR_BUSINESS, "文件大小不符（申报 " + task.getSize() + " 实际 " + all.length + "）");
            }
            store.putObject(task.getSha256(), all);
            for (int i = 0; i < total; i++) {
                store.deleteObject(stagingKey(taskId, i));
            }
            FileBlobMapper blobs = session.getMapper(FileBlobMapper.class);
            FileBlob blob = blobs.selectByHash(task.getSha256());
            if (blob == null) {
                blob = new FileBlob();
                blob.setHash(task.getSha256());
                blob.setObjectKey(task.getSha256());
                blob.setSize((long) all.length);
                blob.setRefCount(0);
                blobs.insert(blob);
            }
            // TASK-044：同目录同名 = 新版本（契约 §五 3004 注 + 总体方案 D6 + 端侧详设 §3.7）
            Map<String, Object> out = commitAssetVersion(session, task.getProjectId(),
                    task.getCategoryId(), task.getName(), userId, blob, all.length);
            out.put("sha256", task.getSha256());
            tasks.updateStatus(taskId, "COMPLETED");
            auditRecorder.get().record(session, userId, "ASSET_UPLOAD", "ASSET",
                    (Long) out.get("asset_id"), task.getProjectId(),
                    "versionId=" + out.get("version_id"));
            return out;
        });
    }

    // ---------------- 工具 ----------------

    private static String stagingKey(long taskId, int index) {
        return "uploads/" + taskId + "/" + String.format("%05d", index);
    }

    private static int countBits(byte[] bitmap, int total) {
        int n = 0;
        for (int i = 0; i < total; i++) {
            if ((bitmap[i / 8] & (1 << (i % 8))) != 0) {
                n++;
            }
        }
        return n;
    }

    private static String sha256Hex(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new UploadException(ERR_BUSINESS, "SHA-256 计算失败: " + e.getMessage());
        }
    }

    private static Map<String, Object> taskMap(UploadTask task) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("task_id", task.getId());
        m.put("sha256", task.getSha256());
        m.put("size", task.getSize());
        m.put("total_chunks", task.getTotalChunks());
        m.put("status", task.getStatus());
        m.put("expire_at", task.getExpireAt());
        return m;
    }

    /**
     * TASK-044：落库「素材 + 版本」——同目录同名时追加为新版本（而非拒绝）。
     *
     * <p>设计依据：契约 §五 3004「同目录同名素材=新版本，不触发此码，走版本创建」+
     * 总体方案 D6「同目录同名=新版本」+ 端侧详设 §3.7「目标目录已有同名素材时……本次上传将生成新版本 vN；
     * 提醒为告知性，不阻断上传」。
     *
     * <p>回收站素材（status=DELETED）仍占用名称（软删除不释放名称——S0-02）→ 该情形显式失败。
     */
    private static Map<String, Object> commitAssetVersion(SqlSession session, long projectId,
                                                          long categoryId, String name, long userId,
                                                          FileBlob blob, long size) {
        AssetMapper assets = session.getMapper(AssetMapper.class);
        Asset existing = assets.selectByUk(projectId, categoryId, name);
        if (existing != null && "DELETED".equals(existing.getStatus())) {
            throw new UploadException(ERR_NAME_TAKEN, "同项目同目录下已存在同名素材（含回收站）");
        }
        Asset asset;
        int versionNo;
        String changeType;
        if (existing != null) {
            // 同名在用 → 该素材追加新版本（版本链只增不减）
            asset = existing;
            versionNo = session.getMapper(AssetVersionMapper.class).selectMaxVersionNo(asset.getId()) + 1;
            changeType = "UPDATE";
        } else {
            asset = new Asset();
            asset.setProjectId(projectId);
            asset.setCategoryId(categoryId);
            asset.setName(name);
            asset.setType("MODEL");
            asset.setSize(size);
            asset.setStatus("NORMAL");
            asset.setCreatedBy(userId);
            assets.insert(asset);
            versionNo = 1;
            changeType = "CREATE";
        }
        AssetVersion version = new AssetVersion();
        version.setAssetId(asset.getId());
        version.setVersionNo(versionNo);
        version.setBlobId(blob.getId());
        version.setSize(size);
        version.setChangeType(changeType);
        version.setStatus("PENDING");
        version.setCreatedBy(userId);
        session.getMapper(AssetVersionMapper.class).insert(version);
        assets.updateCurrentVersion(asset.getId(), size, version.getId());
        session.getMapper(FileBlobMapper.class).incrementRef(blob.getId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("asset_id", asset.getId());
        out.put("version_id", version.getId());
        out.put("blob_id", blob.getId());
        out.put("version_no", versionNo);
        out.put("is_new_version", existing != null);
        return out;
    }
}