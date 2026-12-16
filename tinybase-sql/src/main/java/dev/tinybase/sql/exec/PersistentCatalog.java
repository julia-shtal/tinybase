package dev.tinybase.sql.exec;

import dev.tinybase.sql.catalog.Catalog;
import dev.tinybase.sql.catalog.Column;
import dev.tinybase.sql.catalog.IndexSchema;
import dev.tinybase.sql.catalog.SqlType;
import dev.tinybase.sql.catalog.TableSchema;
import dev.tinybase.storage.BufferPool;
import dev.tinybase.storage.Pager;
import dev.tinybase.storage.btree.BTree;
import dev.tinybase.storage.btree.BTreeCursor;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The schema of the database, kept in its own B+tree whose root page is recorded in the file
 * header. An entry per table ({@code 'T' + name}) and per index ({@code 'I' + name}) holds the
 * definition and the root page of the tree that stores the rows or index entries. Roots never move,
 * so an entry is written only by DDL. All definitions are also held in memory.
 */
final class PersistentCatalog implements Catalog {

  private static final char TABLE_PREFIX = 'T';
  private static final char INDEX_PREFIX = 'I';

  private final BufferPool pool;
  private final BTree tree;
  private final Map<String, TableInfo> tables = new LinkedHashMap<>();
  private final Map<String, IndexInfo> indexes = new LinkedHashMap<>();

  PersistentCatalog(BufferPool pool, Pager pager) {
    this.pool = pool;
    if (pager.catalogRoot() == 0) {
      this.tree = BTree.create(pool);
      pager.setCatalogRoot(tree.rootPageId());
    } else {
      this.tree = BTree.open(pool, pager.catalogRoot());
      load();
    }
  }

  @Override
  public Optional<TableSchema> table(String name) {
    return Optional.ofNullable(tables.get(name)).map(t -> t.schema);
  }

  @Override
  public Optional<IndexSchema> index(String name) {
    return Optional.ofNullable(indexes.get(name)).map(IndexInfo::schema);
  }

  /** Forgets the in-memory schema and reads it again, after a rollback. */
  void reload() {
    tables.clear();
    indexes.clear();
    load();
  }

  TableInfo tableInfo(String name) {
    TableInfo info = tables.get(name);
    if (info == null) {
      throw new SqlExecutionException("no such table: " + name);
    }
    return info;
  }

  IndexInfo indexInfo(String name) {
    IndexInfo info = indexes.get(name);
    if (info == null) {
      throw new SqlExecutionException("no such index: " + name);
    }
    return info;
  }

  List<TableInfo> allTables() {
    return List.copyOf(tables.values());
  }

  /** Creates the tree of a table and its constraint indexes, and records them. */
  void createTable(TableSchema schema) {
    TableInfo table = new TableInfo(schema, BTree.create(pool));
    tables.put(schema.name(), table);
    store(table);
    int n = 0;
    for (List<Integer> columns : schema.uniques()) {
      String name = IndexInfo.CONSTRAINT_PREFIX + schema.name() + "_" + n++;
      addIndex(table, new IndexSchema(name, schema.name(), columns, true));
    }
  }

  /** Creates an index and fills it from the rows already in the table. */
  void createIndex(IndexSchema schema) {
    TableInfo table = tableInfo(schema.table());
    IndexInfo index = new IndexInfo(schema, BTree.create(pool));
    try {
      BTreeCursor cursor = table.scan();
      while (cursor.next()) {
        table.addToIndex(index, cursor.key(), table.decode(cursor.value()));
      }
    } catch (RuntimeException e) {
      index.tree().destroy();
      throw e;
    }
    table.indexes.add(index);
    indexes.put(schema.name(), index);
    store(index, schema);
  }

  void dropIndex(String name) {
    IndexInfo index = indexInfo(name);
    tableInfo(index.schema().table()).indexes.remove(index);
    indexes.remove(name);
    tree.delete(key(INDEX_PREFIX, name));
    index.tree().destroy();
  }

