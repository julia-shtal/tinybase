# TinyBase

An embeddable relational database in pure Java 21 with no runtime dependencies: page-based storage engine, B+trees, write-ahead log, transactions, SQL parser, cost-based planner and a CLI.

> All MVP milestones (0 to 7) are done; the stretch goals in [PLAN.md](PLAN.md) are not started.

```
$ java -jar tinybase-cli/target/tinybase.jar shop.tbdb
tinybase> CREATE TABLE item (id INT PRIMARY KEY, name TEXT NOT NULL, price DOUBLE);
OK
tinybase> INSERT INTO item VALUES (1, 'pen', 1.5), (2, 'ink', 7.25);
2 rows affected
tinybase> SELECT name, price FROM item WHERE price > 2;
name | price
-----+------
ink  |  7.25
(1 row)
tinybase> EXPLAIN SELECT * FROM item WHERE id = 2;
Project id, name, price  (rows=1 cost=4.1)
  IndexScan item using PRIMARY KEY (id = 2) filter (id = 2)  (rows=1 cost=4.1)
```

## Run locally
Requires JDK 21 or newer.

```bash
git clone <repo-url> tinybase && cd tinybase
./mvnw package -DskipTests
java -jar tinybase-cli/target/tinybase.jar shop.tbdb
```

Type `.help` in the shell for its commands: `.tables`, `.schema [name]`, `.timer on|off`, `.quit`. Statements end with `;` and may span lines; the history is kept in `~/.tinybase_history`. `-c "<sql>"` runs a statement and exits, and standard input that is not a terminal is read as a script (the exit status is 1 if a statement failed):

```bash
java -jar tinybase-cli/target/tinybase.jar shop.tbdb -c "SELECT COUNT(*) FROM item"
java -jar tinybase-cli/target/tinybase.jar shop.tbdb < schema.sql
```

## Use it from Java
Add the `tinybase-api` module to your build.

```java
try (Database db = Database.open(Path.of("shop.tbdb"))) {
  db.execute("CREATE TABLE item (id INT PRIMARY KEY, name TEXT NOT NULL, price DOUBLE)");

  PreparedStatement insert = db.prepare("INSERT INTO item VALUES (?, ?, ?)");
  db.inTransaction(() -> {            // commits at the end, rolls back if the lambda throws
    insert.execute(1L, "pen", 1.5);
    insert.execute(2L, "ink", 7.25);
  });

  Result r = db.execute("SELECT name FROM item WHERE price > ?", 2.0);
  for (Object[] row : r.rows()) {
    System.out.println(row[0]);       // values are Long, Double, String, Boolean or null
  }
}
```

A prepared statement parses its text once; names are resolved on every run, so it sees later schema changes. A `Database` and its prepared statements can be shared between threads: queries run in parallel, writes and transactions one at a time.

## Use it through JDBC
`tinybase-jdbc` is a JDBC driver on top of the embedded API. `./mvnw package -DskipTests` also builds `tinybase-jdbc/target/tinybase-jdbc-all.jar`, one jar with the engine inside, for tools that ask for a driver jar (class `dev.tinybase.jdbc.TinyDriver`, URL `jdbc:tinybase:<file>`).

```java
try (Connection c = DriverManager.getConnection("jdbc:tinybase:shop.tbdb")) {
  try (Statement s = c.createStatement()) {
    s.execute("CREATE TABLE item (id INT PRIMARY KEY, name TEXT NOT NULL, price DOUBLE)");
  }
  c.setAutoCommit(false);
  try (PreparedStatement insert = c.prepareStatement("INSERT INTO item VALUES (?, ?, ?)")) {
    insert.setInt(1, 1); insert.setString(2, "pen"); insert.setDouble(3, 1.5);
    insert.addBatch();
    insert.setInt(1, 2); insert.setString(2, "ink"); insert.setDouble(3, 7.25);
    insert.addBatch();
    insert.executeBatch();
  }
  c.commit();
  try (PreparedStatement q = c.prepareStatement("SELECT name FROM item WHERE price > ?")) {
    q.setDouble(1, 2.0);
    try (ResultSet rs = q.executeQuery()) {
      while (rs.next()) System.out.println(rs.getString(1));
    }
  }
}
```

