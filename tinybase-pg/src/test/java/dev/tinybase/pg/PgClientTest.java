package dev.tinybase.pg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tinybase.api.Database;
import java.net.InetAddress;
import java.nio.file.Path;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The server with a real client: the PostgreSQL JDBC driver, which speaks the extended protocol (or
 * the simple one when asked), with parameters and results in text and in binary format.
 */
@Timeout(60)
class PgClientTest {

  @TempDir Path dir;

  private Database database;
  private PgServer server;

  @BeforeEach
  void start() throws Exception {
    database = Database.open(dir.resolve("client.tbdb"));
    server = PgServer.start(database, InetAddress.getLoopbackAddress(), 0);
  }

  @AfterEach
  void stop() {
    server.close();
    database.close();
  }

  private String url(String options) {
    return "jdbc:postgresql://127.0.0.1:"
        + server.port()
        + "/tiny?user=tester&socketTimeout=15&connectTimeout=15"
        + options;
  }

  private Connection connect() throws SQLException {
    return DriverManager.getConnection(url(""));
  }

  private static void run(Connection c, String sql) throws SQLException {
    try (Statement s = c.createStatement()) {
      s.execute(sql);
    }
  }

  private static List<List<Object>> rows(Connection c, String sql) throws SQLException {
    List<List<Object>> rows = new ArrayList<>();
    try (Statement s = c.createStatement();
        ResultSet rs = s.executeQuery(sql)) {
      int width = rs.getMetaData().getColumnCount();
      while (rs.next()) {
        List<Object> row = new ArrayList<>();
        for (int i = 1; i <= width; i++) {
          row.add(rs.getObject(i));
        }
        rows.add(row);
      }
    }
    return rows;
  }

  @Test
  void aClientCanConnectCreateTablesAndQuery() throws SQLException {
    try (Connection c = connect()) {
      assertThat(c.getMetaData().getDatabaseProductVersion()).startsWith("14");
      run(c, "CREATE TABLE item (id INT PRIMARY KEY, name TEXT, price DOUBLE, ok BOOL)");
      run(c, "INSERT INTO item VALUES (1, 'pen', 1.5, TRUE), (2, NULL, NULL, FALSE)");
      assertThat(rows(c, "SELECT id, name, price, ok FROM item ORDER BY id"))
          .containsExactly(
              List.of(1L, "pen", 1.5, true), java.util.Arrays.asList(2L, null, null, false));
    }
  }

  @Test
  void resultMetaDataShowsPostgresTypes() throws SQLException {
    try (Connection c = connect()) {
      run(c, "CREATE TABLE t (i INT, d DOUBLE, s TEXT, b BOOL)");
      try (Statement s = c.createStatement();
          ResultSet rs = s.executeQuery("SELECT i, d AS dd, s, b FROM t")) {
        ResultSetMetaData md = rs.getMetaData();
        assertThat(md.getColumnCount()).isEqualTo(4);
        assertThat(md.getColumnLabel(2)).isEqualTo("dd");
        assertThat(md.getColumnTypeName(1)).isEqualTo("int8");
        assertThat(md.getColumnTypeName(2)).isEqualTo("float8");
        assertThat(md.getColumnTypeName(3)).isEqualTo("text");
        assertThat(md.getColumnTypeName(4)).isEqualTo("bool");
        assertThat(rs.next()).isFalse();
      }
    }
  }

