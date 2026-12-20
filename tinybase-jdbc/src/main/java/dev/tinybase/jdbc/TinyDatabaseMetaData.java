package dev.tinybase.jdbc;

import dev.tinybase.sql.catalog.Column;
import dev.tinybase.sql.catalog.IndexSchema;
import dev.tinybase.sql.catalog.SqlType;
import dev.tinybase.sql.catalog.TableSchema;
import dev.tinybase.sql.exec.Result;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * What tools need to browse a database: product and driver data, tables, columns, primary keys and
 * indexes. There are no catalogs or schemas, so those arguments are ignored and those columns are
 * NULL.
 */
final class TinyDatabaseMetaData extends DatabaseMetaDataBase {

  private static final String TABLE = "TABLE";

  private final TinyConnection connection;

  TinyDatabaseMetaData(TinyConnection connection) {
    this.connection = connection;
  }

  // ---- identity ----

  @Override
  public String getURL() {
    return connection.url();
  }

  @Override
  public String getUserName() {
    return "";
  }

  @Override
  public String getDatabaseProductName() {
    return "TinyBase";
  }

  @Override
  public String getDatabaseProductVersion() {
    return TinyDriver.MAJOR + "." + TinyDriver.MINOR;
  }

  @Override
  public int getDatabaseMajorVersion() {
    return TinyDriver.MAJOR;
  }

  @Override
  public int getDatabaseMinorVersion() {
    return TinyDriver.MINOR;
  }

  @Override
  public String getDriverName() {
    return "TinyBase JDBC driver";
  }

  @Override
  public String getDriverVersion() {
    return TinyDriver.MAJOR + "." + TinyDriver.MINOR;
  }

  @Override
  public int getDriverMajorVersion() {
    return TinyDriver.MAJOR;
  }

  @Override
  public int getDriverMinorVersion() {
    return TinyDriver.MINOR;
  }

  @Override
  public int getJDBCMajorVersion() {
    return 4;
  }

  @Override
  public int getJDBCMinorVersion() {
    return 3;
  }

  @Override
  public Connection getConnection() {
    return connection;
  }

  // ---- capabilities ----

  @Override
  public boolean isReadOnly() {
    return false;
  }

  @Override
  public boolean usesLocalFiles() {
    return true;
  }

  @Override
  public boolean usesLocalFilePerTable() {
    return false;
  }

  @Override
  public boolean allProceduresAreCallable() {
    return false;
  }

  @Override
  public boolean allTablesAreSelectable() {
    return true;
  }

  @Override
  public boolean nullsAreSortedHigh() {
    return false;
  }

  @Override
  public boolean nullsAreSortedLow() {
    return true;
  }

  @Override
  public boolean nullsAreSortedAtStart() {
    return false;
  }

  @Override
  public boolean nullsAreSortedAtEnd() {
    return false;
  }

  @Override
  public String getIdentifierQuoteString() {
    return "\"";
  }

  @Override
  public String getSearchStringEscape() {
    return "\\";
  }

  @Override
  public String getSQLKeywords() {
    return "";
  }

  @Override
  public String getCatalogSeparator() {
    return ".";
  }

  @Override
  public String getCatalogTerm() {
    return "catalog";
  }

  @Override
  public String getSchemaTerm() {
    return "schema";
  }

  @Override
  public String getProcedureTerm() {
    return "procedure";
  }

  @Override
  public boolean isCatalogAtStart() {
    return false;
  }

  @Override
  public boolean supportsTransactions() {
    return true;
  }

  @Override
  public boolean supportsBatchUpdates() {
    return true;
  }

  @Override
  public boolean supportsSavepoints() {
    return false;
  }

  @Override
  public boolean supportsGetGeneratedKeys() {
    return false;
  }

  @Override
  public boolean supportsMultipleResultSets() {
    return false;
  }

  @Override
  public boolean supportsStoredProcedures() {
    return false;
  }

  @Override
  public boolean supportsColumnAliasing() {
    return true;
  }

  @Override
  public boolean supportsGroupBy() {
    return true;
  }

  @Override
  public boolean supportsOuterJoins() {
    return true;
  }

  @Override
  public boolean supportsLimitedOuterJoins() {
    return true;
  }

  @Override
  public boolean supportsFullOuterJoins() {
    return false;
  }

  @Override
  public boolean supportsTableCorrelationNames() {
    return true;
  }

  @Override
  public boolean supportsDataDefinitionAndDataManipulationTransactions() {
    return true;
  }

  @Override
  public boolean supportsDataManipulationTransactionsOnly() {
    return false;
  }

  @Override
  public boolean dataDefinitionCausesTransactionCommit() {
    return false;
  }

  @Override
  public boolean dataDefinitionIgnoredInTransactions() {
    return false;
  }

  @Override
  public boolean supportsSchemasInDataManipulation() {
    return false;
  }

  @Override
  public boolean supportsCatalogsInDataManipulation() {
    return false;
  }

