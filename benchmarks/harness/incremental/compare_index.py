"""Compares two Quill index databases row by row, up to surrogate ids.

Usage: python3.14 compare_index.py A.db B.db
Exit 0 and "equal" when every table holds the same rows; 1 with up to 10 differing rows per table
otherwise; 2 when the schema versions differ.

A surrogate id (an INTEGER PRIMARY KEY referenced by other tables) is replaced by the referenced
row's content, so two indexes that number classes, beans or injection points differently but hold
the same facts compare equal. Columns named like references without a REFERENCES clause
(class_id, to_class_id, ...) are mapped the same way through the classes table, and so are ids inside
JSON text columns: keys beanId/...BeanId through beans, classId/...ClassId through classes.
"""
import collections, json, sqlite3, sys

IGNORED_METADATA = {'indexed_at', 'index_id', 'stage_timings_ms', 'database_write_mode',
                    'application_index_cache_hits', 'application_index_cache_shards', 'project_root'}
IMPLICIT_CLASS_COLUMNS = ('class_id',)
JSON_ID_KEYS = (('beanId', 'BeanId', 'beans'), ('classId', 'ClassId', 'classes'))


class Index:
    def __init__(self, path):
        self.con = sqlite3.connect(f'file:{path}?mode=ro', uri=True)
        self.version = self.con.execute('PRAGMA user_version').fetchone()[0]
        self.tables = [r[0] for r in self.con.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name")]
        self.columns = {t: [r[1] for r in self.con.execute(f'PRAGMA table_info("{t}")')] for t in self.tables}
        self.pk = {t: [r[1] for r in self.con.execute(f'PRAGMA table_info("{t}")') if r[5]] for t in self.tables}
        self.refs = {}
        for t in self.tables:
            refs = {r[3]: r[2] for r in self.con.execute(f'PRAGMA foreign_key_list("{t}")')}
            for column in self.columns[t]:
                if column not in refs and 'classes' in self.tables and t != 'classes' and \
                        (column in IMPLICIT_CLASS_COLUMNS or column.endswith('_class_id')):
                    refs[column] = 'classes'
            self.refs[t] = refs
        self.memo = {}

    def surrogate(self, table):
        """The table's own id column when other rows point to it by that id."""
        pk = self.pk.get(table, [])
        return pk[0] if len(pk) == 1 else None

    def key(self, table, value, depth=0):
        """The content standing for row `value` of `table`, with its own references resolved."""
        if value is None:
            return None
        cache = self.memo.setdefault(table, {})
        if value in cache:
            return cache[value]
        id_column = self.surrogate(table)
        row = self.con.execute(f'SELECT * FROM "{table}" WHERE "{id_column}" = ?', (value,)).fetchone()
        if row is None:
            cache[value] = ('missing', table, value)
            return cache[value]
        cache[value] = ('cycle', table)  # a reference cycle resolves to a marker, not recursion
        cache[value] = self.canonical(table, row, depth + 1)
        return cache[value]

    def canonical(self, table, row, depth=0):
        id_column = self.surrogate(table)
        out = []
        for column, value in zip(self.columns[table], row):
            if column == id_column and (table in self.referenced or column == 'id'):
                continue
            target = self.refs[table].get(column)
            if target and depth < 6:
                value = self.key(target, value, depth)
            elif isinstance(value, str) and value[:1] in '[{':
                value = self.json_ids(value, depth)
            out.append((column, value))
        return tuple(out)

    def json_ids(self, text, depth):
        """JSON text with the ids it holds replaced by the referenced rows' content."""
        try:
            parsed = json.loads(text)
        except ValueError:
            return text

        def walk(node):
            if isinstance(node, list):
                return [walk(item) for item in node]
            if not isinstance(node, dict):
                return node
            mapped = {}
            for name, item in node.items():
                table = next((t for exact, suffix, t in JSON_ID_KEYS
                              if (name == exact or name.endswith(suffix)) and t in self.tables), None)
                if table and isinstance(item, int) and depth < 6:
                    item = repr(self.key(table, item, depth))
                mapped[name] = walk(item)
            return mapped

        return json.dumps(walk(parsed), sort_keys=True)

    def rows(self, table):
        for row in self.con.execute(f'SELECT * FROM "{table}"'):
            if table == 'metadata' and row[0] in IGNORED_METADATA:
                continue
            yield self.canonical(table, row)


def compare(a_path, b_path):
    a, b = Index(a_path), Index(b_path)
    if a.version != b.version:
        print(f'schema versions differ: {a.version} and {b.version}')
        return 2
    for index in (a, b):
        index.referenced = {target for refs in index.refs.values() for target in refs.values()}
    differences = 0
    for table in sorted(set(a.tables) | set(b.tables)):
        if table not in a.tables or table not in b.tables:
            print(f'{table}: only in {"A" if table in a.tables else "B"}')
            differences += 1
            continue
        left, right = collections.Counter(a.rows(table)), collections.Counter(b.rows(table))
        if left == right:
            continue
        differences += 1
        only_a, only_b = left - right, right - left
        print(f'{table}: {sum(only_a.values())} rows only in A, {sum(only_b.values())} only in B')
        for label, rows in (('A', only_a), ('B', only_b)):
            for row in list(rows)[:10]:
                print(f'  {label}: {repr(row)[:400]}')
    if differences:
        return 1
    print('equal')
    return 0


if __name__ == '__main__':
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    sys.exit(compare(sys.argv[1], sys.argv[2]))
