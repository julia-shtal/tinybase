package dev.tinybase.bench;

import java.nio.file.Path;

/** The few operations the benchmarks need, over TinyBase and over SQLite, so both run alike. */
interface Db extends AutoCloseable {

  /** A statement that is prepared once and run many times. */
  interface Prepared {
    /**
     * Runs the statement. For a query it reads every row and returns a checksum of all numbers in
     * it, for other statements the affected row count.
     */
    long run(Object... params);
  }

  void execute(String sql);

  Prepared prepare(String sql);

  void begin();

  void commit();

  @Override
  void close();

  static Db tinybase(Path file) {
    return new TinyBaseDb(file);
  }

  /**
   * SQLite in WAL mode with a full sync at every commit, the setting closest to TinyBase's
   * write-ahead log that forces the log at every commit.
   */
  static Db sqlite(Path file) {
    return new SqliteDb(file);
  }

  /** Integers count as themselves and doubles as quarters, which keeps the sums exact. */
  static long number(Object cell) {
    if (cell instanceof Double d) {
      return Math.round(d * 4);
    }
    return cell instanceof Number n ? n.longValue() : 0;
  }
}
