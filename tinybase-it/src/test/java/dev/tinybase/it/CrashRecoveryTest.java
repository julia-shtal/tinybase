package dev.tinybase.it;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tinybase.sql.exec.Engine;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Crash test. A child JVM commits random transactions and is killed without warning at a random
 * moment (including while it is starting up and recovering); the parent then checks that
 *
 * <ul>
 *   <li>every transaction the child reported as committed is present,
 *   <li>at most one more is present (the one that was being committed), and nothing of any
 *       uncommitted or rolled-back transaction is, and
 *   <li>the whole content equals a model that applied exactly the committed steps.
 * </ul>
 *
 * The same database file is reused for all rounds, so each round also recovers from the previous
 * kill. Half of the rounds are checked on a copy, which leaves the log of the killed process for
 * the next child to recover. Rerun with {@code -Dtinybase.crash.iterations=<n>
 * -Dtinybase.crash.seed=<seed>}.
 */
class CrashRecoveryTest {

  private static final int ITERATIONS = Integer.getInteger("tinybase.crash.iterations", 100);
  private static final long SEED = Long.getLong("tinybase.crash.seed", 7L);

  @TempDir Path dir;

  @Test
  void committedTransactionsSurviveKillingTheProcess() throws Exception {
    Path file = dir.resolve("crash.tbdb");
    Path modelFile = dir.resolve("model.tbdb");
    Random random = new Random(SEED);
    long modelSteps = 0;
    long lastAck = 0;
    int killedWithLog = 0;
    try (Engine model = Engine.open(modelFile)) {
      CrashWorkload.setup(model);
      for (int round = 0; round < ITERATIONS; round++) {
        long acked = runAndKill(file, SEED, 150 + random.nextInt(700));
        lastAck = Math.max(lastAck, acked);
        // A kill before the worker created its log leaves no log file at all.
        Path wal = dir.resolve("crash.tbdb-wal");
        if (Files.exists(wal) && Files.size(wal) > 16) {
          killedWithLog++;
        }

        Path checked = file;
        if (round % 2 == 0) {
          checked = copyOf(file, dir.resolve("copy-" + round + "/crash.tbdb"));
        }
        long steps;
        List<List<List<Object>>> actual;
        try (Engine engine = Engine.open(checked)) {
          engine.verifyIntegrity();
          steps = CrashWorkload.committedSteps(engine);
          actual = dump(engine);
        }

        String where = "round " + round + " (seed " + SEED + ")";
        if (steps < 0) {
          assertThat(lastAck).as("acknowledged steps lost, " + where).isZero();
          assertThat(actual).as("a half-created schema, " + where).isEmpty();
          continue;
        }
        assertThat(steps).as("committed steps present, " + where).isBetween(lastAck, lastAck + 1);
        for (; modelSteps < steps; modelSteps++) {
          CrashWorkload.run(model, SEED, (int) modelSteps + 1);
        }
        assertThat(actual)
            .as("database content after step " + steps + ", " + where)
            .isEqualTo(dump(model));
        lastAck = steps;
      }
    }
    assertThat(lastAck).as("steps committed over all rounds").isGreaterThan(ITERATIONS);
    System.out.printf(
        "crash test: %d kills, %d steps committed, %d kills left log records to replay%n",
        ITERATIONS, lastAck, killedWithLog);
  }

  /** Starts the worker, lets it run for {@code millis}, kills it and returns the last ACK. */
  private static long runAndKill(Path file, long seed, int millis) throws Exception {
    String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    Process process =
        new ProcessBuilder(
                java,
                "-cp",
                System.getProperty("java.class.path"),
                CrashWorker.class.getName(),
                file.toString(),
                Long.toString(seed))
            .redirectErrorStream(true)
            .start();
    AtomicLong acked = new AtomicLong();
    List<String> other = new ArrayList<>();
    Thread reader =
        new Thread(
            () -> {
              try (BufferedReader in =
                  new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = in.readLine()) != null) {
                  if (line.startsWith("ACK ")) {
                    acked.set(Long.parseLong(line.substring(4)));
                  } else {
                    synchronized (other) {
                      other.add(line);
                    }
                  }
                }
              } catch (IOException e) {
                // the process was killed
              }
            });
    reader.start();
    Thread.sleep(millis);
    process.destroyForcibly();
    process.waitFor();
    reader.join();
    synchronized (other) {
      assertThat(other).as("output of the worker").isEmpty();
    }
    return acked.get();
  }

  private static Path copyOf(Path file, Path target) throws IOException {
    Files.createDirectories(target.getParent());
    if (Files.exists(file)) {
      Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
    }
    Path wal = file.resolveSibling(file.getFileName() + "-wal");
    if (Files.exists(wal)) {
      Files.copy(
          wal,
          target.resolveSibling(target.getFileName() + "-wal"),
          StandardCopyOption.REPLACE_EXISTING);
    }
    return target;
  }

  /** All rows of all workload tables, in primary key order; empty if the tables do not exist. */
  private static List<List<List<Object>>> dump(Engine engine) {
    List<List<List<Object>>> dump = new ArrayList<>();
    if (CrashWorkload.committedSteps(engine) < 0) {
      return dump;
    }
    for (String table : CrashWorkload.TABLES) {
      List<List<Object>> rows = new ArrayList<>();
      for (Object[] row : engine.execute("SELECT * FROM " + table + " ORDER BY 1").rows()) {
        rows.add(Arrays.asList(row));
      }
      dump.add(rows);
    }
    return dump;
  }
}
