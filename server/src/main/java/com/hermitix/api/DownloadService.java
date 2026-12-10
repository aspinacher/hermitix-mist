package com.hermitix.api;

import com.hermitix.config.ConfigLoader;
import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.AssetMapper;
import com.hermitix.domain.mapper.AssetVersionMapper;
import com.hermitix.domain.mapper.FileBlobMapper;
import com.hermitix.domain.mapper.ProjectMemberMapper;
import com.hermitix.domain.model.Asset;
import com.hermitix.domain.model.AssetVersion;
import com.hermitix.domain.model.FileBlob;
import com.hermitix.net.AuthContext;
import com.hermitix.storage.BlobStore;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 下载领域服务（TASK-021，M3 F3.4；20 §5.3 下载三端点）。
 *
 * <p>端点：当前版本内容流 binary / 指定版本内容流 content / 批量打包 batch。
 * <p>关键规则：**待审遮蔽按版本粒度**（03 §4 F3.10）——PENDING 版本仅上传者与
 * 审核权角色（项目管理员/系统管理员）可下载，第三方按项目权限只可见已通过版本；
 * 下载动作入审计轨（DOWNLOAD）；对象缺失按 5002（契约 §三 错误码表）。
 */
public final class DownloadService {

    private static final Logger LOG = LoggerFactory.getLogger(DownloadService.class);

    public static final String ERR_BAD_REQUEST = "2001";
    public static final String ERR_REVIEW_STATE = "3006";
    public static final String ERR_ASSET_NOT_FOUND = "4002";
    public static final String ERR_VERSION_NOT_FOUND = "4004";
    public static final String ERR_STORAGE = "5002";

    /** 下载结果（字节流 + 文件名 + 溯源信息；handler 负责写 HTTP 响应）。 */
    public static final class DownloadResult {
        private final byte[] data;
        private final String filename;
        private final long size;
        private final Long assetId;
        private final Integer versionNo;
        private final String blobKey;

        public DownloadResult(byte[] data, String filename, Long assetId,
                              Integer versionNo, String blobKey) {
            this.data = data;
            this.filename = filename;
            this.size = data == null ? 0 : data.length;
            this.assetId = assetId;
            this.versionNo = versionNo;
            this.blobKey = blobKey;
        }

        public byte[] data() {
            return data;
        }

        public String filename() {
            return filename;
        }

        public long size() {
            return size;
        }

        public Long assetId() {
            return assetId;
        }

        public Integer versionNo() {
            return versionNo;
        }

        public String blobKey() {
            return blobKey;
        }
    }

    public static final class DownloadException extends RuntimeException {
        private final String code;

