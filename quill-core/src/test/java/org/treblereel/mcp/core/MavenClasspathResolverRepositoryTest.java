package org.treblereel.mcp.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.treblereel.mcp.core.MavenClasspathResolver.EffectiveProject;
import org.treblereel.mcp.core.MavenClasspathResolver.Repository;

class MavenClasspathResolverRepositoryTest {

    private static final String CENTRAL = "https://repo.maven.apache.org/maven2";

    @Test
    void sameIdWithDifferentPoliciesMergesIntoOneRepository() {
        var merged =
                merge(
                        project(new Repository("central", CENTRAL, "", "false")),
                        project(
                                new Repository("central", CENTRAL, "true", "true"),
                                new Repository(
                                        "github", "https://maven.pkg.github.com/org/*", "", "")));

        assertEquals(
                List.of(
                        new Repository("central", CENTRAL, "true", "true"),
                        new Repository("github", "https://maven.pkg.github.com/org/*", "", "")),
                merged);
    }

    @Test
    void policyStaysDisabledOnlyWhenEveryDeclarationDisablesIt() {
        assertEquals(
                List.of(new Repository("central", CENTRAL, "false", "")),
                merge(
                        project(new Repository("central", CENTRAL, "false", "false")),
                        project(new Repository("central", CENTRAL, "false", ""))));
    }

    @Test
    void firstUrlWinsForOneId() {
        assertEquals(
                List.of(new Repository("mirror", "https://a.example/repo", "", "")),
                merge(
                        project(new Repository("mirror", "https://a.example/repo", "", "")),
                        project(new Repository("mirror", "https://b.example/repo", "", ""))));
    }

    private static List<Repository> merge(EffectiveProject... projects) {
        return new ArrayList<>(MavenClasspathResolver.mergeRepositories(List.of(projects)));
    }

    private static EffectiveProject project(Repository... repositories) {
        return new EffectiveProject(
                "g", "a", "1", null, List.of(), List.of(repositories), List.of());
    }
}
