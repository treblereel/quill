package org.treblereel.mcp.core;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SourceFileHashesTest {
    @TempDir Path root;
    /** A preparation is a snapshot: its source trees are walked once, whoever asks. */
    @Test void aPreparationWalksItsSourceTreesOnce() throws Exception {
        Path source = Files.createDirectories(root.resolve("src"));
        Files.writeString(source.resolve("A.java"), "class A{}");
        ContentHashes.withinPreparation(() -> {
            var first = SourceFileHashes.captureInputsCached(root, List.of(source));
            Files.writeString(source.resolve("B.java"), "class B{}");
            assertEquals(first, SourceFileHashes.captureInputsCached(root, List.of(source)));
            return null;
        });
        assertEquals(2, SourceFileHashes.captureInputsCached(root, List.of(source)).size());
    }
    @Test void capturesContentDespiteRestoredTimestampAndTracksAdditionAndDeletion() throws Exception {
        Path source = Files.createDirectories(root.resolve("src")), file = Files.writeString(source.resolve("A.java"),"class A{}");
        var before = SourceFileHashes.captureJava(root,List.of(source,source));
        var time = Files.getLastModifiedTime(file);
        Files.writeString(file,"class B{}"); Files.setLastModifiedTime(file,time);
        assertNotEquals(before,SourceFileHashes.captureJava(root,List.of(source)));
        Path extra = Files.writeString(source.resolve("B.java"),"class B{}");
        assertEquals(2,SourceFileHashes.captureJava(root,List.of(source)).size());
        Files.delete(extra); assertEquals(1,SourceFileHashes.captureJava(root,List.of(source)).size());
        Files.delete(file); assertTrue(SourceFileHashes.captureJava(root,List.of(source)).isEmpty());
    }
    @Test void excludesFilesOutsideTheProjectThroughSymlinks() throws Exception {
        Path source = Files.createDirectories(root.resolve("src")), outside = Files.createTempFile("quill-source-", ".java");
        try {
            Files.createSymbolicLink(source.resolve("Outside.java"),outside);
            assertTrue(SourceFileHashes.captureJava(root,List.of(source)).isEmpty());
        } finally { Files.deleteIfExists(outside); }
    }
    @Test void inputHashesSkipPackageManagerTreesAndHiddenDirectories() throws Exception {
        Path source = Files.createDirectories(root.resolve("src"));
        Files.writeString(source.resolve("main.ts"),"export {}");
        for (String dir : List.of("main/webui/node_modules/pkg", "main/webui/.git", "main/webui/.yarn/cache", "bower_components"))
            Files.writeString(Files.createDirectories(source.resolve(dir)).resolve("index.js"),"x");
        Files.writeString(Files.createDirectories(source.resolve("main/webui/src")).resolve("app.ts"),"y");
        assertEquals(List.of("src/main.ts","src/main/webui/src/app.ts"),
                List.copyOf(SourceFileHashes.captureInputsCached(root,List.of(source)).keySet()));
    }
}
