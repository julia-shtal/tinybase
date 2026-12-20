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
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The schema of the database, kept in its own B+tree whose root page is recorded in the file
 * header. An entry per table ({@code 'T' + name}) and per index ({@code 'I' + name}) holds the
 * definition and the root page of the tree that stores the rows or index entries. Roots never move,
 * so an entry is written only by DDL. All definitions are also held in memory.
 *
 * <p>The live catalog is used by the writer. A query outside the writer's transaction uses a {@link
 * #viewAt view}: a read-only catalog on a snapshot, made for that query alone. The definitions a
 * view is made from are decoded from the catalog tree as of the snapshot's commit and cached, so
 * the queries of one commit decode the catalog only once.
 */
final class PersistentCatalog implements Catalog {

  private static final char TABLE_PREFIX = 'T';
  private static final char INDEX_PREFIX = 'I';
  private static final char STATS_PREFIX = 'S';

  /** The live pool, or null in a read-only view. */
  private final BufferPool pool;

  private final BTree tree;

  /** The tables and indexes; in a view, only those used so far. */
  private final Map<String, TableInfo> tables = new LinkedHashMap<>();

  private final Map<String, IndexInfo> indexes = new LinkedHashMap<>();

  /**
   * In the live catalog, the definitions of the newest commit a view was made for, or null. Only
   * ever filled from a snapshot, never from the live state, which may hold uncommitted DDL. Null in
   * a view.
   */
  private final AtomicReference<Definitions> cached;

  /** In the live catalog, how often a view decoded the catalog tree; null in a view. */
  private final AtomicLong decodes;

  /** In a view, what it is made from and the snapshot its trees read; null in the live catalog. */
  private final Definitions definitions;

  private final PageReader reader;

  PersistentCatalog(BufferPool pool, Pager pager) {
    this.pool = pool;
    this.cached = new AtomicReference<>();
    this.decodes = new AtomicLong();
    this.definitions = null;
    this.reader = null;
    if (pager.catalogRoot() == 0) {
      this.tree = BTree.create(pool);
      pager.setCatalogRoot(tree.rootPageId());
    } else {
      this.tree = BTree.open(pool, pager.catalogRoot());
      load();
    }
  }

  /** A read-only view; its tables are made from {@code definitions} when first used. */
  private PersistentCatalog(PageReader reader, int catalogRoot, Definitions definitions) {
    this.pool = null;
    this.cached = null;
    this.decodes = null;
    this.definitions = definitions;
    this.reader = reader;
    this.tree = BTree.openAtUnverified(reader, catalogRoot);
  }

  /**
   * A read-only copy of the schema as of {@code snapshot}, whose trees all read through it. The
   * catalog root never moves after the database is created, so the current one is the root at the
   * snapshot. The view must not be used after the snapshot is closed.
   *
   * <p>Safe to call from any thread while the writer changes the live catalog: it reads only the
   * snapshot and the cache. Only the immutable definitions are shared; the tables, indexes and
   * trees of a view are its own, made when the query first asks for them.
   */
  PersistentCatalog viewAt(Snapshot snapshot) {
    requireLive();
    long commit = snapshot.commit();
    Definitions definitions = cached.get();
    if (definitions == null || definitions.commit() != commit) {
      definitions = decode(BTree.openAt(snapshot, tree.rootPageId()), commit);
      decodes.incrementAndGet();
      cached.accumulateAndGet(
          definitions, (old, now) -> old == null || now.commit() > old.commit() ? now : old);
    }
    return new PersistentCatalog(snapshot, tree.rootPageId(), definitions);
  }

  /** How many times {@link #viewAt} has decoded the catalog tree instead of using the cache. */
  long definitionDecodes() {
    requireLive();
    return decodes.get();
  }

  @Override
  public Optional<TableSchema> table(String name) {
    if (definitions != null) {
      return Optional.ofNullable(definitions.tables().get(name)).map(TableDef::schema);
    }
    return Optional.ofNullable(tables.get(name)).map(t -> t.schema);
  }

  @Override
  public Optional<IndexSchema> index(String name) {
    if (definitions != null) {
      return Optional.ofNullable(definitions.indexes().get(name)).map(IndexDef::schema);
    }
    return Optional.ofNullable(indexes.get(name)).map(IndexInfo::schema);
  }

  /** Forgets the in-memory schema and reads it again, after a rollback. */
  void reload() {
    requireLive();
    tables.clear();
    indexes.clear();
    load();
  }

  TableInfo tableInfo(String name) {
    TableInfo info = tables.get(name);
    if (info == null && definitions != null) {
      TableDef def = definitions.tables().get(name);
      if (def != null) {
        info = viewTable(def);
      }
    }
    if (info == null) {
      throw new SqlExecutionException("no such table: " + name);
    }
    return info;
  }

