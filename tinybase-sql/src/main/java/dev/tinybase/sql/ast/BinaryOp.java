package dev.tinybase.sql.ast;

/** Infix operators, from loosest to tightest binding within each group. */
public enum BinaryOp {
  OR("OR"),
  AND("AND"),
  EQ("="),
  NE("<>"),
  LT("<"),
  LE("<="),
  GT(">"),
  GE(">="),
  ADD("+"),
  SUB("-"),
  MUL("*"),
  DIV("/"),
  MOD("%");

  private final String symbol;

  BinaryOp(String symbol) {
    this.symbol = symbol;
  }

  public String symbol() {
    return symbol;
  }

  public boolean isComparison() {
    return this == EQ || this == NE || this == LT || this == LE || this == GT || this == GE;
  }

  public boolean isArithmetic() {
    return this == ADD || this == SUB || this == MUL || this == DIV || this == MOD;
  }

  public boolean isLogical() {
    return this == AND || this == OR;
  }
}
