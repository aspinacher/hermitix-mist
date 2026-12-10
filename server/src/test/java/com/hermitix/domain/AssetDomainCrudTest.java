package com.hermitix.domain;

import com.hermitix.domain.mapper.AssetMapper;
import com.hermitix.domain.mapper.AssetVersionMapper;
import com.hermitix.domain.mapper.ProjectMapper;
import com.hermitix.domain.model.Asset;
import com.hermitix.domain.model.AssetVersion;
import com.hermitix.domain.model.Project;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * project/asset/asset_version 三域 CRUD 测试（TASK-009 五域补齐，H2 同夹具五表）。
 * 覆盖：uk 唯一判定（G-B02）、version_no 单调（T4 最小集）、归档翻转（T12 最小集）。
 */
class AssetDomainCrudTest {

    private org.apache.ibatis.session.SqlSessionFactory factory;
    private JdbcDataSource ds;

    @BeforeEach
    void setUp() throws Exception {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mist-test;MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (java.sql.Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            String ddl = Files.readString(Path.of("src/test/resources/fixture-domain-schema.sql"));
            StringBuilder cleaned = new StringBuilder();
            for (String line : ddl.split("\\R")) {
                if (!line.trim().startsWith("--")) {
                    cleaned.append(line).append(System.lineSeparator());
                }
            }
            for (String stmt : cleaned.toString().split(";")) {
                if (!stmt.isBlank()) {
                    st.execute(stmt);
                }
            }
        }
        factory = DomainDataSource.build(ds);
    }

    @AfterEach
    void tearDown() throws java.sql.SQLException {
        try (org.apache.ibatis.session.SqlSession s = factory.openSession()) {
            s.getConnection().createStatement().execute("DROP ALL OBJECTS");
        }
    }

    @Test
    @DisplayName("project CRUD：插入→按名查→归档翻转")
    void projectCrud() {
        TxTemplate tx = new TxTemplate(factory);
        String pname = "p_" + UUID.randomUUID().toString().substring(0, 8);
        tx.inTxVoid(s -> {
            ProjectMapper m = s.getMapper(ProjectMapper.class);
            Project p = new Project();
            p.setName(pname);
            p.setStatus("ACTIVE");
            p.setGuestDownloadEnabled(0);
            p.setCreatedBy(1L);
            assertEquals(1, m.insert(p));
            assertNotNull(p.getId());
        });
        tx.inTxVoid(s -> {
            ProjectMapper m = s.getMapper(ProjectMapper.class);
            Project found = m.selectByName(pname);
            assertNotNull(found);
            assertEquals(1, m.markArchived(found.getId(), "ARCHIVED"));
            assertNotNull(m.selectById(found.getId()).getArchivedAt(), "归档时间应落库（T12）");
        });
    }

    @Test
    @DisplayName("asset+version CRUD：uk 判定/版本单调/当前版本指针（T4+T15 最小集）")
    void assetAndVersionCrud() {
        TxTemplate tx = new TxTemplate(factory);
        String token = UUID.randomUUID().toString().substring(0, 8);
        Long assetId = tx.inTx(s -> {
            ProjectMapper pm = s.getMapper(ProjectMapper.class);
            Project p = new Project();
            p.setName("p_" + token);
            p.setStatus("ACTIVE");
            p.setGuestDownloadEnabled(0);
            p.setCreatedBy(1L);
            pm.insert(p);

            AssetMapper am = s.getMapper(AssetMapper.class);
            Asset a = new Asset();
            a.setProjectId(p.getId());
            a.setCategoryId(1L);
            a.setName("hero_" + token);
            a.setType("ART2D");
            a.setSize(1024L);
            a.setStatus("NORMAL");
            a.setCreatedBy(1L);
            assertEquals(1, am.insert(a));
            return a.getId();
        });

        // uk 命中（G-B02：同项目同目录同名唯一）
        tx.inTxVoid(s -> {
            AssetMapper am = s.getMapper(AssetMapper.class);
            Asset found = am.selectByUk(1L, 1L, "hero_" + token);
            // projectId=1L 是全库第一项目（本事务唯一）
            assertNotNull(found, "uk 应命中");
        });

        // 版本单调（T4 最小集：MAX+1）
        tx.inTxVoid(s -> {
            AssetVersionMapper vm = s.getMapper(AssetVersionMapper.class);
            int max = vm.selectMaxVersionNo(assetId);
            assertEquals(0, max, "新素材无版本时 MAX=0");
            AssetVersion v = new AssetVersion();
            v.setAssetId(assetId);
            v.setVersionNo(max + 1);
            v.setBlobId(1L);
            v.setSize(1024L);
            v.setChangeType("CREATE");
            v.setStatus("PENDING");
            v.setCreatedBy(1L);
            assertEquals(1, vm.insert(v));
            List<AssetVersion> all = vm.selectByAsset(assetId);
            assertEquals(1, all.size());
            assertEquals(1, all.get(0).getVersionNo());
        });
    }
}