        public DownloadException(String code, String message) {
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
    private final ConfigLoader config;
    private final Supplier<AuthService.AuditRecorder> auditRecorder;

    public DownloadService(TxTemplate tx, ProjectAuthz authz, BlobStore store,
                          ConfigLoader config,
                          Supplier<AuthService.AuditRecorder> auditRecorder) {
        this.tx = tx;
        this.authz = authz;
        this.store = store;
        this.config = config;
        this.auditRecorder = auditRecorder;
    }

    // ---------------- 当前版本内容流 ----------------

    public DownloadResult currentBinary(AuthContext ctx, long projectId, long assetId) {
        authz.requireMemberOrSysAdmin(ctx, projectId);
        return tx.inTx(session -> {
            Asset asset = requireAsset(session, projectId, assetId);
            if (asset.getCurrentVersionId() == null) {
                throw new DownloadException(ERR_VERSION_NOT_FOUND, "素材无任何版本");
            }
            AssetVersion v = session.getMapper(AssetVersionMapper.class)
                    .selectById(asset.getCurrentVersionId());
            if (v == null) {
                throw new DownloadException(ERR_VERSION_NOT_FOUND, "当前版本不存在");
            }
            return readAndAudit(session, ctx, projectId, asset, v);
        });
    }

    // ---------------- 指定版本内容流 ----------------

    public DownloadResult versionContent(AuthContext ctx, long projectId, long assetId,
                                         int versionNo) {
        authz.requireMemberOrSysAdmin(ctx, projectId);
        if (versionNo <= 0) {
            throw new DownloadException(ERR_BAD_REQUEST, "版本号须为正整数");
        }
        return tx.inTx(session -> {
            Asset asset = requireAsset(session, projectId, assetId);
            AssetVersion target = null;
            for (AssetVersion v : session.getMapper(AssetVersionMapper.class)
                    .selectByAsset(assetId)) {
                if (v.getVersionNo() != null && v.getVersionNo() == versionNo) {
                    target = v;
                    break;
                }
            }
            if (target == null) {
                throw new DownloadException(ERR_VERSION_NOT_FOUND, "版本不存在: v" + versionNo);
            }
            return readAndAudit(session, ctx, projectId, asset, target);
        });
    }

    // ---------------- 批量打包 ----------------

    /**
     * 批量打包：items 每项 {asset_id, version_no}；任一不可用整体拒绝（先校验后打包，
     * 不产出半个 zip）。zip 走 upload.temp-dir 中转后整体返回（M1 同步语义；
     * 服务端流式+任务句柄为 P2 演进项）。
     */
    public DownloadResult batch(AuthContext ctx, long projectId,
                                List<long[]> items) {
        authz.requireMemberOrSysAdmin(ctx, projectId);
        if (items == null || items.isEmpty()) {
            throw new DownloadException(ERR_BAD_REQUEST, "批量下载项不能为空");
        }
        if (items.size() > 200) {
            throw new DownloadException(ERR_BAD_REQUEST, "单次批量下载上限 200 项");
        }
        return tx.inTx(session -> {
            List<Asset> assets = new ArrayList<>();
            List<AssetVersion> versions = new ArrayList<>();
            for (long[] item : items) {
                if (item == null || item.length < 2 || item[0] <= 0 || item[1] <= 0) {
                    throw new DownloadException(ERR_BAD_REQUEST,
                            "批量项须为 {asset_id, version_no} 正整数对");
                }
                Asset asset = requireAsset(session, projectId, item[0]);
                AssetVersion v = findVersion(session, item[0], (int) item[1]);
                if (v == null) {
                    throw new DownloadException(ERR_VERSION_NOT_FOUND,
                            "素材 " + item[0] + " 版本不存在: v" + item[1]);
                }
                checkPendingMask(session, ctx, projectId, v);
                assets.add(asset);
                versions.add(v);
            }
            List<byte[]> payloads = new ArrayList<>();
            for (int i = 0; i < versions.size(); i++) {
                payloads.add(readBlob(session, versions.get(i)));
                auditRecorder.get().record(session, ctx.identity().userId(), "ASSET_DOWNLOAD", "ASSET",
                        assets.get(i).getId(), projectId,
                        "batch=1/" + items.size() + " version=v" + versions.get(i).getVersionNo());
            }
            byte[] zip = zipPack(assets, versions, payloads);
            return new DownloadResult(zip, "hermitix-batch-" + projectId + ".zip",
                    null, null, null);
        });
    }

    // ---------------- 内部 ----------------

    private DownloadResult readAndAudit(SqlSession session, AuthContext ctx,
                                        long projectId, Asset asset, AssetVersion v) {
        checkPendingMask(session, ctx, projectId, v);
        byte[] data = readBlob(session, v);
        auditRecorder.get().record(session, ctx.identity().userId(), "ASSET_DOWNLOAD", "ASSET",
                asset.getId(), projectId, "version=v" + v.getVersionNo() + " bytes=" + data.length);
        return new DownloadResult(data, safeName(asset.getName()), asset.getId(),
                v.getVersionNo(), v.getBlobId() == null ? null : String.valueOf(v.getBlobId()));
    }

    /**
     * 待审遮蔽按版本粒度（03 §4 F3.10）：PENDING 版本仅上传者本人与审核权角色
     * （项目管理员/系统管理员）可下载；其他项目成员拒绝 3006。
     */
    private void checkPendingMask(SqlSession session, AuthContext ctx,
                                 long projectId, AssetVersion v) {
        if (!"PENDING".equals(v.getStatus())) {
            return;
        }
        long userId = ctx.identity().userId();
        if (v.getCreatedBy() != null && v.getCreatedBy() == userId) {
            return;
        }
        if ("SYS_ADMIN".equals(ctx.identity().globalRole())) {
            return;
        }
        var member = session.getMapper(ProjectMemberMapper.class)
                .selectByProjectAndUser(projectId, userId);
        if (member != null && "PROJECT_ADMIN".equals(member.getProjectRole())) {
            return;
        }
        throw new DownloadException(ERR_REVIEW_STATE,
                "该版本待审中，仅上传者与审核权角色可下载");
    }

    private byte[] readBlob(SqlSession session, AssetVersion v) {
        if (v.getBlobId() == null) {
            throw new DownloadException(ERR_STORAGE, "版本未绑定内容对象");
        }
        FileBlob blob = session.getMapper(FileBlobMapper.class).selectById(v.getBlobId());
        if (blob == null || blob.getObjectKey() == null) {
            throw new DownloadException(ERR_STORAGE, "内容对象记录缺失");
        }
        byte[] data = store.getObject(blob.getObjectKey()).orElse(null);
        if (data == null) {
            throw new DownloadException(ERR_STORAGE, "内容对象不存在: " + blob.getObjectKey());
        }
        return data;
    }

    private static AssetVersion findVersion(SqlSession session, long assetId, int versionNo) {
        for (AssetVersion v : session.getMapper(AssetVersionMapper.class)
                .selectByAsset(assetId)) {
            if (v.getVersionNo() != null && v.getVersionNo() == versionNo) {
                return v;
            }
        }
        return null;
    }

    private static Asset requireAsset(SqlSession session, long projectId, long assetId) {
        Asset asset = session.getMapper(AssetMapper.class).selectById(assetId);
        if (asset == null || asset.getProjectId() == null || asset.getProjectId() != projectId) {
            throw new DownloadException(ERR_ASSET_NOT_FOUND, "素材不存在或不属于该项目");
        }
        return asset;
    }

    /** zip 打包走 upload.temp-dir 中转（临时目录阈值配置外置；完成后即删中转文件）。 */
    private byte[] zipPack(List<Asset> assets, List<AssetVersion> versions,
                          List<byte[]> payloads) {
        String tempDir = config.getString("upload.temp-dir");
        Path staged = null;
        try {
            Files.createDirectories(Path.of(tempDir));
            staged = Files.createTempFile(Path.of(tempDir), "batch-", ".zip");
            try (ZipOutputStream zos = new ZipOutputStream(
                    Files.newOutputStream(staged), StandardCharsets.UTF_8)) {
                for (int i = 0; i < payloads.size(); i++) {
                    String entry = entryName(assets.get(i), versions.get(i));
                    zos.putNextEntry(new ZipEntry(entry));
                    zos.write(payloads.get(i));
                    zos.closeEntry();
                }
            }
            return Files.readAllBytes(staged);
        } catch (IOException e) {
            LOG.error("批量打包失败: {}", e.toString());
            throw new DownloadException(ERR_STORAGE, "批量打包失败: " + e.getMessage());
        } finally {
            if (staged != null) {
                try {
                    Files.deleteIfExists(staged);
                } catch (IOException e) {
                    LOG.warn("中转 zip 清理失败: {}", staged);
                }
            }
        }
    }

    private static String entryName(Asset asset, AssetVersion v) {
        String base = safeName(asset.getName());
        return base + "/v" + v.getVersionNo() + "-" + base;
    }

    private static String safeName(String name) {
        if (name == null || name.isBlank()) {
            return "asset";
        }
        String cleaned = name.replaceAll("[\\\\/\\u0000-\\u001f]", "_");
        return cleaned.length() > 120 ? cleaned.substring(0, 120) : cleaned;
    }
}