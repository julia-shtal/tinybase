package dev.tinybase.bench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/** The schema, the data and the queries shared by every benchmark. */
final class Workload {

  static final int CUSTOMERS = 10_000;
  static final int REGIONS = 50;

  static final String POINT = "SELECT id, cat, price FROM item WHERE id = ?";
  static final String RANGE = "SELECT id, price FROM item WHERE id BETWEEN ? AND ?";
  static final String JOIN =
      "SELECT c.region, COUNT(*), SUM(i.price) FROM item i JOIN customer c ON i.cust = c.id"
          + " WHERE i.id BETWEEN ? AND ? GROUP BY c.region ORDER BY c.region";

  private static final int BATCH = 5_000;

  private Workload() {}

  /** Deletes a directory with everything in it. */
  static void deleteTree(Path dir) throws IOException {
    try (Stream<Path> files = Files.walk(dir)) {
      for (Path path : files.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }

  /** Creates the tables and loads {@code rows} items, with ids 0 to rows - 1. */
  static void load(Db db, long rows) {
    db.execute("CREATE TABLE customer (id INT PRIMARY KEY, region INT NOT NULL)");
    db.execute(
        "CREATE TABLE item (id INT PRIMARY KEY, cat INT NOT NULL, cust INT NOT NULL,"
            + " price DOUBLE NOT NULL, name TEXT NOT NULL)");
    Db.Prepared insertCustomer = db.prepare("INSERT INTO customer VALUES (?, ?)");
    db.begin();
    for (long id = 0; id < CUSTOMERS; id++) {
      insertCustomer.run(id, id % REGIONS);
    }
    db.commit();
    Db.Prepared insertItem = db.prepare("INSERT INTO item VALUES (?, ?, ?, ?, ?)");
    for (long from = 0; from < rows; from += BATCH) {
      db.begin();
      for (long id = from; id < Math.min(rows, from + BATCH); id++) {
        insertItem.run(id, id % 100, id % CUSTOMERS, (id % 1000) * 0.25, "item-" + id);
      }
      db.commit();
    }
  }

  /** Gathers statistics, which both engines need to plan the join well. */
  static void analyze(Db db) {
    db.execute("ANALYZE");
  }
}
