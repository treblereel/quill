"""Runs incremental-preparation scenarios on a project clone and checks each against a fresh index.

Usage:
  python3.14 scenarios.py --binary QUILL --project CLONE --out RESULTS.json [--only NAME | --from NAME] [--no-verify]

The clone must already hold a current index (quill init --index-only). Scenarios run in order and
change only compiled output of one module plus a probe class they own, so the clone's own
uncommitted work is left alone:

  no_change       quill update --force with nothing changed
  commit_only     an empty commit, then quill update
  class_added     a probe class compiled into the module, then quill update
  class_body      the probe's method body changed and recompiled, then quill update
  class_removed   the probe's source and class files removed, then quill update
  module_rebuilt  every class file of the module touched (same bytes), then quill update

Each scenario records wall time, user and system CPU, peak RSS, the generation's stage_timings_ms
and, unless --no-verify, the compare_index verdict against a fresh quill init --index-only of the
same tree (which then serves as the next scenario's base). Never run two of these at once on one
machine: CPU contention distorts the timings.
"""
import argparse, json, os, re, sqlite3, subprocess, sys, time
from pathlib import Path

HERE = Path(__file__).resolve().parent
ORDER = ['no_change', 'commit_only', 'class_added', 'class_body', 'class_removed', 'module_rebuilt']
PROBE = 'quillprobe/IncrementalProbe'


def timed(command, cwd):
    started = time.monotonic()
    result = subprocess.run(['/usr/bin/time', '-l', *command], cwd=cwd, capture_output=True, text=True)
    wall = time.monotonic() - started
    stats = {'wall_s': round(wall, 1), 'exit': result.returncode}
    m = re.search(r'([\d.]+) real\s+([\d.]+) user\s+([\d.]+) sys', result.stderr)
    if m:
        stats.update(user_s=float(m.group(2)), sys_s=float(m.group(3)))
    m = re.search(r'(\d+)\s+maximum resident set size', result.stderr)
    if m:
        stats['max_rss_mb'] = int(m.group(1)) // (1024 * 1024)
    rows = re.search(r'SQLite delta: (\d+) inserted, (\d+) deleted, (\d+) unchanged', result.stdout + result.stderr)
    if rows:
        stats['rows'] = {'inserted': int(rows.group(1)), 'deleted': int(rows.group(2)), 'unchanged': int(rows.group(3))}
    # /usr/bin/time -l appends its counters (lines of a number and a label); keep Quill's own lines.
    own = [line for line in (result.stdout + result.stderr).splitlines()
           if line.strip() and not re.match(r'\s*[\d.]+\s+\S', line)]
    stats['output_tail'] = own[-3:]
    return stats


def latest_db(project):
    dbs = sorted((p for p in (project / '.quill').glob('*.db') if not p.name.startswith('.')),
                 key=lambda p: p.stat().st_mtime)
    return dbs[-1] if dbs else None


def stage_timings(db):
    con = sqlite3.connect(f'file:{db}?mode=ro', uri=True)
    row = con.execute("SELECT value FROM metadata WHERE key='stage_timings_ms'").fetchone()
    return json.loads(row[0]) if row else None


def pick_module(project):
    """The first module with compiled main classes and a Java source root, by path order. Hidden
    directories (.quill, nested worktrees under .claude or .git) are not part of the project."""
    for classes in sorted(project.glob('**/target/classes')):
        module = classes.parent.parent
        hidden = any(part.startswith('.') for part in classes.relative_to(project).parts)
        if hidden or not (module / 'src/main/java').is_dir():
            continue
        if any(classes.rglob('*.class')):
            return module
    raise SystemExit('no module with target/classes and src/main/java')


def write_probe(module, body):
    source = module / 'src/main/java' / (PROBE + '.java')
    source.parent.mkdir(parents=True, exist_ok=True)
    source.write_text('package quillprobe;\n\npublic class IncrementalProbe {\n'
                      f'    public int value() {{ return {body}; }}\n}}\n')
    out = module / 'target/classes'
    subprocess.run(['javac', '-d', str(out), str(source)], check=True)


def remove_probe(module):
    for path in [module / 'src/main/java' / (PROBE + '.java'), module / 'target/classes' / (PROBE + '.class')]:
        path.unlink(missing_ok=True)
    for directory in [module / 'src/main/java/quillprobe', module / 'target/classes/quillprobe']:
        if directory.is_dir() and not any(directory.iterdir()):
            directory.rmdir()


