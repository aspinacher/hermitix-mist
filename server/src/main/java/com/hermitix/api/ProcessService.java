package com.hermitix.api;

import com.hermitix.domain.TxTemplate;
import com.hermitix.domain.mapper.AssetMetaMapper;
import com.hermitix.domain.mapper.AssetSpecReportMapper;
import com.hermitix.domain.mapper.AssetVersionMapper;
import com.hermitix.domain.mapper.FileBlobMapper;
import com.hermitix.domain.mapper.ThumbnailMapper;
import com.hermitix.domain.model.AssetMeta;
import com.hermitix.domain.model.AssetVersion;
import com.hermitix.domain.model.FileBlob;
import com.hermitix.domain.model.Thumbnail;
import com.hermitix.net.AuthContext;
import com.hermitix.storage.BlobStore;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.function.Supplier;

/**
 * 处理领域服务（TASK-022，M5 F5.1~F5.4；20 §5.4 处理三端点）。
 *
 * <p>meta：宽高时长只读（asset_meta，version_id 唯一）；spec-reports：按版本含未解决拒绝档
 * （asset_spec_report，R1 可分发判定输入）；thumbnail：按规格参数（thumbnail，同源同规格唯一，
 * 重复生成即覆盖语义=先删后插）。**位图/通用图标降级锥（F5.1）**：图像像素位图直接派生；
 * 非位图（音频/模型/文档）降级通用图标占位。M1 同步语义；PSD 深解与 ProcessQueue 异步化为 P2。
 * <p>错误码：2001 参数 / 3001 业务 / 4002 素材 / 4004 版本 / 5002 对象存储。
 */
public final class ProcessService {

    private static final Logger LOG = LoggerFactory.getLogger(ProcessService.class);

    public static final String ERR_BAD_REQUEST = "2001";
    public static final String ERR_BUSINESS = "3001";
    public static final String ERR_ASSET_NOT_FOUND = "4002";
    public static final String ERR_VERSION_NOT_FOUND = "4004";
    public static final String ERR_STORAGE = "5002";

    /** 缩略图规格 → 像素边长（spec 字典码；尺寸外置配置 F6.4，M1 内置两档）。 */
    private static final Map<String, Integer> SPEC_SIZE = Map.of("preview", 512, "grid", 128);

    public static final class ProcessException extends RuntimeException {
        private final String code;

        public ProcessException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private final TxTemplate tx;
    private final BlobStore store;

    public ProcessService(TxTemplate tx, BlobStore store) {
        this.tx = tx;
        this.store = store;
    }

    // ---------------- meta（宽高时长只读） ----------------

    public Map<String, Object> meta(long projectId, long assetId, Integer versionNo) {
        return tx.inTx(session -> {
            AssetVersion v = requireVersion(session, projectId, assetId, versionNo);
            AssetMeta meta = session.getMapper(AssetMetaMapper.class)
                    .selectByVersion(v.getId());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("version_id", v.getId());
            out.put("version_no", v.getVersionNo());
            out.put("width", meta == null ? null : meta.getWidth());
            out.put("height", meta == null ? null : meta.getHeight());
            out.put("duration", meta == null ? null : meta.getDuration());
            out.put("meta_json", meta == null ? null : meta.getMetaJson());
            return out;
        });
    }

    // ---------------- spec-reports（按版本含未解决拒绝档） ----------------

