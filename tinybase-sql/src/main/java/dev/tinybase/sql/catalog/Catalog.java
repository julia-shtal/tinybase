package dev.tinybase.sql.catalog;

import java.util.Optional;

/** Read access to the schema the binder checks statements against. Names are lower case. */
public interface Catalog {

  Optional<TableSchema> table(String name);

  Optional<IndexSchema> index(String name);
}
