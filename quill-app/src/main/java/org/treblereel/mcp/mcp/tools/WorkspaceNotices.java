package org.treblereel.mcp.mcp.tools;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Workspace discovery notices attached to a fan-out answer. A workspace with many linked worktrees
 * produced hundreds of identical "skipped" lines on every query (casehub, 2026-11-21); past a few,
 * they are summarized by reason. The full list stays in {@code quill workspace status}.
 */
final class WorkspaceNotices {
    static final int LIST_LIMIT = 5;
    private static final int EXAMPLES = 3;

    private static final Pattern WORKTREE =
            Pattern.compile("^Worktree (.+): linked checkout of (.+); skipped");
    private static final Pattern SUBMODULE = Pattern.compile("^Submodule (.+?): .*initialize");
    private static final Pattern SUBMODULE_UNAVAILABLE =
            Pattern.compile("^Submodule unavailable: (.+)$");

    private WorkspaceNotices() {}

    private record Group(List<String> notices, Set<String> repositories) {}

    static void append(ObjectNode root, List<String> notices) {
        append(root, "uninitialized", "uninitialized_summary", notices, LIST_LIMIT);
    }

    /**
     * Shared by every workspace fan-out answer. Up to {@link #LIST_LIMIT} notices are listed as
     * they are. Past that, notices of a known bulk reason (skipped linked worktrees, submodules)
     * become {@code summaryKey} entries; any other notice may be a real failure and stays listed
     * under {@code listKey}, up to {@code listCap}.
     *
     * @return whether the listed notices were cut at {@code listCap}
     */
    static boolean append(
            ObjectNode root, String listKey, String summaryKey, List<String> notices, int listCap) {
        if (notices.isEmpty()) return false;
        if (notices.size() <= LIST_LIMIT) {
            ArrayNode list = root.putArray(listKey);
            notices.forEach(list::add);
            return false;
        }
        Map<String, Group> groups = new LinkedHashMap<>();
        List<String> unclassified = new ArrayList<>();
        for (String notice : notices) {
            String reason = null;
            String repository = null;
            Matcher matcher;
            if ((matcher = WORKTREE.matcher(notice)).find()) {
                reason = "linked_worktree_skipped";
                repository = matcher.group(2);
            } else if ((matcher = SUBMODULE_UNAVAILABLE.matcher(notice)).find()) {
                reason = "submodule_unavailable";
                repository = matcher.group(1);
            } else if ((matcher = SUBMODULE.matcher(notice)).find()) {
                reason = "submodule_not_initialized";
                repository = matcher.group(1);
            }
            if (reason == null) {
                unclassified.add(notice);
                continue;
            }
            Group group =
                    groups.computeIfAbsent(
                            reason, key -> new Group(new ArrayList<>(), new LinkedHashSet<>()));
            group.notices().add(notice);
            group.repositories().add(repository);
        }
        if (!unclassified.isEmpty()) {
            ArrayNode list = root.putArray(listKey);
            unclassified.stream().limit(listCap).forEach(list::add);
        }
        if (groups.isEmpty()) return unclassified.size() > listCap;
        ArrayNode summary = root.putArray(summaryKey);
        groups.forEach(
                (reason, group) -> {
                    ObjectNode entry = summary.addObject();
                    entry.put("reason", reason);
                    entry.put("count", group.notices().size());
                    ArrayNode repositories = entry.putArray("repositories");
                    group.repositories().stream().limit(10).forEach(repositories::add);
                    if (group.repositories().size() > 10)
                        entry.put("repositories_total", group.repositories().size());
                    ArrayNode examples = entry.putArray("examples");
                    group.notices().stream().limit(EXAMPLES).forEach(examples::add);
                });
        root.put(
                summaryKey + "_full_list",
                "quill workspace status --project <workspace root> lists every notice");
        return unclassified.size() > listCap;
    }
}
