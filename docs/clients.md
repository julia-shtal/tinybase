# JDBC and PostgreSQL clients

## Use it through JDBC
`tinybase-jdbc` is a JDBC driver on top of the embedded API. `./mvnw package -DskipTests` also builds `tinybase-jdbc/target/tinybase-jdbc-all.jar`, one jar with the engine inside, for tools that ask for a driver jar (class `dev.tinybase.jdbc.TinyDriver`, URL `jdbc:tinybase:<file>`).

```java
try (Connection c = DriverManager.getConnection("jdbc:tinybase:shop.tbdb")) {
  try (Statement s = c.createStatement()) {
    s.execute("CREATE TABLE item (id INT PRIMARY KEY, name TEXT NOT NULL, price DOUBLE)");
  }
  c.setAutoCommit(false);
  try (PreparedStatement insert = c.prepareStatement("INSERT INTO item VALUES (?, ?, ?)")) {
    insert.setInt(1, 1); insert.setString(2, "pen"); insert.setDouble(3, 1.5);
    insert.addBatch();
    insert.setInt(1, 2); insert.setString(2, "ink"); insert.setDouble(3, 7.25);
    insert.addBatch();
    insert.executeBatch();
  }
  c.commit();
  try (PreparedStatement q = c.prepareStatement("SELECT name FROM item WHERE price > ?")) {
    q.setDouble(1, 2.0);
    try (ResultSet rs = q.executeQuery()) {
      while (rs.next()) System.out.println(rs.getString(1));
    }
  }
}
```

What the driver does and does not do:
- Types map as `INT` to `BIGINT`, `DOUBLE`, `TEXT` to `VARCHAR` and `BOOL` to `BOOLEAN`. Result column types are known even when a query returns no rows. There is no decimal, date or binary type, so those setters and getters are missing (`BigDecimal` is converted to and from `DOUBLE`).
- Result sets are held in memory and may be forward-only or scroll-insensitive, never updatable. Generated keys, savepoints, stored procedures and isolation levels other than `READ COMMITTED` (the default) and `SERIALIZABLE` are not supported and fail with `SQLFeatureNotSupportedException`.
- Errors carry an SQLSTATE: `42000` for syntax errors and unknown names, `23000` for constraint violations, `HY000` for other statement errors.
- Connections to one file in the same JVM share one open database. After `setAutoCommit(false)` a transaction holds the engine's single writer role until `commit()` or `rollback()`, so other connections that write wait. Queries on other connections do not wait: each runs on a snapshot of the last commit and does not see the open transaction's changes. Each statement takes its own snapshot (`READ COMMITTED`).
- `DatabaseMetaData` answers `getTables`, `getColumns`, `getPrimaryKeys`, `getIndexInfo` and the product and capability questions that tools ask.
## Connect with psql or another PostgreSQL client
`tinybase-pg` is a server for the PostgreSQL wire protocol (version 3), so existing PostgreSQL clients can talk to a TinyBase file. `./mvnw package -DskipTests` builds `tinybase-pg/target/tinybase-server.jar`.

```bash
java -jar tinybase-pg/target/tinybase-server.jar shop.tbdb --port 5433
psql -h 127.0.0.1 -p 5433 -U any any
```

```
any=> CREATE TABLE item (id INT PRIMARY KEY, name TEXT);
CREATE TABLE
any=> INSERT INTO item VALUES (1, 'pen');
INSERT 0 1
any=> SELECT * FROM item;
```

The server is embeddable too: `PgServer.start(database, InetAddress.getLoopbackAddress(), 0)` serves an open `Database` and `port()` tells where.

What it covers and what it does not:
- **Protocol:** startup, the simple query protocol and the extended one (Parse, Bind, Describe, Execute, Close, Sync, Flush, with portals that suspend after a row limit), parameters `$1`, `$2`, ... in any order, and text and binary formats for `int2/4/8`, `float4/8`, `bool` and text. Errors carry a SQLSTATE and a transaction block reports its state in ReadyForQuery.
- **Tested with** the PostgreSQL JDBC driver 42.7.5 (simple and extended mode, binary transfer, batches, fetch size, transactions, six concurrent connections) and with hand-written protocol messages, including malformed ones. `psql` 18.1 was run by hand on 2026-12-20: `-c` and `-f` scripts, interactive-style input from a pipe, `CREATE`, `INSERT`, `SELECT`, `BEGIN`/`ROLLBACK`, `\x`, error messages and `\bind` all work. `\dt` fails (no `pg_catalog`, see below).
- **No security:** any user name is accepted, there is no password check and no TLS. The server listens on 127.0.0.1 unless `--host` says otherwise; do not expose it to a network you do not trust.
- **No `pg_catalog`:** `psql` meta commands such as `\d` and `\dt` query PostgreSQL's system tables and fail; use `SELECT` on your own tables. The shell's `.tables` and `.schema` have no equivalent here. `SET` and `RESET` are accepted and ignored; `::` casts, `SHOW` and `COPY` are not supported.
- **Types:** `INT` is `int8`, `DOUBLE` is `float8`, `TEXT` is `text`, `BOOL` is `bool`. A parameter whose type the client leaves open is a string, so `WHERE id = $1` needs the client to say `int` (drivers do; `psql`'s `\bind` does not).
- **Transactions:** each connection has a thread and `BEGIN` to `COMMIT` runs on it. As everywhere in TinyBase an open transaction holds the single writer role, so other sessions that write wait until it ends; their queries read the last commit and do not wait. A failed statement inside a transaction does not abort it (PostgreSQL would); the status stays `T`. `BEGIN READ ONLY` gives a read-only transaction one snapshot for all its statements without taking the writer role; JDBC `setReadOnly(true)` with auto-commit off does the same. Do not leave one open: it keeps old page versions in memory.
