package org.treblereel.mcp.mcp.support;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.model.MetaEnvelope;

/**
 * caseflows (2026-11-27): the index was six commits behind, 45 of 6,522 Java files in 10 of 637
 * modules, and every answer was low confidence with a build_required warning, about untouched
 * classes too. Two things kept the relevance rule from engaging: any changed build file bore on
 * every answer (23% of the project's commits touch a pom), and two stale reasons came without a
 * list of files. A build file bears on the targets its directory holds or whose build names it,
 * and a reason whose files are listed is a file reason.
 */
class StaleRelevanceBuildFilesTest {
    @TempDir Path root;

    private static final String TARGET = "service/src/main/java/p/Target.java";

    @BeforeEach
    void project() throws Exception {
        String parent = "<parent><groupId>acme</groupId><artifactId>parent</artifactId></parent>";
        write("pom.xml", "<project><groupId>acme</groupId><artifactId>parent</artifactId></project>");
        write("service/pom.xml", "<project>" + parent + "<artifactId>service</artifactId></project>");
        write("other/pom.xml", "<project>" + parent + "<artifactId>other</artifactId></project>");
        write(TARGET, "package p; class Target {}");
    }

    private void write(String path, String text) throws Exception {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private static MetaEnvelope stale(String... reasons) {
        return new MetaEnvelope(
                "index", "2026-11-27T00:00:00Z", "a", "b", true, false, 0, 0, true,
                List.of(reasons), true, 0, 0, 0);
    }

    private boolean unrelated(String changed, Set<String> targetFiles) {
        return StaleRelevance.unrelated(
                root,
                stale("commit_changed_after_index"),
                Set.of(changed),
                Set.of("Target"),
                targetFiles,
                "p.Target");
    }

    @Test
    void aSiblingModulesBuildFileDoesNotBearOnTheTarget() {
        assertTrue(unrelated("other/pom.xml", Set.of(TARGET)));
    }

    @Test
    void theTargetsOwnAndParentBuildFilesBearOnIt() {
        assertFalse(unrelated("service/pom.xml", Set.of(TARGET)));
        assertFalse(unrelated("pom.xml", Set.of(TARGET)));
    }

    @Test
    void aBuildFileTheTargetsBuildNamesBearsOnIt() throws Exception {
        write("bom/pom.xml", "<project><parent><groupId>acme</groupId><artifactId>parent</artifactId></parent>"
                + "<artifactId>acme-bom</artifactId></project>");
        assertTrue(unrelated("bom/pom.xml", Set.of(TARGET)), "nothing imports it");

        write("service/pom.xml", "<project><artifactId>service</artifactId><dependencyManagement>"
                + "<dependency><groupId>acme</groupId>\n  <artifactId>acme-bom</artifactId>"
                + "<scope>import</scope></dependency></dependencyManagement></project>");
        assertFalse(unrelated("bom/pom.xml", Set.of(TARGET)), "the target's module imports it");
    }

    /**
     * caseflows: aggregators are named "parent" in their own group, and every pom has a parent
     * element. Only the same group and artifact is a reference.
     */
    @Test
    void anArtifactOfTheSameNameInAnotherGroupIsNotAReference() throws Exception {
        write("pom.xml", "<project><groupId>acme</groupId><artifactId>parent</artifactId></project>");
        write("service/pom.xml", "<project><parent><groupId>acme</groupId><artifactId>parent</artifactId>"
                + "</parent><artifactId>service</artifactId></project>");
        write("other/pom.xml", "<project><groupId>acme.other</groupId><artifactId>parent</artifactId>"
                + "</project>");
        assertTrue(unrelated("other/pom.xml", Set.of(TARGET)));

        // A reference whose group is a property cannot be told apart.
        write("service/pom.xml", "<project><artifactId>service</artifactId><dependency>"
                + "<groupId>${other.group}</groupId><artifactId>parent</artifactId></dependency></project>");
        assertFalse(unrelated("other/pom.xml", Set.of(TARGET)));
    }

    @Test
    void projectWideAndUnreadableBuildFilesBearOnEveryTarget() throws Exception {
        write("other/settings.gradle", "include 'x'");
        assertFalse(unrelated("other/settings.gradle", Set.of(TARGET)));
        assertFalse(unrelated("other/gradle.properties", Set.of(TARGET)));
        // Removed: what it declared is gone, which the index still shows.
        Files.delete(root.resolve("other/pom.xml"));
        assertFalse(unrelated("other/pom.xml", Set.of(TARGET)));
    }

    /**
     * caseflows: case.yaml and worker.yaml changed, and an answer that said "case" and "worker"
     * was taken to name their classes. Only a JVM source declares a class of its file's name; a
     * resource bears on an answer through its text.
     */
    @Test
    void aChangedResourceIsNotAClassTheAnswerNames() throws Exception {
        write("other/src/test/resources/calls/case.yaml", "steps: []");
        assertTrue(
                StaleRelevance.unrelated(
                        root,
                        stale("commit_changed_after_index"),
                        Set.of("other/src/test/resources/calls/case.yaml"),
                        Set.of("Target"),
                        Set.of(TARGET),
                        "p.Target is used in one case"));

        write("other/src/test/resources/calls/wiring.yaml", "bean: p.Target");
        assertFalse(
                unrelated("other/src/test/resources/calls/wiring.yaml", Set.of(TARGET)),
                "a resource whose text names the target bears on it");

        write("other/src/main/java/q/Case.java", "package q; class Case {}");
        assertFalse(
                StaleRelevance.unrelated(
                        root,
                        stale("commit_changed_after_index"),
                        Set.of("other/src/main/java/q/Case.java"),
                        Set.of("Target"),
                        Set.of(TARGET),
                        "p.Target is used by q.Case"),
                "a changed class the answer names bears on it");
    }

    @Test
    void withoutATargetFileABuildFileBearsOnTheAnswer() {
        assertFalse(unrelated("other/pom.xml", Set.of()));
    }

    @Test
    void aReasonWhoseFilesAreListedIsAFileReason() throws Exception {
        write("other/src/main/java/q/Other.java", "package q; class Other {}");
        Set<String> changed = Set.of("other/src/main/java/q/Other.java");
        MetaEnvelope freshness =
                stale(
                        "commit_changed_after_index",
                        "indexed_jvm_sources_changed",
                        "compiled_snapshot_changed");

        assertFalse(
                StaleRelevance.unrelated(
                        root, freshness, changed, Set.of("Target"), Set.of(TARGET), "p.Target"),
                "an aggregate reason cannot be compared");
        assertTrue(
                StaleRelevance.unrelated(
                        root,
                        freshness,
                        changed,
                        Set.of("Target"),
                        Set.of(TARGET),
                        "p.Target",
                        Set.of("indexed_jvm_sources_changed", "compiled_snapshot_changed")));
        assertFalse(
                StaleRelevance.unrelated(
                        root,
                        freshness,
                        changed,
                        Set.of("Target"),
                        Set.of(TARGET),
                        "p.Target",
                        Set.of("indexed_jvm_sources_changed")),
                "one reason is still aggregate");
    }
}
