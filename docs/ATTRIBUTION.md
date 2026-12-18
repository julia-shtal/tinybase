# Data, assets and licences

| Item | Source | Licence | Notes |
|---|---|---|---|
| JLine 3.28.0 | https://github.com/jline/jline3 | BSD-3-Clause | Line editing and history in `tinybase-cli`; bundled into `tinybase.jar` |
| JMH 1.37 | https://github.com/openjdk/jmh | GPL-2.0 with Classpath Exception | Benchmark harness in `tinybase-bench`; bundled into `benchmarks.jar`, which is not distributed |
| sqlite-jdbc 3.47.1.0 | https://github.com/xerial/sqlite-jdbc | Apache-2.0 (SQLite itself is public domain) | Comparison numbers in `tinybase-bench` and differential tests in `tinybase-it` |
| PostgreSQL JDBC driver 42.7.5 | https://github.com/pgjdbc/pgjdbc | BSD-2-Clause | Test-only client for the wire protocol tests in `tinybase-pg`; not bundled into any jar |
