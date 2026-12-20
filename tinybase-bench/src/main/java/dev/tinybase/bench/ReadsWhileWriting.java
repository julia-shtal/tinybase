package dev.tinybase.bench;

import dev.tinybase.api.Database;
import dev.tinybase.api.PreparedStatement;
import dev.tinybase.sql.exec.Result;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Macro benchmark: reader threads run point lookups for a few seconds while one thread commits
 * small update transactions in a loop. It prints reads per second and commits per second.
 *
 * <p>Usage: {@code java -cp benchmarks.jar dev.tinybase.bench.ReadsWhileWriting [--rows N]
 * [--readers N] [--seconds N]}. The output is a Markdown table.
 */
public final class ReadsWhileWriting {

  private ReadsWhileWriting() {}

  public static void main(String[] args) throws Exception {
    long rows = 200_000;
    int readers = 4;
    int seconds = 3;
    for (int i = 0; i + 1 < args.length; i += 2) {
      long value = Long.parseLong(args[i + 1].replace("_", ""));
      switch (args[i]) {
        case "--rows" -> rows = value;
        case "--readers" -> readers = (int) value;
        case "--seconds" -> seconds = (int) value;
        default -> throw new IllegalArgumentException("unknown option " + args[i]);
      }
    }
    Path dir = Files.createTempDirectory("tinybase-bench-rww");
    try {
      run(dir.resolve("tinybase.db"), rows, readers, seconds);
    } finally {
      Workload.deleteTree(dir);
    }
  }

  private static void run(Path file, long rows, int readers, int seconds) throws Exception {
    try (Database db = Database.open(file)) {
      try (Db loader = new Loader(db)) {
        Workload.load(loader, rows);
        Workload.analyze(loader);
      }
      double alone = lookupsPerSecond(db, rows, 1, seconds, false);
      double reads = lookupsPerSecond(db, rows, readers, seconds, true);
      System.out.printf(
          Locale.ROOT,
          "| Benchmark (%,d rows, %d s) | Result |%n"
              + "|---|---:|%n"
              + "| Point lookups, 1 reader, no writer | %,.0f reads/s |%n"
              + "| Point lookups, %d readers, 1 writer | %,.0f reads/s |%n"
              + "| Commits by the writer meanwhile | %,.0f commits/s |%n",
          rows,
          seconds,
          alone,
          readers,
          reads,
          lastCommitsPerSecond);
    }
  }

  private static double lastCommitsPerSecond;

  private static double lookupsPerSecond(
      Database db, long rows, int readers, int seconds, boolean withWriter) throws Exception {
    AtomicBoolean stop = new AtomicBoolean();
    AtomicLong reads = new AtomicLong();
    AtomicLong commits = new AtomicLong();
    List<Thread> threads = new ArrayList<>();
    List<Throwable> failures = java.util.Collections.synchronizedList(new ArrayList<>());
    for (int r = 0; r < readers; r++) {
      threads.add(
          new Thread(
              () -> {
                try {
                  PreparedStatement point = db.prepare(Workload.POINT);
                  long count = 0;
                  while (!stop.get()) {
                    Result result =
                        point.execute((long) ThreadLocalRandom.current().nextInt((int) rows));
                    if (result.rows().size() != 1) {
                      throw new IllegalStateException("lookup found " + result.rows().size());
                    }
                    count++;
                  }
                  reads.addAndGet(count);
                } catch (Throwable t) {
                  failures.add(t);
                }
              }));
    }
    if (withWriter) {
      threads.add(
          new Thread(
              () -> {
                try {
                  PreparedStatement update =
                      db.prepare("UPDATE item SET price = price + 0.25 WHERE id = ?");
                  long count = 0;
                  while (!stop.get()) {
                    update.execute((long) ThreadLocalRandom.current().nextInt((int) rows));
                    count++;
                  }
                  commits.addAndGet(count);
                } catch (Throwable t) {
                  failures.add(t);
                }
              }));
    }
    long t0 = System.nanoTime();
    threads.forEach(Thread::start);
    Thread.sleep(seconds * 1000L);
    stop.set(true);
    for (Thread t : threads) {
      t.join();
    }
    double elapsed = (System.nanoTime() - t0) / 1e9;
    if (!failures.isEmpty()) {
      throw new IllegalStateException("a thread failed", failures.get(0));
    }
    lastCommitsPerSecond = commits.get() / elapsed;
    return reads.get() / elapsed;
  }

  /** Lets {@link Workload} load data through an already open database. */
  private record Loader(Database db) implements Db {
    @Override
    public void execute(String sql) {
      db.execute(sql);
    }

    @Override
    public Prepared prepare(String sql) {
      PreparedStatement statement = db.prepare(sql);
      return params -> statement.execute(params).affected();
    }

    @Override
    public void begin() {
      db.execute("BEGIN");
    }

    @Override
    public void commit() {
      db.execute("COMMIT");
    }

    @Override
    public void close() {
      // the caller owns the database
    }
  }
}
