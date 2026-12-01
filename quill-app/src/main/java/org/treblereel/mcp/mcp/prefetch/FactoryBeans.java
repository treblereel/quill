package org.treblereel.mcp.mcp.prefetch;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.treblereel.mcp.db.ReadQueryContext;
import org.treblereel.mcp.model.ClassRecord;

/**
 * Spring exposes a FactoryBean class bean's getObject() product under the bean name and the factory
 * itself under "&" + name. Apollo AQ-002: a package line that listed RestTemplateFactory as a plain
 * class bean led Claude to answer that no bean is produced by a FactoryBean.
 */
final class FactoryBeans {

    private static final String FACTORY_BEAN = "org.springframework.beans.factory.FactoryBean";
    private static final String SMART_FACTORY_BEAN =
            "org.springframework.beans.factory.SmartFactoryBean";
    private static final Pattern QUALIFIER = Pattern.compile("@Qualifier\\(\\\\?\"([^\"\\\\]+)");
    private static final int MAX_DEPTH = 8;

    private FactoryBeans() {}

    /**
     * "; FactoryBean: the name x resolves to its product T, the factory itself is &x", or "" when
     * the class does not implement FactoryBean.
     */
    static String note(ReadQueryContext db, String className, Object qualifiers) {
        if (className == null || !implementsFactoryBean(db, className)) return "";
        String name = beanName(className, qualifiers);
        return "; FactoryBean: the name "
                + name
                + " resolves to its product "
                + product(db, className)
                + ", the factory itself is &"
                + name;
    }

    static boolean implementsFactoryBean(ReadQueryContext db, String className) {
        String current = className;
        for (int depth = 0; current != null && depth < MAX_DEPTH; depth++) {
            ClassRecord cls =
                    db.symbols.findClassesByName(current).stream().findFirst().orElse(null);
            if (cls == null) return false;
            if (cls.interfaces() != null
                    && (cls.interfaces().contains(FACTORY_BEAN)
                            || cls.interfaces().contains(SMART_FACTORY_BEAN))) return true;
            current = "java.lang.Object".equals(cls.superclass()) ? null : cls.superclass();
        }
        return false;
    }

    /** The return type of the non-bridge getObject(); "an undetermined type" when not indexed. */
    static String product(ReadQueryContext db, String className) {
        String current = className;
        for (int depth = 0; current != null && depth < MAX_DEPTH; depth++) {
            for (var method : db.symbols.findInheritableMethods(current)) {
                String signature = String.valueOf(method.signature());
                if (!"getObject".equals(method.name()) || !signature.startsWith("getObject():"))
                    continue;
                String type = signature.substring("getObject():".length());
                if (!type.isBlank() && !"java.lang.Object".equals(type)) return type;
            }
            ClassRecord cls =
                    db.symbols.findClassesByName(current).stream().findFirst().orElse(null);
            current =
                    cls == null || "java.lang.Object".equals(cls.superclass())
                            ? null
                            : cls.superclass();
        }
        return "an undetermined type";
    }

    private static String beanName(String className, Object qualifiers) {
        Matcher named = QUALIFIER.matcher(String.valueOf(qualifiers));
        if (named.find()) return named.group(1);
        String simple = className.substring(className.lastIndexOf('.') + 1);
        simple = simple.substring(simple.lastIndexOf('$') + 1);
        return Character.toLowerCase(simple.charAt(0)) + simple.substring(1);
    }
}
