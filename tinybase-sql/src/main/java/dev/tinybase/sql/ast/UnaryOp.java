package dev.tinybase.sql.ast;

public enum UnaryOp {
  NEG("-"),
  NOT("NOT");

  private final String symbol;

  UnaryOp(String symbol) {
    this.symbol = symbol;
  }

  public String symbol() {
    return symbol;
  }
}
