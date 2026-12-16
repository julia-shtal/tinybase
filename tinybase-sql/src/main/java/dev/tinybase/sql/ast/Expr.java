package dev.tinybase.sql.ast;

import dev.tinybase.sql.Position;
import java.util.List;

/** A scalar expression. {@link #position()} is where the expression, or its operator, starts. */
public sealed interface Expr {

  Position position();

  record IntLiteral(Position position, long value) implements Expr {}

  record DoubleLiteral(Position position, double value) implements Expr {}

  record StringLiteral(Position position, String value) implements Expr {}

  record BoolLiteral(Position position, boolean value) implements Expr {}

  record NullLiteral(Position position) implements Expr {}

  /** A {@code ?}; {@code index} counts from 0 in order of appearance. */
  record Parameter(Position position, int index) implements Expr {}

  /** A column, optionally qualified by a table name or alias. */
  record ColumnRef(Ident table, Ident column) implements Expr {
    @Override
    public Position position() {
      return table != null ? table.position() : column.position();
    }
  }

  record Unary(Position position, UnaryOp op, Expr operand) implements Expr {}

  record Binary(Position position, BinaryOp op, Expr left, Expr right) implements Expr {}

  record Like(Position position, Expr value, Expr pattern, boolean negated) implements Expr {}

  record InList(Position position, Expr value, List<Expr> items, boolean negated) implements Expr {
    public InList {
      items = List.copyOf(items);
    }
  }

  record Between(Position position, Expr value, Expr low, Expr high, boolean negated)
      implements Expr {}

  record IsNull(Position position, Expr value, boolean negated) implements Expr {}

  /** A function call; {@code star} is {@code COUNT(*)}, in which case {@code args} is empty. */
  record Call(Ident name, List<Expr> args, boolean star, boolean distinct) implements Expr {
    public Call {
      args = List.copyOf(args);
    }

    @Override
    public Position position() {
      return name.position();
    }
  }
}
