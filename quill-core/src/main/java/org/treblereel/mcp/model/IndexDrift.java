package org.treblereel.mcp.model;

import java.util.List;

/**
 * Which files differ from the index, for stale reasons that otherwise say only "something
 * differs". A list is null when it could not be taken or is too long to compare: the reason then
 * stays aggregate and bears on every answer.
 *
 * @param sources project paths of indexed sources that were added, changed or removed
 * @param classSources project paths of the sources of classes written after the index
 * @param classNames classes written after the index that have no indexed source, such as
 *     generated code
 */
public record IndexDrift(List<String> sources, List<String> classSources, List<String> classNames) {
    public static final int MAX_FILES = 200;

    public IndexDrift {
        sources = sources == null ? null : List.copyOf(sources);
        classSources = classSources == null ? null : List.copyOf(classSources);
        classNames = classNames == null ? List.of() : List.copyOf(classNames);
    }
}
