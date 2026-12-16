package dev.tinybase.sql.bind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tinybase.sql.SqlBindException;
import dev.tinybase.sql.ast.BinaryOp;
import dev.tinybase.sql.ast.Statement.JoinKind;
import dev.tinybase.sql.ast.Statement.TransactionAction;
import dev.tinybase.sql.bind.BoundExpr.Aggregate;
import dev.tinybase.sql.bind.BoundExpr.Column;
import dev.tinybase.sql.bind.BoundExpr.Literal;
import dev.tinybase.sql.bind.BoundStatement.Output;
import dev.tinybase.sql.bind.BoundStatement.Select;
import dev.tinybase.sql.catalog.InMemoryCatalog;
import dev.tinybase.sql.catalog.IndexSchema;
import dev.tinybase.sql.catalog.SqlType;
import dev.tinybase.sql.catalog.TableSchema;
import dev.tinybase.sql.parser.Parser;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BinderTest {

  private final InMemoryCatalog catalog = fixture();
  private final Binder binder = new Binder(catalog);

  private static InMemoryCatalog fixture() {
    InMemoryCatalog catalog = new InMemoryCatalog();
    catalog.addTable(
        new TableSchema(
            "users",
            List.of(
                new dev.tinybase.sql.catalog.Column("id", SqlType.INT, true),
                new dev.tinybase.sql.catalog.Column("name", SqlType.TEXT, true),
                new dev.tinybase.sql.catalog.Column("age", SqlType.INT, false),
                new dev.tinybase.sql.catalog.Column("score", SqlType.DOUBLE, false),
                new dev.tinybase.sql.catalog.Column("active", SqlType.BOOL, false)),
            List.of(0),
            List.of()));
    catalog.addTable(
        new TableSchema(
            "orders",
            List.of(
                new dev.tinybase.sql.catalog.Column("id", SqlType.INT, true),
                new dev.tinybase.sql.catalog.Column("user_id", SqlType.INT, true),
                new dev.tinybase.sql.catalog.Column("total", SqlType.DOUBLE, false),
                new dev.tinybase.sql.catalog.Column("note", SqlType.TEXT, false)),
            List.of(0),
            List.of()));
    catalog.addIndex(new IndexSchema("idx_users_name", "users", List.of(1), false));
    return catalog;
  }

  private BoundStatement bind(String sql) {
    return binder.bind(Parser.parse(sql));
  }

  private Select select(String sql) {
    return (Select) bind(sql);
  }

  // ---- SELECT ----

  @Test
  void starExpandsToEveryColumnWithItsTypeAndPosition() {
    Select select = select("SELECT * FROM users");

    assertThat(select.outputs())
        .extracting(Output::name)
        .containsExactly("id", "name", "age", "score", "active");
    assertThat(select.outputs().get(3).expr()).isEqualTo(new Column(0, 3, "score", SqlType.DOUBLE));
    assertThat(select.sources()).hasSize(1);
    assertThat(select.aggregated()).isFalse();
  }

  @Test
  void qualifiedStarAndJoinsResolveToSourceIndexes() {
    Select select =
        select(
            "SELECT o.*, u.name FROM users u LEFT JOIN orders o ON o.user_id = u.id WHERE o.total > 5");

    assertThat(select.sources()).extracting(BoundStatement.Source::alias).containsExactly("u", "o");
    assertThat(select.outputs())
        .extracting(Output::name)
        .containsExactly("id", "user_id", "total", "note", "name");
    assertThat(select.outputs().get(4).expr()).isEqualTo(new Column(0, 1, "name", SqlType.TEXT));
    assertThat(select.joins()).hasSize(1);
    assertThat(select.joins().get(0).kind()).isEqualTo(JoinKind.LEFT);
    assertThat(select.joins().get(0).source()).isEqualTo(1);
    assertThat(select.joins().get(0).on())
        .isEqualTo(
            new BoundExpr.Binary(
                BinaryOp.EQ,
                new Column(1, 1, "user_id", SqlType.INT),
                new Column(0, 0, "id", SqlType.INT),
                SqlType.BOOL));
    assertThat(select.where().type()).isEqualTo(SqlType.BOOL);
  }

  @Test
  void aliasesHideTheTableName() {
    assertThatThrownBy(() -> bind("SELECT users.id FROM users u"))
        .isInstanceOf(SqlBindException.class)
        .hasMessage("1:8: unknown table 'users' (tables in this query: u)");
  }

  @Test
  void expressionTypesFollowTheRules() {
    Select select =
        select(
            "SELECT age + 1, age + score, age / 2, -score, age > 3, name LIKE 'a%', age IN (1, 2.5),"
                + " score BETWEEN 1 AND age, active AND NOT active, age IS NULL, ? + 1, NULL FROM users");

    assertThat(select.outputs().stream().map(o -> o.expr().type()))
        .containsExactly(
            SqlType.INT,
            SqlType.DOUBLE,
            SqlType.INT,
            SqlType.DOUBLE,
            SqlType.BOOL,
            SqlType.BOOL,
            SqlType.BOOL,
            SqlType.BOOL,
            SqlType.BOOL,
            SqlType.BOOL,
            SqlType.INT,
            SqlType.UNKNOWN);
    assertThat(select.outputs().get(10).expr())
        .isEqualTo(
            new BoundExpr.Binary(
                BinaryOp.ADD, new BoundExpr.Param(0), new Literal(1L, SqlType.INT), SqlType.INT));
  }

  @Test
  void outputNamesComeFromAliasColumnOrCanonicalText() {
    Select select = select("SELECT age AS years, name, age + 1, t.id FROM users t");

    assertThat(select.outputs())
        .extracting(Output::name)
        .containsExactly("years", "name", "(age + 1)", "id");
    assertThat(select("SELECT count(*), SUM(age) FROM users").outputs())
        .extracting(Output::name)
        .containsExactly("count(*)", "sum(age)");
  }

  @Test
  void selectWithoutFromBindsConstants() {
    Select select = select("SELECT 1 + 1, 'x'");

    assertThat(select.sources()).isEmpty();
    assertThat(select.outputs()).hasSize(2);
  }

  @Test
  void aggregatesGetTheirResultTypes() {
    Select select =
        select(
            "SELECT count(*), count(name), sum(age), sum(score), avg(age), min(name), max(score) FROM users");

    assertThat(select.aggregated()).isTrue();
    assertThat(select.outputs().stream().map(o -> o.expr().type()))
        .containsExactly(
            SqlType.INT,
            SqlType.INT,
            SqlType.INT,
            SqlType.DOUBLE,
            SqlType.DOUBLE,
            SqlType.TEXT,
            SqlType.DOUBLE);
    assertThat(select.outputs().get(0).expr())
        .isEqualTo(new Aggregate(AggFunc.COUNT, null, false, SqlType.INT));
  }

  @Test
  void groupByAcceptsKeysExpressionsOverKeysAndAggregates() {
    Select select =
        select(
            "SELECT age, age + 1, count(*) + age, sum(score) FROM users GROUP BY age HAVING count(*) > 1 ORDER BY age DESC");

    assertThat(select.aggregated()).isTrue();
    assertThat(select.groupBy()).containsExactly(new Column(0, 2, "age", SqlType.INT));
    assertThat(select.having()).isNotNull();
    assertThat(select.orderBy().get(0).descending()).isTrue();
  }

  @Test
  void anExpressionThatEqualsAGroupKeyNeedsNoFurtherGrouping() {
    Select select = select("SELECT age + 1, count(*) FROM users GROUP BY age + 1");

    assertThat(select.groupBy()).hasSize(1);
    assertThat(select.outputs().get(0).expr()).isEqualTo(select.groupBy().get(0));
  }

  @Test
  void havingAloneMakesTheQueryAggregated() {
    assertThat(select("SELECT 1 FROM users HAVING count(*) > 0").aggregated()).isTrue();
  }

  @Test
  void orderByAcceptsAliasPositionAndExpression() {
    Select select = select("SELECT name AS n, age FROM users ORDER BY n, 2 DESC, score + 1, age");

    assertThat(select.orderBy().get(0).expr()).isEqualTo(select.outputs().get(0).expr());
    assertThat(select.orderBy().get(1).expr()).isEqualTo(select.outputs().get(1).expr());
    assertThat(select.orderBy().get(2).expr().type()).isEqualTo(SqlType.DOUBLE);
  }

  @Test
  void distinctAllowsOrderingBySelectedExpressions() {
    assertThat(select("SELECT DISTINCT name, age FROM users ORDER BY age, name").distinct())
        .isTrue();
  }

  @Test
  void limitAndOffsetCanBeConstantsOrParameters() {
    Select select = select("SELECT id FROM users LIMIT ? OFFSET 2 + 3");

    assertThat(select.limit()).isEqualTo(new BoundExpr.Param(0));
    assertThat(select.offset().type()).isEqualTo(SqlType.INT);
  }

  // ---- INSERT, UPDATE, DELETE ----

  @Test
  void insertMapsValuesToColumnOrdinals() {
    BoundStatement.Insert all =
        (BoundStatement.Insert)
            bind("INSERT INTO users VALUES (1, 'a', 2, 3, TRUE), (2, 'b', NULL, 1.5, ?)");
    BoundStatement.Insert some =
        (BoundStatement.Insert) bind("INSERT INTO users (name, id, score) VALUES ('a', 1, 2)");

    assertThat(all.columns()).containsExactly(0, 1, 2, 3, 4);
    assertThat(all.rows()).hasSize(2);
    assertThat(some.columns()).containsExactly(1, 0, 3);
  }

  @Test
  void updateAndDeleteBindAgainstTheTable() {
    BoundStatement.Update update =
        (BoundStatement.Update) bind("UPDATE users SET age = age + 1, score = 2 WHERE id = 1");
    BoundStatement.Delete delete = (BoundStatement.Delete) bind("DELETE FROM users WHERE active");
    BoundStatement.Delete deleteAll = (BoundStatement.Delete) bind("DELETE FROM users");

    assertThat(update.assignments())
        .extracting(BoundStatement.Assignment::column)
        .containsExactly(2, 3);
    assertThat(update.where()).isNotNull();
    assertThat(delete.where().type()).isEqualTo(SqlType.BOOL);
    assertThat(deleteAll.where()).isNull();
  }

  // ---- DDL and others ----

  @Test
  void createTableBuildsASchema() {
    BoundStatement.CreateTable create =
        (BoundStatement.CreateTable)
            bind(
                "CREATE TABLE t (a INTEGER, b TEXT NOT NULL UNIQUE, c REAL, d BOOLEAN, e VARCHAR, PRIMARY KEY (a, c), UNIQUE (d, e))");

    TableSchema schema = create.schema();
    assertThat(schema.name()).isEqualTo("t");
    assertThat(schema.columns().stream().map(dev.tinybase.sql.catalog.Column::type))
        .containsExactly(SqlType.INT, SqlType.TEXT, SqlType.DOUBLE, SqlType.BOOL, SqlType.TEXT);
    assertThat(schema.columns().stream().map(dev.tinybase.sql.catalog.Column::notNull))
        .containsExactly(true, true, true, false, false);
    assertThat(schema.primaryKey()).containsExactly(0, 2);
    assertThat(schema.uniques()).containsExactly(List.of(1), List.of(3, 4));
    assertThat(create.ifNotExists()).isFalse();
  }

  @Test
  void aColumnLevelPrimaryKeyImpliesNotNull() {
    TableSchema schema =
        ((BoundStatement.CreateTable) bind("CREATE TABLE t (id INT PRIMARY KEY, x INT)")).schema();

    assertThat(schema.primaryKey()).containsExactly(0);
    assertThat(schema.columns().get(0).notNull()).isTrue();
    assertThat(schema.columns().get(1).notNull()).isFalse();
  }

  @Test
  void createIndexResolvesColumnOrdinals() {
    BoundStatement.CreateIndex create =
        (BoundStatement.CreateIndex) bind("CREATE UNIQUE INDEX idx ON users (age, name)");

    assertThat(create.index()).isEqualTo(new IndexSchema("idx", "users", List.of(2, 1), true));
  }

  @Test
  void ifExistsAndIfNotExistsTolerateWhatTheyMention() {
    assertThat(
            ((BoundStatement.CreateTable) bind("CREATE TABLE IF NOT EXISTS users (a INT)"))
                .ifNotExists())
        .isTrue();
    assertThat(
            ((BoundStatement.CreateIndex)
                    bind("CREATE INDEX IF NOT EXISTS idx_users_name ON users (name)"))
                .ifNotExists())
        .isTrue();
    assertThat(((BoundStatement.DropTable) bind("DROP TABLE IF EXISTS nope")).schema()).isNull();
    assertThat(((BoundStatement.DropTable) bind("DROP TABLE users")).schema().name())
        .isEqualTo("users");
    assertThat(((BoundStatement.DropIndex) bind("DROP INDEX IF EXISTS nope")).index()).isNull();
    assertThat(((BoundStatement.DropIndex) bind("DROP INDEX idx_users_name")).index().table())
        .isEqualTo("users");
  }

  @Test
  void explainAnalyzeAndTransactionStatementsBind() {
    assertThat(bind("EXPLAIN SELECT 1")).isInstanceOf(BoundStatement.Explain.class);
    assertThat(((BoundStatement.Analyze) bind("ANALYZE")).table()).isNull();
    assertThat(((BoundStatement.Analyze) bind("ANALYZE users")).table().name()).isEqualTo("users");
    assertThat(bind("BEGIN")).isEqualTo(new BoundStatement.Transaction(TransactionAction.BEGIN));
  }

  // ---- errors ----

  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          SELECT * FROM nope                                | 1:15: unknown table 'nope'
          SELECT nope FROM users                            | 1:8: unknown column 'nope'
          SELECT u.nope FROM users u                        | 1:10: table 'u' has no column 'nope'
          SELECT x.id FROM users u                          | 1:8: unknown table 'x' (tables in this query: u)
          SELECT nope.* FROM users                          | 1:8: unknown table 'nope' (tables in this query: users)
          SELECT x.a                                        | 1:8: unknown table 'x' (this query has no tables)
          SELECT id FROM users u JOIN orders o ON o.user_id = u.id | 1:8: column 'id' is ambiguous: it is in both 'u' and 'o'; write it as table.column
          SELECT * FROM users JOIN users ON TRUE            | 1:26: table name 'users' appears twice in FROM; give one of them an alias
          SELECT * FROM users JOIN orders ON users.id       | 1:36: ON must be a boolean expression but is INT
          SELECT name + 1 FROM users                        | 1:13: operator + needs numbers but got TEXT and INT
          SELECT -name FROM users                           | 1:8: unary - needs a number but got TEXT
          SELECT NOT age FROM users                         | 1:8: NOT needs a boolean but got INT
          SELECT active AND age FROM users                  | 1:15: operator AND needs booleans but got BOOL and INT
          SELECT age LIKE 'a' FROM users                    | 1:12: LIKE needs text but got INT and TEXT
          SELECT age IN ('a') FROM users                    | 1:16: cannot compare INT with TEXT in IN list
          SELECT age BETWEEN 'a' AND 'b' FROM users         | 1:12: cannot compare INT with TEXT in BETWEEN
          SELECT * FROM users WHERE name = 1                | 1:32: cannot compare TEXT with INT
          SELECT * FROM users WHERE age                     | 1:27: WHERE must be a boolean expression but is INT
          SELECT * FROM users WHERE count(*) > 1            | 1:27: aggregate function count is not allowed in WHERE
          SELECT age FROM users GROUP BY count(*)           | 1:32: aggregate function count is not allowed in GROUP BY
          SELECT sum(count(*)) FROM users                   | 1:12: aggregate functions cannot be nested
          SELECT sum(name) FROM users                       | 1:12: sum needs a number but got TEXT
          SELECT foo(1) FROM users                          | 1:8: unknown function 'foo' (supported: COUNT, SUM, AVG, MIN, MAX)
          SELECT sum(*) FROM users                          | 1:8: sum(*) is not supported; only COUNT(*) is
          SELECT count(id, name) FROM users                 | 1:8: count takes exactly one argument but got 2
          SELECT name, count(*) FROM users                  | 1:8: column 'name' must appear in the GROUP BY clause or be used in an aggregate function
          SELECT id FROM users GROUP BY age                 | 1:8: column 'id' must appear in the GROUP BY clause or be used in an aggregate function
          SELECT * FROM users GROUP BY age                  | 1:8: column 'id' must appear in the GROUP BY clause or be used in an aggregate function
          SELECT name FROM users HAVING name = 'x'              | 1:8: column 'name' must appear in the GROUP BY clause or be used in an aggregate function
          SELECT *                                          | 1:8: SELECT * needs a FROM clause
          SELECT DISTINCT name FROM users ORDER BY age      | 1:42: for SELECT DISTINCT, ORDER BY expressions must appear in the select list
          SELECT name FROM users ORDER BY 2                 | 1:33: ORDER BY position 2 is not in the select list (1 to 1)
          SELECT name FROM users LIMIT 'x'                  | 1:30: LIMIT must be an integer but is TEXT
          SELECT name FROM users LIMIT id                   | 1:30: column 'id' cannot be used here
          INSERT INTO nope VALUES (1)                       | 1:13: unknown table 'nope'
          INSERT INTO users VALUES (1, 'a', 2, 1.5)         | 1:27: row has 4 values but 5 columns are listed
          INSERT INTO users (id, id) VALUES (1, 2)          | 1:24: column 'id' is listed twice
          INSERT INTO users (id, nope) VALUES (1, 2)        | 1:24: table 'users' has no column 'nope'
          INSERT INTO users (id) VALUES (1)                 | 1:13: column 'name' is NOT NULL and has no default, so INSERT must set it
          INSERT INTO users (id, name) VALUES (1, NULL)     | 1:41: column 'name' is NOT NULL but the value is NULL
          INSERT INTO users (id, name, age) VALUES (1, 'a', 'x') | 1:51: cannot store TEXT in column 'age' of type INT
          INSERT INTO users (id, name, age) VALUES (1, 'a', 1.5) | 1:51: cannot store DOUBLE in column 'age' of type INT
          INSERT INTO users (id, name, age) VALUES (age, 'a', 1) | 1:43: column 'age' cannot be used here
          UPDATE users SET age = 1, age = 2                 | 1:27: column 'age' is set twice
          UPDATE users SET age = 'x'                        | 1:24: cannot store TEXT in column 'age' of type INT
          UPDATE users SET nope = 1                         | 1:18: table 'users' has no column 'nope'
          DELETE FROM users WHERE name                      | 1:25: WHERE must be a boolean expression but is TEXT
          CREATE TABLE users (a INT)                        | 1:14: table 'users' already exists
          CREATE TABLE idx_users_name (a INT)               | 1:14: 'idx_users_name' is already used by an index
          CREATE TABLE t (a INT, a TEXT)                    | 1:24: column 'a' is defined twice
          CREATE TABLE t (a FOO)                            | 1:19: unknown column type 'foo' (use INT, DOUBLE, TEXT or BOOL)
          CREATE TABLE t (a INT PRIMARY KEY, b INT PRIMARY KEY) | 1:36: table 't' has more than one PRIMARY KEY; write PRIMARY KEY (a, b) for a composite key
          CREATE TABLE t (a INT PRIMARY KEY, PRIMARY KEY (a)) | 1:36: table 't' has more than one PRIMARY KEY
          CREATE TABLE t (a INT, PRIMARY KEY (z))           | 1:37: unknown column 'z' in table 't'
          CREATE TABLE t (a INT, UNIQUE (a, a))             | 1:35: column 'a' is listed twice
          CREATE INDEX idx ON nope (a)                      | 1:21: unknown table 'nope'
          CREATE INDEX idx ON users (nope)                  | 1:28: table 'users' has no column 'nope'
          CREATE INDEX idx ON users (age, age)              | 1:33: column 'age' is listed twice
          CREATE INDEX idx_users_name ON users (age)        | 1:14: index 'idx_users_name' already exists
          CREATE INDEX users ON users (age)                 | 1:14: 'users' is already used by a table
          DROP TABLE nope                                   | 1:12: unknown table 'nope'
          DROP INDEX nope                                   | 1:12: unknown index 'nope'
          ANALYZE nope                                      | 1:9: unknown table 'nope'
          """)
  void bindErrorsNameThePositionAndTheProblem(String sql, String message) {
    assertThatThrownBy(() -> bind(sql.strip()))
        .isInstanceOf(SqlBindException.class)
        .hasMessage(message.strip());
  }

  @Test
  void bindErrorsExposePositionAndDetail() {
    SqlBindException error = null;
    try {
      bind("SELECT *\nFROM users\nWHERE nope = 1");
    } catch (SqlBindException e) {
      error = e;
    }

    assertThat(error).isNotNull();
    assertThat(error.position().line()).isEqualTo(3);
    assertThat(error.position().column()).isEqualTo(7);
    assertThat(error.detail()).isEqualTo("unknown column 'nope'");
  }

  @Test
  void inMemoryCatalogDropsTablesTogetherWithTheirIndexes() {
    catalog.dropTable("users");

    assertThat(catalog.table("users")).isEmpty();
    assertThat(catalog.index("idx_users_name")).isEmpty();
    assertThat(catalog.table("orders")).isPresent();
    catalog.addIndex(new IndexSchema("i2", "orders", List.of(0), false));
    catalog.dropIndex("i2");
    assertThat(catalog.index("i2")).isEmpty();
  }

  @Test
  void typeNamesAreCaseInsensitiveAndUnknownOnesAreEmpty() {
    assertThat(SqlType.fromName("BigInt")).hasValue(SqlType.INT);
    assertThat(SqlType.fromName("Float")).hasValue(SqlType.DOUBLE);
    assertThat(SqlType.fromName("string")).hasValue(SqlType.TEXT);
    assertThat(SqlType.fromName("blob")).isEmpty();
    assertThat(SqlType.INT.assignableTo(SqlType.DOUBLE)).isTrue();
    assertThat(SqlType.DOUBLE.assignableTo(SqlType.INT)).isFalse();
    assertThat(SqlType.UNKNOWN.assignableTo(SqlType.TEXT)).isTrue();
  }
}
