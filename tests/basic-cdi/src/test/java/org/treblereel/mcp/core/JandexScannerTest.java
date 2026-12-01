package org.treblereel.mcp.core;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jboss.jandex.Index;
import org.jboss.jandex.Indexer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.fixture.*;
import org.treblereel.mcp.model.ClassRecord;

class JandexScannerTest {

    private static final Runnable ANONYMOUS_FIXTURE =
            new Runnable() {
                @Override
                public void run() {}
            };

    @TempDir Path tempDir;
    Index index;

    @BeforeEach
    void setUp() throws Exception {
        Indexer indexer = new Indexer();
        for (Class<?> cls :
                List.of(
                        PaymentService.class,
                        StripePaymentService.class,
                        MockPaymentService.class,
                        OrderService.class,
                        OrderDTO.class,
                        Premium.class,
                        RootMarker.class,
                        ComposedMarker.class,
                        MetaAnnotated.class)) {
            indexer.indexClass(cls);
        }
        index = indexer.complete();
    }

    @Test
    void extractsAllClasses() {
        List<ClassRecord> classes = JandexScanner.extractClasses(index);
        assertEquals(9, classes.size());
    }

    @Test
    void identifiesInterfaces() {
        List<ClassRecord> classes = JandexScanner.extractClasses(index);
        ClassRecord paymentService =
                classes.stream()
                        .filter(c -> c.className().endsWith("PaymentService"))
                        .findFirst()
                        .orElseThrow();
        assertEquals("INTERFACE", paymentService.kind());
    }

    @Test
    void identifiesRecords() {
        List<ClassRecord> classes = JandexScanner.extractClasses(index);
        ClassRecord dto =
                classes.stream()
                        .filter(c -> c.className().endsWith("OrderDTO"))
                        .findFirst()
                        .orElseThrow();
        assertEquals("RECORD", dto.kind());
    }

    @Test
    void identifiesAnnotations() {
        List<ClassRecord> classes = JandexScanner.extractClasses(index);
        ClassRecord premium =
                classes.stream()
                        .filter(c -> c.className().endsWith("Premium"))
                        .findFirst()
                        .orElseThrow();
        assertEquals("ANNOTATION", premium.kind());
    }

    @Test
    void marksBeans() {
        List<ClassRecord> classes = JandexScanner.extractClasses(index);
        ClassRecord stripe =
                classes.stream()
                        .filter(c -> c.className().endsWith("StripePaymentService"))
                        .findFirst()
                        .orElseThrow();
        assertTrue(stripe.isBean());

        ClassRecord dto =
                classes.stream()
                        .filter(c -> c.className().endsWith("OrderDTO"))
                        .findFirst()
                        .orElseThrow();
        assertFalse(dto.isBean());
    }

    @Test
    void capturesSuperclassAndInterfaces() {
        List<ClassRecord> classes = JandexScanner.extractClasses(index);
        ClassRecord stripe =
                classes.stream()
                        .filter(c -> c.className().endsWith("StripePaymentService"))
                        .findFirst()
                        .orElseThrow();
        assertTrue(stripe.interfaces().stream().anyMatch(i -> i.contains("PaymentService")));
    }

    @Test
    void extractsDirectAndMetaClassAnnotationsWithoutConflatingThem() {
        List<ClassRecord> classes = JandexScanner.extractClasses(index);
        Map<String, Integer> ids =
                classes.stream()
                        .collect(
                                Collectors.toMap(
                                        ClassRecord::className,
                                        value -> classes.indexOf(value) + 1));

        var annotations = JandexScanner.extractClassAnnotations(index, index, ids);
        int classId = ids.get(MetaAnnotated.class.getName());

        assertTrue(
                annotations.stream()
                        .anyMatch(
                                value ->
                                        value.classId() == classId
                                                && value.annotationName()
                                                        .equals(ComposedMarker.class.getName())
                                                && value.direct()
                                                && value.viaAnnotation() == null));
        assertTrue(
                annotations.stream()
                        .anyMatch(
                                value ->
                                        value.classId() == classId
                                                && value.annotationName()
                                                        .equals(RootMarker.class.getName())
                                                && !value.direct()
                                                && value.viaAnnotation()
                                                        .equals(ComposedMarker.class.getName())));
    }

