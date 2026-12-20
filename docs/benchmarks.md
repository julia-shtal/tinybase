# Benchmarks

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

**Reads while writing** (`ReadsWhileWriting`, 200,000 rows, 3 s per measurement, TinyBase only): reader threads run point lookups while one thread commits single-row updates in a loop. Three runs each, on the snapshot-read branch (S1) and on `main`, which used a reader-writer lock:

| Measurement | S1 | `main` |
|---|---:|---:|
| 1 reader, no writer | 17,300 to 28,100 reads/s | 56,600 to 59,100 reads/s |
| 4 readers, 1 writer | 6,900 to 8,300 reads/s | 1,200 to 1,800 reads/s |
| Commits by the writer meanwhile | 790 to 1,040 per s | 2,000 to 2,130 per s |

With snapshots the readers no longer wait for each commit, so four readers do about five times as many lookups next to a writer. The price is that a query now builds a catalog view on its snapshot (it scans the catalog tree and opens every table and index tree), which makes a single-threaded point lookup about 2.5 times slower than on `main` (14,900 to 17,600 ops/s against 41,300 to 43,700 in the `Macro` point-lookup workload at 200,000 rows). The writer commits about half as often as on `main`, where it ran while the readers were blocked; the cause was not investigated. See docs/DECISIONS.md.

To reproduce:

```bash
./mvnw package -DskipTests
java -cp tinybase-bench/target/benchmarks.jar dev.tinybase.bench.Macro       # 1M rows
java -cp tinybase-bench/target/benchmarks.jar dev.tinybase.bench.ReadsWhileWriting
java -jar tinybase-bench/target/benchmarks.jar                                # JMH
```
