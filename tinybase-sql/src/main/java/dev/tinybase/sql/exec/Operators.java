package dev.tinybase.sql.exec;

import dev.tinybase.sql.ast.Statement.JoinKind;
import dev.tinybase.sql.exec.ExprCompiler.Eval;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The simple operators: scan, filter, project, distinct, limit and nested-loop join. */
final class Operators {

  private Operators() {}

  /** Produces exactly one empty row; the input of a SELECT without FROM. */
  static final class SingleRow implements Operator {
    private boolean done;

    @Override
    public void open() {
      done = false;
    }

    @Override
    public Object[] next() {
      if (done) {
        return null;
      }
      done = true;
      return new Object[0];
    }

    @Override
    public void close() {}
  }

  /** Reads the rows of an {@link Access}; the value expressions of the access read no columns. */
  static final class AccessScan implements Operator {
    private final Access.Prepared access;
    private Access.RowCursor cursor;

    AccessScan(Access.Prepared access) {
      this.access = access;
    }

    @Override
    public void open() {
      cursor = access.open(new Object[0]);
    }

    @Override
    public Object[] next() {
      return cursor.next();
    }

    @Override
    public void close() {
      cursor = null;
    }
  }

  /**
   * Inner or left join that looks the right table up in an index once per left row. The index
   * access reads its key values from the left row; {@code residual} is evaluated on the joined row
   * (null means true).
   */
  static final class IndexNestedLoopJoin implements Operator {
    private final Operator left;
    private final Access.Prepared inner;
    private final JoinKind kind;
    private final Eval residual;
    private final int rightWidth;
    private Object[] current;
    private Access.RowCursor cursor;
    private boolean matched;

    IndexNestedLoopJoin(
        Operator left, Access.Prepared inner, JoinKind kind, Eval residual, int rightWidth) {
      this.left = left;
      this.inner = inner;
      this.kind = kind;
      this.residual = residual;
      this.rightWidth = rightWidth;
    }

    @Override
    public void open() {
      left.open();
      current = null;
    }

    @Override
    public Object[] next() {
      while (true) {
        if (current == null) {
          current = left.next();
          if (current == null) {
            return null;
          }
          matched = false;
          cursor = inner.open(current);
        }
        Object[] candidate = cursor.next();
        if (candidate == null) {
          Object[] unmatched = current;
          current = null;
          cursor = null;
          if (kind == JoinKind.LEFT && !matched) {
            return NestedLoopJoin.concat(unmatched, new Object[rightWidth]);
          }
          continue;
        }
        Object[] joined = NestedLoopJoin.concat(current, candidate);
        if (residual == null || Boolean.TRUE.equals(residual.eval(joined))) {
          matched = true;
          return joined;
        }
      }
    }

    @Override
    public void close() {
      current = null;
      cursor = null;
      left.close();
    }
  }

  /** Passes rows for which the predicate is true; false and NULL are dropped. */
  static final class Filter implements Operator {
    private final Operator input;
    private final Eval predicate;

    Filter(Operator input, Eval predicate) {
      this.input = input;
      this.predicate = predicate;
    }

    @Override
    public void open() {
      input.open();
    }

    @Override
    public Object[] next() {
      Object[] row;
      while ((row = input.next()) != null) {
        if (Boolean.TRUE.equals(predicate.eval(row))) {
          return row;
        }
      }
      return null;
    }

    @Override
    public void close() {
      input.close();
    }
  }

  /** Computes one output column per evaluator. */
  static final class Project implements Operator {
    private final Operator input;
    private final List<Eval> columns;

    Project(Operator input, List<Eval> columns) {
      this.input = input;
      this.columns = columns;
    }

    @Override
    public void open() {
      input.open();
    }

    @Override
    public Object[] next() {
      Object[] row = input.next();
      if (row == null) {
        return null;
      }
      Object[] out = new Object[columns.size()];
      for (int i = 0; i < out.length; i++) {
        out[i] = columns.get(i).eval(row);
      }
      return out;
    }

    @Override
    public void close() {
      input.close();
    }
  }

  /** Drops rows whose first {@code width} columns were seen before; keeps the first of each. */
  static final class Distinct implements Operator {
    private final Operator input;
    private final int width;
    private Set<List<Object>> seen;

    Distinct(Operator input, int width) {
      this.input = input;
      this.width = width;
    }

    @Override
    public void open() {
      input.open();
      seen = new HashSet<>();
    }

    @Override
    public Object[] next() {
      Object[] row;
      while ((row = input.next()) != null) {
        if (seen.add(Arrays.asList(Arrays.copyOf(row, width)))) {
          return row;
        }
      }
      return null;
    }

    @Override
    public void close() {
      input.close();
      seen = null;
    }
  }

  /** Skips {@code offset} rows, then returns at most {@code limit} rows (negative: all). */
  static final class Limit implements Operator {
    private final Operator input;
    private final long limit;
    private final long offset;
    private long skipped;
    private long returned;

