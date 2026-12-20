package dev.tinybase.sql.exec;

import dev.tinybase.sql.catalog.SqlType;
import dev.tinybase.sql.catalog.TableSchema;
import dev.tinybase.storage.btree.BTree;
import dev.tinybase.storage.btree.BTreeCursor;
import java.util.ArrayList;
import java.util.List;

/**
 * A table and its indexes. Rows live in a clustered tree keyed by the encoded primary key, or by a
 * row id when the table has none. Writes go through {@link #insert} and {@link #delete}, which keep
 * every index in step and log what they did to an {@link Undo}.
 */
final class TableInfo {

  final TableSchema schema;
  final BTree tree;
  final List<IndexInfo> indexes = new ArrayList<>();
  final List<SqlType> types;
  private long nextRowid = -1;

  /** Result of the last ANALYZE, or null; replaced as a whole. */
  volatile TableStats stats;

  TableInfo(TableSchema schema, BTree tree) {
    this(schema, tree, typesOf(schema));
  }

  /** A table whose column types, {@link #typesOf}, are already known. */
  TableInfo(TableSchema schema, BTree tree, List<SqlType> types) {
    this.schema = schema;
    this.tree = tree;
    this.types = types;
  }

  static List<SqlType> typesOf(TableSchema schema) {
    return schema.columns().stream().map(dev.tinybase.sql.catalog.Column::type).toList();
  }

  boolean hasPrimaryKey() {
    return !schema.primaryKey().isEmpty();
  }

  Object[] decode(byte[] value) {
    return RowCodec.decode(value, types);
  }

  /** Scans all rows in key order as {key, row} pairs through the cursor. */
  BTreeCursor scan() {
    return tree.scan();
  }

  /** The key a row is stored under; for tables without primary key a new row id. */
  byte[] keyFor(Object[] row) {
    if (hasPrimaryKey()) {
      return KeyCodec.checkLength(KeyCodec.encode(row, schema.primaryKey(), types));
    }
    if (nextRowid < 0) {
      nextRowid = tree.lastKey().map(KeyCodec::rowidOf).orElse(0L) + 1;
    }
    return KeyCodec.rowid(nextRowid++);
  }

  /**
   * Adds a row under {@code key}, which must come from {@link #keyFor} or from the row being
   * replaced.
   *
   * @throws ConstraintViolationException if the primary key or a unique index already has the value
   */
  void insert(byte[] key, Object[] row, Undo undo) {
    if (tree.get(key).isPresent()) {
      throw new ConstraintViolationException(
          "duplicate primary key in table '" + schema.name() + "'");
    }
    for (IndexInfo index : indexes) {
      byte[] values = indexValues(index, row);
      if (index.schema().unique() && !hasNull(index, row) && prefixExists(index, values)) {
        throw new ConstraintViolationException(
            "duplicate value for unique "
                + (index.isConstraint() ? "constraint" : "index '" + index.schema().name() + "'")
                + " on table '"
                + schema.name()
                + "'");
      }
    }
    tree.put(key, RowCodec.encode(row, types));
    undo.inserted(tree, key);
    for (IndexInfo index : indexes) {
      byte[] entry = KeyCodec.concat(indexValues(index, row), key);
      index.tree().put(entry, new byte[0]);
      undo.inserted(index.tree(), entry);
    }
  }

  /** Removes the row stored under {@code key} together with its index entries. */
  void delete(byte[] key, Object[] row, Undo undo) {
    byte[] stored = tree.get(key).orElseThrow(() -> new IllegalStateException("row vanished"));
    tree.delete(key);
    undo.deleted(tree, key, stored);
    for (IndexInfo index : indexes) {
      byte[] entry = KeyCodec.concat(indexValues(index, row), key);
      index.tree().delete(entry);
      undo.deleted(index.tree(), entry, new byte[0]);
    }
  }

  /** Adds the entry of an existing row to a new index. */
  void addToIndex(IndexInfo index, byte[] key, Object[] row) {
    if (index.schema().unique()
        && !hasNull(index, row)
        && prefixExists(index, indexValues(index, row))) {
      throw new ConstraintViolationException(
          "cannot create unique index '"
              + index.schema().name()
              + "': table '"
              + schema.name()
              + "' has duplicate values");
    }
    index.tree().put(KeyCodec.concat(indexValues(index, row), key), new byte[0]);
  }

  byte[] indexValues(IndexInfo index, Object[] row) {
    return KeyCodec.encode(row, index.schema().columns(), types);
  }

  private boolean hasNull(IndexInfo index, Object[] row) {
    return index.schema().columns().stream().anyMatch(c -> row[c] == null);
  }

  private static boolean prefixExists(IndexInfo index, byte[] prefix) {
    return index.tree().range(prefix, KeyCodec.prefixEnd(prefix)).next();
  }
}
