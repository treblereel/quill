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
    void candidatesOfAnInjectionPointAreMarkedUnderThePromptProfilesActiveFirst() throws Exception {
        ObjectNode packet =
                (ObjectNode)
                        new ObjectMapper()
                                .readTree(
                                        """
                {"facts":[{"kind":"injection_point","injection_point":{"resolution":"ambiguous",
                 "resolution_trace":{"candidates":[
                  {"member":"ldapHolder","profiles":["ldap"],"conditions":[],"disposition":"eligible"},
                  {"member":"defaultHolder","conditions":["@ConditionalOnMissingProfile([auth, ldap])"],"disposition":"eligible"},
                  {"member":"authHolder","profiles":["auth"],"conditions":["@ConditionalOnMissingBean"],"disposition":"eligible"},
                  {"member":"plainHolder","disposition":"eligible"}]}}}]}
                """);

        ProfileActivation.annotate(
                packet, "With spring.profiles.active=github,auth, what is injected?");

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
        assertEquals(
                List.of(
                        "authHolder: active under github,auth",
                        "plainHolder: active under github,auth",
                        "ldapHolder: inactive under github,auth",
                        "defaultHolder: inactive under github,auth"),
                marked);
    }
}