What the driver does and does not do:
- Types map as `INT` to `BIGINT`, `DOUBLE`, `TEXT` to `VARCHAR` and `BOOL` to `BOOLEAN`. Result column types are known even when a query returns no rows. There is no decimal, date or binary type, so those setters and getters are missing (`BigDecimal` is converted to and from `DOUBLE`).
- Result sets are held in memory and may be forward-only or scroll-insensitive, never updatable. Generated keys, savepoints, stored procedures and isolation levels other than `SERIALIZABLE` are not supported and fail with `SQLFeatureNotSupportedException`.
- Errors carry an SQLSTATE: `42000` for syntax errors and unknown names, `23000` for constraint violations, `HY000` for other statement errors.
- Connections to one file in the same JVM share one open database. After `setAutoCommit(false)` a transaction holds the engine's single writer role until `commit()` or `rollback()`, so other connections wait, even to read.
- `DatabaseMetaData` answers `getTables`, `getColumns`, `getPrimaryKeys`, `getIndexInfo` and the product and capability questions that tools ask.
## Connect with psql or another PostgreSQL client
`tinybase-pg` is a server for the PostgreSQL wire protocol (version 3), so existing PostgreSQL clients can talk to a TinyBase file. `./mvnw package -DskipTests` builds `tinybase-pg/target/tinybase-server.jar`.

```bash
java -jar tinybase-pg/target/tinybase-server.jar shop.tbdb --port 5433
psql -h 127.0.0.1 -p 5433 -U any any
```

```
any=> CREATE TABLE item (id INT PRIMARY KEY, name TEXT);
CREATE TABLE
any=> INSERT INTO item VALUES (1, 'pen');
INSERT 0 1
any=> SELECT * FROM item;
```

The server is embeddable too: `PgServer.start(database, InetAddress.getLoopbackAddress(), 0)` serves an open `Database` and `port()` tells where.

