package xyz.apleax.ALogin.SQL;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.PO.SkinLibraryPO;
import xyz.apleax.ALogin.POJO.GameProfile;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * skin_library 全链路回归：真实 H2 内存库 + MP 真实 SQL 生成 + 各 TypeHandler 双向读写
 */
class SkinLibraryRoundTripTest {
    interface SkinLibraryMapper extends BaseMapper<SkinLibraryPO> {
    }

    @Test
    void libraryItemRoundTripsThroughRealDatabase() throws Exception {
        MybatisConfiguration configuration = new MybatisConfiguration();
        GlobalConfigUtils.setGlobalConfig(configuration,
                new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig()));
        configuration.setEnvironment(new Environment("test", new JdbcTransactionFactory(),
                new UnpooledDataSource("org.h2.Driver", "jdbc:h2:mem:library;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "")));
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, "test"), SkinLibraryPO.class);
        configuration.addMapper(SkinLibraryMapper.class);

        try (SqlSession session = new MybatisSqlSessionFactoryBuilder()
                .build(configuration).openSession(true)) {
            session.getConnection().createStatement().execute("""
                    CREATE TABLE skin_library (
                        id BIGINT NOT NULL PRIMARY KEY,
                        account VARCHAR(8) NOT NULL,
                        skin_uuid VARCHAR(38) NOT NULL,
                        file_hash CHAR(64) NOT NULL,
                        variant VARCHAR(16),
                        skin_img BLOB NOT NULL,
                        avatar BLOB,
                        properties VARCHAR(2000) NOT NULL,
                        created_at BIGINT NOT NULL,
                        CONSTRAINT uk_account_hash UNIQUE (account, file_hash),
                        CONSTRAINT uk_account_skin_uuid UNIQUE (account, skin_uuid)
                    )""");

            SkinLibraryMapper mapper = session.getMapper(SkinLibraryMapper.class);
            UUID skinUuid = UUID.randomUUID();
            byte[] skinBytes = {1, 2, 3, 4};
            byte[] avatarBytes = {9, 8};
            List<GameProfile.Property> properties = List.of(
                    new GameProfile.Property("textures", "value-abc", "signature-def"));

            SkinLibraryPO item = new SkinLibraryPO();
            item.setId(1L);
            item.setAccount("69165416");
            item.setSkinUuid(skinUuid);
            item.setFileHash("a".repeat(64));
            item.setVariant("SLIM");
            item.setSkinImg(skinBytes);
            item.setAvatar(avatarBytes);
            item.setProperties(properties);
            item.setCreatedAt(1795684694233L);
            assertEquals(1, mapper.insert(item));

            SkinLibraryPO loaded = mapper.selectById(1L);
            assertEquals("69165416", loaded.getAccount());
            assertEquals(skinUuid, loaded.getSkinUuid());
            assertEquals("a".repeat(64), loaded.getFileHash());
            assertEquals("SLIM", loaded.getVariant());
            assertArrayEquals(skinBytes, loaded.getSkinImg());
            assertArrayEquals(avatarBytes, loaded.getAvatar());
            assertEquals("value-abc", loaded.getProperties().getFirst().value());
            assertEquals("signature-def", loaded.getProperties().getFirst().signature());
            assertEquals(1795684694233L, loaded.getCreatedAt());

            // 列表路径只取三列，不应把 BLOB 带回来
            SkinLibraryPO brief = mapper.selectOne(new LambdaQueryWrapper<SkinLibraryPO>()
                    .select(SkinLibraryPO::getId, SkinLibraryPO::getSkinUuid, SkinLibraryPO::getCreatedAt)
                    .eq(SkinLibraryPO::getAccount, "69165416"));
            assertEquals(1L, brief.getId());
            assertEquals(skinUuid, brief.getSkinUuid());
            assertEquals(1795684694233L, brief.getCreatedAt());
            assertEquals(null, brief.getSkinImg());

            // 同账号同文件唯一键：并发查重的兜底
            SkinLibraryPO duplicate = new SkinLibraryPO();
            duplicate.setId(2L);
            duplicate.setAccount("69165416");
            duplicate.setSkinUuid(UUID.randomUUID());
            duplicate.setFileHash("a".repeat(64));
            duplicate.setSkinImg(skinBytes);
            duplicate.setProperties(properties);
            duplicate.setCreatedAt(1795684694234L);
            assertThrows(Exception.class, () -> mapper.insert(duplicate));

            // 同账号同 skin_uuid 唯一键：同一纹理换编码再传的兜底
            SkinLibraryPO sameTexture = new SkinLibraryPO();
            sameTexture.setId(3L);
            sameTexture.setAccount("69165416");
            sameTexture.setSkinUuid(skinUuid);
            sameTexture.setFileHash("b".repeat(64));
            sameTexture.setSkinImg(skinBytes);
            sameTexture.setProperties(properties);
            sameTexture.setCreatedAt(1795684694235L);
            assertThrows(Exception.class, () -> mapper.insert(sameTexture));

            // 不同账号可以收藏同一张皮肤
            SkinLibraryPO otherAccount = new SkinLibraryPO();
            otherAccount.setId(4L);
            otherAccount.setAccount("12345678");
            otherAccount.setSkinUuid(skinUuid);
            otherAccount.setFileHash("a".repeat(64));
            otherAccount.setSkinImg(skinBytes);
            otherAccount.setProperties(properties);
            otherAccount.setCreatedAt(1795684694236L);
            assertEquals(1, mapper.insert(otherAccount));
            assertTrue(mapper.selectCount(new LambdaQueryWrapper<SkinLibraryPO>()
                    .eq(SkinLibraryPO::getSkinUuid, skinUuid)) == 2);
        }
    }
}
