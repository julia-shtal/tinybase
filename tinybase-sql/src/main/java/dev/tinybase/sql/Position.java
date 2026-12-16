package dev.tinybase.sql;

/** A place in the SQL text; lines and columns count from 1. */
public record Position(int line, int column) implements java.io.Serializable {

  @Override
  public String toString() {
    return line + ":" + column;
  }
}
