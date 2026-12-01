package org.treblereel.mcp.mcp.support;

import java.nio.file.Path;
import java.util.List;

/** Tools that know the roots of the projects they answer for, so a caller's path can be mapped. */
public interface ProjectRootsSource {
    List<Path> projectRoots();
}