  @Override
  public boolean supportsTransactionIsolationLevel(int level) {
    return level == Connection.TRANSACTION_READ_COMMITTED
        || level == Connection.TRANSACTION_SERIALIZABLE;
  }

  @Override
  public int getDefaultTransactionIsolation() {
    return Connection.TRANSACTION_READ_COMMITTED;
  }

  @Override
  public boolean supportsResultSetType(int type) {
    return type == ResultSet.TYPE_FORWARD_ONLY || type == ResultSet.TYPE_SCROLL_INSENSITIVE;
  }

  @Override
  public boolean supportsResultSetConcurrency(int type, int concurrency) {
    return supportsResultSetType(type) && concurrency == ResultSet.CONCUR_READ_ONLY;
  }

  @Override
  public boolean supportsResultSetHoldability(int holdability) {
    return holdability == ResultSet.HOLD_CURSORS_OVER_COMMIT;
  }

  @Override
  public int getResultSetHoldability() {
    return ResultSet.HOLD_CURSORS_OVER_COMMIT;
  }

  // ---- schema ----

  @Override
  public ResultSet getTableTypes() {
    return answer(List.of("TABLE_TYPE"), List.of(SqlType.TEXT), List.<Object[]>of(row(TABLE)));
  }

  @Override
  public ResultSet getCatalogs() {
    return answer(List.of("TABLE_CAT"), List.of(SqlType.TEXT), List.of());
  }

  @Override
  public ResultSet getSchemas() {
    return answer(
        List.of("TABLE_SCHEM", "TABLE_CATALOG"), List.of(SqlType.TEXT, SqlType.TEXT), List.of());
  }

  @Override
  public ResultSet getSchemas(String catalog, String schemaPattern) {
    return getSchemas();
  }

  @Override
  public ResultSet getTables(
      String catalog, String schemaPattern, String tableNamePattern, String[] types)
      throws SQLException {
    boolean wantsTables = types == null || List.of(types).contains(TABLE);
    List<Object[]> rows = new ArrayList<>();
    if (wantsTables) {
      Pattern name = like(tableNamePattern);
      for (TableSchema table : tables()) {
        if (name.matcher(table.name()).matches()) {
          rows.add(row(null, null, table.name(), TABLE, null, null, null, null, null, null));
        }
      }
    }
    return answer(
        List.of(
            "TABLE_CAT",
            "TABLE_SCHEM",
            "TABLE_NAME",
            "TABLE_TYPE",
            "REMARKS",
            "TYPE_CAT",
            "TYPE_SCHEM",
            "TYPE_NAME",
            "SELF_REFERENCING_COL_NAME",
            "REF_GENERATION"),
        List.of(
            SqlType.TEXT,
            SqlType.TEXT,
            SqlType.TEXT,
            SqlType.TEXT,
            SqlType.TEXT,
            SqlType.TEXT,
            SqlType.TEXT,
            SqlType.TEXT,
            SqlType.TEXT,
            SqlType.TEXT),
        rows);
  }

  @Override
  public ResultSet getColumns(
      String catalog, String schemaPattern, String tableNamePattern, String columnNamePattern)
      throws SQLException {
    Pattern tableName = like(tableNamePattern);
    Pattern columnName = like(columnNamePattern);
    List<Object[]> rows = new ArrayList<>();
    for (TableSchema table : tables()) {
      if (!tableName.matcher(table.name()).matches()) {
        continue;
      }
      for (int i = 0; i < table.columns().size(); i++) {
        Column column = table.columns().get(i);
        if (columnName.matcher(column.name()).matches()) {
          rows.add(columnRow(table, i, column));
        }
      }
    }
    List<String> names =
        List.of(
            "TABLE_CAT",
            "TABLE_SCHEM",
            "TABLE_NAME",
            "COLUMN_NAME",
            "DATA_TYPE",
            "TYPE_NAME",
            "COLUMN_SIZE",
            "BUFFER_LENGTH",
            "DECIMAL_DIGITS",
            "NUM_PREC_RADIX",
            "NULLABLE",
            "REMARKS",
            "COLUMN_DEF",
            "SQL_DATA_TYPE",
            "SQL_DATETIME_SUB",
            "CHAR_OCTET_LENGTH",
            "ORDINAL_POSITION",
            "IS_NULLABLE",
            "SCOPE_CATALOG",
            "SCOPE_SCHEMA",
            "SCOPE_TABLE",
            "SOURCE_DATA_TYPE",
            "IS_AUTOINCREMENT",
            "IS_GENERATEDCOLUMN");
    List<SqlType> types = new ArrayList<>();
    for (String name : names) {
      boolean number =
          List.of(
                  "DATA_TYPE",
                  "COLUMN_SIZE",
                  "BUFFER_LENGTH",
                  "DECIMAL_DIGITS",
                  "NUM_PREC_RADIX",
                  "NULLABLE",
                  "SQL_DATA_TYPE",
                  "SQL_DATETIME_SUB",
                  "CHAR_OCTET_LENGTH",
                  "ORDINAL_POSITION",
                  "SOURCE_DATA_TYPE")
              .contains(name);
      types.add(number ? SqlType.INT : SqlType.TEXT);
    }
    return answer(names, types, rows);
  }

