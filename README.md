# TinyBase

An embeddable relational database in pure Java 21 with no runtime dependencies: page-based storage engine, B+trees, write-ahead log, transactions, SQL parser, cost-based planner and a CLI.

> Work in progress. Milestones 0 (scaffolding) and 1 (pager and buffer pool) are done; see [PLAN.md](PLAN.md) for the roadmap.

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

## Design decisions
Logged in [docs/DECISIONS.md](docs/DECISIONS.md).