    public Map<String, Object> specReports(long projectId, long assetId, Integer versionNo,
                                           boolean unresolvedOnly) {
        return tx.inTx(session -> {
            AssetVersion v = requireVersion(session, projectId, assetId, versionNo);
            List<com.hermitix.domain.model.AssetSpecReport> rows =
                    session.getMapper(AssetSpecReportMapper.class).selectByVersion(v.getId());
            List<Map<String, Object>> items = new ArrayList<>();
            int unresolvedRejects = 0;
            for (com.hermitix.domain.model.AssetSpecReport r : rows) {
                boolean ur = "REJECTED".equals(r.getLevel())
                        && Boolean.FALSE.equals(r.getResolved());
                if (ur) {
                    unresolvedRejects++;
                }
                if (unresolvedOnly && !ur) {
                    continue;
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", r.getId());
                m.put("version_id", r.getVersionId());
                m.put("rule_code", r.getRuleCode());
                m.put("level", r.getLevel());
                m.put("resolved", r.getResolved());
                m.put("detail_json", r.getDetailJson());
                m.put("created_at", r.getCreatedAt());
                items.add(m);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("version_id", v.getId());
            data.put("version_no", v.getVersionNo());
            data.put("unresolved_rejects", unresolvedRejects);
            data.put("distributable", unresolvedRejects == 0);
            data.put("list", items);
            return data;
        });
    }

    // ---------------- thumbnail（按规格参数，同源同规格唯一） ----------------

    public Map<String, Object> thumbnail(long projectId, long assetId, Integer versionNo,
                                         String spec) {
        String sp = spec == null || spec.isBlank() ? "preview" : spec.trim();
        if (!SPEC_SIZE.containsKey(sp)) {
            throw new ProcessException(ERR_BAD_REQUEST,
                    "规格须为 preview 或 grid（尺寸外置配置 F6.4）");
        }
        return tx.inTx(session -> {
            AssetVersion v = requireVersion(session, projectId, assetId, versionNo);
            FileBlob blob = v.getBlobId() == null ? null
                    : session.getMapper(FileBlobMapper.class).selectById(v.getBlobId());
            if (blob == null || blob.getHash() == null) {
                throw new ProcessException(ERR_STORAGE, "版本未绑定内容对象");
            }
            ThumbnailMapper thumbs = session.getMapper(ThumbnailMapper.class);
            Thumbnail t = thumbs.selectByHashSpec(blob.getHash(), sp);
            if (t != null) {
                byte[] cached = store.getObject(t.getObjectKey()).orElse(null);
                if (cached != null) {
                    return thumbOut(sp, blob.getHash(), cached);
                }
            }
            t = generate(session, blob, sp);
            byte[] data = store.getObject(t.getObjectKey()).orElseThrow(() ->
                    new ProcessException(ERR_STORAGE, "缩略图对象缺失"));
            return thumbOut(sp, blob.getHash(), data);
        });
    }

    // ---------------- 降级锥派生（F5.1） ----------------

    private Thumbnail generate(SqlSession session, FileBlob blob, String spec) {
        byte[] src = store.getObject(blob.getObjectKey()).orElse(null);
        if (src == null) {
            throw new ProcessException(ERR_STORAGE, "源对象不存在: " + blob.getObjectKey());
        }
        int edge = SPEC_SIZE.get(spec);
        byte[] png = isBitmap(src) ? scaledPng(src, edge) : iconPng(edge);
        String key = "thumbs/" + blob.getHash() + "-" + spec + ".png";
        store.putObject(key, png);
        ThumbnailMapper thumbs = session.getMapper(ThumbnailMapper.class);
        thumbs.deleteByHashSpec(blob.getHash(), spec);
        Thumbnail t = new Thumbnail();
        t.setBlobHash(blob.getHash());
        t.setSpec(spec);
        t.setObjectKey(key);
        thumbs.insert(t);
        return t;
    }

    private static boolean isBitmap(byte[] d) {
        if (d.length < 12) {
            return false;
        }
        return (d[0] == (byte) 0x89 && d[1] == 0x50)
                || (d[0] == (byte) 0xFF && d[1] == (byte) 0xD8)
                || (d[0] == 0x42 && d[1] == 0x4D)
                || (d[0] == 0x47 && d[1] == 0x49 && d[2] == 0x46)
                || (d[0] == 0x52 && d[1] == 0x49 && d[2] == 0x46 && d[3] == 0x46);
    }

    /**
     * 位图缩略：M1 纯 Java 最小实现——PNG 直取（已是 PNG 时按需重编码为规格边长
     * 灰度版），JPEG/BMP 等其他位图降级通用图标（保底不失败）；PNG 精细解码重采样
     * 与 ImageIO 全格式支持属 P2（ProcessQueue）。
     */
    private byte[] scaledPng(byte[] src, int edge) {
        if (src[0] == (byte) 0x89 && src[1] == 0x50) {
            return grayPng(src, edge);
        }
        return iconPng(edge);
    }

    /** 从 PNG IHDR 读宽高，最近邻重采样为 edge 边长灰度 PNG（纯 Java，无第三方依赖）。 */
    private byte[] grayPng(byte[] src, int edge) {
        try {
            int w = ((src[16] & 0xFF) << 24) | ((src[17] & 0xFF) << 16)
                    | ((src[18] & 0xFF) << 8) | (src[19] & 0xFF);
            int h = ((src[20] & 0xFF) << 24) | ((src[21] & 0xFF) << 16)
                    | ((src[22] & 0xFF) << 8) | (src[23] & 0xFF);
            if (w <= 0 || h <= 0 || w > 65535 || h > 65535) {
                return iconPng(edge);
            }
            int[] gray = new int[w * h];
            java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(
                    new java.io.ByteArrayInputStream(src));
            if (img == null) {
                return iconPng(edge);
            }
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int rgb = img.getRGB(x, y);
                    int r = (rgb >> 16) & 0xFF;
                    int g = (rgb >> 8) & 0xFF;
                    int b = rgb & 0xFF;
                    gray[y * w + x] = (r * 30 + g * 59 + b * 11) / 100;
                }
            }
            int[] out = new int[edge * edge];
            for (int y = 0; y < edge; y++) {
                int sy = Math.min(h - 1, y * h / edge);
                for (int x = 0; x < edge; x++) {
                    int sx = Math.min(w - 1, x * w / edge);
                    out[y * edge + x] = gray[sy * w + sx];
                }
            }
            return encodePng(out, edge, edge);
        } catch (Exception e) {
            LOG.warn("PNG 缩略派生降级: {}", e.toString());
            return iconPng(edge);
        }
    }

