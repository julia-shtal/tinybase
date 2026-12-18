package dev.tinybase.jdbc;

import dev.tinybase.api.Database;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * The databases open in this JVM. A file can be open only once, so connections to the same file
 * share one {@link Database}, which is closed with its last connection.
 */
final class SharedDatabases {

  private record Entry(Database database, int users) {}

  private static final Map<Path, Entry> OPEN = new HashMap<>();

  private SharedDatabases() {}

  static synchronized Database acquire(Path file) {
    Entry entry = OPEN.get(file);
    Database database = entry == null ? Database.open(file) : entry.database();
    OPEN.put(file, new Entry(database, entry == null ? 1 : entry.users() + 1));
    return database;
  }

  static synchronized void release(Path file) {
    Entry entry = OPEN.get(file);
    if (entry.users() > 1) {
      OPEN.put(file, new Entry(entry.database(), entry.users() - 1));
    } else {
      OPEN.remove(file);
      entry.database().close();
    }
  }
}
