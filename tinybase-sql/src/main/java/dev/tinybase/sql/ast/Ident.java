package dev.tinybase.sql.ast;

import dev.tinybase.sql.Position;

/** A name in the statement, folded to lower case, with the place it was written. */
public record Ident(String name, Position position) {

  @Override
  public String toString() {
    return name;
  }
}
