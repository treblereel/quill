package org.treblereel.mcp.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Spring's @Profile values are expressions ("!auth", "a &amp; b", "(a | b) &amp; !c"); several
 * values match when any does. Comparing them as plain names marked @Profile("!auth") inactive under
 * every profile set.
 */
class SpringProfilesTest {

    @Test
    void valuesAreSpringProfileExpressions() {
        Set<String> github = Set.of("github");
        Set<String> githubAuth = Set.of("github", "auth");
        assertEquals(true, SpringProfiles.matches(List.of("!auth"), github));
        assertEquals(false, SpringProfiles.matches(List.of("!auth"), githubAuth));
        assertEquals(true, SpringProfiles.matches(List.of("github & auth"), githubAuth));
        assertEquals(false, SpringProfiles.matches(List.of("github & auth"), github));
        assertEquals(true, SpringProfiles.matches(List.of("ldap | github"), github));
        assertEquals(false, SpringProfiles.matches(List.of("(ldap | github) & !auth"), githubAuth));
        assertEquals(true, SpringProfiles.matches(List.of("ldap", "auth"), githubAuth));
        assertEquals(true, SpringProfiles.matches(List.of(), github));
    }

    @Test
    void mixingAndWithOrWithoutParenthesesIsNoExpression() {
        // Spring rejects "a & b | c"; Quill does not guess a precedence.
        assertNull(SpringProfiles.matches(List.of("a & b | c"), Set.of("c")));
        assertNull(SpringProfiles.matches(List.of("(a"), Set.of("a")));
    }

    @Test
    void aBeanMethodNeedsTheProfilesOfItsClassAndItsOwn() {
        assertEquals(
                List.of("auth & !ldap"), SpringProfiles.combine(List.of("auth"), List.of("!ldap")));
        assertEquals(
                List.of("(a | b) & (c & d)"),
                SpringProfiles.combine(List.of("a", "b"), List.of("c & d")));
        assertEquals(List.of("a", "b"), SpringProfiles.combine(List.of("a", "b"), List.of()));
        assertEquals(List.of("c"), SpringProfiles.combine(List.of(), List.of("c")));
        assertEquals(
                false,
                SpringProfiles.matches(
                        SpringProfiles.combine(List.of("auth"), List.of("ldap")), Set.of("auth")));
    }
}