    @Test
    void extractsDeclaredFieldsConstructorsAndMethods() {
        List<ClassRecord> classes = JandexScanner.extractClasses(index);
        Map<String, Integer> ids =
                classes.stream()
                        .collect(
                                Collectors.toMap(
                                        ClassRecord::className,
                                        value -> classes.indexOf(value) + 1));

        var members = JandexScanner.extractClassMembers(index, ids);
        int orderService = ids.get(OrderService.class.getName());

        assertTrue(
                members.stream()
                        .anyMatch(
                                member ->
                                        member.classId() == orderService
                                                && member.kind().equals("FIELD")
                                                && member.name().equals("paymentService")
                                                && member.descriptor().startsWith("L")
                                                && member.annotations()
                                                        .contains("jakarta.inject.Inject")));
        assertTrue(
                members.stream()
                        .anyMatch(
                                member ->
                                        member.classId() == orderService
                                                && member.kind().equals("CONSTRUCTOR")
                                                && member.descriptor().endsWith(")V")));
        assertTrue(
                members.stream()
                        .anyMatch(
                                member ->
                                        member.classId() == orderService
                                                && member.kind().equals("METHOD")
                                                && member.descriptor()
                                                        .startsWith("(Ljava/lang/String;)")
                                                && member.signature()
                                                        .contains(
                                                                "createOrder(java.lang.String)")));
    }

    @Test
    void givesAnonymousClassConstructorsAStableNonNullName() throws Exception {
        Indexer indexer = new Indexer();
        indexer.indexClass(ANONYMOUS_FIXTURE.getClass());
        Index anonymousIndex = indexer.complete();
        List<ClassRecord> classes = JandexScanner.extractClasses(anonymousIndex);
        Map<String, Integer> ids = Map.of(ANONYMOUS_FIXTURE.getClass().getName(), 1);

        var constructor =
                JandexScanner.extractClassMembers(anonymousIndex, ids).stream()
                        .filter(member -> member.kind().equals("CONSTRUCTOR"))
                        .findFirst()
                        .orElseThrow();

        assertEquals("<init>", constructor.name());
        assertTrue(constructor.signature().startsWith("<init>("));
        assertEquals(1, classes.size());
    }

    static class ParameterNamesFixture {
        boolean charge(String customerId, int attempts) {
            return customerId.length() > attempts;
        }
    }

    @Test
    void indexesMethodParameterNamesFromBytecode() throws Exception {
        Indexer indexer = new Indexer();
        indexer.indexClass(ParameterNamesFixture.class);

        var charge =
                JandexScanner.extractClassMembers(
                                indexer.complete(),
                                Map.of(ParameterNamesFixture.class.getName(), 1))
                        .stream()
                        .filter(member -> member.name().equals("charge"))
                        .findFirst()
                        .orElseThrow();

        assertEquals(List.of("customerId", "attempts"), charge.parameterNames());
    }

    @Test
    void retainsExactMethodParameterAnnotationLocation() throws Exception {
        Indexer indexer = new Indexer();
        indexer.indexClass(ObserverParam.class);
        indexer.indexClass(ObserverFixture.class);
        Index observerIndex = indexer.complete();

        var observe =
                JandexScanner.extractClassMembers(
                                observerIndex, Map.of(ObserverFixture.class.getName(), 1))
                        .stream()
                        .filter(member -> member.kind().equals("METHOD"))
                        .filter(member -> member.name().equals("observe"))
                        .findFirst()
                        .orElseThrow();

        assertTrue(observe.annotations().contains(ObserverParam.class.getName()));
        var annotation =
                observe.annotationDetails().stream()
                        .filter(
                                value ->
                                        value.annotationName()
                                                .equals(ObserverParam.class.getName()))
                        .findFirst()
                        .orElseThrow();
        assertEquals("METHOD_PARAMETER", annotation.targetKind());
        assertEquals(0, annotation.parameterIndex());
        assertEquals("java.lang.String", annotation.parameterType());
        assertTrue(
                annotation.parameterName().equals("event")
                        || annotation.parameterName().equals("arg0"));
    }