What it covers and what it does not:
- **Protocol:** startup, the simple query protocol and the extended one (Parse, Bind, Describe, Execute, Close, Sync, Flush, with portals that suspend after a row limit), parameters `$1`, `$2`, ... in any order, and text and binary formats for `int2/4/8`, `float4/8`, `bool` and text. Errors carry a SQLSTATE and a transaction block reports its state in ReadyForQuery.
- **Tested with** the PostgreSQL JDBC driver 42.7.5 (simple and extended mode, binary transfer, batches, fetch size, transactions, six concurrent connections) and with hand-written protocol messages, including malformed ones. `psql` itself was not available where this was built, so connecting with it is expected to work but is the one client that has not been run.
- **No security:** any user name is accepted, there is no password check and no TLS. The server listens on 127.0.0.1 unless `--host` says otherwise; do not expose it to a network you do not trust.
- **No `pg_catalog`:** `psql` meta commands such as `\d` and `\dt` query PostgreSQL's system tables and fail; use `SELECT` on your own tables. The shell's `.tables` and `.schema` have no equivalent here. `SET` and `RESET` are accepted and ignored; `::` casts, `SHOW` and `COPY` are not supported.
- **Types:** `INT` is `int8`, `DOUBLE` is `float8`, `TEXT` is `text`, `BOOL` is `bool`. A parameter whose type the client leaves open is a string, so `WHERE id = $1` needs the client to say `int` (drivers do; `psql`'s `\bind` does not).
- **Transactions:** each connection has a thread and `BEGIN` to `COMMIT` runs on it. As everywhere in TinyBase an open transaction holds the single writer role, so other connections wait until it ends. A failed statement inside a transaction does not abort it (PostgreSQL would); the status stays `T`.

## Commands
| Task | Command |
|---|---|
| Build, test and run all checks | `./mvnw verify` |
| Unit tests only | `./mvnw test` |
| Integration tests only | `./mvnw verify -pl tinybase-it -am` |
| Build the shell, the JDBC driver jar, the server jar and the benchmark jars | `./mvnw package -DskipTests` |
| Run the PostgreSQL server | `java -jar tinybase-pg/target/tinybase-server.jar <file> [--host H] [--port P]` |
| Run the shell | `java -jar tinybase-cli/target/tinybase.jar <file>` |
| Run the JMH benchmarks | `java -jar tinybase-bench/target/benchmarks.jar` (after packaging) |
| Run the macro benchmark | `java -cp tinybase-bench/target/benchmarks.jar dev.tinybase.bench.Macro [--rows N]` |
| Format sources | `./mvnw spotless:apply` |
| Check formatting only | `./mvnw spotless:check` |
| Crash test with more kills | `./mvnw verify -pl tinybase-it -am -Dtinybase.crash.iterations=300` |
| Differential test with more workloads | `./mvnw verify -pl tinybase-it -am -Dtinybase.diff.iterations=500` |
| Replay one failing differential workload | `./mvnw verify -pl tinybase-it -am -Dtinybase.diff.seed=<seed> -Dtinybase.diff.iterations=1` |
| Rewrite parser golden files (then review the diff) | `./mvnw test -pl tinybase-sql -am -Dgolden.update=true` |
| Coverage report | `./mvnw verify`, then open `<module>/target/site/jacoco/index.html` |

`verify` runs compilation with `-Xlint:all -Werror`, tests (JUnit 5, AssertJ, jqwik), Spotless (google-java-format), JaCoCo and SpotBugs.

## Architecture
```mermaid
flowchart TB
  SQL --> Lexer --> Parser --> AST --> Binder["Binder: names, types"] --> Planner["Planner: statistics, cost, access paths, join order"]
  Planner --> Exec["Volcano operators"]
  Exec --> Catalog
  Exec --> BT["B+tree access methods"]
  BT --> BP["Buffer pool: clock eviction, pin counts"]
  BP --> Pager["Pager: 4 KiB pages, CRC32C"]
  BP --> WAL["WAL: redo log, checkpoints"]
```

More diagrams are in [docs/architecture.md](docs/architecture.md). Modules:

| Module | Purpose |
|---|---|
| `tinybase-storage` | Pager, buffer pool, slotted pages, B+tree, WAL, recovery |
| `tinybase-sql` | Lexer, parser, AST, binder, planner, executor |
| `tinybase-api` | Embedded API (`Database.open`, prepared statements) |
| `tinybase-jdbc` | JDBC driver (`jdbc:tinybase:<file>`) on top of the API |
| `tinybase-pg` | Server for the PostgreSQL wire protocol on top of the API |
| `tinybase-cli` | Interactive shell |
| `tinybase-bench` | JMH and macro benchmarks |
| `tinybase-it` | Differential tests against SQLite, crash harness, fuzzing |

## How it works
The storage layer reads and writes 4 KiB pages of a single file.

```
page:  | crc32c (4) | type (1) | reserved (3) | lsn (8) | payload ... up to 4096 |
file:  | page 0: header (magic, version, page size, page count, catalog root, free-list head) | pages 1..n |
```

- **Pager** (`dev.tinybase.storage.Pager`): opens or creates the file under an exclusive lock, allocates pages from the free list (a LIFO linked list through the freed pages) or by extending the file, and stamps a CRC32C on every write and verifies it on every read. A flipped bit surfaces as a `CorruptPageException` naming the page.
- **Buffer pool** (`BufferPool`, `PinnedPage`): a fixed number of frames. `fetch` and `allocate` return a pinned page; a pinned page is never evicted. Unpinned frames are reclaimed with the clock algorithm (one reference bit per frame, second chance) and dirty victims are written back first. If every frame is pinned, `BufferPoolExhaustedException` is thrown.

The acceptance test (`BufferPoolStressTest`) runs 60,000 random reads, overwrites, allocations, frees, pins, flushes and reopens through a 16-frame pool and compares every page with an in-memory model, then scans the file to verify all checksums and the free list.

### B+tree
`dev.tinybase.storage.btree.BTree` maps byte-string keys to byte-string values (unsigned lexicographic order) on top of the buffer pool. Tables will use one tree keyed by primary key; secondary indexes another.

```
interior page:  | header | slots ->            free             <- cells | rightmost child |
                  cell = key length, child page, key        (child holds keys below the key)
leaf page:      | header | slots ->            free             <- cells | next leaf |
                  cell = key length, value length, key, value        (or first overflow page)
overflow page:  | header | next page | up to 4,076 bytes of one large value |
```

- **Search** follows separator keys from the root to a leaf and binary-searches the slot array.
- **Insert** splits a full page at its byte midpoint and pushes the separator into the parent; splits can travel up to the root. The root page id never changes: a root split moves the old root into a new child, so one integer identifies a tree.
- **Delete** removes the cell and, if the page falls below a quarter full, merges it with a neighbour when both fit on one page, otherwise moves cells across so they are about equally full. A changed separator can overflow the parent, which then splits like on insert. An interior root left with one child is replaced by that child, and freed pages return to the pager's free list.
- **Range scans** (`range(from, to)`) walk the leaf chain. A cursor keeps no pages pinned, and if the tree changes between calls it finds its place again from the last key it returned.
- **Large values** (over 768 bytes) live in chains of overflow pages, which keeps every leaf cell small enough that a split always works. Keys are limited to 512 bytes.
- `BTree.verify()` checks page types, slot layout, key order and separator bounds, equal leaf depth, overflow chains and the leaf chain, and returns the tree's shape.

The acceptance tests (`BTreePropertyTest`) apply random sequences of put, delete, get and range operations to the tree and to a `java.util.TreeMap` through a 12-frame pool, compare every answer and call `verify()` after every operation. A 25,000-operation run mixes splits, merges and overflow values, and another test reopens the file 30 times between batches.

### SQL front end
`tinybase-sql` turns text into a checked, typed tree in three steps, each in its own package:

```
SQL text --Lexer--> tokens --Parser--> AST (ast) --Binder + Catalog--> BoundStatement (bind)
```

- **Parser** (`Parser.parse`, `Parser.parseScript`): recursive descent with precedence levels `OR < AND < NOT < comparisons/IS/LIKE/IN/BETWEEN < + - < * / % < unary`. It covers `CREATE/DROP TABLE`, `CREATE/DROP INDEX`, multi-row `INSERT`, `UPDATE`, `DELETE`, `SELECT` (DISTINCT, WHERE, GROUP BY, HAVING, ORDER BY, LIMIT/OFFSET, inner and left joins), `BEGIN/COMMIT/ROLLBACK`, `EXPLAIN` and `ANALYZE`, with `?` parameters.
- **Errors** name the position and what was expected, for example `3:12: expected expression but found ';'` or `1:25: unterminated string, missing closing '`. Whatever the input, the parser throws only `SqlSyntaxException`.
- **Binder** (`new Binder(catalog).bind(statement)`): resolves tables, aliases and columns to ordinals, infers types, checks GROUP BY rules and assignments, and fails with `SqlBindException` such as `1:8: column 'id' is ambiguous: it is in both 'u' and 'o'; write it as table.column`.
- **`SqlFormatter`** prints any statement as canonical, fully parenthesized SQL; it backs the golden tests and default output column names.

The acceptance tests are golden files (`tinybase-sql/src/test/resources/golden/parser`), a table of exact parser and binder error messages, a round-trip check (parse, print, parse, print gives the same text) and a fuzz test with random text, random token sequences, mutated valid statements and every prefix of a script.

### Execution
`dev.tinybase.sql.exec.Engine` runs SQL against a database file. The embedded API (`Database`) is a thin layer over it that adds prepared statements and a transaction helper; the engine can be used directly too:

```java
try (Engine db = Engine.open(Path.of("shop.tbdb"))) {
  db.execute("CREATE TABLE item (id INT PRIMARY KEY, name TEXT NOT NULL, price DOUBLE)");
  db.execute("INSERT INTO item VALUES (1, 'pen', 1.5), (2, 'ink', 7.25)");
  Result r = db.execute("SELECT name FROM item WHERE price > ? ORDER BY name", 2.0);
}
```

- **Storage of tables.** A table is a B+tree keyed by its primary key (or a hidden row id). Keys are encoded so that byte order equals SQL order (`KeyCodec`); a row is a null bitmap, fixed-width fields, then text offsets and data (`RowCodec`). A secondary index is a second tree whose keys are the indexed columns followed by the row key; UNIQUE constraints are hidden unique indexes.
- **Catalog.** One more B+tree, rooted at the catalog page id in the file header, holds every table and index definition with the root page of its tree. Reopening the file reads it back.
- **Queries.** The binder's output becomes a tree of Volcano operators (`open/next/close`): `Scan`, `NestedLoopJoin` (inner and left), `Filter`, `HashAggregate` (COUNT, SUM, AVG, MIN, MAX, DISTINCT), `Project`, `Distinct`, `Sort` and `Limit`. `ORDER BY` spills sorted runs to temporary files when its memory budget is exceeded and merges them.
- **Writes.** INSERT, UPDATE and DELETE enforce PRIMARY KEY, UNIQUE and NOT NULL and keep indexes in step. Each statement logs its tree changes and undoes them if it fails, so a statement is all or nothing even inside a transaction. Row search uses indexes too (see Planner and EXPLAIN).

The acceptance test (`DifferentialTest` in `tinybase-it`) generates random schemas, rows and statements (joins, grouping, DISTINCT, LIMIT/OFFSET, NULLs, constraint violations, UPDATE and DELETE), runs each on TinyBase and on SQLite, and requires identical rows, affected counts and success or failure; it also compares the tables after reopening the file. The default run is 60 workloads, and 400 workloads (about 33,000 queries) agreed with SQLite when this milestone was finished.

### Planner and EXPLAIN
`Planner` chooses an access path per table and a join order. `EXPLAIN <statement>` returns the chosen plan as text, one line per row, for example `IndexScan item using item_cat_price (cat = 3, price > 100)`.

- **Access paths** (`Access`): a full scan (`SeqScan`) or a range of the primary key tree or of a secondary index (`IndexScan`). Equalities on a leading prefix of the index columns plus one range on the next column become the scan bounds. The whole `WHERE` is applied again above every index scan, so bounds only have to select a superset of the answer. `OR` and expressions such as `id + 0 = 1` use a full scan.
- **Cost model**: 3 per tree descent, 1 per row read, and 3 more per row fetched through a secondary index. The cheapest path wins.
- **Statistics**: `ANALYZE [table]` counts rows, distinct values and NULLs per column, builds an equi-depth histogram (32 buckets, from a sample of up to 4,096 values) of every INT, DOUBLE and TEXT column, and stores it all in the catalog tree, so it survives a restart. Histograms size ranges (`<`, `<=`, `>`, `>=`, `BETWEEN`) for both scans and index slices; on a column where 95 % of the values are below 100, `v > 1000` is estimated at about 5 % of the rows instead of the default third, which is what makes the index win. Without `ANALYZE` the planner assumes 1000 rows and `rows / 10` distinct values. Statistics are not refreshed automatically; run `ANALYZE` after bulk changes.
- **Parameters**: a plan is made for every execution, so the values of `?` are known and are used for the estimates like literals. `EXPLAIN` still prints `?1`, and `EXPLAIN` without values uses the default guesses.
- **Join algorithms**: for every join the cheapest of three is chosen. *Nested loops* scan the right input again for every left row. An *index nested-loop join* looks the right table up in an index with a value from the left row, which is best when few left rows remain. A *hash join* reads the right input once into an in-memory table keyed by the columns of the join's equalities (`a.x = b.y`, also expressions, several keys, `INT` against `DOUBLE`) and probes it with every left row; any other condition of the join is checked on each candidate pair. It handles inner and left joins, and a NULL key never matches. The hash table is not spilled to disk, so the planner does not consider a hash join whose input it estimates at more than 1,000,000 rows. Sort-merge join is not implemented.
- **Join order**: for up to four tables joined only with inner joins, dynamic programming over left-deep orders picks the cheapest, which also picks the smaller input as the hashed side. Other queries join in the written order.

The acceptance tests are `PlannerTest` and `HashJoinTest` (plan choice for indexed and non-indexed predicates, skewed data, parameters, joins, `ANALYZE`; hash joins agree with forced nested loops on random data with NULLs, duplicates, mixed number types, residual conditions and left joins), `HistogramTest` (accuracy on uniform and skewed data, storage format), the differential test against SQLite, which exercises index scans and hash joins, and `IndexSpeedupTest`, where point lookups and ranges ran 24 to 50 times faster with an index (the test requires 10 times). Making a hash join treat NULL keys as equal is caught by the differential test on its first workload.

### Transactions and recovery
Every statement is its own transaction unless you `BEGIN`; `execute` returns only after the commit is on disk, and a failed statement leaves nothing behind. `Engine` is safe to share between threads: queries run in parallel, a writer (and a transaction, from `BEGIN` to `COMMIT`) is exclusive, so readers never see uncommitted rows.

```
database file  tinybase.tbdb      pages, checksummed, written lazily
log file       tinybase.tbdb-wal  header | record* where record = length, crc32c, PAGE(page id, offset, bytes) ... COMMIT
```

- **No-steal.** Pages changed by an open transaction stay in the buffer pool and are never written to the data file, so the file always holds the state before the transaction. That is why there is no undo: `ROLLBACK` drops the changed frames. The limit is that one transaction can change at most as many pages as the pool has frames.
- **Commit.** For every changed page the pool compares the page with the file, builds records for the byte ranges that differ, appends them with a commit record in a single write and forces the log. Then the transaction is durable; the pages themselves are written later by eviction or a checkpoint.
- **Checkpoint.** When the log passes 4 MiB (and on close) all dirty pages are written, the data file is synced and the log is emptied.
- **Recovery.** On open, the committed transactions in the log are replayed into the file in order; a transaction without a complete commit record (a torn tail, or a crash before the commit was logged) is ignored. Replay only sets bytes to their committed values, so it can be interrupted and repeated. The header page and the free list are ordinary pages in the log too, so allocations and the catalog root are recovered with the data.

The acceptance test (`CrashRecoveryTest` in `tinybase-it`) starts a child JVM that commits random transactions (inserts, deletes, transfers, large values, rollbacks), kills it without warning after a random time, reopens the same file and checks that every acknowledged transaction is there, at most one more is, and that all tables equal a model that applied exactly those transactions. It repeats this 100 times on one file, so each round recovers from the previous kill; in 150 rounds with different seeds, 89 kills left log records to replay and the result was always correct. `TransactionTest` covers the storage layer with random B+tree operations, rollbacks and simulated crashes, torn log tails and damaged records.

## Benchmarks
TinyBase and SQLite (through `sqlite-jdbc` 3.47.1.0, in WAL mode with `synchronous = FULL`, so that both force their log at every commit) run the same schema, data and queries through the same adapter, and both run `ANALYZE` after loading. The macro benchmark checks that both return identical answers before it prints anything. The tables are the output of the commands below on one machine (Intel Core Ultra 5 125H, 32 GB, SSD, Windows 11, JDK 23), a single run each, so treat differences under about 20 % as noise.

**Macro benchmark** (`Macro`): 1,000,000 rows of `item(id, cat, cust, price, name)` with ids in increasing order, 10,000 `customer` rows, and the join groups 20,000 items by customer region.

| Benchmark (1,000,000 rows) | TinyBase | SQLite | TinyBase speed vs SQLite |
|---|---:|---:|---:|
| Insert, batches of 5,000 rows per transaction | 213,832 rows/s | 98,047 rows/s | 2.18x |
| Point lookups by primary key (200,000) | 43,970 ops/s | 33,652 ops/s | 1.31x |
| Range scans of 100 rows (5,000) | 888,376 rows/s | 637,360 rows/s | 1.39x |
| Join with GROUP BY over 20,000 item rows (20 runs) | 32.2 ms/run | 15.8 ms/run | 0.49x |
| Size on disk | 123 MiB | 47 MiB | |

**JMH** (`QueryBenchmark`, 100,000 rows, 3 warm-up and 5 measured iterations of 1 s, one fork), average time per call, lower is better:

| Query | TinyBase | SQLite |
|---|---:|---:|
| Point lookup by primary key | 14.0 ± 1.8 µs | 20.4 ± 2.7 µs |
| Range scan of 100 rows | 74 ± 11 µs | 134 ± 29 µs |
| Join with GROUP BY over 1,000 rows | 1,939 ± 200 µs | 873 ± 53 µs |
| Join with GROUP BY over 20,000 rows | 20,743 ± 3,044 µs | 15,843 ± 1,004 µs |

**What the hash join and the histograms changed.** Before them (milestone 7) the join over 20,000 rows ran as an index nested-loop join and took 50.4 ms per run in the macro benchmark, 0.26 times SQLite's speed. Now the planner reads the 10,000 customers once into a hash table, and the same join takes 32.2 ms (27.6 ms in an earlier run), 0.49 times SQLite's speed; in JMH it is 0.76 times. The join over 1,000 rows is still an index join, because 1,000 lookups cost less than hashing 10,000 rows. This depends on the planner knowing the values of the `BETWEEN ? AND ?` limits: when it did not, it guessed a quarter of the table, chose the hash join for the 1,000-row case too and made it nearly twice as slow (3.3 ms instead of 1.8 ms), which is why parameter values are now passed to the planner.

How to read this:
- TinyBase wins where its work is simple: appending in key order, and single-table lookups and short ranges on a primary key. SQLite is still 1.3 to 2.2 times as fast at joins with aggregation; TinyBase has not been profiled for that.
- The insert result is not a general claim that TinyBase writes faster than SQLite. The keys arrive in order, which is the best case for a B+tree, SQLite is driven through JDBC one `setObject` call per value, and TinyBase uses 2.6 times the disk space (not investigated; B+tree pages split at the byte midpoint are not full). The insert code did not change between three runs, and they measured 380,000, 229,000 and 214,000 rows per second, so this row is the noisiest.
- The 4 MiB buffer pool of TinyBase and the 2 MiB default cache of SQLite are both much smaller than the data, so lookups mostly read through the operating system's file cache.
- The macro numbers include JIT warm-up. A smaller run (50,000 rows, 20,000 lookups) showed TinyBase at 0.35 times SQLite's point-lookup speed, so use the JMH table for per-query latency.

To reproduce:

```bash
./mvnw package -DskipTests
java -cp tinybase-bench/target/benchmarks.jar dev.tinybase.bench.Macro       # 1M rows
java -jar tinybase-bench/target/benchmarks.jar                                # JMH
```

## Design decisions
Logged in [docs/DECISIONS.md](docs/DECISIONS.md).

## License
Copyright (c) 2026 Julia Shtal. All rights reserved. No permission is granted to use, copy, modify, merge, publish, distribute, sublicense or sell this software without prior written permission; see [LICENSE](LICENSE).
