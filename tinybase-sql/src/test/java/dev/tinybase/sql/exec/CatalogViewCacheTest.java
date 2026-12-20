package dev.tinybase.sql.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tinybase.sql.catalog.Column;
import dev.tinybase.sql.catalog.IndexSchema;
import dev.tinybase.sql.catalog.SqlType;
import dev.tinybase.sql.catalog.TableSchema;
import dev.tinybase.storage.BufferPool;
import dev.tinybase.storage.Pager;
import dev.tinybase.storage.Snapshot;
import dev.tinybase.storage.Wal;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Snapshot views share the definitions decoded from the catalog tree while the commit number stays
 * the same, and never see DDL that is not committed.
 */
class CatalogViewCacheTest {

  @TempDir Path dir;

  private Pager pager;
  private Wal wal;
  private BufferPool pool;
  private PersistentCatalog catalog;

  @BeforeEach
  void open() {
    Path file = dir.resolve("catalog.tbdb");
    Path walFile = dir.resolve("catalog.tbdb-wal");
    pager = Pager.open(file, walFile);
    wal = Wal.open(walFile, false);
    pool = new BufferPool(pager, 64);
    pool.attachWal(wal, Long.MAX_VALUE);
    pool.begin();
    catalog = new PersistentCatalog(pool, pager);
    pool.commit();
    committed(() -> catalog.createTable(table("t", "a")));
  }

  @AfterEach
  void close() {
    if (pool.inTransaction()) {
      pool.rollback();
    }
    wal.close();
    pager.close();
  }

  private static TableSchema table(String name, String... columns) {
    return new TableSchema(
        name,
        List.of(columns).stream().map(c -> new Column(c, SqlType.INT, false)).toList(),
        List.of(),
        List.of());
  }

  private void committed(Runnable ddl) {
    pool.begin();
    ddl.run();
    pool.commit();
  }

  private static List<String> columns(PersistentCatalog view, String table) {
    return view.table(table).orElseThrow().columns().stream().map(Column::name).toList();
  }

  @Test
  void viewsOfTheSameCommitDecodeTheCatalogOnce() {
    long before = catalog.definitionDecodes();
    try (Snapshot first = pool.openSnapshot();
        Snapshot second = pool.openSnapshot()) {
      PersistentCatalog a = catalog.viewAt(first);
      PersistentCatalog b = catalog.viewAt(second);

      assertThat(catalog.definitionDecodes()).isEqualTo(before + 1);
      assertThat(columns(a, "t")).containsExactly("a");
      assertThat(columns(b, "t")).containsExactly("a");
      // Each view has its own mutable table objects.
      assertThat(a.tableInfo("t")).isNotSameAs(b.tableInfo("t"));
      assertThat(a.tableInfo("t").indexes).isNotSameAs(b.tableInfo("t").indexes);
    }
  }

  @Test
  void viewAfterACommittedDdlSeesTheNewSchema() {
    try (Snapshot snapshot = pool.openSnapshot()) {
      assertThat(catalog.viewAt(snapshot).table("u")).isEmpty();
    }
    committed(() -> catalog.createTable(table("u", "x", "y")));
    committed(() -> catalog.createIndex(new IndexSchema("u_x", "u", List.of(0), false)));

    try (Snapshot snapshot = pool.openSnapshot()) {
      PersistentCatalog view = catalog.viewAt(snapshot);
      assertThat(columns(view, "u")).containsExactly("x", "y");
      assertThat(view.index("u_x")).isPresent();
      assertThat(view.allIndexes()).extracting(IndexSchema::name).containsExactly("u_x");
      IndexInfo index = view.indexInfo("u_x");
      assertThat(view.tableInfo("u").indexes).containsExactly(index);
      assertThat(view.allTables()).extracting(t -> t.schema.name()).containsExactly("t", "u");
      assertThatThrownBy(() -> view.tableInfo("nope")).isInstanceOf(SqlExecutionException.class);
      assertThatThrownBy(() -> view.indexInfo("nope")).isInstanceOf(SqlExecutionException.class);
    }
  }

  @Test
  void readerOfAnOlderCommitKeepsItsSchemaWhileANewReaderSeesTheChange() {
    try (Snapshot old = pool.openSnapshot()) {
      PersistentCatalog oldView = catalog.viewAt(old);
      committed(
          () -> {
            catalog.dropTable("t");
            catalog.createTable(table("t", "b", "c"));
          });

      try (Snapshot now = pool.openSnapshot()) {
        assertThat(columns(catalog.viewAt(now), "t")).containsExactly("b", "c");
      }
      assertThat(columns(oldView, "t")).containsExactly("a");
      // A view made later for the old snapshot does not take the newer cached definitions.
      assertThat(columns(catalog.viewAt(old), "t")).containsExactly("a");
    }
  }

  @Test
  void uncommittedDdlIsNotVisibleToOtherThreadsAfterTheCacheIsFilled() throws Exception {
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      try (Snapshot snapshot = pool.openSnapshot()) {
        catalog.viewAt(snapshot);
      }
      pool.begin();
      catalog.createTable(table("u", "x"));
      catalog.dropTable("t");
      long decodes = catalog.definitionDecodes();

      List<String> seen =
          executor
              .submit(
                  () -> {
                    try (Snapshot snapshot = pool.openSnapshot()) {
                      PersistentCatalog view = catalog.viewAt(snapshot);
                      return view.allTables().stream().map(t -> t.schema.name()).toList();
                    }
                  })
              .get(5, TimeUnit.SECONDS);

      assertThat(seen).containsExactly("t");
      assertThat(catalog.definitionDecodes()).isEqualTo(decodes);
      assertThat(catalog.table("u")).isPresent();
      pool.rollback();
      catalog.reload();
    } finally {
      executor.shutdownNow();
    }
    try (Snapshot snapshot = pool.openSnapshot()) {
      PersistentCatalog view = catalog.viewAt(snapshot);
      assertThat(view.table("u")).isEmpty();
      assertThat(view.table("t")).isPresent();
    }
  }

  @Test
  void viewsAreReadOnly() {
    try (Snapshot snapshot = pool.openSnapshot()) {
      PersistentCatalog view = catalog.viewAt(snapshot);
      assertThatThrownBy(() -> view.createTable(table("v", "a")))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> view.viewAt(snapshot)).isInstanceOf(IllegalStateException.class);
    }
  }
}
