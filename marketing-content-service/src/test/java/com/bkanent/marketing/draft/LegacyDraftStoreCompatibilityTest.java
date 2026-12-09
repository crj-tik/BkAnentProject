package com.bkanent.marketing.draft;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfSystemProperty(named = "legacyMarketingStoreSource", matches = ".+")
class LegacyDraftStoreCompatibilityTest {
    private static final String ID = "mwd-12345678-01f1-4a11-b123-000000000009";
    private static final String STORE = "com.bkanent.marketing.draft.MarketingDraftJdbcStore";
    @TempDir Path classes;

    @Test
    void currentLegacyCurrentReadsTheSameHistoricalDraftAndKeepsForeignActorOut() throws Exception {
        var source = Path.of(System.getProperty("legacyMarketingStoreSource"));
        assertThat(source).isRegularFile();
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).isNotNull();
        assertThat(compiler.run(null, null, null, "-classpath", System.getProperty("surefire.test.class.path"),
                "-d", classes.toString(), source.toString())).isZero();

        String host = System.getenv("BK_ROLLBACK_MYSQL_HOST");
        if (host == null) {
            // Can validate the probe locally even without Docker. Not a MySQL result.
            var fixture = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                    .addScript("classpath:draft/image-selection-fixture.sql").build();
            try {
                fixture(new JdbcTemplate(fixture));
                verify(new JdbcTemplate(fixture));
            } finally {
                fixture.shutdown();
            }
        } else {
            assertThat(host).matches("(?:10[.]|172[.](?:1[6-9]|2[0-9]|3[01])[.]|192[.]168[.])[0-9.]+");
            var password = System.getenv("BK_ROLLBACK_MYSQL_SECRET");
            assertThat(password != null && password.matches("[a-f0-9]{64}")).isTrue();
            var ds = new DriverManagerDataSource("jdbc:mysql://" + host
                    + ":3306/bk_marketing?connectTimeout=5000&socketTimeout=5000&sslMode=DISABLED&allowPublicKeyRetrieval=true",
                    "bk_initcheck_probe", password);
            verify(new JdbcTemplate(ds));
        }
    }

    private void verify(JdbcTemplate db) throws Exception {
        var mapper = new ObjectMapper();
        var expected = Map.of("version", 1L, "hash", "a".repeat(64),
                "body", "synthetic legacy sample", "price", "3200000.01");
        assertThat(read(new MarketingDraftJdbcStore(db, mapper), 77L)).isEqualTo(expected);
        try (var legacy = legacyLoader()) {
            var clazz = Class.forName(STORE, true, legacy);
            assertThat(clazz.getClassLoader()).isSameAs(legacy);
            var constructor = clazz.getDeclaredConstructor(JdbcTemplate.class, ObjectMapper.class);
            constructor.setAccessible(true);
            Object store = constructor.newInstance(db, mapper);
            assertThat(read(store, 77L)).isEqualTo(expected);
            assertThat(read(store, 78L)).isNull();
        }
        var current = new MarketingDraftJdbcStore(db, mapper);
        assertThat(read(current, 77L)).isEqualTo(expected);
        assertThat(read(current, 78L)).isNull();
    }

    private URLClassLoader legacyLoader() throws IOException {
        return new URLClassLoader(new URL[]{classes.toUri().toURL()}, getClass().getClassLoader()) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.equals(STORE) && !name.startsWith(STORE + "$")) return super.loadClass(name, resolve);
                synchronized (getClassLoadingLock(name)) {
                    Class<?> type = findLoadedClass(name);
                    if (type == null) type = findClass(name);
                    if (resolve) resolveClass(type);
                    return type;
                }
            }
        };
    }

    private static Map<String, Object> read(Object store, long actor) throws Exception {
        Method method = store.getClass().getDeclaredMethod("lockDraft", String.class, long.class);
        method.setAccessible(true);
        var draft = method.invoke(store, ID, actor);
        if (draft == null) return null;
        return Map.of("version", field(draft, "version"), "hash", field(draft, "hash"),
                "body", ((JsonNode) field(draft, "view")).path("body").textValue(),
                "price", ((JsonNode) field(draft, "listingSnapshot")).path("askingPriceYuan").textValue());
    }

    private static Object field(Object draft, String name) throws Exception {
        Method method = draft.getClass().getDeclaredMethod(name);
        method.setAccessible(true);
        return method.invoke(draft);
    }

    private static void fixture(JdbcTemplate db) {
        db.update("INSERT INTO marketing_workflow_draft(content_id,owner_user_id,current_revision) VALUES(?,?,1)", ID, 77);
        db.update("""
                INSERT INTO marketing_workflow_draft_revision(content_id,revision_no,content_hash,draft_json,listing_snapshot_json)
                VALUES(?,1,?,?,?)
                """, ID, "a".repeat(64), "{\"body\":\"synthetic legacy sample\"}", "{\"askingPriceYuan\":\"3200000.01\"}");
    }
}
