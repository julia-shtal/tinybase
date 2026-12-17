package dev.tinybase.sql.exec;

import dev.tinybase.sql.ast.BinaryOp;
import dev.tinybase.sql.bind.BoundExpr;
import dev.tinybase.sql.catalog.SqlType;
import dev.tinybase.sql.exec.ExprCompiler.Eval;
import dev.tinybase.storage.btree.BTree;
import dev.tinybase.storage.btree.BTreeCursor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A way to read the rows of one table: all of them in key order, or the slice that a predicate
 * selects from the clustered tree (by primary key) or from a secondary index.
 *
 * <p>An index slice is described by equalities on the leading columns of the index followed by an
 * optional range on the next column, for example {@code a = 1 AND b = 5 AND c > 7} on an index over
 * (a, b, c). The value expressions may read other tables' columns, which is how an index
 * nested-loop join looks up the inner table once per outer row. Every predicate that was used is
 * still applied again as a filter above, so the access only has to return a superset.
 */
final class Access {

  /** Cost of walking down a tree to the first entry. */
  static final double DESCENT = 3;

  /** Cost of reading one entry in key order. */
  static final double ROW = 1;

  /** Extra cost of fetching a row from the table through a secondary index entry. */
  static final double FETCH = 3;

  /** Returns rows one at a time; {@link #key()} is the table key of the last row. */
  interface RowCursor {
    Object[] next();

    byte[] key();
  }

  /** An access whose value expressions are compiled and ready to open. */
  final class Prepared {
    private final List<Eval> eq;
    private final Eval low;
    private final Eval high;

    private Prepared(List<Eval> eq, Eval low, Eval high) {
      this.eq = eq;
      this.low = low;
      this.high = high;
    }

    /** Opens a scan; {@code context} is the row that the value expressions read. */
    RowCursor open(Object[] context) {
      Bounds bounds = bounds(context);
      if (bounds == null) {
        return new Cursor(null);
      }
      return new Cursor(tree().range(bounds.from(), bounds.to()));
    }

    private Bounds bounds(Object[] context) {
      List<SqlType> types = table.types;
      List<Integer> columns = columns();
      byte[] prefix = new byte[0];
      int used = 0;
      for (int i = 0; i < eq.size(); i++) {
        Object value = eq.get(i).eval(context);
        if (value == null) {
          return null;
        }
        SqlType type = types.get(columns.get(i));
        Object fitted = Values.fit(value, type);
        if (fitted == null) {
          break;
        }
        byte[] encoded = KeyCodec.encodeValue(fitted, type);
        if (prefix.length + encoded.length > BTree.MAX_KEY_SIZE) {
          return null;
        }
        prefix = KeyCodec.concat(prefix, encoded);
        used++;
      }
      byte[] from = prefix.length == 0 ? null : prefix;
      byte[] to = prefix.length == 0 ? null : KeyCodec.prefixEnd(prefix);
      if (used == eq.size() && rangeColumn >= 0) {
        SqlType type = types.get(rangeColumn);
        boolean skipNulls = true;
        if (low != null) {
          Object value = low.eval(context);
          if (value == null) {
            return null;
          }
          Object fitted = Values.fit(value, type);
          if (fitted != null) {
            byte[] bound = KeyCodec.concat(prefix, KeyCodec.encodeValue(fitted, type));
            from = lowerInclusive ? bound : KeyCodec.prefixEnd(bound);
            if (from == null) {
              return null;
            }
            skipNulls = false;
          }
        }
        if (skipNulls) {
          from = KeyCodec.concat(prefix, new byte[] {1});
        }
        if (high != null) {
          Object value = high.eval(context);
          if (value == null) {
            return null;
          }
          Object fitted = Values.fit(value, type);
          if (fitted != null) {
            byte[] bound = KeyCodec.concat(prefix, KeyCodec.encodeValue(fitted, type));
            to = upperInclusive ? KeyCodec.prefixEnd(bound) : bound;
          }
        }
      }
      return new Bounds(from, to);
    }
  }

  private record Bounds(byte[] from, byte[] to) {}

  private final class Cursor implements RowCursor {
    private final BTreeCursor cursor;
    private byte[] key;

    Cursor(BTreeCursor cursor) {
      this.cursor = cursor;
    }

    @Override
    public Object[] next() {
      if (cursor == null || !cursor.next()) {
        return null;
      }
      if (index == null) {
        key = cursor.key();
        return table.decode(cursor.value());
      }
      byte[] entry = cursor.key();
      int rowKeyAt = KeyCodec.skip(entry, 0, index.schema().columns(), table.types);
      key = Arrays.copyOfRange(entry, rowKeyAt, entry.length);
      byte[] value =
          table
              .tree
              .get(key)
              .orElseThrow(() -> new IllegalStateException("index entry without row"));
      return table.decode(value);
    }

    @Override
    public byte[] key() {
      return key;
    }
  }

  final TableInfo table;

  /** The secondary index to scan, or null for the clustered tree. */
  final IndexInfo index;

