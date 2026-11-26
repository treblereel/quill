package org.treblereel.mcp.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.jboss.jandex.Indexer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Real use (caseflows, 2026-11-26): 203 YAML files that are no configuration (workflow DSLs, JSON
 * schemas, test data) gave 4,244 configuration keys such as "of", "from" and "timeout", against 420
 * from the application files; casehub's JSON schemas gave "type". YAML is configuration when Spring
 * Boot, Spring Cloud, Quarkus or SmallRye read it: application*.yml and bootstrap*.yml, or a file a
 * configuration names in spring.config.name, spring.config.import, quarkus.config.locations or
 * smallrye.config.locations.
 */
class ConfigurationYamlScopeTest {
    @TempDir Path root;

    @Test
    void onlyYamlTheFrameworksReadIsConfiguration() throws Exception {
        Path resources = Files.createDirectories(root.resolve("src/main/resources"));
        Files.writeString(resources.resolve("application.yml"), "server:\n  port: 8080\n");
        Files.writeString(resources.resolve("application-prod.yaml"), "app:\n  mode: prod\n");
        Files.writeString(resources.resolve("bootstrap.yml"), "cloud:\n  name: x\n");
        Files.writeString(
                resources.resolve("application.properties"),
                "spring.config.import=optional:classpath:extra.yml\n"
                        + "quarkus.config.locations=more.yaml\n");
        Files.writeString(resources.resolve("extra.yml"), "extra:\n  key: 1\n");
        Files.writeString(resources.resolve("more.yaml"), "more:\n  key: 2\n");
        Path workflows = Files.createDirectories(resources.resolve("workflows"));
        Files.writeString(
                workflows.resolve("order.yaml"), "of: items\nfrom: start\ntimeout: 10s\n");
        Files.writeString(resources.resolve("schema.yaml"), "type: object\n");
        // A module directory named "bootstrap" makes no file in it a bootstrap file.
        Path module = Files.createDirectories(root.resolve("bootstrap/src/test/resources"));
        Files.writeString(module.resolve("dsl.yaml"), "dsl: v1\n");

        var result =
                ConfigurationScanner.scan(
                        root,
                        List.of(root, root.resolve("bootstrap")),
                        new Indexer().complete(),
                        Map.of(),
                        List.of());

        List<String> yaml =
                result.configuration().definitions().stream()
                        .filter(definition -> definition.kind().equals("yaml_property"))
                        .map(ConfigurationScanner.Definition::key)
                        .sorted()
                        .toList();
        assertEquals(
                List.of("app.mode", "cloud.name", "extra.key", "more.key", "server.port"), yaml);
    }
}
