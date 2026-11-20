package org.treblereel.mcp.mcp.spring;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.mcp.JavaEvidenceFixture;
import org.treblereel.mcp.mcp.TestReads;
import org.treblereel.mcp.mcp.spring.ConditionEvaluator.Activity;
import org.treblereel.mcp.mcp.spring.ConditionEvaluator.Status;
import org.treblereel.mcp.model.BeanRecord;

class ConditionEvaluatorTest {
    @TempDir Path root;

    /** Spring annotation stubs, so fixtures compile and index as a Spring project would. */
    static Map<String, String> stubs() {
        Map<String, String> files = new LinkedHashMap<>();
        String ann =
                "import java.lang.annotation.*; @Retention(RetentionPolicy.RUNTIME) public @interface ";
        files.put(
                "src/main/java/org/springframework/context/annotation/Profile.java",
                "package org.springframework.context.annotation; "
                        + ann
                        + "Profile { String[] value(); }");
        files.put(
                "src/main/java/org/springframework/context/annotation/Conditional.java",
                "package org.springframework.context.annotation; "
                        + ann
                        + "Conditional { Class<?>[] value(); }");
        files.put(
                "src/main/java/org/springframework/context/annotation/Bean.java",
                "package org.springframework.context.annotation; " + ann + "Bean {}");
        files.put(
                "src/main/java/org/springframework/context/annotation/Configuration.java",
                "package org.springframework.context.annotation; " + ann + "Configuration {}");
        files.put(
                "src/main/java/org/springframework/boot/autoconfigure/condition/ConditionalOnProperty.java",
                "package org.springframework.boot.autoconfigure.condition; "
                        + ann
                        + "ConditionalOnProperty { String prefix() default \"\"; String[] name() default {}; String[] value() default {};"
                        + " String havingValue() default \"\"; boolean matchIfMissing() default false; }");
        files.put(
                "src/main/java/org/springframework/boot/autoconfigure/condition/ConditionalOnMissingBean.java",
                "package org.springframework.boot.autoconfigure.condition; "
                        + ann
                        + "ConditionalOnMissingBean { Class<?>[] value() default {}; String[] name() default {}; }");
        files.put("src/main/java/p/Holder.java", "package p; public interface Holder {}");
        return files;
    }

    static final String IMPORTS =
            "package p; import org.springframework.context.annotation.*; import org.springframework.boot.autoconfigure.condition.*; ";

    Jdbi index(Map<String, String> sources) throws Exception {
        Map<String, String> files = stubs();
        files.putAll(sources);
        return JavaEvidenceFixture.index(root, files);
    }

    /** Inserts a Spring @Bean method bean producing p.Holder; returns its id. */
    static int bean(Jdbi db, String declaringClass, String member, String profilesJson) {
        return db.withHandle(
                h ->
                        h.createUpdate(
                                        "INSERT INTO beans(class_id, kind, scope, qualifiers, bean_types, declaring_class_id, member_name, framework, profiles) "
                                                + "SELECT id, 'BEAN_METHOD', 'singleton', '[]', '[\"p.Holder\"]', id, :member, 'spring', :profiles FROM classes WHERE class_name = :cls")
                                .bind("member", member)
                                .bind("profiles", profilesJson)
                                .bind("cls", declaringClass)
                                .executeAndReturnGeneratedKeys("id")
                                .mapTo(Integer.class)
                                .one());
    }

    static Map<Integer, Status> evaluate(
            Jdbi db, String module, List<Integer> ids, String... profiles) throws Exception {
        return TestReads.read(
                db,
                scope -> {
                    List<BeanRecord> beans =
                            new ArrayList<>(scope.beans.findBeansByIds(ids).values());
                    return ConditionEvaluator.evaluate(scope, beans, module, List.of(profiles));
                });
    }

    @Test
    void profileSelectsOneOfTwo() throws Exception {
        var db =
                index(
                        Map.of(
                                "src/main/java/p/Config.java",
                                IMPORTS
                                        + "@Configuration class Config { @Bean @Profile(\"auth\") Holder auth(){return null;} @Bean @Profile(\"ldap\") Holder ldap(){return null;} }"));
        int auth = bean(db, "p.Config", "auth", "[\"auth\"]");
        int ldap = bean(db, "p.Config", "ldap", "[\"ldap\"]");
        var result = evaluate(db, ".", List.of(auth, ldap), "auth");
        assertEquals(Activity.ACTIVE, result.get(auth).activity(), result.toString());
        assertEquals(Activity.INACTIVE, result.get(ldap).activity());
        assertTrue(result.get(ldap).reason().contains("ldap"), result.toString());
    }