  private static Object[] columnRow(TableSchema table, int ordinal, Column column) {
    boolean required = column.notNull() || table.primaryKey().contains(ordinal);
    int jdbcType =
        switch (column.type()) {
          case INT -> Types.BIGINT;
          case DOUBLE -> Types.DOUBLE;
          case TEXT -> Types.VARCHAR;
          case BOOL -> Types.BOOLEAN;
          case UNKNOWN -> Types.NULL;
        };
    String typeName =
        switch (column.type()) {
          case INT -> "BIGINT";
          case DOUBLE -> "DOUBLE";
          case TEXT -> "VARCHAR";
          case BOOL -> "BOOLEAN";
          case UNKNOWN -> "NULL";
        };
    return row(
        null,
        null,
        table.name(),
        column.name(),
        (long) jdbcType,
        typeName,
        null,
        null,
        null,
        null,
        (long) (required ? columnNoNulls : columnNullable),
        null,
        null,
        null,
        null,
        null,
        (long) ordinal + 1,
        required ? "NO" : "YES",
        null,
        null,
        null,
        null,
        "NO",
        "NO");
  }

  @Override
  public ResultSet getPrimaryKeys(String catalog, String schema, String table) throws SQLException {
    List<Object[]> rows = new ArrayList<>();
    for (TableSchema schemaOfTable : tables()) {
      if (!schemaOfTable.name().equals(table)) {
        continue;
      }
      List<Integer> key = schemaOfTable.primaryKey();
      for (int i = 0; i < key.size(); i++) {
        String column = schemaOfTable.columns().get(key.get(i)).name();
        rows.add(row(null, null, table, column, (long) i + 1, null));
      }
    }
    return answer(
        List.of("TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME", "KEY_SEQ", "PK_NAME"),
        List.of(SqlType.TEXT, SqlType.TEXT, SqlType.TEXT, SqlType.TEXT, SqlType.INT, SqlType.TEXT),
        rows);
  }

  @Override
  public ResultSet getIndexInfo(
      String catalog, String schema, String table, boolean unique, boolean approximate)
      throws SQLException {
    List<TableSchema> all = tables();
    List<IndexSchema> indexes = connection.call(() -> connection.database().indexes());
    List<Object[]> rows = new ArrayList<>();
    for (IndexSchema index : indexes) {
      if (!index.table().equals(table) || (unique && !index.unique())) {
        continue;
      }
      TableSchema owner =
          all.stream().filter(t -> t.name().equals(table)).findFirst().orElseThrow();
      for (int i = 0; i < index.columns().size(); i++) {
        rows.add(
            row(
                null,
                null,
                table,
                index.unique() ? 0L : 1L,
                null,
                index.name(),
                (long) tableIndexOther,
                (long) i + 1,
                owner.columns().get(index.columns().get(i)).name(),
                "A",
                null,
                null,
                null));
      }
    }
    return answer(
        List.of(
            "TABLE_CAT",
            "TABLE_SCHEM",
            "TABLE_NAME",
            "NON_UNIQUE",
            "INDEX_QUALIFIER",
            "INDEX_NAME",
            "TYPE",
            "ORDINAL_POSITION",
            "COLUMN_NAME",
            "ASC_OR_DESC",
            "CARDINALITY",
            "PAGES",
            "FILTER_CONDITION"),
        List.of(
            SqlType.TEXT,
            SqlType.TEXT,
            SqlType.TEXT,
            SqlType.INT,
            SqlType.TEXT,
            SqlType.TEXT,
            SqlType.INT,
            SqlType.INT,
            SqlType.TEXT,
            SqlType.TEXT,
            SqlType.INT,
            SqlType.INT,
            SqlType.TEXT),
        rows);
  }

  // ---- helpers ----

  private List<TableSchema> tables() throws SQLException {
    return connection.call(() -> connection.database().tables());
  }

  private static ResultSet answer(List<String> names, List<SqlType> types, List<Object[]> rows) {
    return TinyResultSet.of(new Result(names, types, rows, rows.size()));
  }

  private static Object[] row(Object... values) {
    return values;
  }

  /** Turns a JDBC search pattern ({@code %}, {@code _}, escape {@code \}) into a regex. */
  private static Pattern like(String pattern) {
    if (pattern == null) {
      return Pattern.compile(".*", Pattern.DOTALL);
    }
    StringBuilder regex = new StringBuilder();
    for (int i = 0; i < pattern.length(); i++) {
      char c = pattern.charAt(i);
      if (c == '\\' && i + 1 < pattern.length()) {
        regex.append(Pattern.quote(String.valueOf(pattern.charAt(++i))));
      } else if (c == '%') {
        regex.append(".*");
      } else if (c == '_') {
        regex.append('.');
      } else {
        regex.append(Pattern.quote(String.valueOf(c)));
      }
    }
    return Pattern.compile(regex.toString(), Pattern.DOTALL);
  }
}
