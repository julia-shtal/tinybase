package dev.tinybase.sql.exec;

import dev.tinybase.sql.ast.BinaryOp;
import dev.tinybase.sql.bind.BoundExpr;
import java.util.List;
import java.util.Map;

/**
 * Turns bound expressions into evaluators over one row. Evaluation follows SQL: NULL propagates
 * through arithmetic and comparison, AND/OR use three-valued logic, and division or remainder by
 * zero gives NULL. Parameters are fixed at compile time.
 *
 * <p>Expressions are looked up in {@code slots} first: after grouping, a group key or an aggregate
 * is a column of the aggregated row rather than something to recompute.
 */
final class ExprCompiler {

  /** Computes a value from the current row. */
  interface Eval {
    Object eval(Object[] row);
  }

  /** Where the columns and precomputed expressions of a row are; compiled once params are known. */
  record Layout(int[] sourceOffsets, Map<BoundExpr, Integer> slots) {
    ExprCompiler compiler(Object[] params) {
      return new ExprCompiler(sourceOffsets, slots, params);
    }
  }

  private final int[] sourceOffsets;
  private final Map<BoundExpr, Integer> slots;
  private final Object[] params;

  /**
   * @param sourceOffsets position of the first column of each FROM source in the row
   * @param slots expressions that are already computed, with their position in the row
   * @param params values of the {@code ?} parameters
   */
  ExprCompiler(int[] sourceOffsets, Map<BoundExpr, Integer> slots, Object[] params) {
    this.sourceOffsets = sourceOffsets;
    this.slots = slots;
    this.params = params;
  }

  Eval compile(BoundExpr expr) {
    Integer slot = slots.get(expr);
    if (slot != null) {
      int at = slot;
      return row -> row[at];
    }
    return switch (expr) {
      case BoundExpr.Literal e -> {
        Object value = e.value();
        yield row -> value;
      }
      case BoundExpr.Param e -> {
        if (e.index() >= params.length) {
          throw new SqlExecutionException(
              "parameter ?" + (e.index() + 1) + " has no value; " + params.length + " given");
        }
        Object value = params[e.index()] == null ? null : Values.normalize(params[e.index()]);
        yield row -> value;
      }
      case BoundExpr.Column e -> {
        int at = sourceOffsets[e.source()] + e.ordinal();
        yield row -> row[at];
      }
      case BoundExpr.Unary e -> unary(e);
      case BoundExpr.Binary e -> binary(e);
      case BoundExpr.Like e -> like(e);
      case BoundExpr.InList e -> inList(e);
      case BoundExpr.Between e -> between(e);
      case BoundExpr.IsNull e -> {
        Eval value = compile(e.value());
        boolean negated = e.negated();
        yield row -> (value.eval(row) == null) != negated;
      }
      case BoundExpr.Aggregate e ->
          throw new SqlExecutionException("aggregate " + e.function() + " is not allowed here");
    };
  }

  private Eval unary(BoundExpr.Unary e) {
    Eval operand = compile(e.operand());
    return switch (e.op()) {
      case NOT ->
          row -> {
            Object v = operand.eval(row);
            return v == null ? null : !(Boolean) v;
          };
      case NEG ->
          row -> {
            Object v = operand.eval(row);
            if (v == null) {
              return null;
            }
            if (v instanceof Long l) {
              return negate(l);
            }
            return Values.noNegativeZero(-(Double) v);
          };
    };
  }

  private static Object negate(long value) {
    if (value == Long.MIN_VALUE) {
      throw new SqlExecutionException("integer overflow");
    }
    return -value;
  }

  private Eval binary(BoundExpr.Binary e) {
    Eval left = compile(e.left());
    Eval right = compile(e.right());
    BinaryOp op = e.op();
    if (op == BinaryOp.AND) {
      return row -> and(left.eval(row), right.eval(row));
    }
    if (op == BinaryOp.OR) {
      return row -> or(left.eval(row), right.eval(row));
    }
    if (op.isComparison()) {
      return row -> {
        Object a = left.eval(row);
        Object b = right.eval(row);
        return a == null || b == null ? null : test(op, Values.compare(a, b));
      };
    }
    return row -> {
      Object a = left.eval(row);
      Object b = right.eval(row);
      return a == null || b == null ? null : arithmetic(op, a, b);
    };
  }