def change(name, project, module):
    if name == 'commit_only':
        subprocess.run(['git', 'commit', '--allow-empty', '-q', '-m', 'incremental scenario'], cwd=project, check=True)
    elif name == 'class_added':
        write_probe(module, 1)
    elif name == 'class_body':
        write_probe(module, 2)
    elif name == 'class_removed':
        remove_probe(module)
    elif name == 'module_rebuilt':
        now = time.time()
        for path in (module / 'target/classes').rglob('*.class'):
            os.utime(path, (now, now))


def retarget_receipts(project):
    """Rewrites compile receipts that name the project the clone was copied from, so they name the
    clone; returns how many changed. A receipt naming another tree makes every preparation hash
    that tree's sources and outputs outside the project, where the content-hash cache does not
    keep them, so each run pays it again (seconds on caseflows) and the test outputs read stale."""
    changed = 0
    for receipt in sorted(project.glob('**/quill-*-*.properties')):
        if receipt.parent.name not in ('target', 'build'):
            continue
        text = receipt.read_text()
        match = re.search(r'^compilationModule=(.+)$', text, re.M)
        if not match:
            continue
        recorded = match.group(1).strip()
        module = receipt.parent.parent
        relative = module.relative_to(project).as_posix()
        if recorded == str(module) or not (relative == '.' or recorded.endswith('/' + relative)):
            continue
        original = recorded if relative == '.' else recorded[:-len(relative) - 1]
        if original == str(project):
            continue
        receipt.write_text(re.sub(r'(?m)(=)' + re.escape(original) + r'(?=/|$)', r'\g<1>' + str(project).replace('\\', '\\\\'), text))
        changed += 1
    return changed


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--binary', required=True)
    parser.add_argument('--project', required=True)
    parser.add_argument('--out', required=True)
    parser.add_argument('--only', choices=ORDER)
    parser.add_argument('--from', dest='start', choices=ORDER,
                        help='resume at this scenario, keeping earlier results already in --out')
    parser.add_argument('--no-verify', action='store_true')
    args = parser.parse_args()
    project = Path(args.project).resolve()
    if latest_db(project) is None:
        raise SystemExit('the clone has no index; run quill init --index-only first')
    retargeted = retarget_receipts(project)
    if retargeted:
        # The receipts are index inputs: settle them in a generation before the first scenario.
        print(f'retargeted {retargeted} compile receipts to the clone', flush=True)
        subprocess.run([args.binary, 'update', '--project', str(project)], cwd=project, capture_output=True)
    module = pick_module(project)
    results = {'binary': args.binary, 'project': str(project), 'module': str(module.relative_to(project)), 'scenarios': {}}
    names = [args.only] if args.only else ORDER
    if args.start:
        names = ORDER[ORDER.index(args.start):]
        if Path(args.out).exists():
            results['scenarios'] = {k: v for k, v in json.loads(Path(args.out).read_text())['scenarios'].items()
                                    if k not in names}
    for name in names:
        if name == 'class_body' and not (module / 'target/classes' / (PROBE + '.class')).exists():
            write_probe(module, 1)
            subprocess.run([args.binary, 'update', '--project', str(project)], cwd=project, capture_output=True)
        change(name, project, module)
        command = [args.binary, 'update', '--timings', '--project', str(project)]
        if name == 'no_change':
            command.insert(2, '--force')
        stats = timed(command, project)
        updated = latest_db(project)
        stats['stage_timings_ms'] = stage_timings(updated)
        if not args.no_verify:
            fresh = timed([args.binary, 'init', '--index-only', '--project', str(project)], project)
            reference = latest_db(project)
            verdict = subprocess.run([sys.executable, str(HERE / 'compare_index.py'), str(updated), str(reference)],
                                     capture_output=True, text=True)
            stats['verdict'] = verdict.stdout.strip().splitlines()[-1] if verdict.returncode == 0 else verdict.stdout.strip()[:2000]
            stats['equal'] = verdict.returncode == 0
            stats['fresh_wall_s'] = fresh['wall_s']
        results['scenarios'][name] = stats
        print(f"{name:15} {stats['wall_s']:7.1f}s user {stats.get('user_s')}s rss {stats.get('max_rss_mb')}MB "
              f"rows {stats.get('rows')} equal {stats.get('equal')}", flush=True)
        Path(args.out).write_text(json.dumps(results, indent=2) + '\n')
    remove_probe(module)


if __name__ == '__main__':
    main()
