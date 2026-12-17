package dev.tinybase.bench;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Random;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Macro benchmark: loads the same data into TinyBase and SQLite and times bulk insert, point
 * lookups, range scans and a join. It also checks that both engines return the same answers.
 *
 * <p>Usage: {@code java -cp benchmarks.jar dev.tinybase.bench.Macro [--rows N] [--lookups N]
 * [--ranges N] [--joins N]}. The output is a Markdown table.
 */
public final class Macro {

  private static final int RANGE_ROWS = 100;
  private static final int JOIN_ROWS = 20_000;
  private static final long SEED = 42;

  /** What one engine measured. */
  private record Measured(
      double insertSeconds,
      double lookupSeconds,
      double rangeSeconds,
      double joinSeconds,
      long megabytes,
      long lookupSum,
      long rangeSum,
      long joinSum) {
    Measured withMegabytes(long value) {
      return new Measured(
          insertSeconds,
          lookupSeconds,
          rangeSeconds,
          joinSeconds,
          value,
          lookupSum,
          rangeSum,
          joinSum);
    }
  }

  private Macro() {}

  public static void main(String[] args) throws IOException {
    long rows = 1_000_000;
    int lookups = 200_000;
    int ranges = 5_000;
    int joins = 20;
    for (int i = 0; i + 1 < args.length; i += 2) {
      long value = Long.parseLong(args[i + 1].replace("_", ""));
      switch (args[i]) {
        case "--rows" -> rows = value;
        case "--lookups" -> lookups = (int) value;
        case "--ranges" -> ranges = (int) value;
        case "--joins" -> joins = (int) value;
        default -> throw new IllegalArgumentException("unknown option " + args[i]);
      }
    }
    if (rows < 2L * JOIN_ROWS) {
      throw new IllegalArgumentException("--rows must be at least " + 2L * JOIN_ROWS);
    }
    Path dir = Files.createTempDirectory("tinybase-bench");
    try {
      System.err.println("Loading " + rows + " rows into each engine; this takes a while.");
      Measured tiny = measure("tinybase", dir, Db::tinybase, rows, lookups, ranges, joins);
      Measured lite = measure("sqlite", dir, Db::sqlite, rows, lookups, ranges, joins);
      if (tiny.lookupSum != lite.lookupSum
          || tiny.rangeSum != lite.rangeSum
          || tiny.joinSum != lite.joinSum) {
        throw new IllegalStateException("the engines returned different answers: " + tiny + lite);
      }
      print(rows, lookups, ranges, joins, tiny, lite);
    } finally {
      Workload.deleteTree(dir);
    }
  }

  private static Measured measure(
      String name, Path dir, Function<Path, Db> open, long rows, int lookups, int ranges, int joins)
      throws IOException {
    Path file = dir.resolve(name + ".db");
    Measured measured;
    try (Db db = open.apply(file)) {
      long t0 = System.nanoTime();
      Workload.load(db, rows);
      double insert = seconds(t0);
      Workload.analyze(db);

      Db.Prepared point = db.prepare(Workload.POINT);
      Random random = new Random(SEED);
      long[] ids = random.longs(lookups, 0, rows).toArray();
      long lookupSum = 0;
      t0 = System.nanoTime();
      for (long id : ids) {
        lookupSum += point.run(id);
      }
      double lookup = seconds(t0);

      Db.Prepared range = db.prepare(Workload.RANGE);
      long[] starts = random.longs(ranges, 0, rows - RANGE_ROWS).toArray();
      long rangeSum = 0;
      t0 = System.nanoTime();
      for (long start : starts) {
        rangeSum += range.run(start, start + RANGE_ROWS - 1);
      }
      double scan = seconds(t0);

      Db.Prepared join = db.prepare(Workload.JOIN);
      long[] joinStarts = random.longs(joins, 0, rows - JOIN_ROWS).toArray();
      long joinSum = 0;
      t0 = System.nanoTime();
      for (int i = 0; i < joins; i++) {
        joinSum += join.run(joinStarts[i], joinStarts[i] + JOIN_ROWS - 1);
      }
      double joined = seconds(t0);
      System.err.printf(Locale.ROOT, "%s done (insert %.1f s)%n", name, insert);
      measured = new Measured(insert, lookup, scan, joined, 0, lookupSum, rangeSum, joinSum);
    }
    return measured.withMegabytes(size(dir, name) >> 20);
  }

  private static double seconds(long startNanos) {
    return (System.nanoTime() - startNanos) / 1e9;
  }

  private static long size(Path dir, String prefix) throws IOException {
    try (Stream<Path> files = Files.list(dir)) {
      return files
          .filter(p -> p.getFileName().toString().startsWith(prefix))
          .mapToLong(
              p -> {
                try {
                  return Files.size(p);
                } catch (IOException e) {
                  throw new UncheckedIOException(e);
                }
              })
          .sum();
    }
  }

  private static void print(
      long rows, int lookups, int ranges, int joins, Measured tiny, Measured lite) {
    System.out.printf(
        Locale.ROOT,
        """
        | Benchmark (%,d rows) | TinyBase | SQLite | TinyBase speed vs SQLite |
        |---|---:|---:|---:|
        | Insert, batches of 5,000 rows per transaction | %s rows/s | %s rows/s | %s |
        | Point lookups by primary key (%,d) | %s ops/s | %s ops/s | %s |
        | Range scans of %d rows (%,d) | %s rows/s | %s rows/s | %s |
        | Join with GROUP BY over %,d item rows (%d runs) | %s ms/run | %s ms/run | %s |
        | Size on disk | %d MiB | %d MiB | |
        %n""",
        rows,
        rate(rows, tiny.insertSeconds),
        rate(rows, lite.insertSeconds),
        ratio(lite.insertSeconds, tiny.insertSeconds),
        lookups,
        rate(lookups, tiny.lookupSeconds),
        rate(lookups, lite.lookupSeconds),
        ratio(lite.lookupSeconds, tiny.lookupSeconds),
        RANGE_ROWS,
        ranges,
        rate((long) ranges * RANGE_ROWS, tiny.rangeSeconds),
        rate((long) ranges * RANGE_ROWS, lite.rangeSeconds),
        ratio(lite.rangeSeconds, tiny.rangeSeconds),
        JOIN_ROWS,
        joins,
        String.format(Locale.ROOT, "%.1f", tiny.joinSeconds * 1000 / joins),
        String.format(Locale.ROOT, "%.1f", lite.joinSeconds * 1000 / joins),
        ratio(lite.joinSeconds, tiny.joinSeconds),
        tiny.megabytes,
        lite.megabytes);
  }

  private static String rate(long operations, double seconds) {
    return String.format(Locale.ROOT, "%,.0f", operations / seconds);
  }

  /** TinyBase speed relative to SQLite, so 0.50x means TinyBase takes twice as long. */
  private static String ratio(double sqliteSeconds, double tinySeconds) {
    return String.format(Locale.ROOT, "%.2fx", sqliteSeconds / tinySeconds);
  }
}