  void dropTable(String name) {
    TableInfo table = tableInfo(name);
    for (IndexInfo index : List.copyOf(table.indexes)) {
      indexes.remove(index.schema().name());
      tree.delete(key(INDEX_PREFIX, index.schema().name()));
      index.tree().destroy();
    }
    tables.remove(name);
    tree.delete(key(TABLE_PREFIX, name));
    table.tree.destroy();
  }

  private void addIndex(TableInfo table, IndexSchema schema) {
    IndexInfo index = new IndexInfo(schema, BTree.create(pool));
    table.indexes.add(index);
    indexes.put(schema.name(), index);
    store(index, schema);
  }

  private void load() {
    BTreeCursor cursor = tree.scan();
    List<IndexEntry> pending = new ArrayList<>();
    while (cursor.next()) {
      byte[] key = cursor.key();
      try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(cursor.value()))) {
        if (key[0] == TABLE_PREFIX) {
          TableSchema schema = readTable(in);
          int root = in.readInt();
          tables.put(schema.name(), new TableInfo(schema, BTree.open(pool, root)));
        } else {
          IndexSchema schema = readIndex(in);
          pending.add(new IndexEntry(schema, in.readInt()));
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
    for (IndexEntry entry : pending) {
      IndexInfo index = new IndexInfo(entry.schema(), BTree.open(pool, entry.root()));
      tables.get(entry.schema().table()).indexes.add(index);
      indexes.put(entry.schema().name(), index);
    }
  }

  private record IndexEntry(IndexSchema schema, int root) {}

  private void store(TableInfo table) {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bytes)) {
      writeTable(out, table.schema);
      out.writeInt(table.tree.rootPageId());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    tree.put(key(TABLE_PREFIX, table.schema.name()), bytes.toByteArray());
  }

  private void store(IndexInfo index, IndexSchema schema) {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bytes)) {
      writeIndex(out, schema);
      out.writeInt(index.tree().rootPageId());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    tree.put(key(INDEX_PREFIX, schema.name()), bytes.toByteArray());
  }

  private static byte[] key(char prefix, String name) {
    return (prefix + name).getBytes(StandardCharsets.UTF_8);
  }

  private static void writeTable(DataOutputStream out, TableSchema schema) throws IOException {
    out.writeUTF(schema.name());
    out.writeInt(schema.columns().size());
    for (Column column : schema.columns()) {
      out.writeUTF(column.name());
      out.writeByte(column.type().ordinal());
      out.writeBoolean(column.notNull());
    }
    writeInts(out, schema.primaryKey());
    out.writeInt(schema.uniques().size());
    for (List<Integer> unique : schema.uniques()) {
      writeInts(out, unique);
    }
  }

  private static TableSchema readTable(DataInputStream in) throws IOException {
    String name = in.readUTF();
    int count = in.readInt();
    List<Column> columns = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      String columnName = in.readUTF();
      SqlType type = SqlType.values()[in.readByte()];
      columns.add(new Column(columnName, type, in.readBoolean()));
    }
    List<Integer> primaryKey = readInts(in);
    int uniqueCount = in.readInt();
    List<List<Integer>> uniques = new ArrayList<>();
    for (int i = 0; i < uniqueCount; i++) {
      uniques.add(readInts(in));
    }
    return new TableSchema(name, columns, primaryKey, uniques);
  }

  private static void writeIndex(DataOutputStream out, IndexSchema schema) throws IOException {
    out.writeUTF(schema.name());
    out.writeUTF(schema.table());
    writeInts(out, schema.columns());
    out.writeBoolean(schema.unique());
  }

  private static IndexSchema readIndex(DataInputStream in) throws IOException {
    String name = in.readUTF();
    String table = in.readUTF();
    List<Integer> columns = readInts(in);
    return new IndexSchema(name, table, columns, in.readBoolean());
  }

  private static void writeInts(DataOutputStream out, List<Integer> values) throws IOException {
    out.writeInt(values.size());
    for (int value : values) {
      out.writeInt(value);
    }
  }

  private static List<Integer> readInts(DataInputStream in) throws IOException {
    int count = in.readInt();
    List<Integer> values = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      values.add(in.readInt());
    }
    return values;
  }
}
