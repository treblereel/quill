#!/usr/bin/env python3
"""Summarize real-use Quill captures of one project or workspace.

Reads <root>/.quill/debug/sessions/*.jsonl (one file per MCP server process) and
<root>/.quill/debug/prefetch.jsonl (one line per prefetch hook run), optionally only
from a given time on, and prints:
  - sessions: how they started (client, mode) and ended (reason, duration), and how
    many made no request, called no tool, or called tools;
  - tool calls by tool, with errors and median latency;
  - prefetch runs by outcome and status, facts delivered, and index_stale share.

Usage: python3 report.py <root> [--since 2026-11-22T00:00]
"""
import argparse
import collections
import glob
import json
import os
import statistics


def lines(path):
    with open(path, encoding="utf-8") as handle:
        for raw in handle:
            raw = raw.strip()
            if not raw:
                continue
            try:
                yield json.loads(raw)
            except json.JSONDecodeError:
                continue


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("root")
    parser.add_argument("--since", default="", help="ISO time; earlier lines are skipped")
    args = parser.parse_args()
    debug = os.path.join(args.root, ".quill", "debug")

    sessions = []
    tools = collections.defaultdict(list)
    tool_errors = collections.Counter()
    for path in sorted(glob.glob(os.path.join(debug, "sessions", "*.jsonl"))):
        records = [r for r in lines(path) if r.get("ts", "") >= args.since]
        if not records and os.path.getsize(path) and args.since:
            continue
        start = next((r for r in records if r.get("kind") == "session_start"), None)
        end = next((r for r in records if r.get("kind") == "session_end"), None)
        requests = [r for r in records if r.get("direction") == "in" and r.get("kind") == "request"]
        calls = [r for r in records if r.get("direction") == "out" and r.get("method") == "tools/call"]
        for call in calls:
            name = call.get("inner_tool") or call.get("tool") or "?"
            tools[name].append(call.get("duration_ms", 0))
            if call.get("is_error"):
                tool_errors[name] += 1
        protocol = "modern" if any(r.get("method") == "server/discover" and not r.get("is_error")
                                   for r in records if r.get("direction") == "out") else "legacy"
        sessions.append({
            "file": os.path.basename(path),
            "recorded": start is not None,
            "parent": (start or {}).get("parent"),
            "end": (end or {}).get("reason", "no_end_line"),
            "duration_s": round((end or {}).get("duration_ms", 0) / 1000),
            "requests": len(requests),
            "calls": len(calls),
            "protocol": protocol,
        })

    print(f"== sessions ({len(sessions)}; {sum(s['recorded'] for s in sessions)} with session_start)")
    print("ended:", dict(collections.Counter(s["end"] for s in sessions)))
    print("clients:", dict(collections.Counter(s["parent"] for s in sessions if s["recorded"])))
    print("protocol:", dict(collections.Counter(s["protocol"] for s in sessions)))
    print("no request:", sum(s["requests"] == 0 for s in sessions),
          " no tool call:", sum(s["requests"] > 0 and s["calls"] == 0 for s in sessions),
          " called tools:", sum(s["calls"] > 0 for s in sessions))
    durations = [s["duration_s"] for s in sessions if s["end"] != "no_end_line"]
    if durations:
        print("duration s: median", statistics.median(durations), "max", max(durations))

    print(f"== tool calls ({sum(len(v) for v in tools.values())})")
    for name, latencies in sorted(tools.items(), key=lambda item: -len(item[1])):
        print(f"  {name:32} {len(latencies):4}  errors {tool_errors[name]:3}  "
              f"median {statistics.median(latencies):6.0f} ms")

    path = os.path.join(debug, "prefetch.jsonl")
    runs = [r for r in lines(path) if r.get("ts", "") >= args.since] if os.path.exists(path) else []
    prompts = [r for r in runs if r.get("event") == "UserPromptSubmit"]
    print(f"== prefetch ({len(runs)} runs, {len(prompts)} prompts, "
          f"{len({r.get('session') for r in prompts})} client sessions)")
    print("outcome:", dict(collections.Counter(r.get("outcome") for r in prompts)))
    print("status:", dict(collections.Counter(r.get("status") for r in prompts if r.get("status"))))
    with_facts = [r for r in prompts if r.get("facts", 0) > 0]
    stale = [r for r in prompts if r.get("status") == "index_stale"]
    if prompts:
        print(f"prompts with facts: {len(with_facts)} ({100 * len(with_facts) // len(prompts)}%), "
              f"index_stale: {len(stale)} ({100 * len(stale) // len(prompts)}%)")
    kinds = collections.Counter(kind for r in with_facts for kind in r.get("fact_kinds", []))
    if kinds:
        print("fact kinds:", dict(kinds.most_common(10)))
    if with_facts:
        print("packet chars: median", statistics.median(r.get("chars", 0) for r in with_facts))


if __name__ == "__main__":
    main()
