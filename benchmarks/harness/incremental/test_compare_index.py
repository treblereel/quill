"""Tests for compare_index: equal up to surrogate ids, different on content, refuse other schemas."""
import json, sqlite3, subprocess, sys, tempfile, unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCHEMA = """
CREATE TABLE classes (id INTEGER PRIMARY KEY, class_name TEXT NOT NULL, module TEXT);
CREATE TABLE beans (id INTEGER PRIMARY KEY, class_id INTEGER NOT NULL REFERENCES classes(id), kind TEXT);
CREATE TABLE injection_points (id INTEGER PRIMARY KEY, bean_id INTEGER NOT NULL REFERENCES beans(id),
  field_name TEXT, target_type TEXT, resolved_bean_id INTEGER REFERENCES beans(id),
  resolution_candidates TEXT);
CREATE TABLE metadata (key TEXT PRIMARY KEY, value TEXT);
"""


def build(path, class_ids, resolved_to, version=36, indexed_at='t1', candidate=None):
    """class_ids maps class name to id; resolved_to names the class whose bean the point resolves to;
    candidate names the class whose bean the point's resolution trace lists (default resolved_to)."""
    con = sqlite3.connect(path)
    con.executescript(SCHEMA)
    con.execute(f'PRAGMA user_version={version}')
    for name, cid in class_ids.items():
        con.execute('INSERT INTO classes VALUES (?,?,?)', (cid, name, 'm'))
        con.execute('INSERT INTO beans VALUES (?,?,?)', (cid * 10, cid, 'CLASS'))
    consumer = class_ids['x.Consumer']
    candidates = json.dumps([{'beanId': class_ids[candidate or resolved_to] * 10, 'relatedBeanId': None,
                              'disposition': 'SELECTED'}])
    con.execute('INSERT INTO injection_points VALUES (?,?,?,?,?,?)',
                (consumer * 100, consumer * 10, 'service', 'x.Service', class_ids[resolved_to] * 10, candidates))
    con.execute("INSERT INTO metadata VALUES ('indexed_at', ?)", (indexed_at,))
    con.execute("INSERT INTO metadata VALUES ('dependency_index', 'complete')")
    con.commit(); con.close()


def run(a, b):
    return subprocess.run([sys.executable, str(HERE / 'compare_index.py'), str(a), str(b)], capture_output=True, text=True)


class CompareIndexTest(unittest.TestCase):
    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())

    def test_same_rows_with_permuted_ids_are_equal(self):
        build(self.dir / 'a.db', {'x.Consumer': 1, 'x.Impl': 2, 'x.Other': 3}, 'x.Impl', indexed_at='t1')
        build(self.dir / 'b.db', {'x.Consumer': 3, 'x.Impl': 1, 'x.Other': 2}, 'x.Impl', indexed_at='t2')
        result = run(self.dir / 'a.db', self.dir / 'b.db')
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn('equal', result.stdout)

    def test_a_different_resolution_is_reported(self):
        build(self.dir / 'a.db', {'x.Consumer': 1, 'x.Impl': 2, 'x.Other': 3}, 'x.Impl')
        build(self.dir / 'b.db', {'x.Consumer': 1, 'x.Impl': 2, 'x.Other': 3}, 'x.Other')
        result = run(self.dir / 'a.db', self.dir / 'b.db')
        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertIn('injection_points', result.stdout)

    def test_a_different_candidate_bean_is_reported(self):
        build(self.dir / 'a.db', {'x.Consumer': 1, 'x.Impl': 2, 'x.Other': 3}, 'x.Impl')
        build(self.dir / 'b.db', {'x.Consumer': 1, 'x.Impl': 2, 'x.Other': 3}, 'x.Impl', candidate='x.Other')
        result = run(self.dir / 'a.db', self.dir / 'b.db')
        self.assertEqual(1, result.returncode, result.stdout + result.stderr)

    def test_another_schema_version_is_refused(self):
        build(self.dir / 'a.db', {'x.Consumer': 1, 'x.Impl': 2}, 'x.Impl', version=36)
        build(self.dir / 'b.db', {'x.Consumer': 1, 'x.Impl': 2}, 'x.Impl', version=35)
        result = run(self.dir / 'a.db', self.dir / 'b.db')
        self.assertEqual(2, result.returncode, result.stdout + result.stderr)


if __name__ == '__main__':
    unittest.main()
