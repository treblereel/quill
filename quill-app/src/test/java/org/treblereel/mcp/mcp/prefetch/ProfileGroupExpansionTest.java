package org.treblereel.mcp.mcp.prefetch;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.mcp.JavaEvidenceFixture;
import org.treblereel.mcp.mcp.TestReads;

/**
 * Spring Boot activates a profile's group (spring.profiles.group.github = mysql, as in Apollo's
 * portal, configservice, adminservice and assembly) and spring.profiles.include with it; marking
 * only the profiles the prompt names called @Profile("mysql") a non-match under github.
 */
class ProfileGroupExpansionTest {
    @TempDir Path root;

    @Test
    void groupsAndIncludesOfTheMainConfigurationJoinTheGivenProfiles() throws Exception {
        Jdbi db = JavaEvidenceFixture.index(root, "package p; class A {}");
        Path resources = Files.createDirectories(root.resolve("app/src/main/resources"));
        Files.writeString(
                resources.resolve("application.properties"),
                "spring.profiles.group.github = mysql\nspring.profiles.include=metrics\n");
        Files.writeString(
                resources.resolve("application.yml"),
                "spring:\n  profiles:\n    group:\n      mysql: [h2, pool]\n");
        // Spring Boot rejects groups in a profile-specific file; Quill does not read them there.
        Files.writeString(
                resources.resolve("application-mysql.properties"),
                "spring.profiles.group.mysql=bad\n");
        Path tests = Files.createDirectories(root.resolve("app/src/test/resources"));
        Files.writeString(
                tests.resolve("application.properties"), "spring.profiles.include=fake\n");
        db.useHandle(
                h -> {
                    String insert =
                            "INSERT INTO configuration_definitions(key, kind, file, line, module, source_set, evidence) VALUES (?, ?, ?, ?, 'app', ?, '{}')";
                    String main = "app/src/main/resources/";
                    h.execute(
                            insert,
                            "spring.profiles.group.github",
                            "property",
                            main + "application.properties",
                            1,
                            "main");
                    h.execute(
                            insert,
                            "spring.profiles.include",
                            "property",
                            main + "application.properties",
                            2,
                            "main");
                    h.execute(
                            insert,
                            "spring.profiles.group.mysql",
                            "yaml_property",
                            main + "application.yml",
                            4,
                            "main");
                    h.execute(
                            insert,
                            "spring.profiles.group.mysql",
                            "property",
                            main + "application-mysql.properties",
                            1,
                            "main");
                    h.execute(
                            insert,
                            "spring.profiles.include",
                            "property",
                            "app/src/test/resources/application.properties",
                            1,
                            "test");
                });
        ObjectNode packet =
                (ObjectNode)
                        new ObjectMapper()
                                .readTree(
                                        """
                {"facts":[{"kind":"injection_point","injection_point":{"resolution_trace":{"candidates":[
                  {"member":"ldap","profiles":["ldap"]},{"member":"bad","profiles":["bad"]},
                  {"member":"fake","profiles":["fake"]},{"member":"pool","profiles":["pool"]},
                  {"member":"metrics","profiles":["metrics"]},{"member":"mysql","profiles":["mysql"]}]}}}]}
                """);

        TestReads.read(
                db,
                scope -> {
                    ProfileActivation.annotate(
                            scope, root, packet, "Run with spring.profiles.active=github.");
                    return null;
                });

        List<String> marked = new ArrayList<>();
        for (JsonNode candidate : packet.at("/facts/0/injection_point/resolution_trace/candidates"))
            marked.add(
                    candidate.path("member").asText()
                            + ": "
                            + candidate.path("profile_status").asText());
        String label = "github (+metrics,mysql,h2,pool from spring.profiles.group/include)";
        assertEquals(
                List.of(
                        "pool: @Profile matches " + label,
                        "metrics: @Profile matches " + label,
                        "mysql: @Profile matches " + label,
                        "ldap: @Profile does not match " + label,
                        "bad: @Profile does not match " + label,
                        "fake: @Profile does not match " + label),
                marked);
    }
}
