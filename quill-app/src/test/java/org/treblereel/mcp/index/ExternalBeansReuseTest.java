package org.treblereel.mcp.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.db.IndexFixture;
import org.treblereel.mcp.db.IndexWriter;
import org.treblereel.mcp.db.QuillDatabase;
import org.treblereel.mcp.model.ExternalBeanRecord;
import org.treblereel.mcp.model.ExternalInjectionPointRecord;

/** External beans depend only on the dependency jars, so an update reads them from its base. */
class ExternalBeansReuseTest {

    @TempDir Path root;

    private static final List<ExternalBeanRecord> BEANS =
            List.of(
                    new ExternalBeanRecord(
                            1,
                            "lib.Audit",
                            "INTERCEPTOR",
                            "@Dependent",
                            List.of("@Default", "@Any"),
                            List.of(),
                            false,
                            false,
                            10,
                            List.of(),
                            null,
                            List.of("lib.Audit", "java.lang.Object"),
                            "cdi",
                            "g:lib:1",
                            "/repo/g/lib/1/lib-1.jar",
                            List.of(
                                    new ExternalInjectionPointRecord(
                                            "FIELD",
                                            "java.lang.String",
                                            List.of("@Default"),
                                            "name",
                                            List.of(
                                                    "org.eclipse.microprofile.config.inject.ConfigProperty"),
                                            "audit.name",
                                            null,
                                            true)),
                            List.of("@lib.Audited")),
                    new ExternalBeanRecord(
                            2,
                            "lib.Factory",
                            "PRODUCER_METHOD",
                            "@Singleton",
                            List.of(),
                            List.of(),
                            true,
                            true,
                            null,
                            List.of("prod"),
                            "client",
                            List.of("lib.Client"),
                            "spring",
                            null,
                            null,
                            List.of(),
                            List.of()));

    @Test
    void theBaseExternalBeansAreReusedWhenJarsAndIndexerAreUnchanged() {
        Path base = base("jars-1", "1.0");

        assertEquals(BEANS, DatabaseDelta.reusableExternalBeans(base, inputs("jars-1", "1.0")));
    }

    @Test
    void changedJarsOrIndexerOrNoBaseRescan() {
        Path base = base("jars-1", "1.0");

        assertNull(DatabaseDelta.reusableExternalBeans(base, inputs("jars-2", "1.0")));
        assertNull(DatabaseDelta.reusableExternalBeans(base, inputs("jars-1", "1.1")));
        assertNull(DatabaseDelta.reusableExternalBeans(null, inputs("jars-1", "1.0")));
        assertNull(
                DatabaseDelta.reusableExternalBeans(
                        root.resolve("missing.db"), inputs("jars-1", "1.0")));
    }

    private Path base(String jars, String version) {
        Path db = root.resolve("base.db");
        IndexWriter.writeFresh(
                QuillDatabase.createForBulkLoad(db),
                new IndexFixture().metadata(inputs(jars, version)).externalBeans(BEANS).snapshot());
        return db;
    }

    private static Map<String, String> inputs(String jars, String version) {
        return Map.of(
                DatabaseDelta.DEPENDENCY_FINGERPRINT, jars, DatabaseDelta.INDEXER_VERSION, version);
    }
}
