package dev.tinybase.sql.exec;

import dev.tinybase.storage.btree.BTree;
import java.util.ArrayList;
import java.util.List;

/**
 * The changes one statement made to trees, kept so that a statement that fails half-way can be
 * taken back. This is statement atomicity only; transactions arrive with the WAL.
 */
final class Undo {

  private record Entry(BTree tree, byte[] key, byte[] previous) {}

  private final List<Entry> entries = new ArrayList<>();

  /** Records that {@code key} was added to {@code tree} and did not exist before. */
  void inserted(BTree tree, byte[] key) {
    entries.add(new Entry(tree, key, null));
  }

  /** Records that {@code key} with {@code value} was removed from {@code tree}. */
  void deleted(BTree tree, byte[] key, byte[] value) {
    entries.add(new Entry(tree, key, value));
  }

  void rollback() {
    for (int i = entries.size() - 1; i >= 0; i--) {
      Entry entry = entries.get(i);
      if (entry.previous() == null) {
        entry.tree().delete(entry.key());
      } else {
        entry.tree().put(entry.key(), entry.previous());
      }
    }
    entries.clear();
  }
}
