package dev.tinybase.sql.exec;

import dev.tinybase.sql.ast.BinaryOp;
import dev.tinybase.sql.bind.BoundExpr;
import java.util.List;

/**
 * Row count and selectivity estimates from {@link TableStats}. Without statistics a table is
 * assumed to hold {@link #DEFAULT_ROWS} rows with a tenth as many distinct values per column;
 * primary keys and single-column unique indexes are always taken as unique. Predicates are assumed
 * independent.
 */
final class Estimator {

  static final double DEFAULT_ROWS = 1000;
  private static final double RANGE = 1.0 / 3;
  private static final double BETWEEN = 1.0 / 4;
  private static final double LIKE = 1.0 / 4;
  private static final double OTHER = 1.0 / 3;
  private static final double DEFAULT_NULLS = 0.05;

  /** The value of an expression that is not a constant or a parameter with a value. */
  static final Object UNKNOWN = new Object();

  private final List<TableInfo> tables;
  private final Object[] params;

  /**
   * @param tables the table of every FROM source, by source index
   * @param params the values of the statement's parameters, which the estimates may use because the
   *     plan is made for one execution
   */
  Estimator(List<TableInfo> tables, Object[] params) {
    this.tables = tables;
    this.params = params;
  }

  /** The value of a literal or of a parameter that has one (possibly null), else UNKNOWN. */
  Object constant(BoundExpr expr) {
    if (expr instanceof BoundExpr.Literal l) {
      return l.value();
    }
    if (expr instanceof BoundExpr.Param p && p.index() < params.length) {
      Object value = params[p.index()];
      try {
        return value == null ? null : Values.normalize(value);
      } catch (SqlExecutionException e) {
        return UNKNOWN;
      }
    }
    return UNKNOWN;
  }

  double rows(int source) {
    TableStats stats = tables.get(source).stats;
    return Math.max(1, stats == null ? DEFAULT_ROWS : stats.rows());
  }

  /** Estimated number of distinct values of a column. */
  double distinct(int source, int column) {
    TableInfo table = tables.get(source);
    double rows = rows(source);
    if (table.schema.primaryKey().equals(List.of(column))) {
      return rows;
    }
    for (IndexInfo index : table.indexes) {
      if (index.schema().unique() && index.schema().columns().equals(List.of(column))) {
        return rows;
      }
    }
    TableStats stats = table.stats;
    if (stats == null) {
      return Math.max(1, rows / 10);
    }
    return Math.max(1, Math.min(rows, stats.distinct().get(column)));
  }

  private double nullFraction(int source, int column) {
    TableStats stats = tables.get(source).stats;
    if (stats == null || stats.rows() == 0) {
      return DEFAULT_NULLS;
    }
    return (double) stats.nulls().get(column) / stats.rows();
  }

  /** The fraction of rows (or row pairs) for which {@code expr} is true. */
  double selectivity(BoundExpr expr) {
    double s =
        switch (expr) {
          case BoundExpr.Binary e -> binary(e);
          case BoundExpr.Unary e ->
              e.op() == dev.tinybase.sql.ast.UnaryOp.NOT ? 1 - selectivity(e.operand()) : OTHER;
          case BoundExpr.Between e -> between(e);
          case BoundExpr.Like e -> e.negated() ? 1 - LIKE : LIKE;
          case BoundExpr.InList e -> {
            double inList =
                e.value() instanceof BoundExpr.Column c
                    ? Math.min(1, e.items().size() / distinct(c.source(), c.ordinal()))
                    : OTHER;
            yield e.negated() ? 1 - inList : inList;
          }
          case BoundExpr.IsNull e -> {
            double nulls =
                e.value() instanceof BoundExpr.Column c
                    ? nullFraction(c.source(), c.ordinal())
                    : DEFAULT_NULLS;
            yield e.negated() ? 1 - nulls : nulls;
          }
          default -> OTHER;
        };
    return Math.min(1, Math.max(1e-6, s));
  }

  private double binary(BoundExpr.Binary e) {
    BinaryOp op = e.op();
    if (op == BinaryOp.AND) {
      return selectivity(e.left()) * selectivity(e.right());
    }
    if (op == BinaryOp.OR) {
      double a = selectivity(e.left());
      double b = selectivity(e.right());
      return a + b - a * b;
    }
    if (op == BinaryOp.EQ || op == BinaryOp.NE) {
      double equal = equality(e.left(), e.right());
      return op == BinaryOp.EQ ? equal : 1 - equal;
    }
    if (op == BinaryOp.LT || op == BinaryOp.LE || op == BinaryOp.GT || op == BinaryOp.GE) {
      double fraction = comparison(e);
      if (fraction >= 0) {
        return fraction;
      }
    }
    // Range comparisons and any other operator share the same default guess.
    return RANGE;
  }

  /** A column compared with a constant, from the histogram; -1 if it cannot tell. */
  private double comparison(BoundExpr.Binary e) {
    BinaryOp op = e.op();
    BoundExpr.Column column;
    Object value;
    if (e.left() instanceof BoundExpr.Column c) {
      column = c;
      value = constant(e.right());
    } else if (e.right() instanceof BoundExpr.Column c) {
      column = c;
      value = constant(e.left());
      op = Access.flip(op);
    } else {
      return -1;
    }
    if (value == UNKNOWN || value == null) {
      return -1;
    }
    boolean inclusive = op == BinaryOp.LE || op == BinaryOp.GE;
    boolean upper = op == BinaryOp.LT || op == BinaryOp.LE;
    return rangeFraction(
        column.source(),
        column.ordinal(),
        upper ? null : value,
        inclusive,
        upper ? value : null,
        inclusive);
  }

  private double between(BoundExpr.Between e) {
    double fraction = -1;
    if (e.value() instanceof BoundExpr.Column c) {
      Object low = constant(e.low());
      Object high = constant(e.high());
      if (low != UNKNOWN && low != null && high != UNKNOWN && high != null) {
        fraction = rangeFraction(c.source(), c.ordinal(), low, true, high, true);
      }
    }
    if (fraction < 0) {
      fraction = BETWEEN;
    }
    return e.negated() ? 1 - fraction : fraction;
  }

  /**
   * The fraction of all rows whose value in a column lies within the limits (a null limit is open),
   * from the histogram made by ANALYZE; -1 if there is none or the limits do not fit it.
   */
  double rangeFraction(
      int source,
      int column,
      Object low,
      boolean lowInclusive,
      Object high,
      boolean highInclusive) {
    TableStats stats = tables.get(source).stats;
    if (stats == null || (low == null && high == null)) {
      return -1;
    }
    Histogram histogram = stats.histograms().get(column);
    if (histogram == null) {
      return -1;
    }
    double fraction = histogram.between(low, lowInclusive, high, highInclusive);
    return fraction < 0 ? -1 : fraction * (1 - nullFraction(source, column));
  }

  private double equality(BoundExpr left, BoundExpr right) {
    double a = left instanceof BoundExpr.Column l ? distinct(l.source(), l.ordinal()) : 0;
    double b = right instanceof BoundExpr.Column r ? distinct(r.source(), r.ordinal()) : 0;
    double d = Math.max(a, b);
    return d == 0 ? 1.0 / 10 : 1 / d;
  }

  /** Selectivity of a range predicate made of {@code bounds} limits (1 or 2) on one column. */
  static double range(int bounds) {
    return bounds == 2 ? BETWEEN : RANGE;
  }
}
