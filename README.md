# TinyBase

An embeddable relational database in pure Java 21 with no runtime dependencies: page-based storage engine, B+trees, write-ahead log, transactions, SQL parser, cost-based planner and a CLI.

> Work in progress. Milestones 0 (scaffolding), 1 (pager and buffer pool) and 2 (B+tree) are done; see [PLAN.md](PLAN.md) for the roadmap.

## Run locally
Requires JDK 21 or newer.

```bash
git clone <repo-url> tinybase && cd tinybase
./mvnw verify
```

## Commands
| Task | Command |
|---|---|
| Build, test and run all checks | `./mvnw verify` |
| Unit tests only | `./mvnw test` |
| Integration tests only | `./mvnw verify -pl tinybase-it -am` |
| Format sources | `./mvnw spotless:apply` |
| Check formatting only | `./mvnw spotless:check` |
| Coverage report | `./mvnw verify`, then open `<module>/target/site/jacoco/index.html` |

`verify` runs compilation with `-Xlint:all -Werror`, tests (JUnit 5, AssertJ, jqwik), Spotless (google-java-format), JaCoCo and SpotBugs.

## Architecture
See [docs/architecture.md](docs/architecture.md). Modules:

| Module | Purpose |
|---|---|
| `tinybase-storage` | Pager, buffer pool, slotted pages, B+tree, WAL, recovery |
| `tinybase-sql` | Lexer, parser, AST, binder, planner, executor |
| `tinybase-api` | Embedded API (`Database.open`, prepared statements) |
| `tinybase-cli` | Interactive shell |
| `tinybase-bench` | JMH and macro benchmarks |
| `tinybase-it` | Differential tests against SQLite, crash harness, fuzzing |

## How it works so far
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

## Design decisions
Logged in [docs/DECISIONS.md](docs/DECISIONS.md).