  IndexInfo indexInfo(String name) {
    IndexInfo info = indexes.get(name);
    if (info == null && definitions != null) {
      IndexDef def = definitions.indexes().get(name);
      if (def != null) {
        tableInfo(def.schema().table());
        info = indexes.get(name);
      }
    }
    if (info == null) {
      throw new SqlExecutionException("no such index: " + name);
    }
    return info;
  }

  List<TableInfo> allTables() {
    if (definitions != null) {
      return definitions.tables().keySet().stream().map(this::tableInfo).toList();
    }
    return List.copyOf(tables.values());
  }

  List<IndexSchema> allIndexes() {
    List<IndexSchema> all =
        definitions != null
            ? definitions.indexes().values().stream().map(IndexDef::schema).toList()
            : indexes.values().stream().map(IndexInfo::schema).toList();
    return all.stream().filter(i -> !i.name().startsWith(IndexInfo.CONSTRAINT_PREFIX)).toList();
  }

  /** Makes the table of a view and its indexes, with trees that read the view's snapshot. */
  private TableInfo viewTable(TableDef def) {
    TableInfo table =
        new TableInfo(def.schema(), BTree.openAtUnverified(reader, def.root()), def.types());
    table.stats = def.stats();
    for (IndexDef indexDef : def.indexes()) {
      IndexInfo index =
          new IndexInfo(indexDef.schema(), BTree.openAtUnverified(reader, indexDef.root()));
      table.indexes.add(index);
      indexes.put(indexDef.schema().name(), index);
    }
    tables.put(def.schema().name(), table);
    return table;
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

  private void addIndex(TableInfo table, IndexSchema schema) {
    IndexInfo index = new IndexInfo(schema, BTree.create(pool));
    table.indexes.add(index);
    indexes.put(schema.name(), index);
    store(index, schema);
  }

  /** Reads the live state from the catalog tree; every tree root is checked. */
  private void load() {
    Definitions loaded = decode(tree, -1);
    for (TableDef def : loaded.tables().values()) {
      TableInfo table = new TableInfo(def.schema(), BTree.open(pool, def.root()), def.types());
      table.stats = def.stats();
      tables.put(def.schema().name(), table);
    }
    for (IndexDef def : loaded.indexes().values()) {
      IndexInfo index = new IndexInfo(def.schema(), BTree.open(pool, def.root()));
      tables.get(def.schema().table()).indexes.add(index);
      indexes.put(def.schema().name(), index);
    }
  }

  /**
   * The definitions stored in {@code catalogTree}: tables and indexes in key order, each table with
   * its statistics and its indexes.
   */
  private static Definitions decode(BTree catalogTree, long commit) {
    BTreeCursor cursor = catalogTree.scan();
    List<TableSchema> schemas = new ArrayList<>();
    List<Integer> roots = new ArrayList<>();
    Map<String, IndexDef> indexDefs = new LinkedHashMap<>();
    Map<String, TableStats> statistics = new HashMap<>();
    while (cursor.next()) {
      byte[] key = cursor.key();
      try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(cursor.value()))) {
        if (key[0] == TABLE_PREFIX) {
          schemas.add(readTable(in));
          roots.add(in.readInt());
        } else if (key[0] == STATS_PREFIX) {
          statistics.put(
              new String(key, 1, key.length - 1, StandardCharsets.UTF_8), TableStats.readFrom(in));
        } else {
          IndexSchema schema = readIndex(in);
          indexDefs.put(schema.name(), new IndexDef(schema, in.readInt()));
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
    Map<String, TableDef> tableDefs = new LinkedHashMap<>();
    for (int i = 0; i < schemas.size(); i++) {
      TableSchema schema = schemas.get(i);
      List<IndexDef> ofTable =
          indexDefs.values().stream()
              .filter(d -> d.schema().table().equals(schema.name()))
              .toList();
      tableDefs.put(
          schema.name(),
          new TableDef(schema, roots.get(i), statistics.get(schema.name()), ofTable));
    }
    return new Definitions(commit, tableDefs, indexDefs);
  }

  /**
   * The decoded catalog as of one commit, by name in key order. Immutable, so all views of that
   * commit share it.
   *
   * @param commit the commit number of the snapshot it was read from; -1 for the live catalog
   */
  private record Definitions(
      long commit, Map<String, TableDef> tables, Map<String, IndexDef> indexes) {
    Definitions {
      tables = Collections.unmodifiableMap(new LinkedHashMap<>(tables));
      indexes = Collections.unmodifiableMap(new LinkedHashMap<>(indexes));
    }
  }

  /**
   * A table entry: its definition, the root of its row tree, its statistics (null before ANALYZE)
   * and its indexes.
   */
  private record TableDef(
      TableSchema schema, int root, TableStats stats, List<SqlType> types, List<IndexDef> indexes) {
    TableDef(TableSchema schema, int root, TableStats stats, List<IndexDef> indexes) {
      this(schema, root, stats, TableInfo.typesOf(schema), indexes);
    }

    TableDef {
      types = List.copyOf(types);
      indexes = List.copyOf(indexes);
    }
  }

  private record IndexDef(IndexSchema schema, int root) {}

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
