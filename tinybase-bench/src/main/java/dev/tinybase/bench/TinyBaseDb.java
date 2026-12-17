package dev.tinybase.bench;

import dev.tinybase.api.Database;
import dev.tinybase.api.PreparedStatement;
import dev.tinybase.sql.exec.Result;
import java.nio.file.Path;

/** TinyBase through its embedded API. */
final class TinyBaseDb implements Db {

  private final Database db;

  TinyBaseDb(Path file) {
    this.db = Database.open(file);
  }

  @Override
  public void execute(String sql) {
    db.execute(sql);
  }

  @Override
  public Prepared prepare(String sql) {
    PreparedStatement statement = db.prepare(sql);
    return params -> {
      Result r = statement.execute(params);
      if (r.columns().isEmpty()) {
        return r.affected();
      }
      long sum = 0;
      for (Object[] row : r.rows()) {
        for (Object cell : row) {
          sum += Db.number(cell);
        }
      }
      return sum;
    };
  }

  @Override
  public void begin() {
    db.execute("BEGIN");
  }

  @Override
  public void commit() {
    db.execute("COMMIT");
  }

  @Override
  public void close() {
    db.close();
  }
}
