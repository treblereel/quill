package org.treblereel.mcp.mcp.spring;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ProfileExpressionTest {
    private static final Set<String> ACTIVE = Set.of("github", "auth", "mysql");

    private static boolean matches(String... values) {
        return ProfileExpression.matches(List.of(values), ACTIVE);
    }

    @Test
    void plainNamesAreOred() {
        assertTrue(matches("auth"));
        assertFalse(matches("ldap"));
        assertTrue(matches("ldap", "auth"));
    }

    @Test
    void negation() {
        assertFalse(matches("!auth"));
        assertTrue(matches("!ldap"));
    }

    @Test
    void andOrAndParentheses() {
        assertTrue(matches("github & auth"));
        assertFalse(matches("github & ldap"));
        assertTrue(matches("ldap | mysql"));
        assertTrue(matches("!(ldap | oidc)"));
        assertTrue(matches("github & (ldap | auth)"));
    }

    @Test
    void mixingAndWithOrWithoutParenthesesIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> matches("a & b | c"));
    }

    @Test
    void unbalancedParenthesesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> matches("(auth"));
    }
}
