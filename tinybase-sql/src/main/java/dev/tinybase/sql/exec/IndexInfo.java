package dev.tinybase.sql.exec;

import dev.tinybase.sql.catalog.IndexSchema;
import dev.tinybase.storage.btree.BTree;

/** A secondary index with its tree. Entries are keyed by index columns followed by the row key. */
record IndexInfo(IndexSchema schema, BTree tree) {

  /** Prefix of the names of the indexes created for UNIQUE constraints. */
  static final String CONSTRAINT_PREFIX = "$uq_";

  boolean isConstraint() {
    return schema.name().startsWith(CONSTRAINT_PREFIX);
  }
}
