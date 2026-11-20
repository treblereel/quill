package org.treblereel.mcp.mcp.spring;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Spring's {@code @Profile} matching: the values are ORed, and each value is an expression of
 * profile names with {@code !}, {@code &}, {@code |} and parentheses, where {@code &} and {@code |}
 * cannot be mixed without parentheses (as {@code Profiles.of} rejects it).
 */
public final class ProfileExpression {

    private ProfileExpression() {}

    /** True when any value matches the active profiles; a malformed value throws. */
    public static boolean matches(List<String> profileValues, Set<String> active) {
        boolean any = false;
        for (String value : profileValues) any |= new Parser(value, active).parse();
        return any;
    }

    /** The profile names an expression mentions. */
    public static Set<String> names(String expression) {
        Set<String> names = new java.util.LinkedHashSet<>();
        for (String token : expression.split("[\\s!&|()]+")) if (!token.isEmpty()) names.add(token);
        return names;
    }

    private static final class Parser {
        private final List<String> tokens = new ArrayList<>();
        private final Set<String> active;
        private final String source;
        private int position;

        Parser(String source, Set<String> active) {
            this.source = source;
            this.active = active;
            int i = 0;
            while (i < source.length()) {
                char c = source.charAt(i);
                if (Character.isWhitespace(c)) i++;
                else if ("!&|()".indexOf(c) >= 0) {
                    tokens.add(String.valueOf(c));
                    i++;
                } else {
                    int start = i;
                    while (i < source.length()
                            && !Character.isWhitespace(source.charAt(i))
                            && "!&|()".indexOf(source.charAt(i)) < 0) i++;
                    tokens.add(source.substring(start, i));
                }
            }
        }

        boolean parse() {
            if (tokens.isEmpty()) throw malformed();
            boolean result = expression();
            if (position != tokens.size()) throw malformed();
            return result;
        }

        /** A unary term, then either only {@code &} or only {@code |} operators. */
        private boolean expression() {
            boolean result = unary();
            String operator = null;
            while (position < tokens.size() && (peek("&") || peek("|"))) {
                String next = tokens.get(position++);
                if (operator != null && !operator.equals(next)) throw malformed();
                operator = next;
                boolean right = unary();
                result = next.equals("&") ? result && right : result || right;
            }
            return result;
        }

        private boolean unary() {
            if (position >= tokens.size()) throw malformed();
            String token = tokens.get(position++);
            switch (token) {
                case "!":
                    return !unary();
                case "(":
                    boolean inner = expression();
                    if (position >= tokens.size() || !tokens.get(position++).equals(")"))
                        throw malformed();
                    return inner;
                case "&", "|", ")":
                    throw malformed();
                default:
                    return active.contains(token);
            }
        }

        private boolean peek(String token) {
            return tokens.get(position).equals(token);
        }

        private IllegalArgumentException malformed() {
            return new IllegalArgumentException("Malformed profile expression: " + source);
        }
    }
}
