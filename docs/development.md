# Development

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
