package org.treblereel.mcp.mcp.query;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.db.IndexReader;
import org.treblereel.mcp.mcp.JavaEvidenceFixture;
import org.treblereel.mcp.mcp.TestReads;

class MethodLinesTest {
    @TempDir Path root;

    private static final String CALLS =
            "package p; class Fixture {\n int a(){return b();}\n int b(){\n return 1;\n }\n}";

    private String range(Jdbi db, String cls, String method, String descriptor) throws Exception {
        return TestReads.read(
                db,
                scope -> {
                    var record = IndexReader.findClassByName(db, cls).orElseThrow();
                    return new MethodLines(scope)
                            .range(record, method, descriptor)
                            .map(MethodLines::text)
                            .orElse(null);
                });
    }

    @Test
    void rangeOfAMethodWithCalls() throws Exception {
        var db = JavaEvidenceFixture.index(root, CALLS);
        assertEquals("3-5", range(db, "p.Fixture", "b", "()I"));
        assertEquals("2-2", range(db, "p.Fixture", "a", "()I"));
    }

    @Test
    void constructorUsesTheClassName() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root, "package p; class Fixture {\n Fixture(){ super(); }\n}");
        assertEquals("2-2", range(db, "p.Fixture", "<init>", "()V"));
    }

    @Test
    void equalArityOverloadsWithoutEvidenceAreOmitted() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; abstract class Fixture {\n abstract int p(int x);\n abstract int p(long x);\n}");
        assertNull(range(db, "p.Fixture", "p", "(I)I"));
        assertNull(range(db, "p.Fixture", "p", "(J)I"));
    }

    @Test
    void nestedClassMethodIsPlacedInItsOwnBody() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; class Fixture {\n int run(){return 1;}\n static class In { int run(){return 2;} }\n}");
        assertEquals("2-2", range(db, "p.Fixture", "run", "()I"));
        assertEquals("3-3", range(db, "p.Fixture$In", "run", "()I"));
    }

    @Test
    void staleFileHasNoRanges() throws Exception {
        var db = JavaEvidenceFixture.index(root, CALLS);
        Files.writeString(root.resolve("src/main/java/p/Fixture.java"), CALLS + "\n// edited\n");
        assertNull(range(db, "p.Fixture", "b", "()I"));
        assertNull(range(db, "p.Fixture", "a", "()I"));
    }

    @Test
    void nullDescriptorNeedsAUniqueName() throws Exception {
        var db = JavaEvidenceFixture.index(root, CALLS);
        assertEquals("3-5", range(db, "p.Fixture", "b", null));
    }

    @Test
    void nullDescriptorWithOverloadsHasNoRange() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; class Fixture {\n int b(){ return 1; }\n int b(int x){ return x; }\n}");
        assertNull(range(db, "p.Fixture", "b", null));
        assertEquals("2-2", range(db, "p.Fixture", "b", "()I"));
    }

    @Test
    void enclosingFindsTheNamedMethodOfALambdaLine() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; class Fixture {\n int a(){ Runnable r = () -> b();\n r.run();\n return 0; }\n int b(){ return 1; }\n}");
        var found =
                TestReads.read(
                        db,
                        scope ->
                                new MethodLines(scope)
                                        .enclosing(
                                                IndexReader.findClassByName(db, "p.Fixture")
                                                        .orElseThrow(),
                                                List.of(2)));
        assertEquals(1, found.size(), found.toString());
        assertEquals("a", found.getFirst().name());
        assertEquals("2-4", found.getFirst().lines());
    }

    @Test
    void syntheticAndClinitHaveNoRange() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; class Fixture {\n static int X = f();\n static int f(){ return 1; }\n}");
        assertNull(range(db, "p.Fixture", "<clinit>", "()V"));
        assertEquals("3-3", range(db, "p.Fixture", "f", "()I"));
    }

    @Test
    void sourcePathIsRepoRelative() throws Exception {
        var db = JavaEvidenceFixture.index(root, CALLS);
        assertEquals(
                "src/main/java/p/Fixture.java",
                TestReads.read(
                        db,
                        scope ->
                                new MethodLines(scope)
                                        .sourcePath(
                                                IndexReader.findClassByName(db, "p.Fixture")
                                                        .orElseThrow())));
    }

    @Test
    void aLambdaCallIsNotADeclaration() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; class Fixture {\n void start(){ Runnable r = () -> other(); r.run(); }\n void other(){ System.out.println(); }\n}");
        assertEquals("3-3", range(db, "p.Fixture", "other", "()V"));
    }

    @Test
    void aMethodTheClassDoesNotDeclareHasNoRange() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p;\nclass Base { void handle(Object o) {} }\nclass Sub extends Base {\n void handle(String s) { log(s); }\n void log(String s) {}\n}");
        assertNull(range(db, "p.Sub", "handle", "(Ljava/lang/Object;)V"));
        assertEquals("4-4", range(db, "p.Sub", "handle", "(Ljava/lang/String;)V"));
    }

    @Test
    void enumConstructorsArePlacedByTheirSourceArity() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; enum Fixture {\n LOW, HIGH(1, 2);\n Fixture() {}\n Fixture(int a, int b) {}\n}");
        assertEquals("3-3", range(db, "p.Fixture", "<init>", "(Ljava/lang/String;I)V"));
        assertEquals("4-4", range(db, "p.Fixture", "<init>", "(Ljava/lang/String;III)V"));
        assertEquals("3-3", range(db, "p.Fixture", "<init>", "()V"));
        assertEquals("4-4", range(db, "p.Fixture", "<init>", "(II)V"));
    }

    @Test
    void innerClassConstructorsArePlacedByTheirSourceArity() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; class Fixture {\n class Inner {\n Inner(int a) {}\n Inner(int a, int b) {}\n }\n}");
        assertEquals("3-3", range(db, "p.Fixture$Inner", "<init>", "(Lp/Fixture;I)V"));
        assertEquals("4-4", range(db, "p.Fixture$Inner", "<init>", "(Lp/Fixture;II)V"));
        assertEquals("3-3", range(db, "p.Fixture$Inner", "<init>", "(I)V"));
    }

    @Test
    void aMalformedDescriptorGivesNoRangeInsteadOfFailing() throws Exception {
        var db = JavaEvidenceFixture.index(root, CALLS);
        assertNull(range(db, "p.Fixture", "b", "not a descriptor"));
        var found =
                TestReads.read(
                        db,
                        scope ->
                                new MethodLines(scope)
                                        .enclosing(
                                                IndexReader.findClassByName(db, "p.Fixture")
                                                        .orElseThrow(),
                                                List.of(4)));
        assertEquals("b", found.getFirst().name());
    }

    @Test
    void aFileIsParsedOncePerNameAndArity() throws Exception {
        var db = JavaEvidenceFixture.index(root, CALLS);
        int parses =
                TestReads.read(
                        db,
                        scope -> {
                            var lines = new MethodLines(scope);
                            var cls = IndexReader.findClassByName(db, "p.Fixture").orElseThrow();
                            for (int i = 0; i < 20; i++) {
                                lines.range(cls, "b", "()I");
                                lines.range(cls, "a", "()I");
                                lines.enclosing(cls, List.of(2, 4));
                            }
                            return lines.parses();
                        });
        assertEquals(1, parses);
    }

    private static final String NESTED =
            "package p; class Fixture {\n int run(){return 1;}\n static class In {\n int run(){return 2;}\n }\n}";

    @Test
    void aNestedClassHasItsDeclarationRange() throws Exception {
        var db = JavaEvidenceFixture.index(root, NESTED);
        String lines =
                TestReads.read(
                        db,
                        scope ->
                                new MethodLines(scope)
                                        .classRange(
                                                IndexReader.findClassByName(db, "p.Fixture$In")
                                                        .orElseThrow())
                                        .map(MethodLines::text)
                                        .orElse(null));
        assertEquals("3-5", lines);
    }

    private MethodLines.Declared declaredIn(Jdbi db, String cls, String method, String descriptor)
            throws Exception {
        return TestReads.read(
                db,
                scope ->
                        new MethodLines(scope)
                                .declaredIn(
                                        IndexReader.findClassByName(db, cls).orElseThrow(),
                                        method,
                                        descriptor,
                                        List.of())
                                .orElse(null));
    }

    @Test
    void aLambdaIsDeclaredInItsNamedMethod() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; class Fixture {\n int a(){\n Runnable r = () -> b();\n r.run();\n return 0;\n }\n int b(){ return 1; }\n}");
        var declared = declaredIn(db, "p.Fixture", "lambda$a$0", "()V");
        assertEquals(new MethodLines.Declared("p.Fixture", "a", "2-6"), declared);
    }

    @Test
    void anAnonymousClassIsDeclaredInItsNamedMethod() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; class Fixture {\n Runnable make(){\n return new Runnable() {\n public void run(){ b(); }\n };\n }\n void b(){}\n}");
        var declared = declaredIn(db, "p.Fixture$1", "run", "()V");
        assertEquals(new MethodLines.Declared("p.Fixture", "make", "2-6"), declared);
    }

    @Test
    void aNamedMethodOfANamedClassIsNotRedirected() throws Exception {
        var db = JavaEvidenceFixture.index(root, NESTED);
        assertNull(declaredIn(db, "p.Fixture$In", "run", "()I"));
        assertNull(declaredIn(db, "p.Fixture", "run", "()I"));
    }

    @Test
    void aNestedClassRangeStartsAtItsAnnotation() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; class Fixture {\n @Deprecated\n static class In\n {\n int run(){return 2;}\n }\n}");
        String lines =
                TestReads.read(
                        db,
                        scope ->
                                new MethodLines(scope)
                                        .classRange(
                                                IndexReader.findClassByName(db, "p.Fixture$In")
                                                        .orElseThrow())
                                        .map(MethodLines::text)
                                        .orElse(null));
        assertEquals("2-6", lines);
    }

    @Test
    void aLambdaOutsideAnyMethodIsNotRedirected() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; class Fixture {\n Runnable r = () -> b();\n int b(){ return 1; }\n}");
        assertNull(declaredIn(db, "p.Fixture", "lambda$new$0", "()V"));
    }

    @Test
    void linesInTwoMethodsAreNotRedirected() throws Exception {
        var db = JavaEvidenceFixture.index(root, CALLS);
        var declared =
                TestReads.read(
                        db,
                        scope ->
                                new MethodLines(scope)
                                        .declaredIn(
                                                IndexReader.findClassByName(db, "p.Fixture")
                                                        .orElseThrow(),
                                                "lambda$x$0",
                                                null,
                                                List.of(2, 4))
                                        .orElse(null));
        assertNull(declared);
    }

    @Test
    void anAnonymousClassInANestedClassIsDeclaredInTheNestedMethod() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; class Fixture {\n static class In {\n Runnable make(){\n return new Runnable() {\n public void run(){ b(); }\n };\n }\n void b(){}\n }\n}");
        assertEquals(
                new MethodLines.Declared("p.Fixture$In", "make", "3-7"),
                declaredIn(db, "p.Fixture$In$1", "run", "()V"));
    }

    @Test
    void aLambdaInAConstructorIsDeclaredInTheConstructor() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; class Fixture {\n Fixture(){\n Runnable r = () -> b();\n r.run();\n }\n void b(){}\n}");
        assertEquals(
                new MethodLines.Declared("p.Fixture", "Fixture", "2-5"),
                declaredIn(db, "p.Fixture", "lambda$new$0", "()V"));
    }
}
