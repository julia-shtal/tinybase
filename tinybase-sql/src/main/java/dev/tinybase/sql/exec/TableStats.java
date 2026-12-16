package dev.tinybase.sql.exec;

import java.util.List;

/**
 * What ANALYZE found out about a table: its row count and, for every column, the number of distinct
 * non-NULL values and the number of NULLs. The planner treats them as estimates; they go stale as
 * the table changes.
 */
record TableStats(long rows, List<Long> distinct, List<Long> nulls) {

  TableStats {
    distinct = List.copyOf(distinct);
    nulls = List.copyOf(nulls);
  }
}
