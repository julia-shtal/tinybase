package dev.tinybase.sql.exec;

import dev.tinybase.sql.catalog.Catalog;
import dev.tinybase.sql.catalog.Column;
import dev.tinybase.sql.catalog.IndexSchema;
import dev.tinybase.sql.catalog.SqlType;
import dev.tinybase.sql.catalog.TableSchema;
import dev.tinybase.storage.BufferPool;
import dev.tinybase.storage.PageReader;
import dev.tinybase.storage.Pager;
import dev.tinybase.storage.Snapshot;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The schema of the database, kept in its own B+tree whose root page is recorded in the file
 * header. An entry per table ({@code 'T' + name}) and per index ({@code 'I' + name}) holds the
 * definition and the root page of the tree that stores the rows or index entries. Roots never move,
 * so an entry is written only by DDL. All definitions are also held in memory.
 *
 * <p>The live catalog is used by the writer. A query outside the writer's transaction uses a {@link
 * #viewAt view}: a read-only catalog loaded from a snapshot, made for that query alone.
 */
final class PersistentCatalog implements Catalog {

  private static final char TABLE_PREFIX = 'T';
  private static final char INDEX_PREFIX = 'I';
  private static final char STATS_PREFIX = 'S';

  /** The live pool, or null in a read-only view. */
  private final BufferPool pool;

  private final PageReader reader;
  private final BTree tree;
  private final Map<String, TableInfo> tables = new LinkedHashMap<>();
  private final Map<String, IndexInfo> indexes = new LinkedHashMap<>();

  PersistentCatalog(BufferPool pool, Pager pager) {
    this.pool = pool;
    this.reader = pool;
    if (pager.catalogRoot() == 0) {
      this.tree = BTree.create(pool);
      pager.setCatalogRoot(tree.rootPageId());
    } else {
      this.tree = BTree.open(pool, pager.catalogRoot());
      load();
    }
  }

  private PersistentCatalog(PageReader reader, int catalogRoot) {
    this.pool = null;
    this.reader = reader;
    this.tree = BTree.openAt(reader, catalogRoot);
    load();
  }

  /**
   * A read-only copy of the schema as of {@code snapshot}, whose trees all read through it. The
   * catalog root never moves after the database is created, so the current one is the root at the
   * snapshot. The view must not be used after the snapshot is closed.
   */
  PersistentCatalog viewAt(Snapshot snapshot) {
    return new PersistentCatalog(snapshot, tree.rootPageId());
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

  List<IndexSchema> allIndexes() {
    return indexes.values().stream().filter(i -> !i.isConstraint()).map(IndexInfo::schema).toList();
  }

  /** Creates the tree of a table and its constraint indexes, and records them. */
  void createTable(TableSchema schema) {
    requireLive();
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
    requireLive();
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
    requireLive();
    IndexInfo index = indexInfo(name);
    tableInfo(index.schema().table()).indexes.remove(index);
    indexes.remove(name);
    tree.delete(key(INDEX_PREFIX, name));
    index.tree().destroy();
  }

  void dropTable(String name) {
    requireLive();
    TableInfo table = tableInfo(name);
    for (IndexInfo index : List.copyOf(table.indexes)) {
      indexes.remove(index.schema().name());
      tree.delete(key(INDEX_PREFIX, index.schema().name()));
      index.tree().destroy();
    }
    tables.remove(name);
    tree.delete(key(STATS_PREFIX, name));
    tree.delete(key(TABLE_PREFIX, name));
    table.tree.destroy();
  }

  /**
   * Counts rows, distinct values and NULLs of every column of {@code table}, builds histograms from
   * a sample of the values, and stores the result.
   */
  void analyze(TableInfo table) {
    requireLive();
    int columns = table.types.size();
    long rows = 0;
    long[] nulls = new long[columns];
    List<Set<Object>> seen = new ArrayList<>();
    List<Histogram.Sampler> samplers = new ArrayList<>();
    for (int i = 0; i < columns; i++) {
      seen.add(new HashSet<>());
      samplers.add(table.types.get(i) == SqlType.BOOL ? null : new Histogram.Sampler(i));
    }
    BTreeCursor cursor = table.scan();
    while (cursor.next()) {
      Object[] row = table.decode(cursor.value());
      rows++;
      for (int i = 0; i < columns; i++) {
        if (row[i] == null) {
          nulls[i]++;
        } else {
          seen.get(i).add(row[i]);
          if (samplers.get(i) != null) {
            samplers.get(i).add(row[i]);
          }
        }
      }
    }
    List<Long> distinct = new ArrayList<>();
    List<Long> nullCounts = new ArrayList<>();
    List<Histogram> histograms = new ArrayList<>();
    for (int i = 0; i < columns; i++) {
      distinct.add((long) seen.get(i).size());
      nullCounts.add(nulls[i]);
      histograms.add(samplers.get(i) == null ? null : samplers.get(i).build());
    }
    TableStats stats = new TableStats(rows, distinct, nullCounts, histograms);
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bytes)) {
      stats.writeTo(out);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    tree.put(key(STATS_PREFIX, table.schema.name()), bytes.toByteArray());
    table.stats = stats;
  }

  private void requireLive() {
    if (pool == null) {
      throw new IllegalStateException("this catalog is a read-only view");
    }
  }

  private BTree open(int root) {
    return pool == null ? BTree.openAt(reader, root) : BTree.open(pool, root);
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
    Map<String, TableStats> statistics = new LinkedHashMap<>();
    while (cursor.next()) {
      byte[] key = cursor.key();
      try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(cursor.value()))) {
        if (key[0] == TABLE_PREFIX) {
          TableSchema schema = readTable(in);
          int root = in.readInt();
          tables.put(schema.name(), new TableInfo(schema, open(root)));
        } else if (key[0] == STATS_PREFIX) {
          statistics.put(
              new String(key, 1, key.length - 1, StandardCharsets.UTF_8), TableStats.readFrom(in));
        } else {
          IndexSchema schema = readIndex(in);
          pending.add(new IndexEntry(schema, in.readInt()));
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
    statistics.forEach((name, stats) -> tables.get(name).stats = stats);
    for (IndexEntry entry : pending) {
      IndexInfo index = new IndexInfo(entry.schema(), open(entry.root()));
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