    @Test
    void classAndMethodProfilesAreAnded() throws Exception {
        var db =
                index(
                        Map.of(
                                "src/main/java/p/Config.java",
                                IMPORTS
                                        + "@Configuration @Profile(\"ldap\") class Config { @Bean @Profile(\"auth\") Holder auth(){return null;} }"));
        int auth = bean(db, "p.Config", "auth", "[\"ldap\",\"auth\"]");
        assertEquals(
                Activity.INACTIVE, evaluate(db, ".", List.of(auth), "auth").get(auth).activity());
    }

    @Test
    void propertyMatchesAndMissing() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(
                "src/main/java/p/Config.java",
                IMPORTS
                        + "@Configuration class Config { @Bean @ConditionalOnProperty(name=\"app.mode\", havingValue=\"web\") Holder web(){return null;} }");
        files.put("src/main/resources/application.properties", "app.mode=web\n");
        var db = index(files);
        int web = bean(db, "p.Config", "web", null);
        assertEquals(Activity.ACTIVE, evaluate(db, ".", List.of(web)).get(web).activity());

        Map<String, String> absent = new LinkedHashMap<>(files);
        absent.put("src/main/resources/application.properties", "other=1\n");
        root = root.resolve("absent");
        var db2 = index(absent);
        int web2 = bean(db2, "p.Config", "web", null);
        Status status = evaluate(db2, ".", List.of(web2)).get(web2);
        assertEquals(Activity.INACTIVE, status.activity(), status.toString());
        assertTrue(status.reason().contains("not set"), status.toString());
    }

    @Test
    void propertyPlaceholderDepends() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(
                "src/main/java/p/Config.java",
                IMPORTS
                        + "@Configuration class Config { @Bean @ConditionalOnProperty(name=\"app.mode\", havingValue=\"web\") Holder web(){return null;} }");
        files.put("src/main/resources/application.properties", "app.mode=${MODE}\n");
        var db = index(files);
        int web = bean(db, "p.Config", "web", null);
        Status status = evaluate(db, ".", List.of(web)).get(web);
        assertEquals(Activity.DEPENDS, status.activity(), status.toString());
        assertTrue(status.reason().contains("MODE"), status.toString());
    }

    @Test
    void customConditionDepends() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(
                "src/main/java/p/OnSomething.java",
                IMPORTS
                        + "import java.lang.annotation.*; @Retention(RetentionPolicy.RUNTIME) @Conditional(OnSomething.Check.class) public @interface OnSomething { String[] value() default {}; class Check {} }");
        files.put(
                "src/main/java/p/Config.java",
                IMPORTS
                        + "@Configuration class Config { @Bean @OnSomething({\"auth\"}) Holder custom(){return null;} }");
        var db = index(files);
        int custom = bean(db, "p.Config", "custom", null);
        Status status = evaluate(db, ".", List.of(custom), "auth").get(custom);
        assertEquals(Activity.DEPENDS, status.activity(), status.toString());
        assertTrue(status.reason().contains("OnSomething"), status.toString());
    }

    @Test
    void missingBeanYieldsToUnconditional() throws Exception {
        var db =
                index(
                        Map.of(
                                "src/main/java/p/Config.java",
                                IMPORTS
                                        + "@Configuration class Config { @Bean @ConditionalOnMissingBean Holder fallback(){return null;} @Bean Holder plain(){return null;} }"));
        int fallback = bean(db, "p.Config", "fallback", null);
        int plain = bean(db, "p.Config", "plain", null);
        var result = evaluate(db, ".", List.of(fallback, plain));
        assertEquals(Activity.INACTIVE, result.get(fallback).activity(), result.toString());
        assertEquals(Activity.ACTIVE, result.get(plain).activity());
    }

    @Test
    void missingBeanTieDepends() throws Exception {
        var db =
                index(
                        Map.of(
                                "src/main/java/p/Config.java",
                                IMPORTS
                                        + "@Configuration class Config { @Bean @ConditionalOnMissingBean Holder a(){return null;} @Bean @ConditionalOnMissingBean Holder b(){return null;} }"));
        int a = bean(db, "p.Config", "a", null);
        int b = bean(db, "p.Config", "b", null);
        var result = evaluate(db, ".", List.of(a, b));
        assertEquals(Activity.DEPENDS, result.get(a).activity(), result.toString());
        assertTrue(result.get(b).reason().contains("registration order"), result.toString());
    }

    @Test
    void otherModuleIsInactive() throws Exception {
        var db =
                index(
                        Map.of(
                                "src/main/java/p/Config.java",
                                IMPORTS
                                        + "@Configuration class Config { @Bean Holder plain(){return null;} }"));
        db.useHandle(
                h -> h.execute("UPDATE classes SET module = 'm2' WHERE class_name = 'p.Config'"));
        int plain = bean(db, "p.Config", "plain", null);
        Status status = evaluate(db, "m1", List.of(plain)).get(plain);
        assertEquals(Activity.INACTIVE, status.activity(), status.toString());
        assertTrue(status.reason().contains("other module m2"), status.toString());
    }

    @Test
    void acrossApplications() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(
                "src/main/java/p/Config.java",
                IMPORTS
                        + "@Configuration class Config { @Bean @ConditionalOnProperty(name=\"app.mode\", havingValue=\"web\") Holder web(){return null;} }");
        files.put("src/main/resources/application.properties", "app.mode=web\n");
        var db = index(files);
        db.useHandle(
                h -> {
                    h.execute("UPDATE classes SET module = 'core' WHERE class_name = 'p.Config'");
                    h.execute(
                            "UPDATE configuration_definitions SET module = 'app1' WHERE key = 'app.mode'");
                    h.execute(
                            "INSERT INTO module_classpath VALUES ('app1','core',1,'project_dependency'), ('app2','core',1,'project_dependency')");
                });
        int web = bean(db, "p.Config", "web", null);
        var result =
                TestReads.read(
                        db,
                        scope ->
                                ConditionEvaluator.evaluateAcrossApplications(
                                        scope,
                                        new ArrayList<>(
                                                scope.beans.findBeansByIds(List.of(web)).values()),
                                        ActiveProfiles.fromArgument("")));
        assertEquals(Activity.ACTIVE, result.get(web).get("app1").activity(), result.toString());
        assertEquals(Activity.INACTIVE, result.get(web).get("app2").activity(), result.toString());
    }

    @Test
    void methodProfileIsReadFromItsAnnotation() throws Exception {
        // The bean row carries no profiles, so only the method's own @Profile can decide.
        var db =
                index(
                        Map.of(
                                "src/main/java/p/Config.java",
                                IMPORTS
                                        + "@Configuration class Config { @Bean @Profile(\"ldap\") Holder ldap(){return null;} }"));
        int ldap = bean(db, "p.Config", "ldap", null);
        Status status = evaluate(db, ".", List.of(ldap), "auth").get(ldap);
        assertEquals(Activity.INACTIVE, status.activity(), status.toString());
    }

    @Test
    void composedProfileAnnotationDepends() throws Exception {
        // C1: a class-level composed annotation carrying @Profile("dev") and a method
        // @Profile("prod"): the index merges them into one ORed list; Spring needs both.
        Map<String, String> files = new LinkedHashMap<>();
        files.put(
                "src/main/java/p/Dev.java",
                IMPORTS
                        + "import java.lang.annotation.*; @Retention(RetentionPolicy.RUNTIME) @Profile(\"dev\") public @interface Dev {}");
        files.put(
                "src/main/java/p/Config.java",
                IMPORTS
                        + "@Configuration @Dev class Config { @Bean @Profile(\"prod\") Holder prod(){return null;} }");
        var db = index(files);
        int prod = bean(db, "p.Config", "prod", "[\"dev\",\"prod\"]");
        Status status = evaluate(db, ".", List.of(prod), "prod").get(prod);
        assertEquals(Activity.DEPENDS, status.activity(), status.toString());
    }

    @Test
    void composedConditionAnnotationDepends() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(
                "src/main/java/p/OnFeature.java",
                IMPORTS
                        + "import java.lang.annotation.*; @Retention(RetentionPolicy.RUNTIME) @ConditionalOnProperty(name=\"feature\") public @interface OnFeature {}");
        files.put(
                "src/main/java/p/Config.java",
                IMPORTS
                        + "@Configuration class Config { @Bean @OnFeature Holder feature(){return null;} }");
        var db = index(files);
        int feature = bean(db, "p.Config", "feature", null);
        Status status = evaluate(db, ".", List.of(feature)).get(feature);
        assertEquals(Activity.DEPENDS, status.activity(), status.toString());
        assertTrue(status.reason().contains("OnFeature"), status.toString());
    }

    @Test
    void prefixWithTrailingDot() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(
                "src/main/java/p/Config.java",
                IMPORTS
                        + "@Configuration class Config { @Bean @ConditionalOnProperty(prefix=\"app.\", name=\"enabled\", havingValue=\"true\") Holder on(){return null;} }");
        files.put("src/main/resources/application.properties", "app.enabled=true\n");
        var db = index(files);
        int on = bean(db, "p.Config", "on", null);
        Status status = evaluate(db, ".", List.of(on)).get(on);
        assertEquals(Activity.ACTIVE, status.activity(), status.toString());
    }

    @Test
    void relaxedBindingFindsTheKey() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(
                "src/main/java/p/Config.java",
                IMPORTS
                        + "@Configuration class Config { @Bean @ConditionalOnProperty(prefix=\"app\", name=\"my-key\", havingValue=\"on\") Holder on(){return null;} }");
        files.put("src/main/resources/application.properties", "app.myKey=on\n");
        var db = index(files);
        int on = bean(db, "p.Config", "on", null);
        Status status = evaluate(db, ".", List.of(on)).get(on);
        assertEquals(Activity.ACTIVE, status.activity(), status.toString());
    }

    @Test
    void missingBeanWithAnExplicitTargetDepends() throws Exception {
        var db =
                index(
                        Map.of(
                                "src/main/java/p/Config.java",
                                IMPORTS
                                        + "@Configuration class Config { @Bean @ConditionalOnMissingBean(name=\"other\") Holder fallback(){return null;} }"));
        int fallback = bean(db, "p.Config", "fallback", null);
        Status status = evaluate(db, ".", List.of(fallback)).get(fallback);
        assertEquals(Activity.DEPENDS, status.activity(), status.toString());
    }

    @Test
    void missingBeanSeesBeansOutsideTheGivenSlice() throws Exception {
        var db =
                index(
                        Map.of(
                                "src/main/java/p/Config.java",
                                IMPORTS
                                        + "@Configuration class Config { @Bean @ConditionalOnMissingBean Holder fallback(){return null;} @Bean Holder plain(){return null;} }"));
        int fallback = bean(db, "p.Config", "fallback", null);
        bean(db, "p.Config", "plain", null);
        Status status = evaluate(db, ".", List.of(fallback)).get(fallback);
        assertEquals(Activity.INACTIVE, status.activity(), status.toString());
    }

    @Test
    void aCdiBeanDepends() throws Exception {
        var db =
                index(
                        Map.of(
                                "src/main/java/p/Config.java",
                                IMPORTS
                                        + "@Configuration class Config { @Bean Holder plain(){return null;} }"));
        int plain = bean(db, "p.Config", "plain", null);
        db.useHandle(h -> h.execute("UPDATE beans SET framework = 'cdi'"));
        Status status = evaluate(db, ".", List.of(plain)).get(plain);
        assertEquals(Activity.DEPENDS, status.activity(), status.toString());
    }

    @Test
    void profileDecisionsDependWhenAGroupIsUnsettled() throws Exception {
        var db =
                index(
                        Map.of(
                                "src/main/java/p/Config.java",
                                IMPORTS
                                        + "@Configuration class Config { @Bean @Profile(\"mysql\") Holder mysql(){return null;} }"));
        int mysql = bean(db, "p.Config", "mysql", null);
        Status status =
                TestReads.read(
                        db,
                        scope ->
                                ConditionEvaluator.evaluate(
                                                scope,
                                                new ArrayList<>(
                                                        scope.beans
                                                                .findBeansByIds(List.of(mysql))
                                                                .values()),
                                                ".",
                                                List.of("github"),
                                                "group github in application.yml")
                                        .get(mysql));
        assertEquals(Activity.DEPENDS, status.activity(), status.toString());
        assertTrue(status.reason().contains("group github"), status.toString());
    }

    @Test
    void aLibraryModuleIsJudgedByTheApplicationsThatAssembleIt() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(
                "src/main/java/p/Config.java",
                IMPORTS
                        + "@Configuration class Config { @Bean @ConditionalOnProperty(name=\"app.mode\", havingValue=\"web\") Holder web(){return null;} }");
        files.put("src/main/resources/application.properties", "app.mode=web\n");
        var db = index(files);
        db.useHandle(
                h -> {
                    h.execute("UPDATE classes SET module = 'core' WHERE class_name = 'p.Config'");
                    h.execute(
                            "UPDATE configuration_definitions SET module = 'app1' WHERE key = 'app.mode'");
                    h.execute(
                            "INSERT INTO module_classpath VALUES ('app1','core',1,'project_dependency')");
                });
        int web = bean(db, "p.Config", "web", null);
        Status status =
                TestReads.read(
                        db,
                        scope ->
                                ConditionEvaluator.evaluateForModule(
                                                scope,
                                                new ArrayList<>(
                                                        scope.beans
                                                                .findBeansByIds(List.of(web))
                                                                .values()),
                                                "core",
                                                ActiveProfiles.fromArgument("x"))
                                        .get(web));
        assertEquals(Activity.ACTIVE, status.activity(), status.toString());
    }
}
