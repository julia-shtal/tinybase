# TinyBase: a relational database from scratch in Java

An embeddable relational database in pure Java 21 with no dependencies. It has a page-based storage engine, B+trees, a write-ahead log, transactions, a SQL parser, a cost-based planner and a CLI.

## What it demonstrates
Storage engines, buffer management, crash recovery, query processing (parse → plan → execute), and testing discipline (fuzzing, crash tests, differential tests against SQLite).

## Stack
Java 21, Maven multi-module, no runtime dependencies. Tests: JUnit 5, AssertJ, jqwik, JMH; SQLite JDBC **test-only** for differential tests. JLine for the CLI (only CLI module).

## Scope
**MVP**
- Types: `INT` (64-bit), `DOUBLE`, `TEXT` (UTF-8), `BOOL`, `NULL` semantics (three-valued logic).
- DDL: `CREATE TABLE` (PRIMARY KEY, NOT NULL, UNIQUE), `DROP TABLE`, `CREATE INDEX`, `DROP INDEX`.
- DML: `INSERT` (multi-row), `UPDATE`, `DELETE`, `SELECT` with `WHERE`, `ORDER BY`, `LIMIT/OFFSET`, `DISTINCT`, aggregates (`COUNT SUM AVG MIN MAX`) with `GROUP BY`/`HAVING`, inner `JOIN … ON`, `LEFT JOIN`, expressions, `LIKE`, `IN`, `BETWEEN`, `IS NULL`.
- Transactions: `BEGIN/COMMIT/ROLLBACK`, autocommit; single writer, multiple readers (a reader-writer lock in M5; page-version snapshots since S1, so readers do not wait).
- `EXPLAIN` showing the physical plan and estimated cost.
- Embedded API (`Database.open(path)`, `PreparedStatement`-like API with `?` parameters) + CLI shell.

**Stretch**
- MVCC with snapshot isolation; minimal JDBC driver; hash join and sort-merge join; statistics with histograms; Postgres wire protocol.

## Architecture
```mermaid
flowchart TB
  SQL --> Lexer --> Parser --> AST --> Binder[Binder: names, types] --> Planner[Logical plan → rules → physical plan]
  Planner --> Exec[Volcano iterators]
  Exec --> Catalog
  Exec --> BT[B+tree access methods]
  BT --> BP[Buffer pool: LRU-K/clock]
  BP --> Pager[Pager: 4 KiB pages, file I/O]
  BP --> WAL[WAL: redo log, checkpoints]
```
Modules: `tinybase-storage` (pager, buffer pool, slotted pages, B+tree, WAL, recovery), `tinybase-sql` (lexer, parser, AST, binder, planner, executor), `tinybase-api` (embedded API), `tinybase-cli`, `tinybase-bench`, `tinybase-it`.

## Key design
- **File format:** single file, page 0 = header (magic, version, page size, catalog root, free-list head, checksum). Pages carry type, LSN, CRC32C.
- **Tables:** clustered B+tree keyed by primary key (or hidden rowid). Leaf pages are slotted pages with variable-length records; overflow pages for large TEXT.
- **Secondary indexes:** B+tree of (index key, primary key).
- **Buffer pool:** fixed frames, pin counts, clock eviction, dirty tracking; flush only after the WAL record with page LSN is durable (WAL rule).
- **WAL:** physiological redo records (page id, offset, bytes) + commit records; group commit; checkpoints; recovery = redo from last checkpoint, discard uncommitted (no-steal policy keeps undo out of MVP; log the decision).
- **Row format:** null bitmap + fixed fields + offsets for variable fields.
- **Planner:** rule-based rewrites (predicate pushdown, constant folding), then cost-based choice between seq scan and index scan, join order for ≤ 4 tables by dynamic programming, nested-loop join and index nested-loop join. Statistics: row counts and distinct counts per column (refreshed by `ANALYZE`).
- **Executor:** Volcano iterator `open/next/close`, with operators Scan, IndexScan, Filter, Project, Sort (external sort when larger than memory budget), Limit, HashAggregate, NestedLoopJoin, IndexNLJoin.

## Milestones

### M0: Scaffolding
- [x] Modules, CI, Spotless, JaCoCo, jqwik.

### M1: Pager and buffer pool
- [x] File header, page allocation, free list, CRC; buffer pool with pin/unpin and clock eviction.
**Accept:** stress test with random page writes/reads under a 16-frame pool; checksums verified.

### M2: B+tree
- [x] Insert, delete (with merge/redistribute), point lookup, range scan cursors; overflow pages.
**Accept:** property tests: random operation sequences checked against `TreeMap`; tree invariants checked after every operation.

### M3: SQL front end
- [x] Lexer, recursive-descent parser with good error messages (line:col, expected token), AST, binder with catalog.
**Accept:** parser golden tests; error messages tested.

### M4: Execution
- [x] Catalog stored in system tables; DDL; INSERT/SELECT/UPDATE/DELETE with operators listed above; aggregates; joins; ORDER BY with external sort.
**Accept:** **differential tests vs SQLite**: random schemas, data and queries (from a generator restricted to the supported subset) give identical results (ordered by all columns when there's no ORDER BY).

### M5: Transactions and WAL
- [x] WAL, commit/rollback, checkpoints, recovery; concurrency decision recorded.
**Accept:** crash test harness: child JVM runs random transactions, is killed with `kill -9` at random moments (100+ iterations); after restart all committed transactions are present and no uncommitted ones are.

### M6: Planner and EXPLAIN
- [x] Statistics, cost model, index selection, join ordering, `EXPLAIN`.
**Accept:** tests asserting plan choice for indexed vs non-indexed predicates; benchmark shows index speed-up.

### M7: API, CLI, benchmarks, docs
- [x] Embedded API with prepared statements; CLI with `.tables`, `.schema`, `.timer`, history.
- [x] JMH and macro benchmarks (insert 1M rows, point lookups, range scans, join) with SQLite numbers for context.
- [x] README: architecture diagram, page layout figure, recovery explanation, benchmark table.

### Stretch
- S1 Snapshot reads (done; page versions in the buffer pool, one writer, see docs/DECISIONS.md). S2 JDBC driver (done; `tinybase-jdbc`, URL `jdbc:tinybase:<file>`). S3 Hash join + histograms (done; sort-merge join was left out, see docs/DECISIONS.md). S4 Postgres wire protocol (done; `tinybase-pg`, tested with the PostgreSQL JDBC driver and raw messages; `psql` itself was not run, see docs/DECISIONS.md).

## Testing strategy
Property tests for storage, differential SQL tests vs SQLite, crash-recovery harness, fuzzing the parser with random byte strings (must never throw anything but `SqlSyntaxException`).
