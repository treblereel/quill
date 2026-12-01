package org.treblereel.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The indexer version names one build, so code changes between snapshot builds are seen. */
class IndexerVersionTest {

    @Test
    void aBuildTimeIsPartOfTheIndexerVersion() {
        assertEquals(
                "1.0-SNAPSHOT+20261124101500123",
                QuillTopCommand.indexerVersion("1.0-SNAPSHOT", "20261124101500123"));
    }

    @Test
    void withoutABuildTimeTheVersionHoldsForThisProcessOnly() {
        String missing = QuillTopCommand.indexerVersion("dev", null);
        String unfiltered = QuillTopCommand.indexerVersion("dev", "${quill.build.time}");

        assertTrue(missing.startsWith("dev+process-"), missing);
        assertEquals(missing, unfiltered);
        assertNotEquals("dev", missing);
    }

    @Test
    void theRunningBuildHasABuildTime() {
        String version = QuillTopCommand.indexerVersion();

        assertFalse(version.contains("process-"), version);
        assertFalse(version.contains("${"), version);
    }
}
