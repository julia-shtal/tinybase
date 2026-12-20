# Architecture

## The big picture
Start here. These diagrams use plain words; the code-level diagrams further down name the classes.

### Layers
```mermaid
flowchart TB
  subgraph Clients["Ways in"]
    direction LR
    Shell["Shell"] ~~~ Java["Java API"] ~~~ JDBC["JDBC driver"] ~~~ PG["PostgreSQL clients"]
  end
  subgraph Engine["SQL engine"]
    direction LR
    P["Parse"] --> B["Check names<br/>and types"] --> Pl["Plan"] --> E["Execute"]
  end
  subgraph Storage["Storage engine"]
    direction LR
    T["B+trees:<br/>tables and indexes"] --> BP["Buffer pool:<br/>pages in memory"] --> Pg["Pager:<br/>4 KiB pages"]
    BP --> W["Write-ahead log"]
  end
  subgraph Disk["Two files on disk"]
    direction LR
    DB[("database file<br/>.tbdb")] ~~~ WL[("log file<br/>.tbdb-wal")]
  end
  Clients --> Engine --> Storage
  Pg --> DB
  W --> WL
```

Every client goes through the same engine, and the engine only talks to the storage layer through B+trees.

### A query's journey
```mermaid
flowchart LR
  Q["SELECT name FROM item<br/>WHERE id = 2"] --> L["1. Parse<br/>text becomes a tree"]
  L --> B["2. Bind<br/>does item exist?<br/>is id a number?"]
  B --> P["3. Plan<br/>cheapest way<br/>to find id = 2"]
  P --> X["4. Execute<br/>operators pull<br/>rows one by one"]
  X --> S["5. Storage<br/>walk the B+tree<br/>to the page"]
  S --> R["Result: ink"]
```

### Everything is a tree of pages
```mermaid
flowchart TB
  H["Header page (page 0)"] -->|catalog root| Cat["Catalog tree<br/>one entry per table and index"]
  Cat -->|root page of| T["Table tree 'item'<br/>rows keyed by primary key"]
  Cat -->|root page of| I["Index tree 'i_name'<br/>keys are (name, primary key)"]
  H -->|free-list head| Fr["Free pages<br/>reused before the file grows"]
```

```mermaid
flowchart LR
  subgraph Page["One page: 4,096 bytes"]
    direction LR
    A["crc32c<br/>4 bytes"] ~~~ B["type<br/>1"] ~~~ C["reserved<br/>3"] ~~~ D["lsn<br/>8"] ~~~ E["payload<br/>up to 4,080 bytes"]
  end
```

Every page carries a checksum that is verified on every read, so a flipped bit shows up as an error that names the page.

### A table and its index
```mermaid
flowchart LR
  Q["WHERE name = 'ink'"] -->|"1. look up in the index"| I["Index tree on name<br/>ink → id 2<br/>pen → id 1"]
  I -->|"2. look up id 2<br/>in the table"| T["Table tree, keyed by id<br/>id 1: pen, 1.5<br/>id 2: ink, 7.25"]
```

The table is itself a B+tree keyed by its primary key. An index is a second tree, so a lookup through an index is two tree walks.

### How a page split works
```mermaid
flowchart LR
  subgraph Before["1. A full leaf gets key 40"]
    L0["10 20 30 40<br/>does not fit"]
  end
  subgraph After["2. Split in the middle, new root"]
    R["root: 30"] --> LA["10 20"]
    R --> LB["30 40"]
  end
  Before --> After
```

A full page is split at its byte midpoint and the separator key moves up to the parent; splits can travel up to the root. The root page id never changes, so one number identifies a tree.

### How a commit stays safe
```mermaid
sequenceDiagram
  participant You
  participant Engine
  participant Pool as Buffer pool, in memory
  participant Log as Log file
  participant File as Database file
  You->>Engine: BEGIN, INSERT ...
  Engine->>Pool: change pages (kept in memory only)
  Note over Pool,File: No-steal: the database file still holds the old state
  You->>Engine: COMMIT
  Engine->>Pool: which bytes changed?
  Pool->>Log: append the changes and a COMMIT record, then fsync
  Log-->>You: durable, so COMMIT returns
  Note over Pool,File: Later, eviction or a checkpoint writes the pages
  Pool->>File: checkpoint when the log passes 4 MiB, and on close
```

ROLLBACK just drops the changed pages from memory, which is why there is no undo log.

### What happens after a crash
```mermaid
flowchart TB
  O["Open the database"] --> R["Read the log from the start"]
  R --> Q{"Is this transaction's<br/>COMMIT record complete?"}
  Q -->|yes| Rp["Replay its changes<br/>into the database file"]
  Q -->|"no: crashed before the commit,<br/>or a torn write at the end"| Ig["Ignore it:<br/>it never happened"]
  Rp --> N["Next transaction"]
  Ig --> N
  N --> Q
  N -->|log ended| Ok["Consistent: every acknowledged<br/>commit is there"]
```

Replay only sets bytes to their committed values, so recovery can itself be interrupted and repeated.

