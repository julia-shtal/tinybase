package dev.tinybase.it;

import dev.tinybase.sql.exec.Engine;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * A deterministic sequence of transactions for the crash test. Step {@code k} inserts ledger rows,
 * moves money between accounts, sometimes deletes old rows or rewrites a large note, and sets
 * {@code progress.k = k}, all in one transaction. The state after steps 1..K is therefore a
 * function of the seed and K alone, and {@code progress.k} tells which steps were committed.
 */
final class CrashWorkload {

  static final String[] TABLES = {"ledger", "account", "progress"};

  private CrashWorkload() {}

  static void setup(Engine engine) {
    engine.execute("BEGIN");
    engine.execute("CREATE TABLE ledger (id INT PRIMARY KEY, n INT NOT NULL, note TEXT)");
    engine.execute("CREATE INDEX ledger_n ON ledger (n)");
    engine.execute("CREATE TABLE account (id INT PRIMARY KEY, balance INT NOT NULL)");
    engine.execute("CREATE TABLE progress (id INT PRIMARY KEY, k INT NOT NULL)");
    engine.execute("INSERT INTO progress VALUES (1, 0)");
    for (int id = 1; id <= 8; id++) {
      engine.execute("INSERT INTO account VALUES (" + id + ", 1000)");
    }
    engine.execute("COMMIT");
  }

  /** The number of committed steps, or -1 if the database has no tables at all. */
  static long committedSteps(Engine engine) {
    try {
      return (Long) engine.execute("SELECT k FROM progress").rows().get(0)[0];
    } catch (dev.tinybase.sql.SqlBindException e) {
      return -1;
    }
  }

  static void run(Engine engine, long seed, int k) {
    engine.execute("BEGIN");
    for (String sql : statements(seed, k)) {
      engine.execute(sql);
    }
    engine.execute("COMMIT");
  }

  /** Changes a transaction would make, abandoned with ROLLBACK; leaves no trace. */
  static void runAndRollBack(Engine engine, int k) {
    engine.execute("BEGIN");
    engine.execute("INSERT INTO ledger VALUES (" + (-k) + ", 0, 'never committed')");
    engine.execute("UPDATE account SET balance = balance + 999");
    engine.execute("DELETE FROM ledger WHERE n = " + (k - 1));
    engine.execute("ROLLBACK");
  }

  static List<String> statements(long seed, int k) {
    Random random = new Random(seed * 1_000_003L + k);
    List<String> sql = new ArrayList<>();
    int rows = 1 + random.nextInt(4);
    for (int j = 0; j < rows; j++) {
      sql.add(
          "INSERT INTO ledger VALUES (" + (k * 10L + j) + ", " + k + ", '" + note(random) + "')");
    }
    int from = 1 + random.nextInt(8);
    int to = 1 + random.nextInt(8);
    int amount = random.nextInt(50);
    sql.add("UPDATE account SET balance = balance - " + amount + " WHERE id = " + from);
    sql.add("UPDATE account SET balance = balance + " + amount + " WHERE id = " + to);
    if (random.nextInt(5) == 0 && k > 10) {
      sql.add("DELETE FROM ledger WHERE n = " + (k - 1 - random.nextInt(10)));
    }
    if (random.nextInt(10) == 0 && k > 10) {
      sql.add(
          "UPDATE ledger SET note = '"
              + "L".repeat(1500 + random.nextInt(3000))
              + "' WHERE n = "
              + (k - 1 - random.nextInt(10)));
    }
    sql.add("UPDATE progress SET k = " + k);
    return sql;
  }

  private static String note(Random random) {
    int length = random.nextInt(8) == 0 ? 800 + random.nextInt(2000) : 5 + random.nextInt(40);
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < length; i++) {
      sb.append((char) ('a' + random.nextInt(26)));
    }
    return sb.toString();
  }
}
