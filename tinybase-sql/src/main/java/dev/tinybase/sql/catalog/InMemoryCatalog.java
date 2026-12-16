package dev.tinybase.sql.catalog;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * A catalog held in memory; the persistent catalog of the executor implements the same interface.
 */
public final class InMemoryCatalog implements Catalog {

  private final Map<String, TableSchema> tables = new HashMap<>();
  private final Map<String, IndexSchema> indexes = new HashMap<>();

  @Override
  public Optional<TableSchema> table(String name) {
    return Optional.ofNullable(tables.get(name));
  }

  @Override
  public Optional<IndexSchema> index(String name) {
    return Optional.ofNullable(indexes.get(name));
  }

  public void addTable(TableSchema table) {
    tables.put(table.name(), table);
  }

  public void addIndex(IndexSchema index) {
    indexes.put(index.name(), index);
  }

  /** Removes a table and its indexes. */
  public void dropTable(String name) {
    tables.remove(name);
    indexes.values().removeIf(index -> index.table().equals(name));
  }

  public void dropIndex(String name) {
    indexes.remove(name);
  }
}
