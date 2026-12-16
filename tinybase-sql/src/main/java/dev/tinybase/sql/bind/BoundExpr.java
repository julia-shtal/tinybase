package dev.tinybase.sql.bind;

import dev.tinybase.sql.ast.BinaryOp;
import dev.tinybase.sql.ast.UnaryOp;
import dev.tinybase.sql.catalog.SqlType;
import java.util.List;

/**
 * An expression whose names are resolved and whose type is known. Records compare structurally, so
 * two occurrences of the same column or expression are equal.
 */
public sealed interface BoundExpr {

  SqlType type();

  /** A constant: Long, Double, String, Boolean, or null for NULL. */
  record Literal(Object value, SqlType type) implements BoundExpr {}

  /** The {@code index}-th {@code ?} of the statement. */
  record Param(int index) implements BoundExpr {
    @Override
    public SqlType type() {
      return SqlType.UNKNOWN;
    }
  }

  /** Column {@code ordinal} of the {@code source}-th table of the FROM clause. */
  record Column(int source, int ordinal, String name, SqlType type) implements BoundExpr {}

  record Unary(UnaryOp op, BoundExpr operand, SqlType type) implements BoundExpr {}

  record Binary(BinaryOp op, BoundExpr left, BoundExpr right, SqlType type) implements BoundExpr {}

  record Like(BoundExpr value, BoundExpr pattern, boolean negated) implements BoundExpr {
    @Override
    public SqlType type() {
      return SqlType.BOOL;
    }
  }

  record InList(BoundExpr value, List<BoundExpr> items, boolean negated) implements BoundExpr {
    public InList {
      items = List.copyOf(items);
    }

    @Override
    public SqlType type() {
      return SqlType.BOOL;
    }
  }

  record Between(BoundExpr value, BoundExpr low, BoundExpr high, boolean negated)
      implements BoundExpr {
    @Override
    public SqlType type() {
      return SqlType.BOOL;
    }
  }

  record IsNull(BoundExpr value, boolean negated) implements BoundExpr {
    @Override
    public SqlType type() {
      return SqlType.BOOL;
    }
  }

  /** {@code arg} is null for {@code COUNT(*)}. */
  record Aggregate(AggFunc function, BoundExpr arg, boolean distinct, SqlType type)
      implements BoundExpr {}
}
