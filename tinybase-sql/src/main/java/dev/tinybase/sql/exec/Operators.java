package dev.tinybase.sql.exec;

import dev.tinybase.sql.ast.Statement.JoinKind;
import dev.tinybase.sql.exec.ExprCompiler.Eval;
import dev.tinybase.storage.btree.BTreeCursor;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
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

  /** Full scan of a table in primary key order. */
  static final class Scan implements Operator {
    private final TableInfo table;
    private BTreeCursor cursor;

    Scan(TableInfo table) {
      this.table = table;
    }

    @Override
    public void open() {
      cursor = table.scan();
    }

    @Override
    public Object[] next() {
      return cursor.next() ? table.decode(cursor.value()) : null;
    }

    @Override
    public void close() {
      cursor = null;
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
        if (Boolean.TRUE.equals(on.eval(joined))) {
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

    private static Object[] concat(Object[] a, Object[] b) {
      Object[] out = Arrays.copyOf(a, a.length + b.length);
      System.arraycopy(b, 0, out, a.length, b.length);
      return out;
    }
  }
}