  final int source;
  private final List<Integer> eqColumns;
  private final List<BoundExpr> eqValues;
  private final int rangeColumn;
  private final BoundExpr lower;
  private final boolean lowerInclusive;
  private final BoundExpr upper;
  private final boolean upperInclusive;

  /** Estimated rows returned per opening. */
  final double matched;

  /** Estimated cost per opening. */
  final double cost;

  private Access(
      TableInfo table,
      IndexInfo index,
      int source,
      List<Integer> eqColumns,
      List<BoundExpr> eqValues,
      int rangeColumn,
      BoundExpr lower,
      boolean lowerInclusive,
      BoundExpr upper,
      boolean upperInclusive,
      double matched,
      double cost) {
    this.table = table;
    this.index = index;
    this.source = source;
    this.eqColumns = eqColumns;
    this.eqValues = eqValues;
    this.rangeColumn = rangeColumn;
    this.lower = lower;
    this.lowerInclusive = lowerInclusive;
    this.upper = upper;
    this.upperInclusive = upperInclusive;
    this.matched = matched;
    this.cost = cost;
  }

  boolean isFullScan() {
    return eqColumns.isEmpty() && rangeColumn < 0;
  }

  boolean usesEquality() {
    return !eqColumns.isEmpty();
  }

  private List<Integer> columns() {
    return index == null ? table.schema.primaryKey() : index.schema().columns();
  }

  private BTree tree() {
    return index == null ? table.tree : index.tree();
  }

  Prepared prepare(ExprCompiler compiler) {
    List<Eval> eq = eqValues.stream().map(compiler::compile).toList();
    return new Prepared(
        eq,
        lower == null ? null : compiler.compile(lower),
        upper == null ? null : compiler.compile(upper));
  }

  /** One line for EXPLAIN. */
  String describe(List<String> names) {
    String label =
        names.size() > 1 ? table.schema.name() + " " + names.get(source) : table.schema.name();
    if (isFullScan()) {
      return "SeqScan " + label;
    }
    List<String> terms = new ArrayList<>();
    for (int i = 0; i < eqColumns.size(); i++) {
      terms.add(
          table.schema.columns().get(eqColumns.get(i)).name()
              + " = "
              + Exprs.text(eqValues.get(i), names));
    }
    if (rangeColumn >= 0) {
      String column = table.schema.columns().get(rangeColumn).name();
      if (lower != null) {
        terms.add(column + (lowerInclusive ? " >= " : " > ") + Exprs.text(lower, names));
      }
      if (upper != null) {
        terms.add(column + (upperInclusive ? " <= " : " < ") + Exprs.text(upper, names));
      }
    }
    String using = index == null ? "PRIMARY KEY" : index.schema().name();
    return "IndexScan " + label + " using " + using + " (" + String.join(", ", terms) + ")";
  }

  // ---- choosing ----

  /** The unfiltered scan of the clustered tree. */
  static Access fullScan(TableInfo table, int source, Estimator estimator) {
    double rows = estimator.rows(source);
    return new Access(
        table, null, source, List.of(), List.of(), -1, null, false, null, false, rows, rows * ROW);
  }

  /**
   * Every index (and the primary key) that some conjunct can narrow, plus the full scan when {@code
   * available} is empty. A conjunct {@code column OP value} counts when the value reads only
   * sources in {@code available}; those are the tables already joined when the access is the inner
   * side of an index nested-loop join. With a non-empty {@code available} only accesses with an
   * equality prefix are returned.
   */
  static List<Access> candidates(
      TableInfo table,
      int source,
      List<BoundExpr> conjuncts,
      Set<Integer> available,
      Estimator estimator) {
    List<Access> found = new ArrayList<>();
    if (available.isEmpty()) {
      found.add(fullScan(table, source, estimator));
    }
    Map<Integer, BoundExpr> equal = new HashMap<>();
    Map<Integer, Limit> lows = new HashMap<>();
    Map<Integer, Limit> highs = new HashMap<>();
    for (BoundExpr conjunct : conjuncts) {
      collect(conjunct, source, available, equal, lows, highs);
    }
    if (table.hasPrimaryKey()) {
      build(
              table,
              null,
              table.schema.primaryKey(),
              true,
              source,
              equal,
              lows,
              highs,
              available,
              estimator)
          .ifPresent(found::add);
    }
    for (IndexInfo index : table.indexes) {
      build(
              table,
              index,
              index.schema().columns(),
              index.schema().unique(),
              source,
              equal,
              lows,
              highs,
              available,
              estimator)
          .ifPresent(found::add);
    }
    return found;
  }

  /** The cheapest of {@code candidates}. */
  static Access cheapest(List<Access> candidates) {
    Access best = candidates.get(0);
    for (Access candidate : candidates) {
      if (candidate.cost < best.cost) {
        best = candidate;
      }
    }
    return best;
  }

  private record Limit(BoundExpr value, boolean inclusive) {}

