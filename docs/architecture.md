# Architecture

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

## Module dependencies
```mermaid
flowchart LR
  storage --> sql --> api
  api --> jdbc
  api --> pg
  api --> cli
  api --> bench
  jdbc --> it
  api --> it
```

Dependencies point from the lower layer to the layer that uses it. `tinybase-storage` has no dependency on any other module, so the page and recovery logic can be tested in isolation.

## API, shell and benchmarks
```mermaid
flowchart TB
  Main["cli.Main: JLine terminal, -c, piped input"] --> Shell["cli.Shell: statements, dot commands"]
  Shell --> Splitter["SqlSplitter"]
  Shell --> Printers["ResultPrinter / SchemaPrinter"]
  Shell --> Database
  Database["api.Database"] --> Prepared["api.PreparedStatement: parsed AST"]
  Database --> Engine["sql.exec.Engine"]
  Prepared --> Engine
  Macro["bench.Macro, QueryBenchmark (JMH)"] --> Db["bench.Db adapter"]
  Db --> Database
  Db --> SQLite[(SQLite via JDBC)]
```

`Database` adds prepared statements and `inTransaction` to `Engine` and nothing else. `Shell` has no dependency on JLine, only `Main` does. The benchmarks run one `Workload` through the `Db` adapter on both TinyBase and SQLite.

## PostgreSQL server
```mermaid
sequenceDiagram
  participant C as Client (psql, JDBC)
  participant S as PgSession (thread per connection)
  participant D as api.Database
  C->>S: SSLRequest
  S-->>C: N
  C->>S: StartupMessage (3.0)
  S-->>C: AuthenticationOk, ParameterStatus..., BackendKeyData, ReadyForQuery
  C->>S: Parse / Bind / Describe / Execute / Sync
  S->>D: describe(statement), execute(statement, params)
  S-->>C: ParseComplete, BindComplete, RowDescription, DataRow..., CommandComplete, ReadyForQuery
  C->>S: Terminate
```

`PgServer` accepts connections and starts one `PgSession` thread for each. The thread matters: the engine ties `BEGIN ... COMMIT` to the thread that began it, so a session that stays on its own thread gets transactions for free. `Placeholders` turns `$n` into `?`, `PgTypes` converts values in text and binary format, `CommandTags` writes the `INSERT 0 1` style tags, and `PgException` maps engine exceptions to SQLSTATE codes. Malformed messages end the connection with a FATAL error; other errors fail the statement and, in the extended protocol, the messages up to the next Sync.

## B+tree
```mermaid
flowchart TB
  Root["root (interior, id never changes)"] --> A["interior"]
  Root --> B["interior"]
  A --> L1["leaf"]
  A --> L2["leaf"]
  B --> L3["leaf"]
  B --> L4["leaf"]
  L1 -.next.-> L2 -.next.-> L3 -.next.-> L4
  L2 --> O1["overflow"] --> O2["overflow"]
```

Solid arrows are child pointers; dotted arrows are the next-leaf chain used by range scans. A leaf cell whose value is longer than 768 bytes points to a chain of overflow pages. Page layout, limits and rebalancing rules are in `docs/DECISIONS.md`.

## Execution
```mermaid
flowchart TB
  Engine --> Parser --> Binder --> Planner
  Planner --> Access["Access: PK / index slices"]
  Planner --> Estimator["Estimator + TableStats + Histogram"]
  Planner --> Explain["PlanNode: EXPLAIN text"]
  Binder --> Dml[Dml: insert, update, delete]
  Planner --> Ops["Scan / NestedLoopJoin / IndexNestedLoopJoin / HashJoin / Filter / HashAggregate / Project / Distinct / Sort / Limit"]
  Ops --> Table[TableInfo: clustered tree + index trees]
  Dml --> Table
  Dml --> Undo
  Engine --> Catalog[PersistentCatalog: tree at the header's catalog root]
  Catalog --> Table
```

`TableInfo` is the only place that writes rows: it keeps the clustered tree and every index tree in step and logs each change to `Undo`. `Planner` builds a `PlanNode` tree from the bound query; the same tree prints as `EXPLAIN` output and becomes the operators. `Access` chooses between a full scan and a primary key or secondary index slice by estimated cost (`Estimator` uses the `TableStats` and equi-depth `Histogram`s that `ANALYZE` stores in the catalog tree, and the values of the statement's parameters), and `Dml` uses it to find rows for UPDATE and DELETE. For every join `Planner` picks the cheapest of nested loops, an index nested-loop join and a hash join (`Operators.HashJoin` reads the right input into a map once and probes it with every left row).

## Transactions and recovery
```mermaid
flowchart LR
  Engine -->|BEGIN / COMMIT / ROLLBACK| Pool[BufferPool]
  Pool -->|changed pages stay here until commit| Frames[(frames: txnDirty)]
  Pool -->|commit: byte-range diffs + COMMIT, fsync| Wal[(tinybase.tbdb-wal)]
  Pool -->|evict committed pages, checkpoint| Pager --> File[(tinybase.tbdb)]
  Wal -->|open: replay committed transactions| Pager
```

The pager's header and free-list pages go through the same frames, so one mechanism covers data, allocation and the catalog root. The engine adds a reader-writer lock: readers share, a writer or an open transaction is exclusive.