  /** Three-valued AND: false wins over NULL. */
  private static Object and(Object a, Object b) {
    if (Boolean.FALSE.equals(a) || Boolean.FALSE.equals(b)) {
      return false;
    }
    return a == null || b == null ? null : true;
  }

  /** Three-valued OR: true wins over NULL. */
  private static Object or(Object a, Object b) {
    if (Boolean.TRUE.equals(a) || Boolean.TRUE.equals(b)) {
      return true;
    }
    return a == null || b == null ? null : false;
  }

  private static boolean test(BinaryOp op, int order) {
    return switch (op) {
      case EQ -> order == 0;
      case NE -> order != 0;
      case LT -> order < 0;
      case LE -> order <= 0;
      case GT -> order > 0;
      case GE -> order >= 0;
      default -> throw new IllegalStateException("not a comparison: " + op);
    };
  }

  private static Object arithmetic(BinaryOp op, Object a, Object b) {
    if (a instanceof Long x && b instanceof Long y) {
      return switch (op) {
        case ADD -> Math.addExact(x, y);
        case SUB -> Math.subtractExact(x, y);
        case MUL -> Math.multiplyExact(x, y);
        case DIV -> y == 0 ? null : divide(x, y);
        case MOD -> y == 0 ? null : (Object) (y == -1 ? 0L : x % y);
        default -> throw new IllegalStateException("not arithmetic: " + op);
      };
    }
    double x = ((Number) a).doubleValue();
    double y = ((Number) b).doubleValue();
    return switch (op) {
      case ADD -> x + y + 0.0;
      case SUB -> x - y + 0.0;
      case MUL -> x * y + 0.0;
      case DIV -> y == 0 ? null : (Object) (x / y + 0.0);
      case MOD -> {
        long divisor = (long) y;
        yield divisor == 0 ? null : (Object) (double) ((long) x % divisor);
      }
      default -> throw new IllegalStateException("not arithmetic: " + op);
    };
  }

  private static Object divide(long x, long y) {
    if (x == Long.MIN_VALUE && y == -1) {
      throw new SqlExecutionException("integer overflow");
    }
    return x / y;
  }

  private Eval like(BoundExpr.Like e) {
    Eval value = compile(e.value());
    Eval pattern = compile(e.pattern());
    boolean negated = e.negated();
    return row -> {
      Object v = value.eval(row);
      Object p = pattern.eval(row);
      if (v == null || p == null) {
        return null;
      }
      return Values.like((String) v, (String) p) != negated;
    };
  }

  private Eval inList(BoundExpr.InList e) {
    Eval value = compile(e.value());
    List<Eval> items = e.items().stream().map(this::compile).toList();
    boolean negated = e.negated();
    return row -> {
      Object v = value.eval(row);
      if (v == null) {
        return null;
      }
      boolean sawNull = false;
      for (Eval item : items) {
        Object candidate = item.eval(row);
        if (candidate == null) {
          sawNull = true;
        } else if (Values.compare(v, candidate) == 0) {
          return !negated;
        }
      }
      return sawNull ? null : (Object) negated;
    };
  }

  private Eval between(BoundExpr.Between e) {
    Eval value = compile(e.value());
    Eval low = compile(e.low());
    Eval high = compile(e.high());
    boolean negated = e.negated();
    return row -> {
      Object v = value.eval(row);
      Object lo = low.eval(row);
      Object hi = high.eval(row);
      Object atLeast = v == null || lo == null ? null : (Object) (Values.compare(v, lo) >= 0);
      Object atMost = v == null || hi == null ? null : (Object) (Values.compare(v, hi) <= 0);
      Object inside = and(atLeast, atMost);
      return inside == null ? null : (Object) ((Boolean) inside != negated);
    };
  }
}