  private static void collect(
      BoundExpr conjunct,
      int source,
      Set<Integer> available,
      Map<Integer, BoundExpr> equal,
      Map<Integer, Limit> lows,
      Map<Integer, Limit> highs) {
    if (conjunct instanceof BoundExpr.Binary b && b.op().isComparison() && b.op() != BinaryOp.NE) {
      if (b.left() instanceof BoundExpr.Column c
          && c.source() == source
          && available.containsAll(Exprs.sources(b.right()))) {
        add(b.op(), c.ordinal(), b.right(), equal, lows, highs);
      } else if (b.right() instanceof BoundExpr.Column c
          && c.source() == source
          && available.containsAll(Exprs.sources(b.left()))) {
        add(flip(b.op()), c.ordinal(), b.left(), equal, lows, highs);
      }
    } else if (conjunct instanceof BoundExpr.Between b
        && !b.negated()
        && b.value() instanceof BoundExpr.Column c
        && c.source() == source
        && available.containsAll(Exprs.sources(b.low()))
        && available.containsAll(Exprs.sources(b.high()))) {
      add(BinaryOp.GE, c.ordinal(), b.low(), equal, lows, highs);
      add(BinaryOp.LE, c.ordinal(), b.high(), equal, lows, highs);
    }
  }

  static BinaryOp flip(BinaryOp op) {
    return switch (op) {
      case LT -> BinaryOp.GT;
      case LE -> BinaryOp.GE;
      case GT -> BinaryOp.LT;
      case GE -> BinaryOp.LE;
      default -> op;
    };
  }

  private static void add(
      BinaryOp op,
      int column,
      BoundExpr value,
      Map<Integer, BoundExpr> equal,
      Map<Integer, Limit> lows,
      Map<Integer, Limit> highs) {
    switch (op) {
      case EQ -> equal.putIfAbsent(column, value);
      case GT -> lows.putIfAbsent(column, new Limit(value, false));
      case GE -> lows.putIfAbsent(column, new Limit(value, true));
      case LT -> highs.putIfAbsent(column, new Limit(value, false));
      case LE -> highs.putIfAbsent(column, new Limit(value, true));
      default -> throw new IllegalStateException("not a comparison: " + op);
    }
  }

  private static java.util.Optional<Access> build(
      TableInfo table,
      IndexInfo index,
      List<Integer> columns,
      boolean unique,
      int source,
      Map<Integer, BoundExpr> equal,
      Map<Integer, Limit> lows,
      Map<Integer, Limit> highs,
      Set<Integer> available,
      Estimator estimator) {
    List<Integer> eqColumns = new ArrayList<>();
    List<BoundExpr> eqValues = new ArrayList<>();
    int next = 0;
    while (next < columns.size() && equal.containsKey(columns.get(next))) {
      eqColumns.add(columns.get(next));
      eqValues.add(equal.get(columns.get(next)));
      next++;
    }
    int rangeColumn = -1;
    Limit low = null;
    Limit high = null;
    if (next < columns.size()) {
      int column = columns.get(next);
      if (lows.containsKey(column) || highs.containsKey(column)) {
        rangeColumn = column;
        low = lows.get(column);
        high = highs.get(column);
      }
    }
    if (eqColumns.isEmpty() && rangeColumn < 0 || !available.isEmpty() && eqColumns.isEmpty()) {
      return java.util.Optional.empty();
    }
    double matched = estimator.rows(source);
    for (int column : eqColumns) {
      matched /= estimator.distinct(source, column);
    }
    if (unique && eqColumns.size() == columns.size()) {
      matched = Math.min(matched, 1);
    }
    if (rangeColumn >= 0) {
      matched *= rangeShare(estimator, source, rangeColumn, low, high);
    }
    matched = Math.max(matched, 0.01);
    double cost = DESCENT + matched * (index == null ? ROW : ROW + FETCH);
    return java.util.Optional.of(
        new Access(
            table,
            index,
            source,
            eqColumns,
            eqValues,
            rangeColumn,
            low == null ? null : low.value(),
            low != null && low.inclusive(),
            high == null ? null : high.value(),
            high != null && high.inclusive(),
            matched,
            cost));
  }

  /**
   * The share of the rows that a range on {@code column} selects: from the histogram when the
   * limits are literals or parameters with values, otherwise the default guess for one or two
   * limits.
   */
  private static double rangeShare(
      Estimator estimator, int source, int column, Limit low, Limit high) {
    Object lowValue = low == null ? null : estimator.constant(low.value());
    Object highValue = high == null ? null : estimator.constant(high.value());
    boolean known =
        (low == null || lowValue != Estimator.UNKNOWN && lowValue != null)
            && (high == null || highValue != Estimator.UNKNOWN && highValue != null);
    if (known) {
      double share =
          estimator.rangeFraction(
              source,
              column,
              lowValue,
              low != null && low.inclusive(),
              highValue,
              high != null && high.inclusive());
      if (share >= 0) {
        return share;
      }
    }
    return Estimator.range((low != null ? 1 : 0) + (high != null ? 1 : 0));
  }
}
