package dev.tinybase.bench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/** Query latency on a table of 100,000 rows, for TinyBase and SQLite side by side. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class QueryBenchmark {

  private static final int ROWS = 100_000;

  @Param({"tinybase", "sqlite"})
  public String engine;

  private Path dir;
  private Db db;
  private Db.Prepared point;
  private Db.Prepared range;
  private Db.Prepared join;

  @Setup
  public void setUp() throws IOException {
    dir = Files.createTempDirectory("tinybase-jmh");
    Path file = dir.resolve("bench.db");
    db = engine.equals("tinybase") ? Db.tinybase(file) : Db.sqlite(file);
    Workload.load(db, ROWS);
    Workload.analyze(db);
    point = db.prepare(Workload.POINT);
    range = db.prepare(Workload.RANGE);
    join = db.prepare(Workload.JOIN);
  }

  @TearDown
  public void tearDown() throws IOException {
    db.close();
    Workload.deleteTree(dir);
  }

  @Benchmark
  public long pointLookup() {
    return point.run(ThreadLocalRandom.current().nextLong(ROWS));
  }

  @Benchmark
  public long rangeScan100Rows() {
    long start = ThreadLocalRandom.current().nextLong(ROWS - 100);
    return range.run(start, start + 99);
  }

  @Benchmark
  public long joinGroupBy1000Rows() {
    long start = ThreadLocalRandom.current().nextLong(ROWS - 1000);
    return join.run(start, start + 999);
  }

  @Benchmark
  public long joinGroupBy20000Rows() {
    long start = ThreadLocalRandom.current().nextLong(ROWS - 20_000);
    return join.run(start, start + 19_999);
  }
}