    @Test
    void storesErasedDescriptorsForGenericMembers() throws Exception {
        Indexer indexer = new Indexer();
        indexer.indexClass(GenericFixture.class);
        Index genericIndex = indexer.complete();

        var members =
                JandexScanner.extractClassMembers(
                        genericIndex, Map.of(GenericFixture.class.getName(), 1));
        var classGeneric =
                members.stream()
                        .filter(member -> member.name().equals("classGeneric"))
                        .findFirst()
                        .orElseThrow();
        var methodGeneric =
                members.stream()
                        .filter(member -> member.name().equals("methodGeneric"))
                        .findFirst()
                        .orElseThrow();

        assertEquals("(Ljava/lang/Number;)Ljava/lang/Number;", classGeneric.descriptor());
        assertEquals(
                "(Ljava/lang/CharSequence;)Ljava/lang/CharSequence;", methodGeneric.descriptor());
    }

    @Test
    void resolvesSourcesInRootOrderAndCountsTokens() throws Exception {
        Path relative = Path.of("org/treblereel/mcp/fixture/PaymentService.java");
        Path first = tempDir.resolve("first");
        Path second = tempDir.resolve("second");
        Files.createDirectories(first.resolve(relative).getParent());
        Files.createDirectories(second.resolve(relative).getParent());
        Files.writeString(
                first.resolve(relative),
                "package org.treblereel.mcp.fixture; public interface PaymentService {}");
        Files.writeString(second.resolve(relative), "ignored duplicate source");

        ClassRecord paymentService =
                JandexScanner.extractClasses(index, List.of(first, second)).stream()
                        .filter(record -> record.className().endsWith("PaymentService"))
                        .findFirst()
                        .orElseThrow();

        assertEquals(first.resolve(relative).toString(), paymentService.sourceFile());
        assertTrue(paymentService.sourceTokens() > 0);
    }

    @Test
    void countsMultipleMatchedSourcesExactly() throws Exception {
        Path sourceRoot = tempDir.resolve("sources");
        Map<String, String> sources =
                Map.of(
                        "PaymentService",
                                "package org.treblereel.mcp.fixture; interface PaymentService {}",
                        "StripePaymentService",
                                "package org.treblereel.mcp.fixture; class StripePaymentService {}",
                        "OrderDTO",
                                "package org.treblereel.mcp.fixture; record OrderDTO(String id) {}");
        for (var entry : sources.entrySet()) {
            Path source =
                    sourceRoot
                            .resolve("org/treblereel/mcp/fixture/")
                            .resolve(entry.getKey() + ".java");
            Files.createDirectories(source.getParent());
            Files.writeString(source, entry.getValue());
        }

        Map<String, ClassRecord> records =
                JandexScanner.extractClasses(index, List.of(sourceRoot)).stream()
                        .collect(
                                Collectors.toMap(
                                        record ->
                                                record.className()
                                                        .substring(
                                                                record.className().lastIndexOf('.')
                                                                        + 1),
                                        Function.identity()));

        sources.forEach(
                (className, source) ->
                        assertEquals(
                                TokenCounter.count(source), records.get(className).sourceTokens()));
    }

    @Test
    void resolvesKotlinSourceAndCountsTokens() throws Exception {
        Path relative = Path.of("org/treblereel/mcp/fixture/PaymentService.kt");
        Path sourceRoot = tempDir.resolve("kotlin");
        Files.createDirectories(sourceRoot.resolve(relative).getParent());
        String source = "package org.treblereel.mcp.fixture\ninterface PaymentService";
        Files.writeString(sourceRoot.resolve(relative), source);

        ClassRecord paymentService =
                JandexScanner.extractClasses(index, List.of(sourceRoot)).stream()
                        .filter(record -> record.className().endsWith("PaymentService"))
                        .findFirst()
                        .orElseThrow();

        assertEquals(sourceRoot.resolve(relative).toString(), paymentService.sourceFile());
        assertEquals(TokenCounter.count(source), paymentService.sourceTokens());
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    @interface RootMarker {}

    @RootMarker
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    @interface ComposedMarker {}

    @ComposedMarker
    static class MetaAnnotated {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.PARAMETER)
    @interface ObserverParam {}

    static class ObserverFixture {
        void observe(@ObserverParam String event) {}
    }

    static class GenericFixture<T extends Number> {
        T classGeneric(T value) {
            return value;
        }

        <V extends CharSequence> V methodGeneric(V value) {
            return value;
        }
    }
}
