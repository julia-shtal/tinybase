package dev.tinybase.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLSyntaxErrorException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JdbcDriverTest {

  @TempDir Path dir;

  private String url() {
    return "jdbc:tinybase:" + dir.resolve("test.tbdb");
  }

  private Connection connect() throws SQLException {
    return DriverManager.getConnection(url());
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

  // ---- driver and URL ----

  @Test
  void driverManagerFindsTheDriverByUrlAndIgnoresOtherUrls() throws SQLException {
    assertThat(DriverManager.getDriver(url())).isInstanceOf(TinyDriver.class);
    TinyDriver driver = new TinyDriver();
    assertThat(driver.acceptsURL("jdbc:sqlite:x")).isFalse();
    assertThat(driver.acceptsURL(null)).isFalse();
    assertThat(driver.connect("jdbc:sqlite:x", null)).isNull();
    assertThat(driver.getMajorVersion()).isZero();
    assertThat(driver.getMinorVersion()).isEqualTo(1);
    assertThat(driver.jdbcCompliant()).isFalse();
    assertThat(driver.getPropertyInfo(url(), null)).isEmpty();
    assertThatThrownBy(driver::getParentLogger).isInstanceOf(SQLFeatureNotSupportedException.class);
  }

  @Test
  void connectFailsWithConnectionStateForAnEmptyOrUnusablePath() {
    assertThatThrownBy(() -> DriverManager.getConnection("jdbc:tinybase:"))
        .isInstanceOf(SQLException.class)
        .extracting(e -> ((SQLException) e).getSQLState())
        .isEqualTo("08001");
    assertThatThrownBy(
            () -> DriverManager.getConnection("jdbc:tinybase:" + dir.resolve("no/such/dir/db")))
        .isInstanceOf(SQLException.class)
        .hasMessageContaining("cannot open");
  }

  // ---- statements and result sets ----

  @Test
  void createInsertAndQueryReturnTypedValues() throws SQLException {
    try (Connection c = connect();
        Statement s = c.createStatement()) {
      assertThat(s.execute("CREATE TABLE t (id INT PRIMARY KEY, name TEXT, score DOUBLE, ok BOOL)"))
          .isFalse();
      assertThat(s.getUpdateCount()).isZero();
      assertThat(
              s.executeUpdate("INSERT INTO t VALUES (1, 'ann', 1.5, TRUE), (2, NULL, NULL, FALSE)"))
          .isEqualTo(2);
      try (ResultSet rs = s.executeQuery("SELECT id, name, score, ok FROM t ORDER BY id")) {
        assertThat(rs.next()).isTrue();
        assertThat(rs.getLong("id")).isEqualTo(1);
        assertThat(rs.getInt(1)).isEqualTo(1);
        assertThat(rs.getString("NAME")).isEqualTo("ann");
        assertThat(rs.getDouble(3)).isEqualTo(1.5);
        assertThat(rs.getBoolean(4)).isTrue();
        assertThat(rs.wasNull()).isFalse();
        assertThat(rs.getObject(1)).isEqualTo(1L);
        assertThat(rs.getObject(2, String.class)).isEqualTo("ann");
        assertThat(rs.getBigDecimal(3)).isEqualByComparingTo(new BigDecimal("1.5"));

        assertThat(rs.next()).isTrue();
        assertThat(rs.getString(2)).isNull();
        assertThat(rs.wasNull()).isTrue();
        assertThat(rs.getDouble(3)).isZero();
        assertThat(rs.wasNull()).isTrue();
        assertThat(rs.getObject(2, String.class)).isNull();
        assertThat(rs.getBigDecimal("score")).isNull();
        assertThat(rs.getBoolean(4)).isFalse();

        assertThat(rs.next()).isFalse();
        assertThat(rs.next()).isFalse();
        assertThat(rs.getStatement()).isSameAs(s);
        assertThat(rs.getType()).isEqualTo(ResultSet.TYPE_FORWARD_ONLY);
        assertThat(rs.getConcurrency()).isEqualTo(ResultSet.CONCUR_READ_ONLY);
      }
    }
  }

  @Test
  void resultSetMetaDataKnowsColumnTypesEvenWithoutRows() throws SQLException {
    try (Connection c = connect();
        Statement s = c.createStatement()) {
      s.execute("CREATE TABLE t (id INT, name TEXT, score DOUBLE, ok BOOL)");
      try (ResultSet rs = s.executeQuery("SELECT id, name AS label, score, ok FROM t")) {
        ResultSetMetaData md = rs.getMetaData();
        assertThat(md.getColumnCount()).isEqualTo(4);
        assertThat(md.getColumnLabel(2)).isEqualTo("label");
        assertThat(md.getColumnName(2)).isEqualTo("label");
        assertThat(md.getColumnType(1)).isEqualTo(Types.BIGINT);
        assertThat(md.getColumnType(2)).isEqualTo(Types.VARCHAR);
        assertThat(md.getColumnType(3)).isEqualTo(Types.DOUBLE);
        assertThat(md.getColumnType(4)).isEqualTo(Types.BOOLEAN);
        assertThat(md.getColumnTypeName(1)).isEqualTo("BIGINT");
        assertThat(md.getColumnTypeName(2)).isEqualTo("VARCHAR");
        assertThat(md.getColumnClassName(1)).isEqualTo("java.lang.Long");
        assertThat(md.getColumnClassName(3)).isEqualTo("java.lang.Double");
        assertThat(md.getColumnClassName(4)).isEqualTo("java.lang.Boolean");
        assertThat(md.isSigned(1)).isTrue();
        assertThat(md.isSigned(2)).isFalse();
        assertThat(md.isCaseSensitive(2)).isTrue();
        assertThat(md.isNullable(1)).isEqualTo(ResultSetMetaData.columnNullableUnknown);
        assertThat(md.getTableName(1)).isEmpty();
        assertThat(md.isReadOnly(1)).isTrue();
        assertThat(md.getColumnDisplaySize(1)).isPositive();
        assertThatThrownBy(() -> md.getColumnType(5)).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> md.getColumnLabel(0)).isInstanceOf(SQLException.class);
      }
      try (ResultSet rs = s.executeQuery("SELECT NULL")) {
        assertThat(rs.getMetaData().getColumnType(1)).isEqualTo(Types.NULL);
      }
    }
  }

  @Test
  void gettersConvertBetweenTypesAndRejectBadValues() throws SQLException {
    try (Connection c = connect();
        Statement s = c.createStatement()) {
      s.execute("CREATE TABLE t (n INT, d DOUBLE, s TEXT, b BOOL)");
      s.execute("INSERT INTO t VALUES (300, 2.75, '42', TRUE), (1, 1.0, 'x', FALSE)");
      try (ResultSet rs = s.executeQuery("SELECT n, d, s, b FROM t ORDER BY n DESC")) {
        rs.next();
        assertThat(rs.getString(1)).isEqualTo("300");
        assertThat(rs.getString(4)).isEqualTo("true");
        assertThat(rs.getLong(2)).isEqualTo(2);
        assertThat(rs.getInt(3)).isEqualTo(42);
        assertThat(rs.getLong(4)).isEqualTo(1);
        assertThat(rs.getFloat(1)).isEqualTo(300f);
        assertThat(rs.getBoolean(1)).isTrue();
        assertThat(rs.getShort(1)).isEqualTo((short) 300);
        assertThat(rs.getDouble(3)).isEqualTo(42.0);
        assertThat(rs.getObject(1, Integer.class)).isEqualTo(300);
        assertThat(rs.getObject(1, Short.class)).isEqualTo((short) 300);
        assertThat(rs.getObject(2, Float.class)).isEqualTo(2.75f);
        assertThat(rs.getObject(4, Boolean.class)).isTrue();
        assertThat(rs.getObject(1, BigDecimal.class)).isEqualByComparingTo("300");
        assertThat(rs.getObject(1, Object.class)).isEqualTo(300L);
        assertThat(rs.getObject(1, Long.class)).isEqualTo(300L);
        assertThat(rs.getObject(2, Double.class)).isEqualTo(2.75);
        assertThat(rs.getObject(1, String.class)).isEqualTo("300");
        assertThatThrownBy(() -> rs.getByte(1)).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> rs.getObject(1, java.util.Date.class))
            .isInstanceOf(SQLException.class);
        assertThat(rs.getBigDecimal(3)).isEqualByComparingTo("42");

        rs.next();
        assertThatThrownBy(() -> rs.getLong(3)).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> rs.getDouble(3)).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> rs.getBoolean(3)).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> rs.getBigDecimal(3)).isInstanceOf(SQLException.class);
        assertThat(rs.getBoolean(2)).isTrue();
        assertThat(rs.getByte(1)).isEqualTo((byte) 1);
        assertThatThrownBy(() -> rs.getString(9)).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> rs.getString("nope")).isInstanceOf(SQLException.class);
      }
    }
  }

  @Test
  void resultSetRejectsUseBeforeFirstRowAfterCloseAndForScrolling() throws SQLException {
    try (Connection c = connect();
        Statement s = c.createStatement()) {
      s.execute("CREATE TABLE t (a INT)");
      s.execute("INSERT INTO t VALUES (1)");
      ResultSet rs = s.executeQuery("SELECT a FROM t");
      assertThatThrownBy(() -> rs.getInt(1)).isInstanceOf(SQLException.class);
      assertThatThrownBy(rs::previous).isInstanceOf(SQLException.class);
      assertThatThrownBy(rs::first).isInstanceOf(SQLException.class);
      assertThat(rs.isClosed()).isFalse();
      rs.close();
      assertThat(rs.isClosed()).isTrue();
      assertThatThrownBy(rs::next).isInstanceOf(SQLException.class);
      assertThatThrownBy(() -> rs.getInt(1)).isInstanceOf(SQLException.class);
    }
  }

  @Test
  void scrollableResultSetMovesInBothDirections() throws SQLException {
    try (Connection c = connect();
        Statement setup = c.createStatement()) {
      setup.execute("CREATE TABLE t (a INT)");
      setup.execute("INSERT INTO t VALUES (1), (2), (3)");
      try (Statement s =
              c.createStatement(ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.CONCUR_READ_ONLY);
          ResultSet rs = s.executeQuery("SELECT a FROM t ORDER BY a")) {
        assertThat(rs.getType()).isEqualTo(ResultSet.TYPE_SCROLL_INSENSITIVE);
        assertThat(rs.isBeforeFirst()).isTrue();
        assertThat(rs.last()).isTrue();
        assertThat(rs.getInt(1)).isEqualTo(3);
        assertThat(rs.isLast()).isTrue();
        assertThat(rs.getRow()).isEqualTo(3);
        assertThat(rs.previous()).isTrue();
        assertThat(rs.getInt(1)).isEqualTo(2);
        assertThat(rs.first()).isTrue();
        assertThat(rs.isFirst()).isTrue();
        assertThat(rs.relative(2)).isTrue();
        assertThat(rs.getInt(1)).isEqualTo(3);
        assertThat(rs.relative(1)).isFalse();
        assertThat(rs.isAfterLast()).isTrue();
        assertThat(rs.getRow()).isZero();
        assertThat(rs.absolute(2)).isTrue();
        assertThat(rs.getInt(1)).isEqualTo(2);
        assertThat(rs.absolute(-1)).isTrue();
        assertThat(rs.getInt(1)).isEqualTo(3);
        assertThat(rs.absolute(10)).isFalse();
        assertThat(rs.absolute(-10)).isFalse();
        rs.beforeFirst();
        assertThat(rs.next()).isTrue();
        rs.afterLast();
        assertThat(rs.previous()).isTrue();
        assertThat(rs.getInt(1)).isEqualTo(3);
      }
    }
  }

  @Test
  void emptyResultSetHasNoPositionFlags() throws SQLException {
    try (Connection c = connect();
        Statement s =
            c.createStatement(ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.CONCUR_READ_ONLY)) {
      s.execute("CREATE TABLE t (a INT)");
      try (ResultSet rs = s.executeQuery("SELECT a FROM t")) {
        assertThat(rs.isBeforeFirst()).isFalse();
        assertThat(rs.isAfterLast()).isFalse();
        assertThat(rs.isFirst()).isFalse();
        assertThat(rs.isLast()).isFalse();
        assertThat(rs.next()).isFalse();
      }
    }
  }

  @Test
  @SuppressWarnings("try")
  void statementBookkeepingFollowsJdbcRules() throws SQLException {
    try (Connection c = connect();
        Statement s = c.createStatement()) {
      s.execute("CREATE TABLE t (a INT)");
      s.execute("INSERT INTO t VALUES (1), (2), (3)");

      assertThat(s.execute("SELECT a FROM t")).isTrue();
      assertThat(s.getUpdateCount()).isEqualTo(-1);
      assertThat(s.getResultSet()).isNotNull();
      assertThat(s.getMoreResults()).isFalse();
      assertThat(s.getResultSet()).isNull();

      assertThat(s.execute("UPDATE t SET a = a + 10")).isFalse();
      assertThat(s.getUpdateCount()).isEqualTo(3);
      assertThat(s.getLargeUpdateCount()).isEqualTo(3L);
      assertThat(s.getResultSet()).isNull();

      assertThatThrownBy(() -> s.executeQuery("UPDATE t SET a = a"))
          .isInstanceOf(SQLException.class);
      assertThat(rows(c, "SELECT a FROM t")).hasSize(3);
      assertThatThrownBy(() -> s.executeUpdate("SELECT a FROM t")).isInstanceOf(SQLException.class);

      s.setMaxRows(2);
      assertThat(s.getMaxRows()).isEqualTo(2);
      try (ResultSet rs = s.executeQuery("SELECT a FROM t ORDER BY a")) {
        assertThat(rs.next()).isTrue();
        assertThat(rs.next()).isTrue();
        assertThat(rs.next()).isFalse();
      }
      s.setMaxRows(0);
      assertThatThrownBy(() -> s.setMaxRows(-1)).isInstanceOf(SQLException.class);

      s.setFetchSize(10);
      s.setQueryTimeout(5);
      s.setEscapeProcessing(true);
      s.setFetchDirection(ResultSet.FETCH_FORWARD);
      assertThat(s.getFetchSize()).isZero();
      assertThat(s.getQueryTimeout()).isZero();
      assertThat(s.getFetchDirection()).isEqualTo(ResultSet.FETCH_FORWARD);
      assertThat(s.getResultSetType()).isEqualTo(ResultSet.TYPE_FORWARD_ONLY);
      assertThat(s.getResultSetConcurrency()).isEqualTo(ResultSet.CONCUR_READ_ONLY);
      assertThat(s.getResultSetHoldability()).isEqualTo(ResultSet.HOLD_CURSORS_OVER_COMMIT);
      assertThat(s.getConnection()).isSameAs(c);
      assertThat(s.getWarnings() == null).isTrue();
      s.clearWarnings();

      ResultSet open = s.executeQuery("SELECT a FROM t");
      s.close();
      assertThat(open.isClosed()).isTrue();
      assertThat(s.isClosed()).isTrue();
      s.close();
      assertThatThrownBy(() -> s.execute("SELECT 1")).isInstanceOf(SQLException.class);
    }
  }

  @Test
  void explainReturnsThePlanAsRows() throws SQLException {
    try (Connection c = connect()) {
      run(c, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
      List<List<Object>> plan = rows(c, "EXPLAIN SELECT v FROM t WHERE id = 1");
      assertThat(plan).isNotEmpty();
      assertThat(plan.get(0).get(0)).isInstanceOf(String.class);
    }
  }

  // ---- prepared statements ----

  @Test
  void preparedStatementBindsParametersAndCanBeReused() throws SQLException {
    try (Connection c = connect()) {
      run(c, "CREATE TABLE t (id INT PRIMARY KEY, name TEXT, score DOUBLE, ok BOOL)");
      try (PreparedStatement insert = c.prepareStatement("INSERT INTO t VALUES (?, ?, ?, ?)")) {
        insert.setInt(1, 1);
        insert.setString(2, "ann");
        insert.setDouble(3, 1.5);
        insert.setBoolean(4, true);
        assertThat(insert.executeUpdate()).isEqualTo(1);

        insert.setLong(1, 2);
        insert.setNull(2, Types.VARCHAR);
        insert.setBigDecimal(3, new BigDecimal("2.25"));
        insert.setObject(4, Boolean.FALSE);
        assertThat(insert.execute()).isFalse();

        insert.setShort(1, (short) 3);
        insert.setObject(2, 'c');
        insert.setFloat(3, 0.5f);
        insert.setByte(4, (byte) 1);
        assertThatThrownBy(insert::executeUpdate).isInstanceOf(SQLException.class);
        insert.setBoolean(4, false);
        assertThat(insert.executeUpdate()).isEqualTo(1);

        insert.clearParameters();
        assertThatThrownBy(insert::executeUpdate).isInstanceOf(SQLException.class);
      }
      try (PreparedStatement find = c.prepareStatement("SELECT name, score FROM t WHERE id = ?")) {
        find.setObject(1, 2, Types.BIGINT);
        try (ResultSet rs = find.executeQuery()) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getString(1)).isNull();
          assertThat(rs.getDouble(2)).isEqualTo(2.25);
        }
        find.setObject(1, 3, Types.BIGINT, 0);
        try (ResultSet rs = find.executeQuery()) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getString(1)).isEqualTo("c");
        }
        find.setNull(1, Types.BIGINT, "BIGINT");
        try (ResultSet rs = find.executeQuery()) {
          assertThat(rs.next()).isFalse();
        }
        assertThat(find.getMetaData()).isNull();
      }
    }
  }

  @Test
  void preparedStatementChecksParameterNumbersAndTypes() throws SQLException {
    try (Connection c = connect()) {
      run(c, "CREATE TABLE t (a INT, b INT)");
      try (PreparedStatement ps = c.prepareStatement("INSERT INTO t VALUES (?, ?)")) {
        assertThatThrownBy(() -> ps.setInt(0, 1)).isInstanceOf(SQLException.class);
        ps.setInt(2, 1);
        assertThatThrownBy(ps::execute).hasMessageContaining("parameter 1");
        ps.setInt(1, 1);
        assertThatThrownBy(() -> ps.setObject(1, new Object()))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("java.lang.Object");
        ps.setString(2, "text in an INT column");
        assertThatThrownBy(ps::execute).isInstanceOf(SQLException.class);
        ps.setInt(2, 2);
        ps.setObject(1, null);
        assertThat(ps.executeUpdate()).isEqualTo(1);
      }
      try (PreparedStatement ps = c.prepareStatement("SELECT a FROM t")) {
        assertThatThrownBy(() -> ps.execute("SELECT 1")).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> ps.executeQuery("SELECT 1")).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> ps.executeUpdate("SELECT 1")).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> ps.addBatch("SELECT 1")).isInstanceOf(SQLException.class);
        assertThatThrownBy(ps::executeUpdate).isInstanceOf(SQLException.class);
      }
      try (PreparedStatement ps = c.prepareStatement("INSERT INTO t VALUES (1, 1)")) {
        assertThatThrownBy(ps::executeQuery).isInstanceOf(SQLException.class);
      }
    }
  }

  @Test
  void prepareRejectsBadSqlWithASyntaxState() throws SQLException {
    try (Connection c = connect()) {
      assertThatThrownBy(() -> c.prepareStatement("SELEC 1"))
          .isInstanceOf(SQLSyntaxErrorException.class)
          .extracting(e -> ((SQLException) e).getSQLState())
          .isEqualTo("42000");
    }
  }

  @Test
  void batchesRunInOrderAndReportTheFailingStatement() throws SQLException {
    try (Connection c = connect()) {
      run(c, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
      try (PreparedStatement ps = c.prepareStatement("INSERT INTO t VALUES (?, ?)")) {
        for (int i = 1; i <= 3; i++) {
          ps.setInt(1, i);
          ps.setInt(2, i * 10);
          ps.addBatch();
        }
        assertThat(ps.executeBatch()).containsExactly(1, 1, 1);
        assertThat(ps.executeBatch()).isEmpty();

        ps.setInt(1, 4);
        ps.setInt(2, 40);
        ps.addBatch();
        ps.setInt(1, 1);
        ps.setInt(2, 99);
        ps.addBatch();
        ps.setInt(1, 5);
        ps.setInt(2, 50);
        ps.addBatch();
        assertThatThrownBy(ps::executeBatch)
            .isInstanceOfSatisfying(
                BatchUpdateException.class,
                e -> {
                  assertThat(e.getUpdateCounts()).containsExactly(1);
                  assertThat(e.getSQLState()).isEqualTo("23000");
                });
        ps.setInt(1, 6);
        ps.setInt(2, 60);
        ps.addBatch();
        ps.clearBatch();
        assertThat(ps.executeBatch()).isEmpty();
      }
      assertThat(rows(c, "SELECT COUNT(*) FROM t")).containsExactly(List.of(4L));

      try (Statement s = c.createStatement()) {
        s.addBatch("UPDATE t SET v = v + 1");
        s.addBatch("DELETE FROM t WHERE id = 1");
        assertThat(s.executeBatch()).containsExactly(4, 1);
        s.addBatch("SELECT 1");
        assertThatThrownBy(s::executeBatch).isInstanceOf(BatchUpdateException.class);
        s.addBatch("DELETE FROM t");
        s.clearBatch();
        assertThat(s.executeBatch()).isEmpty();
      }
    }
  }

  // ---- errors ----

  @Test
  void errorsCarryStandardSqlStates() throws SQLException {
    try (Connection c = connect();
        Statement s = c.createStatement()) {
      s.execute("CREATE TABLE t (id INT PRIMARY KEY)");
      s.execute("INSERT INTO t VALUES (1)");
      assertThatThrownBy(() -> s.execute("INSERT INTO t VALUES (1)"))
          .isInstanceOf(SQLIntegrityConstraintViolationException.class)
          .extracting(e -> ((SQLException) e).getSQLState())
          .isEqualTo("23000");
      assertThatThrownBy(() -> s.execute("SELEC"))
          .isInstanceOf(SQLSyntaxErrorException.class)
          .extracting(e -> ((SQLException) e).getSQLState())
          .isEqualTo("42000");
      assertThatThrownBy(() -> s.execute("SELECT * FROM missing"))
          .isInstanceOf(SQLSyntaxErrorException.class)
          .hasMessageNotContaining("SqlBindException")
          .extracting(e -> ((SQLException) e).getSQLState())
          .isEqualTo("42000");
      assertThatThrownBy(() -> s.execute("SELECT 9223372036854775807 + 1"))
          .isInstanceOf(SQLException.class)
          .extracting(e -> ((SQLException) e).getSQLState())
          .isEqualTo("HY000");
    }
  }

  @Test
  void unsupportedFeaturesFailWithFeatureNotSupported() throws SQLException {
    try (Connection c = connect()) {
      assertThatThrownBy(c::createBlob).isInstanceOf(SQLFeatureNotSupportedException.class);
      assertThatThrownBy(() -> c.createStatement(ResultSet.TYPE_SCROLL_SENSITIVE, 1007))
          .isInstanceOf(SQLFeatureNotSupportedException.class);
      assertThatThrownBy(
              () -> c.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_UPDATABLE))
          .isInstanceOf(SQLFeatureNotSupportedException.class);
      assertThatThrownBy(() -> c.prepareStatement("SELECT 1", Statement.RETURN_GENERATED_KEYS))
          .isInstanceOf(SQLFeatureNotSupportedException.class);
      assertThatThrownBy(() -> c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ))
          .isInstanceOf(SQLFeatureNotSupportedException.class);
      try (Statement s = c.createStatement();
          ResultSet rs = s.executeQuery("SELECT 1")) {
        assertThatThrownBy(() -> rs.getBytes(1))
            .isInstanceOf(SQLFeatureNotSupportedException.class);
        assertThatThrownBy(() -> s.getGeneratedKeys())
            .isInstanceOf(SQLFeatureNotSupportedException.class);
      }
    }
  }

  @Test
  void wrapperMethodsReturnTheObjectItself() throws SQLException {
    try (Connection c = connect();
        Statement s = c.createStatement();
        ResultSet rs = s.executeQuery("SELECT 1")) {
      assertThat(c.isWrapperFor(Connection.class)).isTrue();
      assertThat(c.isWrapperFor(String.class)).isFalse();
      assertThat(c.unwrap(Connection.class)).isSameAs(c);
      assertThatThrownBy(() -> c.unwrap(String.class)).isInstanceOf(SQLException.class);
      assertThat(s.unwrap(Statement.class)).isSameAs(s);
      assertThat(rs.unwrap(ResultSet.class)).isSameAs(rs);
    }
  }

  // ---- connections and transactions ----

  @Test
  void connectionDefaultsAndClosing() throws SQLException {
    Connection c = connect();
    assertThat(c.getAutoCommit()).isTrue();
    assertThat(c.isReadOnly()).isFalse();
    assertThat(c.getCatalog()).isNull();
    assertThat(c.getSchema()).isNull();
    assertThat(c.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
    assertThat(c.getHoldability()).isEqualTo(ResultSet.HOLD_CURSORS_OVER_COMMIT);
    assertThat(c.getWarnings() == null).isTrue();
    assertThat(c.nativeSQL("SELECT 1")).isEqualTo("SELECT 1");
    assertThat(c.getClientInfo()).isEmpty();
    assertThat(c.getClientInfo("x")).isNull();
    assertThat(c.isValid(1)).isTrue();
    assertThatThrownBy(() -> c.isValid(-1)).isInstanceOf(SQLException.class);
    c.setReadOnly(false);
    c.setCatalog("x");
    c.setSchema("x");
    c.setHoldability(ResultSet.HOLD_CURSORS_OVER_COMMIT);
    c.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
    assertThat(c.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_SERIALIZABLE);
    c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
    c.setClientInfo("a", "b");
    c.setClientInfo(new java.util.Properties());
    c.clearWarnings();
    assertThatThrownBy(c::commit).isInstanceOf(SQLException.class);
    assertThatThrownBy(c::rollback).isInstanceOf(SQLException.class);

    c.close();
    c.close();
    assertThat(c.isClosed()).isTrue();
    assertThat(c.isValid(1)).isFalse();
    assertThatThrownBy(c::createStatement).isInstanceOf(SQLException.class);
    assertThatThrownBy(() -> c.prepareStatement("SELECT 1")).isInstanceOf(SQLException.class);
    assertThatThrownBy(c::getAutoCommit).isInstanceOf(SQLException.class);
    assertThatThrownBy(c::getMetaData).isInstanceOf(SQLException.class);
  }

  @Test
  void rollbackUndoesAndCommitKeepsChanges() throws SQLException {
    try (Connection c = connect()) {
      run(c, "CREATE TABLE t (a INT)");
      c.setAutoCommit(false);
      assertThat(c.getAutoCommit()).isFalse();

      run(c, "INSERT INTO t VALUES (1)");
      assertThat(rows(c, "SELECT a FROM t")).containsExactly(List.of(1L));
      c.rollback();
      assertThat(rows(c, "SELECT a FROM t")).isEmpty();

      run(c, "INSERT INTO t VALUES (2)");
      c.commit();
      run(c, "INSERT INTO t VALUES (3)");
      c.rollback();
      c.rollback();
      assertThat(rows(c, "SELECT a FROM t")).containsExactly(List.of(2L));

      run(c, "INSERT INTO t VALUES (4)");
      c.setAutoCommit(true);
      assertThat(rows(c, "SELECT a FROM t ORDER BY a")).containsExactly(List.of(2L), List.of(4L));
    }
  }

  @Test
  void commitAndRollbackStatementsWork() throws SQLException {
    try (Connection c = connect()) {
      run(c, "CREATE TABLE t (a INT)");
      c.setAutoCommit(false);
      run(c, "INSERT INTO t VALUES (1)");
      run(c, "COMMIT");
      run(c, "INSERT INTO t VALUES (2)");
      run(c, "ROLLBACK");
      c.commit();
      assertThat(rows(c, "SELECT a FROM t")).containsExactly(List.of(1L));
    }
  }

  @Test
  void aTransactionMayContinueOnAnotherThread() throws Exception {
    ExecutorService other = Executors.newSingleThreadExecutor();
    try (Connection c = connect()) {
      run(c, "CREATE TABLE t (a INT)");
      c.setAutoCommit(false);
      run(c, "INSERT INTO t VALUES (1)");
      other
          .submit(
              () -> {
                run(c, "INSERT INTO t VALUES (2)");
                c.commit();
                return null;
              })
          .get(10, TimeUnit.SECONDS);
      assertThat(rows(c, "SELECT a FROM t ORDER BY a")).containsExactly(List.of(1L), List.of(2L));
      c.rollback();
    } finally {
      other.shutdownNow();
    }
  }

  @Test
  void failedStatementInsideATransactionLeavesItUsable() throws SQLException {
    try (Connection c = connect()) {
      run(c, "CREATE TABLE t (id INT PRIMARY KEY)");
      c.setAutoCommit(false);
      run(c, "INSERT INTO t VALUES (1)");
      assertThatThrownBy(() -> run(c, "INSERT INTO t VALUES (1)"))
          .isInstanceOf(SQLIntegrityConstraintViolationException.class);
      run(c, "INSERT INTO t VALUES (2)");
      c.commit();
      assertThat(rows(c, "SELECT id FROM t ORDER BY id")).containsExactly(List.of(1L), List.of(2L));
    }
  }

  @Test
  void closingRollsBackAnOpenTransactionAndDataSurvivesReopening() throws SQLException {
    try (Connection c = connect()) {
      run(c, "CREATE TABLE t (a INT)");
      run(c, "INSERT INTO t VALUES (1)");
    }
    try (Connection c = connect()) {
      c.setAutoCommit(false);
      run(c, "INSERT INTO t VALUES (2)");
    }
    try (Connection c = connect()) {
      assertThat(rows(c, "SELECT a FROM t")).containsExactly(List.of(1L));
    }
  }

  @Test
  void connectionsToOneFileShareTheDatabaseAndTheLastCloseReleasesIt() throws SQLException {
    Connection first = connect();
    Connection second = connect();
    run(first, "CREATE TABLE t (a INT)");
    run(second, "INSERT INTO t VALUES (7)");
    first.close();
    assertThat(rows(second, "SELECT a FROM t")).containsExactly(List.of(7L));
    second.close();
    try (Connection again = connect()) {
      assertThat(rows(again, "SELECT a FROM t")).containsExactly(List.of(7L));
    }
  }

  @Test
  void aTransactionBlocksWritersOnOtherConnectionsUntilItEnds() throws Exception {
    ExecutorService other = Executors.newSingleThreadExecutor();
    try (Connection a = connect();
        Connection b = connect()) {
      run(a, "CREATE TABLE t (a INT)");
      a.setAutoCommit(false);
      run(a, "INSERT INTO t VALUES (1)");
      var pending =
          other.submit(
              () -> {
                run(b, "INSERT INTO t VALUES (2)");
                return null;
              });
      Thread.sleep(200);
      assertThat(pending.isDone()).isFalse();
      a.commit();
      pending.get(10, TimeUnit.SECONDS);
      assertThat(rows(b, "SELECT a FROM t ORDER BY a")).containsExactly(List.of(1L), List.of(2L));
    } finally {
      other.shutdownNow();
    }
  }

  // ---- DatabaseMetaData ----

  @Test
  void databaseMetaDataDescribesProductAndDriver() throws SQLException {
    try (Connection c = connect()) {
      DatabaseMetaData md = c.getMetaData();
      assertThat(md.getURL()).isEqualTo(url());
      assertThat(md.getDatabaseProductName()).isEqualTo("TinyBase");
      assertThat(md.getDriverName()).contains("TinyBase");
      assertThat(md.getDriverVersion()).isEqualTo("0.1");
      assertThat(md.getDatabaseProductVersion()).isEqualTo("0.1");
      assertThat(md.getDriverMajorVersion()).isZero();
      assertThat(md.getDatabaseMinorVersion()).isEqualTo(1);
      assertThat(md.getJDBCMajorVersion()).isEqualTo(4);
      assertThat(md.getConnection()).isSameAs(c);
      assertThat(md.getIdentifierQuoteString()).isEqualTo("\"");
      assertThat(md.supportsTransactions()).isTrue();
      assertThat(md.supportsBatchUpdates()).isTrue();
      assertThat(md.supportsSavepoints()).isFalse();
      assertThat(md.supportsTransactionIsolationLevel(Connection.TRANSACTION_SERIALIZABLE))
          .isTrue();
      assertThat(md.supportsTransactionIsolationLevel(Connection.TRANSACTION_READ_COMMITTED))
          .isTrue();
      assertThat(md.supportsTransactionIsolationLevel(Connection.TRANSACTION_REPEATABLE_READ))
          .isFalse();
      assertThat(md.getDefaultTransactionIsolation())
          .isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
      assertThat(md.supportsResultSetType(ResultSet.TYPE_SCROLL_INSENSITIVE)).isTrue();
      assertThat(md.supportsResultSetType(ResultSet.TYPE_SCROLL_SENSITIVE)).isFalse();
      assertThat(md.supportsResultSetConcurrency(ResultSet.TYPE_FORWARD_ONLY, 1008)).isFalse();
      assertThat(md.nullsAreSortedLow()).isTrue();
      assertThat(md.isReadOnly()).isFalse();
      assertThat(md.usesLocalFiles()).isTrue();
    }
  }

  @Test
  void databaseMetaDataListsTablesColumnsKeysAndIndexes() throws SQLException {
    try (Connection c = connect()) {
      run(
          c,
          "CREATE TABLE item (id INT, shop INT, name TEXT NOT NULL, price DOUBLE, PRIMARY KEY"
              + " (id, shop))");
      run(c, "CREATE TABLE tag (label TEXT)");
      run(c, "CREATE INDEX item_name ON item (name)");
      run(c, "CREATE UNIQUE INDEX item_price ON item (price, name)");
      DatabaseMetaData md = c.getMetaData();

      assertThat(names(md.getTables(null, null, "%", null), 3)).containsExactly("item", "tag");
      assertThat(names(md.getTables(null, null, "it_m", new String[] {"TABLE"}), 3))
          .containsExactly("item");
      assertThat(names(md.getTables(null, null, "%", new String[] {"VIEW"}), 3)).isEmpty();
      assertThat(names(md.getTables(null, null, "ta\\_g", null), 3)).isEmpty();
      assertThat(names(md.getTableTypes(), 1)).containsExactly("TABLE");
      assertThat(names(md.getCatalogs(), 1)).isEmpty();
      assertThat(names(md.getSchemas(), 1)).isEmpty();
      assertThat(names(md.getSchemas(null, "%"), 1)).isEmpty();

      try (ResultSet rs = md.getColumns(null, null, "item", "%")) {
        List<String> found = new ArrayList<>();
        while (rs.next()) {
          found.add(
              rs.getString("COLUMN_NAME")
                  + ":"
                  + rs.getString("TYPE_NAME")
                  + ":"
                  + rs.getInt("DATA_TYPE")
                  + ":"
                  + rs.getInt("ORDINAL_POSITION")
                  + ":"
                  + rs.getString("IS_NULLABLE")
                  + ":"
                  + rs.getInt("NULLABLE"));
        }
        assertThat(found)
            .containsExactly(
                "id:BIGINT:-5:1:NO:0",
                "shop:BIGINT:-5:2:NO:0",
                "name:VARCHAR:12:3:NO:0",
                "price:DOUBLE:8:4:YES:1");
      }
      assertThat(names(md.getColumns(null, null, "item", "p%"), 4)).containsExactly("price");
      assertThat(names(md.getColumns(null, null, "nothing", "%"), 4)).isEmpty();

      try (ResultSet rs = md.getPrimaryKeys(null, null, "item")) {
        assertThat(rs.next()).isTrue();
        assertThat(rs.getString("COLUMN_NAME")).isEqualTo("id");
        assertThat(rs.getShort("KEY_SEQ")).isEqualTo((short) 1);
        assertThat(rs.next()).isTrue();
        assertThat(rs.getString("COLUMN_NAME")).isEqualTo("shop");
        assertThat(rs.next()).isFalse();
      }
      assertThat(names(md.getPrimaryKeys(null, null, "tag"), 4)).isEmpty();

      try (ResultSet rs = md.getIndexInfo(null, null, "item", false, false)) {
        List<String> found = new ArrayList<>();
        while (rs.next()) {
          found.add(
              rs.getString("INDEX_NAME")
                  + ":"
                  + rs.getInt("ORDINAL_POSITION")
                  + ":"
                  + rs.getString("COLUMN_NAME")
                  + ":"
                  + rs.getBoolean("NON_UNIQUE"));
        }
        assertThat(found)
            .containsExactly(
                "item_name:1:name:true", "item_price:1:price:false", "item_price:2:name:false");
      }
      assertThat(names(md.getIndexInfo(null, null, "item", true, false), 6))
          .containsExactly("item_price", "item_price");
    }
  }

  private static List<String> names(ResultSet rs, int column) throws SQLException {
    List<String> names = new ArrayList<>();
    try (rs) {
      while (rs.next()) {
        names.add(rs.getString(column));
      }
    }
    return names;
  }

  @Test
  void readOnlyTransactionReadsOneSnapshotAndRejectsWrites() throws SQLException {
    try (Connection setup = connect()) {
      run(setup, "CREATE TABLE ro (a INT)");
      run(setup, "INSERT INTO ro VALUES (1)");
    }
    try (Connection reader = connect();
        Connection writer = connect()) {
      reader.setReadOnly(true);
      reader.setAutoCommit(false);
      assertThat(rows(reader, "SELECT COUNT(*) FROM ro")).containsExactly(List.of(1L));

      // The writer is not blocked by the open read-only transaction.
      run(writer, "INSERT INTO ro VALUES (2)");

      assertThat(rows(reader, "SELECT COUNT(*) FROM ro")).containsExactly(List.of(1L));
      assertThatThrownBy(() -> run(reader, "INSERT INTO ro VALUES (3)"))
          .isInstanceOf(SQLException.class)
          .hasMessageContaining("read-only");
      assertThatThrownBy(() -> reader.setReadOnly(false))
          .isInstanceOf(SQLException.class)
          .hasMessageContaining("transaction");
      reader.commit();

      assertThat(rows(reader, "SELECT COUNT(*) FROM ro")).containsExactly(List.of(2L));
      reader.commit();
      reader.setReadOnly(false);
      assertThat(reader.isReadOnly()).isFalse();
    }
  }
}