  @Test
  void preparedStatementsBindEveryTypeInBothDirections() throws SQLException {
    try (Connection c = connect()) {
      run(c, "CREATE TABLE t (id INT PRIMARY KEY, n INT, d DOUBLE, s TEXT, b BOOL)");
      try (PreparedStatement insert = c.prepareStatement("INSERT INTO t VALUES (?, ?, ?, ?, ?)")) {
        insert.setLong(1, 1);
        insert.setInt(2, 42);
        insert.setDouble(3, 2.5);
        insert.setString(4, "héllo wörld");
        insert.setBoolean(5, true);
        assertThat(insert.executeUpdate()).isEqualTo(1);

        insert.setInt(1, 2);
        insert.setNull(2, java.sql.Types.INTEGER);
        insert.setNull(3, java.sql.Types.DOUBLE);
        insert.setNull(4, java.sql.Types.VARCHAR);
        insert.setNull(5, java.sql.Types.BOOLEAN);
        assertThat(insert.executeUpdate()).isEqualTo(1);

        insert.setInt(1, 3);
        insert.setShort(2, (short) -7);
        insert.setFloat(3, 0.25f);
        insert.setString(4, "");
        insert.setBoolean(5, false);
        assertThat(insert.executeUpdate()).isEqualTo(1);
      }
      try (PreparedStatement find = c.prepareStatement("SELECT n, d, s, b FROM t WHERE id = ?")) {
        find.setInt(1, 1);
        try (ResultSet rs = find.executeQuery()) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getInt(1)).isEqualTo(42);
          assertThat(rs.getDouble(2)).isEqualTo(2.5);
          assertThat(rs.getString(3)).isEqualTo("héllo wörld");
          assertThat(rs.getBoolean(4)).isTrue();
        }
        find.setInt(1, 2);
        try (ResultSet rs = find.executeQuery()) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getObject(1)).isNull();
          assertThat(rs.getString(3)).isNull();
          assertThat(rs.wasNull()).isTrue();
        }
        find.setInt(1, 3);
        try (ResultSet rs = find.executeQuery()) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getInt(1)).isEqualTo(-7);
          assertThat(rs.getDouble(2)).isEqualTo(0.25);
          assertThat(rs.getString(3)).isEmpty();
          assertThat(rs.getBoolean(4)).isFalse();
        }
      }
    }
  }

  @Test
  void parametersInLimitsExpressionsAndInListsWork() throws SQLException {
    try (Connection c = connect()) {
      run(c, "CREATE TABLE t (a INT)");
      run(c, "INSERT INTO t VALUES (1), (2), (3), (4), (5)");
      try (PreparedStatement ps =
          c.prepareStatement(
              "SELECT a FROM t WHERE a + ? > ? AND a IN (?, ?, ?) ORDER BY a LIMIT ?")) {
        ps.setInt(1, 1);
        ps.setInt(2, 2);
        ps.setInt(3, 1);
        ps.setInt(4, 3);
        ps.setInt(5, 5);
        ps.setInt(6, 2);
        try (ResultSet rs = ps.executeQuery()) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getInt(1)).isEqualTo(3);
          assertThat(rs.next()).isTrue();
          assertThat(rs.getInt(1)).isEqualTo(5);
          assertThat(rs.next()).isFalse();
        }
      }
    }
  }

  @Test
  void binaryTransferGivesTheSameAnswersAsText() throws SQLException {
    // prepareThreshold=1 makes the driver use named server-side statements and binary results
    try (Connection c =
        DriverManager.getConnection(url("&prepareThreshold=1&binaryTransfer=true"))) {
      run(c, "CREATE TABLE t (id INT PRIMARY KEY, d DOUBLE, s TEXT, b BOOL)");
      try (PreparedStatement insert = c.prepareStatement("INSERT INTO t VALUES (?, ?, ?, ?)");
          PreparedStatement select =
              c.prepareStatement("SELECT id, d, s, b FROM t WHERE id >= ? ORDER BY id")) {
        for (int i = 1; i <= 20; i++) {
          insert.setInt(1, i);
          insert.setDouble(2, i / 4.0);
          insert.setString(3, "row " + i);
          insert.setBoolean(4, i % 2 == 0);
          insert.executeUpdate();
        }
        for (int round = 0; round < 4; round++) {
          select.setInt(1, 18);
          try (ResultSet rs = select.executeQuery()) {
            for (int id = 18; id <= 20; id++) {
              assertThat(rs.next()).isTrue();
              assertThat(rs.getLong(1)).isEqualTo(id);
              assertThat(rs.getDouble(2)).isEqualTo(id / 4.0);
              assertThat(rs.getString(3)).isEqualTo("row " + id);
              assertThat(rs.getBoolean(4)).isEqualTo(id % 2 == 0);
            }
            assertThat(rs.next()).isFalse();
          }
        }
      }
    }
  }

  @Test
  void theSimpleProtocolRunsScriptsAndEveryResult() throws SQLException {
    try (Connection c = DriverManager.getConnection(url("&preferQueryMode=simple"))) {
      try (Statement s = c.createStatement()) {
        assertThat(
                s.execute(
                    "CREATE TABLE t (a INT); INSERT INTO t VALUES (1), (2); SELECT a FROM t ORDER BY a"))
            .isFalse();
        assertThat(s.getUpdateCount()).isZero();
        assertThat(s.getMoreResults()).isFalse();
        assertThat(s.getUpdateCount()).isEqualTo(2);
        assertThat(s.getMoreResults()).isTrue();
        try (ResultSet rs = s.getResultSet()) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getInt(1)).isEqualTo(1);
          assertThat(rs.next()).isTrue();
          assertThat(rs.getInt(1)).isEqualTo(2);
        }
      }
    }
  }

  @Test
  void batchesRunAsOneRoundTripAndReportFailures() throws SQLException {
    try (Connection c = connect()) {
      run(c, "CREATE TABLE t (id INT PRIMARY KEY)");
      try (PreparedStatement ps = c.prepareStatement("INSERT INTO t VALUES (?)")) {
        for (int i = 1; i <= 5; i++) {
          ps.setInt(1, i);
          ps.addBatch();
        }
        assertThat(ps.executeBatch()).containsExactly(1, 1, 1, 1, 1);
        ps.setInt(1, 5);
        ps.addBatch();
        assertThatThrownBy(ps::executeBatch).isInstanceOf(BatchUpdateException.class);
      }
      assertThat(rows(c, "SELECT COUNT(*) FROM t")).containsExactly(List.of(5L));
    }
  }

  @Test
  void transactionsCommitAndRollback() throws SQLException {
    try (Connection c = connect()) {
      run(c, "CREATE TABLE t (a INT)");
      c.setAutoCommit(false);
      run(c, "INSERT INTO t VALUES (1)");
      c.rollback();
      assertThat(rows(c, "SELECT a FROM t")).isEmpty();
      run(c, "INSERT INTO t VALUES (2)");
      c.commit();
      run(c, "INSERT INTO t VALUES (3)");
      c.rollback();
      assertThat(rows(c, "SELECT a FROM t")).containsExactly(List.of(2L));
      c.commit();
    }
  }

  @Test
  void errorsCarryTheStateAndLeaveTheConnectionUsable() throws SQLException {
    try (Connection c = connect()) {
      run(c, "CREATE TABLE t (id INT PRIMARY KEY)");
      run(c, "INSERT INTO t VALUES (1)");
      assertThatThrownBy(() -> run(c, "INSERT INTO t VALUES (1)"))
          .isInstanceOfSatisfying(
              SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("23000"));
      assertThatThrownBy(() -> run(c, "SELEC 1"))
          .isInstanceOfSatisfying(
              SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42601"));
      assertThatThrownBy(() -> rows(c, "SELECT * FROM nope"))
          .isInstanceOf(SQLException.class)
          .hasMessageContaining("nope");
      assertThat(rows(c, "SELECT COUNT(*) FROM t")).containsExactly(List.of(1L));
    }
  }

  @Test
  void aFetchSizeReadsLargeResultsThroughSuspendedPortals() throws SQLException {
    try (Connection c = connect()) {
      run(c, "CREATE TABLE t (a INT)");
      c.setAutoCommit(false);
      try (PreparedStatement insert = c.prepareStatement("INSERT INTO t VALUES (?)")) {
        for (int i = 1; i <= 25; i++) {
          insert.setInt(1, i);
          insert.addBatch();
        }
        insert.executeBatch();
      }
      try (Statement s = c.createStatement()) {
        s.setFetchSize(7);
        try (ResultSet rs = s.executeQuery("SELECT a FROM t ORDER BY a")) {
          for (int i = 1; i <= 25; i++) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(i);
          }
          assertThat(rs.next()).isFalse();
        }
      }
      c.commit();
    }
  }

  @Test
  void manyClientsWorkAtTheSameTime() throws Exception {
    try (Connection setup = connect()) {
      run(setup, "CREATE TABLE t (id INT PRIMARY KEY, who INT)");
    }
    try (ExecutorService pool = Executors.newFixedThreadPool(6)) {
      List<Future<?>> done = new ArrayList<>();
      for (int w = 0; w < 6; w++) {
        int who = w;
        done.add(
            pool.submit(
                () -> {
                  try (Connection c = connect();
                      PreparedStatement ps = c.prepareStatement("INSERT INTO t VALUES (?, ?)")) {
                    for (int i = 0; i < 30; i++) {
                      ps.setInt(1, who * 1000 + i);
                      ps.setInt(2, who);
                      ps.executeUpdate();
                    }
                  }
                  return null;
                }));
      }
      for (Future<?> f : done) {
        f.get(60, TimeUnit.SECONDS);
      }
    }
    try (Connection c = connect()) {
      assertThat(rows(c, "SELECT COUNT(*), COUNT(DISTINCT who) FROM t"))
          .containsExactly(List.of(180L, 6L));
    }
  }

  @Test
  void anOpenTransactionBlocksWritersOfOtherConnectionsUntilItEnds() throws Exception {
    try (Connection a = connect();
        Connection b = connect();
        ExecutorService other = Executors.newSingleThreadExecutor()) {
      run(a, "CREATE TABLE t (a INT)");
      a.setAutoCommit(false);
      run(a, "INSERT INTO t VALUES (1)");
      Future<?> pending =
          other.submit(
              () -> {
                run(b, "INSERT INTO t VALUES (2)");
                return null;
              });
      Thread.sleep(300);
      assertThat(pending.isDone()).isFalse();
      a.commit();
      pending.get(10, TimeUnit.SECONDS);
      assertThat(rows(b, "SELECT a FROM t ORDER BY a")).containsExactly(List.of(1L), List.of(2L));
    }
  }

  @Test
  void dataWrittenThroughTheServerIsInTheDatabase() throws SQLException {
    try (Connection c = connect()) {
      run(c, "CREATE TABLE t (a INT)");
      run(c, "INSERT INTO t VALUES (9)");
    }
    assertThat(database.execute("SELECT a FROM t").rows().get(0)[0]).isEqualTo(9L);
  }
}