    /** 通用图标占位 PNG：对角线纹理 + 居中实心块（非位图/解码失败降级锥终点）。 */
    private byte[] iconPng(int edge) {
        int[] px = new int[edge * edge];
        for (int y = 0; y < edge; y++) {
            for (int x = 0; x < edge; x++) {
                boolean border = x == 0 || y == 0 || x == edge - 1 || y == edge - 1;
                boolean diag = Math.abs(x - y) < 2 || Math.abs(x + y - (edge - 1)) < 2;
                px[y * edge + x] = border ? 0x666666 : (diag ? 0x999999 : 0xDDDDDD);
            }
        }
        return encodePng(px, edge, edge);
    }

    /** 最小 PNG 编码器（8-bit 灰度，zlib stored block，CRC32）——纯 Java 无依赖。 */
    private byte[] encodePng(int[] gray, int w, int h) {
        try {
            java.io.ByteArrayOutputStream raw = new java.io.ByteArrayOutputStream();
            for (int y = 0; y < h; y++) {
                raw.write(0);
                for (int x = 0; x < w; x++) {
                    raw.write(gray[y * w + x] & 0xFF);
                }
            }
            byte[] scanlines = raw.toByteArray();
            java.io.ByteArrayOutputStream comp = new java.io.ByteArrayOutputStream();
            java.util.zip.DeflaterOutputStream def = new java.util.zip.DeflaterOutputStream(comp);
            def.write(scanlines);
            def.close();
            byte[] z = comp.toByteArray();
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            out.write(new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A});
            byte[] ihdr = new byte[13];
            putInt(ihdr, 0, w);
            putInt(ihdr, 4, h);
            ihdr[8] = 8;   // bit depth
            ihdr[9] = 0;   // color type: grayscale
            chunk(out, "IHDR", ihdr);
            chunk(out, "IDAT", z);
            chunk(out, "IEND", new byte[0]);
            return out.toByteArray();
        } catch (Exception e) {
            throw new ProcessException(ERR_STORAGE, "PNG 编码失败: " + e.getMessage());
        }
    }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static void chunk(java.io.ByteArrayOutputStream out, String type, byte[] data)
            throws Exception {
        byte[] len = new byte[4];
        putInt(len, 0, data.length);
        out.write(len);
        out.write(type.getBytes(StandardCharsets.US_ASCII));
        out.write(data);
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(type.getBytes(StandardCharsets.US_ASCII));
        crc.update(data);
        byte[] c = new byte[4];
        putInt(c, 0, (int) crc.getValue());
        out.write(c);
    }

    private static Map<String, Object> thumbOut(String spec, String hash, byte[] data) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("spec", spec);
        out.put("blob_hash", hash);
        out.put("size", data.length);
        out.put("content", Base64.getEncoder().encodeToString(data));
        return out;
    }

    // ---------------- 工具 ----------------

    private AssetVersion requireVersion(SqlSession session, long projectId,
                                       long assetId, Integer versionNo) {
        com.hermitix.domain.model.Asset asset = session.getMapper(
                com.hermitix.domain.mapper.AssetMapper.class).selectById(assetId);
        if (asset == null || asset.getProjectId() == null || asset.getProjectId() != projectId) {
            throw new ProcessException(ERR_ASSET_NOT_FOUND, "素材不存在或不属于该项目");
        }
        AssetVersionMapper versions = session.getMapper(AssetVersionMapper.class);
        if (versionNo == null) {
            if (asset.getCurrentVersionId() != null) {
                AssetVersion cur = versions.selectById(asset.getCurrentVersionId());
                if (cur != null) {
                    return cur;
                }
            }
            throw new ProcessException(ERR_VERSION_NOT_FOUND, "素材无任何版本");
        }
        if (versionNo <= 0) {
            throw new ProcessException(ERR_BAD_REQUEST, "版本号须为正整数");
        }
        for (AssetVersion v : versions.selectByAsset(assetId)) {
            if (v.getVersionNo() != null && v.getVersionNo() == versionNo) {
                return v;
            }
        }
        throw new ProcessException(ERR_VERSION_NOT_FOUND, "版本不存在: v" + versionNo);
    }
}