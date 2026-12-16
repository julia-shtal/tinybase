package dev.tinybase.it;

import dev.tinybase.sql.exec.Engine;
import java.nio.file.Path;

/**
 * The child process of the crash test: opens the database (recovering if the last run was killed),
 * then commits workload steps as fast as it can and prints {@code ACK k} after step {@code k}
 * committed. It never stops by itself; the parent kills it.
 */
public final class CrashWorker {

  private CrashWorker() {}

  public static void main(String[] args) {
    Path file = Path.of(args[0]);
    long seed = Long.parseLong(args[1]);
    Engine.Options options = new Engine.Options(48, 1 << 20, false, 40_000);
    Engine engine = Engine.open(file, options);
    long done = CrashWorkload.committedSteps(engine);
    if (done < 0) {
      CrashWorkload.setup(engine);
      done = 0;
    }
    for (int k = (int) done + 1; ; k++) {
      if (k % 7 == 0) {
        CrashWorkload.runAndRollBack(engine, k);
      }
      CrashWorkload.run(engine, seed, k);
      System.out.println("ACK " + k);
      System.out.flush();
    }
  }
}