    Limit(Operator input, long limit, long offset) {
      this.input = input;
      this.limit = limit;
      this.offset = offset;
    }

    @Override
    public void open() {
      input.open();
      skipped = 0;
      returned = 0;
    }

    @Override
    public Object[] next() {
      if (limit >= 0 && returned >= limit) {
        return null;
      }
      while (skipped < offset) {
        if (input.next() == null) {
          return null;
        }
        skipped++;
      }
      Object[] row = input.next();
      if (row != null) {
        returned++;
      }
      return row;
    }

    @Override
    public void close() {
      input.close();
    }
  }

  /**
   * Inner or left join by nested loops: for every left row the right input is scanned again, so
   * memory stays constant. The output row is the left row followed by the right row (NULLs when a
   * left row has no match).
   */
  static final class NestedLoopJoin implements Operator {
    private final Operator left;
    private final Operator right;
    private final JoinKind kind;
    private final Eval on;
    private final int rightWidth;
    private Object[] current;
    private boolean matched;

    NestedLoopJoin(Operator left, Operator right, JoinKind kind, Eval on, int rightWidth) {
      this.left = left;
      this.right = right;
      this.kind = kind;
      this.on = on;
      this.rightWidth = rightWidth;
    }

    @Override
    public void open() {
      left.open();
      current = null;
    }

    @Override
    public Object[] next() {
      while (true) {
        if (current == null) {
          current = left.next();
          if (current == null) {
            return null;
          }
          matched = false;
          right.open();
        }
        Object[] candidate = right.next();
        if (candidate == null) {
          right.close();
          Object[] unmatched = current;
          current = null;
          if (kind == JoinKind.LEFT && !matched) {
            return concat(unmatched, new Object[rightWidth]);
          }
          continue;
        }
        Object[] joined = concat(current, candidate);
        if (on == null || Boolean.TRUE.equals(on.eval(joined))) {
          matched = true;
          return joined;
        }
      }
    }

    @Override
    public void close() {
      if (current != null) {
        right.close();
        current = null;
      }
      left.close();
    }

    static Object[] concat(Object[] a, Object[] b) {
      Object[] out = Arrays.copyOf(a, a.length + b.length);
      System.arraycopy(b, 0, out, a.length, b.length);
      return out;
    }
  }

  /**
   * Joins by hashing the right input once and probing the table with the key of every left row.
   * Rows whose key contains NULL never match, as with {@code =}. The whole right input is held in
   * memory.
   */
  static final class HashJoin implements Operator {
    private final Operator left;
    private final Operator right;
    private final JoinKind kind;
    private final List<Eval> leftKeys;
    private final List<Eval> rightKeys;
    private final Eval residual;
    private final int rightWidth;
    private Map<List<Object>, List<Object[]>> table;
    private Object[] current;
    private List<Object[]> candidates = List.of();
    private int position;
    private boolean matched;

    HashJoin(
        Operator left,
        Operator right,
        JoinKind kind,
        List<Eval> leftKeys,
        List<Eval> rightKeys,
        Eval residual,
        int rightWidth) {
      this.left = left;
      this.right = right;
      this.kind = kind;
      this.leftKeys = leftKeys;
      this.rightKeys = rightKeys;
      this.residual = residual;
      this.rightWidth = rightWidth;
    }

    @Override
    public void open() {
      table = new HashMap<>();
      right.open();
      try {
        Object[] row;
        while ((row = right.next()) != null) {
          List<Object> key = key(rightKeys, row);
          if (key != null) {
            table.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
          }
        }
      } finally {
        right.close();
      }
      left.open();
      current = null;
    }

    @Override
    public Object[] next() {
      while (true) {
        if (current == null) {
          current = left.next();
          if (current == null) {
            return null;
          }
          matched = false;
          position = 0;
          List<Object> key = key(leftKeys, current);
          candidates = key == null ? List.of() : table.getOrDefault(key, List.of());
        }
        while (position < candidates.size()) {
          Object[] joined = NestedLoopJoin.concat(current, candidates.get(position++));
          if (residual == null || Boolean.TRUE.equals(residual.eval(joined))) {
            matched = true;
            return joined;
          }
        }
        Object[] unmatched = current;
        current = null;
        candidates = List.of();
        if (kind == JoinKind.LEFT && !matched) {
          return NestedLoopJoin.concat(unmatched, new Object[rightWidth]);
        }
      }
    }

    @Override
    public void close() {
      current = null;
      candidates = List.of();
      table = null;
      left.close();
    }

    /** The values of the key expressions for a row, or null if one of them is NULL. */
    private static List<Object> key(List<Eval> keys, Object[] row) {
      Object[] values = new Object[keys.size()];
      for (int i = 0; i < values.length; i++) {
        values[i] = keys.get(i).eval(row);
        if (values[i] == null) {
          return null;
        }
      }
      return Arrays.asList(values);
    }
  }
}
