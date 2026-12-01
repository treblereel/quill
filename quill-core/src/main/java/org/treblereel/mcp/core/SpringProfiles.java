package org.treblereel.mcp.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Spring @Profile values as Spring reads them: each value is an expression of profile names with
 * "!", "&amp;", "|" and parentheses, "&amp;" and "|" never mixed without parentheses, and a bean
 * matches when any value does.
 */
public final class SpringProfiles {

    private static final Pattern TOKEN = Pattern.compile("\\s*([()&|!]|[^()&|!\\s]+)");
    private static final Pattern NAME = Pattern.compile("!?[^()&|!\\s]+");

    private SpringProfiles() {}

    /**
     * Whether the values match the active profiles; null when a value is no Spring profile
     * expression.
     */
    public static Boolean matches(Collection<String> values, Set<String> active) {
        if (values == null || values.isEmpty()) return true;
        boolean any = false;
        for (String value : values) {
            Boolean match = new Parser(value, active).parse();
            if (match == null) return null;
            any |= match;
        }
        return any;
    }

    /**
     * A @Bean method's profiles: Spring registers it only when its class's @Profile matches and its
     * own does, so both become one expression.
     */
    public static List<String> combine(List<String> classValues, List<String> methodValues) {
        if (classValues.isEmpty()) return List.copyOf(methodValues);
        if (methodValues.isEmpty()) return List.copyOf(classValues);
        return List.of(group(classValues) + " & " + group(methodValues));
    }

    private static String group(List<String> values) {
        if (values.size() == 1) return operand(values.getFirst());
        List<String> operands = new ArrayList<>();
        values.forEach(value -> operands.add(operand(value)));
        return "(" + String.join(" | ", operands) + ")";
    }

    private static String operand(String value) {
        String text = value.strip();
        return NAME.matcher(text).matches() ? text : "(" + text + ")";
    }

    private static final class Parser {
        private final List<String> tokens = new ArrayList<>();
        private final Set<String> active;
        private int next;

        Parser(String value, Set<String> active) {
            this.active = active;
            Matcher token = TOKEN.matcher(value);
            int end = 0;
            while (token.lookingAt()) {
                tokens.add(token.group(1));
                end = token.end();
                token.region(end, value.length());
            }
            if (!value.substring(end).isBlank()) tokens.clear();
        }

        Boolean parse() {
            if (tokens.isEmpty()) return null;
            Boolean result = expression();
            return result != null && next == tokens.size() ? result : null;
        }

        private Boolean expression() {
            Boolean result = unary();
            String operator = null;
            while (result != null && next < tokens.size()) {
                String token = tokens.get(next);
                if (!token.equals("&") && !token.equals("|")) break;
                if (operator != null && !operator.equals(token)) return null;
                operator = token;
                next++;
                Boolean right = unary();
                if (right == null) return null;
                result = token.equals("&") ? result && right : result || right;
            }
            return result;
        }

        private Boolean unary() {
            if (next >= tokens.size()) return null;
            String token = tokens.get(next++);
            switch (token) {
                case "!" -> {
                    Boolean operand = unary();
                    return operand == null ? null : !operand;
                }
                case "(" -> {
                    Boolean inner = expression();
                    if (inner == null || next >= tokens.size() || !tokens.get(next).equals(")"))
                        return null;
                    next++;
                    return inner;
                }
                case "&", "|", ")" -> {
                    return null;
                }
                default -> {
                    return active.contains(token);
                }
            }
        }
    }
}