### Buffer pool: finding a page
```mermaid
flowchart TB
  F["Need page 17"] --> H{"In the pool?"}
  H -->|yes| Pin["Pin it and return it"]
  H -->|no| Fr{"Free frame?"}
  Fr -->|yes| Rd["Read page 17 from the file<br/>and verify its CRC32C"]
  Fr -->|no| Sw["Clock sweep: skip pinned frames,<br/>clear the reference bit once"]
  Sw --> D{"Victim page<br/>changed?"}
  D -->|yes| Wb["Write it back first"]
  D -->|no| Rd
  Wb --> Rd
  Rd --> Pin
```

A pinned page is never evicted. If every frame is pinned, the pool throws `BufferPoolExhaustedException`.

### How the planner chooses
```mermaid
flowchart TB
  S["For each table in the query"] --> A{"Equality or range on the<br/>leading columns of an index?"}
  A -->|no| Sq["Full scan"]
  A -->|yes| C{"Estimated cheaper<br/>than a full scan?"}
  C -->|yes| Ix["Index scan over a key range"]
  C -->|no| Sq
  Sq --> J["More than one table:<br/>cheapest algorithm for each join"]
  Ix --> J
  J --> NL["Nested loops"]
  J --> IN["Index nested-loop:<br/>look the right table up<br/>for each left row"]
  J --> HJ["Hash join:<br/>hash the right side once,<br/>probe with the left"]
```

Cost is 3 per tree descent, 1 per row read and 3 more per row fetched through a secondary index. `ANALYZE` stores row counts, distinct counts and histograms so the estimates are not guesses. For up to four tables joined with inner joins, the planner also tries the join orders and keeps the cheapest.

### Operators pull rows
```mermaid
flowchart BT
  Scan["Scan item"] -->|rows| Filter["Filter<br/>price > 10"]
  Filter -->|rows| Agg["HashAggregate<br/>COUNT per cat"]
  Agg -->|rows| Proj["Project<br/>cat, count"]
  Proj -->|rows| Sort["Sort by cat"]
  Sort -->|rows| Lim["Limit 3"]
  Lim -->|rows| Out["Client"]
```

For `SELECT cat, COUNT(*) FROM item WHERE price > 10 GROUP BY cat ORDER BY cat LIMIT 3`. Every operator has `open`, `next` and `close`: the top one asks its child for the next row, which asks its child, down to the scan. Rows flow up, requests flow down, and nothing is computed that `LIMIT` does not need.

## Code-level diagrams
Class and package names from here on.

### Pipeline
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

### Module dependencies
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

### API, shell and benchmarks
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

### PostgreSQL server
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

### B+tree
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

### Execution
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

### Transactions and recovery
```mermaid
flowchart LR
  Engine -->|BEGIN / COMMIT / ROLLBACK| Pool[BufferPool]
  Pool -->|changed pages stay here until commit| Frames[(frames: txnDirty)]
  Pool -->|commit: byte-range diffs + COMMIT, fsync| Wal[(tinybase.tbdb-wal)]
  Pool -->|evict committed pages, checkpoint| Pager --> File[(tinybase.tbdb)]
  Wal -->|open: replay committed transactions| Pager
```

The pager's header and free-list pages go through the same frames, so one mechanism covers data, allocation and the catalog root. The engine adds a writer lock: a write statement or an open transaction holds it, so there is one writer at a time. Queries do not take it (next section).

### Snapshot reads
A query opens a `Snapshot`, which is the number of the last commit, and reads every page as of that number. When a commit changes a page and at least one snapshot is open, `BufferPool.commit()` first stores the old content of the page in the `VersionStore`, tagged with the commit number. A snapshot read of a page returns the oldest stored version that is newer than the snapshot, or the current content if the page has not changed since. A page the open transaction has changed or pinned is read from the data file, which holds its committed content (no-steal), and so is a page when the pool has no free frame for it. `PersistentCatalog.viewAt` gives the query a read-only catalog on the snapshot, so it sees the schema of its moment too. The catalog tree is decoded into immutable definitions (schemas, tree roots, statistics) once per commit number and cached in the live catalog: a query of the same commit reuses them, a query of another commit decodes them from its own snapshot. The cache is filled only from snapshots, never from the live catalog, which may hold uncommitted DDL. The view makes its own table, index and tree objects from the definitions when the query first uses them, so they are never shared between queries. A snapshot read never hands out a frame, only a copy: a frame keeps one copy of its committed content that all snapshot reads share until the frame may change (pinned, marked dirty, written, committed, rolled back or reused), and a cursor on a snapshot keeps its leaf until it moves on. The thread that has a transaction open reads the live catalog instead, except in a `BEGIN READ ONLY` transaction: that keeps one snapshot and its catalog view until it ends and takes no writer lock. Versions are dropped when the last snapshot that needs them closes; they stay in memory, capped at 64 MiB (a commit over the cap fails and rolls back). The WAL and recovery do not know about snapshots.

```mermaid
sequenceDiagram
  participant R as Reader (query)
  participant P as BufferPool
  participant W as Writer (commit)
  R->>P: openSnapshot() = commit 7
  W->>P: commit(): page 12 changed
  P->>P: save before-image of page 12 as of commit 7
  P-->>W: commit 8 durable
  R->>P: fetchAt(snapshot 7, page 12)
  P-->>R: copy of the saved before-image
  R->>P: close snapshot, drop versions nobody needs
```
