package org.treblereel.mcp.mcp.prefetch;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Apollo AQ-013 (Codex, 2026-11-25): the injection point fact listed four UserInfoHolder
 * candidates, all "eligible", while the prompt set spring.profiles.active=github,auth; Codex read
 * Spring's autowire candidate selection to decide among them.
 */
class InjectionPointProfileActivationTest {

    @Test
    void candidatesOfAnInjectionPointAreMarkedByTheirProfileExpressionsMatchesFirst()
            throws Exception {
        ObjectNode packet = packet();

        ProfileActivation.annotate(
                packet, "With spring.profiles.active=github,auth, what is injected?");

        assertEquals(
                List.of(
                        "authHolder: @Profile matches github,auth",
                        "defaultHolder: no @Profile",
                        "oddHolder: @Profile not evaluated",
                        "plainHolder: no @Profile",
                        "ldapHolder: @Profile does not match github,auth",
                        "notAuthHolder: @Profile does not match github,auth"),
                marked(packet));
    }

    /** Spring Boot also reads the profiles from the SPRING_PROFILES_ACTIVE environment variable. */
    @Test
    void theEnvironmentVariableSetsTheProfilesToo() throws Exception {
        ObjectNode packet = packet();

        ProfileActivation.annotate(
                packet, "Run with SPRING_PROFILES_ACTIVE=github: what is injected?");

        assertEquals("notAuthHolder: @Profile matches github", marked(packet).get(0));
    }

    private static ObjectNode packet() throws Exception {
        // defaultHolder's condition is a project's own annotation: Quill does not know what it
        // checks, so it states the condition and no verdict.
        return (ObjectNode)
                new ObjectMapper()
                        .readTree(
                                """
                {"facts":[{"kind":"injection_point","injection_point":{"resolution":"ambiguous",
                 "resolution_trace":{"candidates":[
                  {"member":"ldapHolder","profiles":["ldap"],"conditions":[],"disposition":"eligible"},
                  {"member":"defaultHolder","conditions":["@ConditionalOnMissingProfile([auth, ldap])"],"disposition":"eligible"},
                  {"member":"authHolder","profiles":["auth"],"conditions":["@ConditionalOnMissingBean"],"disposition":"eligible"},
                  {"member":"notAuthHolder","profiles":["!auth"],"disposition":"eligible"},
                  {"member":"oddHolder","profiles":["a & b | c"],"disposition":"eligible"},
                  {"member":"plainHolder","disposition":"eligible"}]}}}]}
                """);
    }

    private static List<String> marked(ObjectNode packet) {
        List<String> marked = new ArrayList<>();
        for (JsonNode candidate :
                packet.path("facts")
                        .path(0)
                        .path("injection_point")
                        .path("resolution_trace")
                        .path("candidates"))
            marked.add(
                    candidate.path("member").asText()
                            + ": "
                            + candidate.path("profile_status").asText());
        return marked;
    }
}
