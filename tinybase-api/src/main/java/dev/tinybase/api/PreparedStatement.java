package dev.tinybase.api;

import dev.tinybase.sql.ast.Statement;
import dev.tinybase.sql.exec.Engine;
import dev.tinybase.sql.exec.Result;
import dev.tinybase.sql.parser.Parser;

/**
 * A statement parsed once and run many times with different {@code ?} values. Names are resolved
 * and the plan is chosen on every run, so it sees tables and indexes created or dropped after it
 * was prepared, and it can be shared between threads.
 */
public final class PreparedStatement {

  private final Engine engine;
  private final String sql;
  private final Statement statement;

  PreparedStatement(Engine engine, String sql) {
    this.engine = engine;
    this.sql = sql;
    this.statement = Parser.parse(sql);
  }

  /** Runs the statement with {@code params} filling the {@code ?} marks in order. */
  public Result execute(Object... params) {
    return engine.execute(statement, params);
  }

  public String sql() {
    return sql;
  }

  @Override
  public String toString() {
    return sql;
  }
}
