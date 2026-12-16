package dev.tinybase.sql.exec;

import dev.tinybase.storage.btree.BTreeCursor;
import java.util.HashSet;
import java.util.Set;

/**
 * Verifies that trees are well formed and that every index holds exactly the entries its table
 * implies.
 */
final class IntegrityCheck {

  private IntegrityCheck() {}

  static void run(PersistentCatalog catalog) {
    for (TableInfo table : catalog.allTables()) {
      table.tree.verify();
      Set<String> expected = new HashSet<>();
      for (IndexInfo index : table.indexes) {
        index.tree().verify();
        expected.clear();
        BTreeCursor rows = table.scan();
        while (rows.next()) {
          Object[] row = table.decode(rows.value());
          expected.add(hex(KeyCodec.concat(table.indexValues(index, row), rows.key())));
        }
        Set<String> actual = new HashSet<>();
        BTreeCursor entries = index.tree().scan();
        while (entries.next()) {
          actual.add(hex(entries.key()));
        }
        if (!expected.equals(actual)) {
          throw new IllegalStateException(
              "index '"
                  + index.schema().name()
                  + "' has "
                  + actual.size()
                  + " entries but table '"
                  + table.schema.name()
                  + "' implies "
                  + expected.size());
        }
      }
    }
  }

  private static String hex(byte[] bytes) {
    return java.util.HexFormat.of().formatHex(bytes);
  }
}
