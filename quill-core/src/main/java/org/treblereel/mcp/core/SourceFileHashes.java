package org.treblereel.mcp.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Content evidence for source coordinates; timestamps cannot establish source identity. */
public final class SourceFileHashes {
    private SourceFileHashes() {}
    public static Map<String,String> captureJava(Path project,List<Path> roots) {return captureJava(project,roots,false);}
    /** Live enumeration with guarded content reuse; unsupported volumes retain full SHA checks. */
    public static Map<String,String> captureJavaCached(Path project,List<Path> roots) {return captureJava(project,roots,true);}
    public static Map<String,String> captureJvmCached(Path project, List<Path> roots) {
        return capture(project, roots, true, true, false);
    }
    public static Map<String,String> captureInputsCached(Path project, List<Path> roots) {
        // Asked by the build status, the drift and the source overlay alike in one preparation.
        return ContentHashes.oncePerPreparation(
                "inputs\n" + project.toAbsolutePath().normalize() + "\n" + roots,
                () -> capture(project, roots, true, true, true));
    }
    private static Map<String, String> captureJava(Path project, List<Path> roots,boolean reuseContent) {
        return capture(project, roots, reuseContent, false, false);
    }
    private static Map<String, String> capture(Path project, List<Path> roots, boolean reuseContent, boolean kotlin, boolean allFiles) {
        Path root = project.toAbsolutePath().normalize();
        Map<String, String> hashes = new TreeMap<>();
        try {
            Path realRoot = root.toRealPath();
            var volume=SourceContentCache.volume(realRoot);
            for (Path sourceRoot : roots) {
                if (!Files.isDirectory(sourceRoot)) continue;
                Files.walkFileTree(sourceRoot,new java.nio.file.SimpleFileVisitor<Path>() {
                    @Override public java.nio.file.FileVisitResult preVisitDirectory(Path dir,java.nio.file.attribute.BasicFileAttributes attributes) {
                        return !dir.equals(sourceRoot) && excludedDirectory(dir) ? java.nio.file.FileVisitResult.SKIP_SUBTREE
                                : java.nio.file.FileVisitResult.CONTINUE;
                    }
                    @Override public java.nio.file.FileVisitResult visitFile(Path file,java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                        if(!(allFiles || file.getFileName().toString().endsWith(".java") || kotlin && file.getFileName().toString().endsWith(".kt")) || (!attributes.isRegularFile() && !Files.isRegularFile(file)))
                            return java.nio.file.FileVisitResult.CONTINUE;
                        Path normalized=file.toAbsolutePath().normalize();
                        if(!normalized.startsWith(root))return java.nio.file.FileVisitResult.CONTINUE;
                        Path real=normalized.toRealPath();
                        if(real.startsWith(realRoot))hashes.put(root.relativize(normalized).toString().replace('\\','/'),
                                reuseContent?SourceContentCache.hash(real,volume):hash(real));
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }
                });
            }
            return java.util.Collections.unmodifiableMap(hashes);
        } catch (IOException unavailable) { throw new IllegalStateException("Could not capture Java source evidence", unavailable); }
    }
    /**
     * Package-manager trees and hidden directories (VCS metadata, tool caches) under a source root
     * are not build inputs; a frontend's node_modules alone can hold hundreds of thousands of files.
     */
    static boolean excludedDirectory(Path dir) {
        String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
        return name.equals("node_modules") || name.equals("bower_components") || name.startsWith(".");
    }

    public static String hash(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(file);
                 var sink = new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(), digest)) {
                org.treblereel.mcp.diagnostics.QueryMetrics.sourceRead(input.transferTo(sink));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
