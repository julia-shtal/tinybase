# TinyBase

An embeddable relational database in pure Java 21 with no runtime dependencies: page-based storage engine, B+trees, write-ahead log, transactions, SQL parser, cost-based planner and a CLI.

> Work in progress. Milestone 0 (scaffolding) is done; see [PLAN.md](PLAN.md) for the roadmap.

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

## Design decisions
Logged in [docs/DECISIONS.md](docs/DECISIONS.md).
