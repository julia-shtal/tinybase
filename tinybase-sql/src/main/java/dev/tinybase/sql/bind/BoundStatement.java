package dev.tinybase.sql.bind;

import dev.tinybase.sql.ast.Statement.JoinKind;
import dev.tinybase.sql.ast.Statement.TransactionAction;
import dev.tinybase.sql.catalog.IndexSchema;
import dev.tinybase.sql.catalog.TableSchema;
import java.util.List;

/** A statement checked against the catalog, ready for planning. */
public sealed interface BoundStatement {

  /** A table in the FROM clause under the name the query uses for it. */
  record Source(TableSchema table, String alias) {}

  /** The join of {@code sources.get(source)} to the sources before it. */
  record Join(JoinKind kind, int source, BoundExpr on) {}

  record Output(BoundExpr expr, String name) {}

  record Order(BoundExpr expr, boolean descending) {}

  record Assignment(int column, BoundExpr value) {}

  /**
   * {@code sources} is empty for a select without FROM. {@code aggregated} is true when the query
   * has GROUP BY, HAVING or an aggregate function, so that it produces one row per group. {@code
   * limit} and {@code offset} are null or constant integer expressions.
   */
  record Select(
      boolean distinct,
      List<Source> sources,
      List<Join> joins,
      List<Output> outputs,
      BoundExpr where,
      List<BoundExpr> groupBy,
      BoundExpr having,
      List<Order> orderBy,
      BoundExpr limit,
      BoundExpr offset,
      boolean aggregated)
      implements BoundStatement {
    public Select {
      sources = List.copyOf(sources);
      joins = List.copyOf(joins);
      outputs = List.copyOf(outputs);
      groupBy = List.copyOf(groupBy);
      orderBy = List.copyOf(orderBy);
    }
  }

  /** {@code columns} are table ordinals in the order the values are given. */
  record Insert(TableSchema table, List<Integer> columns, List<List<BoundExpr>> rows)
      implements BoundStatement {
    public Insert {
      columns = List.copyOf(columns);
      rows = List.copyOf(rows.stream().map(List::copyOf).toList());
    }
  }

  record Update(TableSchema table, List<Assignment> assignments, BoundExpr where)
      implements BoundStatement {
    public Update {
      assignments = List.copyOf(assignments);
    }
  }

  record Delete(TableSchema table, BoundExpr where) implements BoundStatement {}

  record CreateTable(TableSchema schema, boolean ifNotExists) implements BoundStatement {}

  record CreateIndex(IndexSchema index, boolean ifNotExists) implements BoundStatement {}

  /** {@code schema} is null when the table does not exist and {@code ifExists} is set. */
  record DropTable(String name, boolean ifExists, TableSchema schema) implements BoundStatement {}

  /** {@code index} is null when the index does not exist and {@code ifExists} is set. */
  record DropIndex(String name, boolean ifExists, IndexSchema index) implements BoundStatement {}

  record Transaction(TransactionAction action) implements BoundStatement {}

  record Explain(BoundStatement statement) implements BoundStatement {}

  /** {@code table} is null to analyze every table. */
  record Analyze(TableSchema table) implements BoundStatement {}
}
