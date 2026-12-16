# Decisions

| Date | Decision | Reason | Alternatives |
|---|---|---|---|
| 2026-12-16 | Maven group `dev.tinybase`, packages `dev.tinybase.<module>`. | Short and neutral; no domain is owned. | `com.juliashtal.tinybase` |
| 2026-12-16 | Compile with `maven.compiler.release=21`, developed on JDK 23. | Plan and conventions target Java 21; `release` guarantees no newer APIs are used, and CI runs Temurin 21. | Toolchain pinned to JDK 21 |
| 2026-12-16 | SpotBugs as the static analysis tool (threshold Medium, effort Max). | Conventions allow Error Prone or SpotBugs, not both; SpotBugs needs no compiler flags and works on JDK 21 and 23. | Error Prone |
| 2026-12-16 | Compiler runs with `-Xlint:all -Werror`. | "No new warnings in the build" is part of the definition of done. | Warnings tolerated |
| 2026-12-16 | `.mvn/jvm.config` exports `jdk.compiler` packages. | google-java-format used by Spotless needs them on JDK 16+. | Spotless on a pinned older JDK |
| 2026-12-16 | JaCoCo reports from M0; the 80 % line-coverage gate for `storage`, `sql` and `api` is added in M1 when the first real classes exist. | A gate on empty modules checks nothing; adding it later keeps M0 green without a dummy rule. | Gate from M0 with `haltOnFailure=false` |
| 2026-12-16 | Test-only and CLI dependencies (SQLite JDBC, JMH, JLine) are added in the milestone that first uses them. | Conventions: no dependency without a reason. | Declare everything in M0 |
| 2026-12-16 | `ToolchainSmokeTest` in `tinybase-it` proves JUnit, AssertJ and jqwik run; it is deleted once M1 adds real tests. | Gives the M0 pipeline a test to execute. | No test in M0 |
| 2026-12-16 | CI has two jobs: `build` (all modules except `tinybase-it`) and `integration` (`tinybase-it` with its upstream modules). | Conventions ask for a separate integration job. | One job |
