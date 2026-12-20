<p align="center">
  <img src="docs/assets/tinybase-logo-midnight.gif" alt="TinyBase" width="640">
</p>

<p align="center">
  <i>An embeddable relational database in pure Java 21, with no runtime dependencies.</i>
</p>

<!-- DEMO SLOT 1, terminal session. When the GIF exists, put this line inside the paragraph below:
     <img src="docs/assets/demo-terminal.gif" alt="A TinyBase shell session" width="720"> -->
<p align="center"></p>

TinyBase is a database written from scratch: a page-based storage engine, B+trees, a write-ahead log, transactions, a SQL parser and a cost-based planner. MVP milestones 0 to 7 are done, plus the JDBC driver, hash joins with histograms and a PostgreSQL protocol server. MVCC is not implemented. Scope and status are in [PLAN.md](PLAN.md).

## Highlights
- **Crash-safe.** A write-ahead log with redo recovery; a test kills a child JVM at random moments and checks that every acknowledged commit survived.
- **Real SQL.** Joins, grouping, `ORDER BY`, secondary indexes, transactions and `EXPLAIN`, checked against SQLite by a differential test.
- **A planner that uses its statistics.** `ANALYZE` builds histograms; the cheapest of nested-loop, index and hash join wins.
- **Four ways in.** Interactive shell, embedded Java API, JDBC driver and a PostgreSQL wire server.
- **No runtime dependencies.**

## Quick start
Requires JDK 21 or newer.

```bash
git clone <repo-url> tinybase && cd tinybase
./mvnw package -DskipTests
java -jar tinybase-cli/target/tinybase.jar shop.tbdb
```

```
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

Type `.help` for the shell's commands (more in [docs/shell.md](docs/shell.md)). `-c "<sql>"` runs one statement and exits, and a script on standard input is read as well:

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

A `Database` and its prepared statements can be shared between threads: there is one writer at a time, and a query reads a snapshot of the last commit, so it never waits for a writer (or an open transaction) and never sees uncommitted data. The isolation level is `READ COMMITTED` per statement.

## Other clients
| Client | How |
|---|---|
| JDBC | Class `dev.tinybase.jdbc.TinyDriver`, URL `jdbc:tinybase:<file>`, one jar: `tinybase-jdbc/target/tinybase-jdbc-all.jar` |
| psql and other PostgreSQL clients | `java -jar tinybase-pg/target/tinybase-server.jar shop.tbdb --port 5433`, then `psql -h 127.0.0.1 -p 5433 -U any any` |

The server has no authentication or TLS; keep it on localhost. Types, limits and what is supported are in [docs/clients.md](docs/clients.md).

## See it work
**Planner.** `EXPLAIN` shows the access path and its cost. Add an index and the plan changes from `SeqScan` to `IndexScan`; `ANALYZE` gives the planner histograms so it can tell when an index is worth using. In the tests, point lookups and ranges ran 24 to 50 times faster with an index.

<!-- DEMO SLOT 2, planner switch. When the GIF exists, put this line inside the paragraph below:
     <img src="docs/assets/demo-planner.gif" alt="EXPLAIN before and after CREATE INDEX" width="720"> -->
<p align="center"></p>

**Crash recovery.** Every statement is a transaction and `execute` returns only after the commit is on disk. If the process dies, the next open replays the committed part of the log and ignores the rest.

<!-- DEMO SLOT 3, crash recovery. When the GIF exists, put this line inside the paragraph below:
     <img src="docs/assets/demo-recovery.gif" alt="kill -9 during a transaction, then recovery" width="720"> -->
<p align="center"></p>

## Documentation
| | |
|---|---|
| [How it works](docs/how-it-works.md) | Pager, buffer pool, B+tree, SQL front end, execution, planner, transactions and recovery |
| [Benchmarks](docs/benchmarks.md) | TinyBase against SQLite, with the commands to reproduce |
| [The shell](docs/shell.md) | Dot commands, history, scripts and exit status |
| [JDBC and PostgreSQL clients](docs/clients.md) | What the driver and the server support |
| [Development](docs/development.md) | Build, test, format, benchmark and test-tuning commands |
| [Architecture diagrams](docs/architecture.md) | More diagrams |
| [Design decisions](docs/DECISIONS.md) | Choices and their reasons |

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

| Module | Purpose |
|---|---|
| `tinybase-storage` | Pager, buffer pool, slotted pages, B+tree, WAL, recovery |
| `tinybase-sql` | Lexer, parser, AST, binder, planner, executor |
| `tinybase-api` | Embedded API (`Database.open`, prepared statements) |
| `tinybase-jdbc` | JDBC driver on top of the API |
| `tinybase-pg` | Server for the PostgreSQL wire protocol on top of the API |
| `tinybase-cli` | Interactive shell |
| `tinybase-bench` | JMH and macro benchmarks |
| `tinybase-it` | Differential tests against SQLite, crash harness, fuzzing |

## Commands
| Task | Command |
|---|---|
| Build, test and run all checks | `./mvnw verify` |
| Unit tests only | `./mvnw test` |
| Build the shell, the driver jar and the server jar | `./mvnw package -DskipTests` |
| Run the shell | `java -jar tinybase-cli/target/tinybase.jar <file>` |
| Run the PostgreSQL server | `java -jar tinybase-pg/target/tinybase-server.jar <file> [--host H] [--port P]` |
| Format sources | `./mvnw spotless:apply` |

More commands (benchmarks, integration tests, crash and differential test tuning, coverage) are in [docs/development.md](docs/development.md).

## License
Copyright (c) 2026 Julia Shtal. All rights reserved. No permission is granted to use, copy, modify, merge, publish, distribute, sublicense or sell this software without prior written permission; see [LICENSE](LICENSE).
