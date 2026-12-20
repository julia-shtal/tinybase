package dev.tinybase.sql.parser;

import dev.tinybase.sql.Position;
import dev.tinybase.sql.SqlSyntaxException;
import dev.tinybase.sql.ast.BinaryOp;
import dev.tinybase.sql.ast.Expr;
import dev.tinybase.sql.ast.Ident;
import dev.tinybase.sql.ast.Statement;
import dev.tinybase.sql.ast.Statement.Analyze;
import dev.tinybase.sql.ast.Statement.Assignment;
import dev.tinybase.sql.ast.Statement.ColumnDef;
import dev.tinybase.sql.ast.Statement.ConstraintKind;
import dev.tinybase.sql.ast.Statement.CreateIndex;
import dev.tinybase.sql.ast.Statement.CreateTable;
import dev.tinybase.sql.ast.Statement.Delete;
import dev.tinybase.sql.ast.Statement.DropIndex;
import dev.tinybase.sql.ast.Statement.DropTable;
import dev.tinybase.sql.ast.Statement.Explain;
import dev.tinybase.sql.ast.Statement.Insert;
import dev.tinybase.sql.ast.Statement.Join;
import dev.tinybase.sql.ast.Statement.JoinKind;
import dev.tinybase.sql.ast.Statement.OrderItem;
import dev.tinybase.sql.ast.Statement.Projection;
import dev.tinybase.sql.ast.Statement.Select;
import dev.tinybase.sql.ast.Statement.SelectItem;
import dev.tinybase.sql.ast.Statement.Star;
import dev.tinybase.sql.ast.Statement.TableConstraint;
import dev.tinybase.sql.ast.Statement.TableRef;
import dev.tinybase.sql.ast.Statement.Transaction;
import dev.tinybase.sql.ast.Statement.TransactionAction;
import dev.tinybase.sql.ast.Statement.Update;
import dev.tinybase.sql.ast.UnaryOp;
import java.util.ArrayList;
import java.util.List;

/**
 * Recursive-descent parser for the supported SQL dialect. The only exception it throws, for any
 * input, is {@link SqlSyntaxException}, whose message names the position and what was expected.
 *
 * <p>Expression precedence, loosest first: {@code OR}, {@code AND}, {@code NOT}, comparisons with
 * {@code IS}, {@code LIKE}, {@code IN} and {@code BETWEEN}, {@code + -}, {@code * / %}, unary sign.
 */
public final class Parser {

  private static final String STATEMENTS =
      "a statement (SELECT, INSERT, UPDATE, DELETE, CREATE, DROP, BEGIN, COMMIT, ROLLBACK,"
          + " EXPLAIN or ANALYZE)";

  private final List<Token> tokens;
  private int index;
  private int parameters;

  private Parser(List<Token> tokens) {
    this.tokens = tokens;
  }

  /** Parses exactly one statement, optionally followed by a semicolon. */
  public static Statement parse(String sql) {
    Parser parser = new Parser(Lexer.tokenize(sql));
    Statement statement = parser.statement();
    parser.accept(TokenType.SEMICOLON);
    if (!parser.at(TokenType.EOF)) {
      throw parser.error("end of input");
    }
    return statement;
  }

  /** Parses statements separated by semicolons; empty statements are skipped. */
  public static List<Statement> parseScript(String sql) {
    Parser parser = new Parser(Lexer.tokenize(sql));
    List<Statement> statements = new ArrayList<>();
    while (true) {
      while (parser.accept(TokenType.SEMICOLON)) {
        // empty statements are allowed
      }
      if (parser.at(TokenType.EOF)) {
        return statements;
      }
      statements.add(parser.statement());
    }
  }

  // ---- statements ----

  private Statement statement() {
    parameters = 0;
    Statement statement = statementBody();
    if (!at(TokenType.SEMICOLON) && !at(TokenType.EOF)) {
      throw error("end of statement");
    }
    return statement;
  }

  private Statement statementBody() {
    Token token = peek();
    if (token.type() == TokenType.KEYWORD) {
      switch (token.text()) {
        case "SELECT":
          return select();
        case "INSERT":
          return insert();
        case "UPDATE":
          return update();
        case "DELETE":
          return delete();
        case "CREATE":
          return create();
        case "DROP":
          return drop();
        case "BEGIN":
          advance();
          if (peek().type() == TokenType.IDENT && peek().text().equals("transaction")) {
            advance();
          }
          if (peek().type() == TokenType.IDENT && peek().text().equals("read")) {
            advance();
            if (!(peek().type() == TokenType.IDENT && peek().text().equals("only"))) {
              throw error("ONLY");
            }
            advance();
            return new Transaction(TransactionAction.BEGIN_READ_ONLY);
          }
          return new Transaction(TransactionAction.BEGIN);
        case "COMMIT":
          advance();
          return new Transaction(TransactionAction.COMMIT);
        case "ROLLBACK":
          advance();
          return new Transaction(TransactionAction.ROLLBACK);
        case "EXPLAIN":
          return explain();
        case "ANALYZE":
          advance();
          return new Analyze(at(TokenType.IDENT) ? ident("table name") : null);
        default:
          break;
      }
    }
    throw error(STATEMENTS);
  }

  private Statement explain() {
    advance();
    Position start = peek().position();
    Statement inner = statementBody();
    if (!(inner instanceof Select
        || inner instanceof Insert
        || inner instanceof Update
        || inner instanceof Delete)) {
      throw new SqlSyntaxException(
          "EXPLAIN supports SELECT, INSERT, UPDATE and DELETE only", start);
    }
    return new Explain(inner);
  }

  private Select select() {
    expectKeyword("SELECT");
    boolean distinct = acceptKeyword("DISTINCT");
    List<SelectItem> items = new ArrayList<>();
    do {
      items.add(selectItem());
    } while (accept(TokenType.COMMA));

    TableRef from = null;
    List<Join> joins = new ArrayList<>();
    if (acceptKeyword("FROM")) {
      from = tableRef();
      Join join;
      while ((join = join()) != null) {
        joins.add(join);
      }
    }
    Expr where = acceptKeyword("WHERE") ? expr() : null;
    List<Expr> groupBy = new ArrayList<>();
    if (acceptKeyword("GROUP")) {
      expectKeyword("BY");
      do {
        groupBy.add(expr());
      } while (accept(TokenType.COMMA));
    }
    Expr having = acceptKeyword("HAVING") ? expr() : null;
    List<OrderItem> orderBy = new ArrayList<>();
    if (acceptKeyword("ORDER")) {
      expectKeyword("BY");
      do {
        Expr key = expr();
        boolean descending = acceptKeyword("DESC");
        if (!descending) {
          acceptKeyword("ASC");
        }
        orderBy.add(new OrderItem(key, descending));
      } while (accept(TokenType.COMMA));
    }
    Expr limit = acceptKeyword("LIMIT") ? additive() : null;
    Expr offset = acceptKeyword("OFFSET") ? additive() : null;
    return new Select(distinct, items, from, joins, where, groupBy, having, orderBy, limit, offset);
  }

  private SelectItem selectItem() {
    Token token = peek();
    if (accept(TokenType.STAR)) {
      return new Star(token.position(), null);
    }
    if (token.type() == TokenType.IDENT
        && peek(1).type() == TokenType.DOT
        && peek(2).type() == TokenType.STAR) {
      Ident table = ident("table name");
      advance();
      advance();
      return new Star(token.position(), table);
    }
    Expr expr = expr();
    Ident alias = null;
    if (acceptKeyword("AS")) {
      alias = ident("column alias");
    } else if (at(TokenType.IDENT)) {
      alias = ident("column alias");
    }
    return new Projection(expr, alias);
  }

  private TableRef tableRef() {
    Ident name = ident("table name");
    Ident alias = null;
    if (acceptKeyword("AS")) {
      alias = ident("table alias");
    } else if (at(TokenType.IDENT)) {
      alias = ident("table alias");
    }
    return new TableRef(name, alias);
  }

  private Join join() {
    JoinKind kind;
    if (acceptKeyword("INNER")) {
      expectKeyword("JOIN");
      kind = JoinKind.INNER;
    } else if (acceptKeyword("LEFT")) {
      acceptKeyword("OUTER");
      expectKeyword("JOIN");
      kind = JoinKind.LEFT;
    } else if (acceptKeyword("JOIN")) {
      kind = JoinKind.INNER;
    } else {
      return null;
    }
    TableRef table = tableRef();
    expectKeyword("ON");
    return new Join(kind, table, expr());
  }

  private Insert insert() {
    expectKeyword("INSERT");
    expectKeyword("INTO");
    Ident table = ident("table name");
    List<Ident> columns = at(TokenType.LPAREN) ? identList("column name") : List.of();
    expectKeyword("VALUES");
    List<List<Expr>> rows = new ArrayList<>();
    do {
      expect(TokenType.LPAREN, "'('");
      List<Expr> row = new ArrayList<>();
      do {
        row.add(expr());
      } while (accept(TokenType.COMMA));
      expect(TokenType.RPAREN, "',' or ')'");
      rows.add(row);
    } while (accept(TokenType.COMMA));
    return new Insert(table, columns, rows);
  }

  private Update update() {
    expectKeyword("UPDATE");
    Ident table = ident("table name");
    expectKeyword("SET");
    List<Assignment> assignments = new ArrayList<>();
    do {
      Ident column = ident("column name");
      expect(TokenType.EQ, "'='");
      assignments.add(new Assignment(column, expr()));
    } while (accept(TokenType.COMMA));
    return new Update(table, assignments, acceptKeyword("WHERE") ? expr() : null);
  }

  private Delete delete() {
    expectKeyword("DELETE");
    expectKeyword("FROM");
    Ident table = ident("table name");
    return new Delete(table, acceptKeyword("WHERE") ? expr() : null);
  }

  private Statement create() {
    expectKeyword("CREATE");
    boolean unique = acceptKeyword("UNIQUE");
    if (!unique && acceptKeyword("TABLE")) {
      return createTable();
    }
    if (acceptKeyword("INDEX")) {
      return createIndex(unique);
    }
    throw error(unique ? "INDEX" : "TABLE, INDEX or UNIQUE INDEX");
  }

  private CreateTable createTable() {
    boolean ifNotExists = ifNotExists();
    Ident name = ident("table name");
    expect(TokenType.LPAREN, "'(' and the column definitions");
    List<ColumnDef> columns = new ArrayList<>();
    List<TableConstraint> constraints = new ArrayList<>();
    do {
      Token token = peek();
      if (acceptKeyword("PRIMARY")) {
        expectKeyword("KEY");
        constraints.add(
            new TableConstraint(
                token.position(), ConstraintKind.PRIMARY_KEY, identList("column name")));
      } else if (acceptKeyword("UNIQUE")) {
        constraints.add(
            new TableConstraint(token.position(), ConstraintKind.UNIQUE, identList("column name")));
      } else {
        columns.add(columnDef());
      }
    } while (accept(TokenType.COMMA));
    expect(TokenType.RPAREN, "',' or ')'");
    return new CreateTable(name, ifNotExists, columns, constraints);
  }

  private ColumnDef columnDef() {
    Ident name = ident("column name or constraint");
    Ident type = ident("column type");
    boolean primaryKey = false;
    boolean notNull = false;
    boolean unique = false;
    while (true) {
      if (acceptKeyword("PRIMARY")) {
        expectKeyword("KEY");
        primaryKey = true;
      } else if (acceptKeyword("NOT")) {
        expectKeyword("NULL");
        notNull = true;
      } else if (acceptKeyword("UNIQUE")) {
        unique = true;
      } else if (!acceptKeyword("NULL")) {
        return new ColumnDef(name, type, primaryKey, notNull, unique);
      }
    }
  }

  private CreateIndex createIndex(boolean unique) {
    boolean ifNotExists = ifNotExists();
    Ident name = ident("index name");
    expectKeyword("ON");
    Ident table = ident("table name");
    return new CreateIndex(name, unique, ifNotExists, table, identList("column name"));
  }

  private boolean ifNotExists() {
    if (!acceptKeyword("IF")) {
      return false;
    }
    expectKeyword("NOT");
    expectKeyword("EXISTS");
    return true;
  }

  private Statement drop() {
    expectKeyword("DROP");
    boolean table = acceptKeyword("TABLE");
    if (!table && !acceptKeyword("INDEX")) {
      throw error("TABLE or INDEX");
    }
    boolean ifExists = false;
    if (acceptKeyword("IF")) {
      expectKeyword("EXISTS");
      ifExists = true;
    }
    Ident name = ident(table ? "table name" : "index name");
    return table ? new DropTable(name, ifExists) : new DropIndex(name, ifExists);
  }

  private List<Ident> identList(String what) {
    expect(TokenType.LPAREN, "'('");
    List<Ident> names = new ArrayList<>();
    do {
      names.add(ident(what));
    } while (accept(TokenType.COMMA));
    expect(TokenType.RPAREN, "',' or ')'");
    return names;
  }

  // ---- expressions ----

  private Expr expr() {
    return or();
  }

  private Expr or() {
    Expr left = and();
    while (at("OR")) {
      Token op = advance();
      left = new Expr.Binary(op.position(), BinaryOp.OR, left, and());
    }
    return left;
  }

  private Expr and() {
    Expr left = not();
    while (at("AND")) {
      Token op = advance();
      left = new Expr.Binary(op.position(), BinaryOp.AND, left, not());
    }
    return left;
  }

  private Expr not() {
    if (at("NOT")) {
      Token op = advance();
      return new Expr.Unary(op.position(), UnaryOp.NOT, not());
    }
    return predicate();
  }

  private Expr predicate() {
    Expr left = additive();
    while (true) {
      Token token = peek();
      BinaryOp comparison = comparison(token.type());
      if (comparison != null) {
        advance();
        left = new Expr.Binary(token.position(), comparison, left, additive());
      } else if (at("IS")) {
        advance();
        boolean negated = acceptKeyword("NOT");
        expectKeyword("NULL");
        left = new Expr.IsNull(token.position(), left, negated);
      } else if (at("NOT") || at("LIKE") || at("IN") || at("BETWEEN")) {
        boolean negated = acceptKeyword("NOT");
        if (!at("LIKE") && !at("IN") && !at("BETWEEN")) {
          throw error("LIKE, IN or BETWEEN after NOT");
        }
        left = patternPredicate(token.position(), left, negated);
      } else {
        return left;
      }
    }
  }

  private Expr patternPredicate(Position position, Expr left, boolean negated) {
    Token keyword = advance();
    switch (keyword.text()) {
      case "LIKE":
        return new Expr.Like(position, left, additive(), negated);
      case "IN":
        {
          expect(TokenType.LPAREN, "'('");
          rejectSubquery();
          List<Expr> items = new ArrayList<>();
          do {
            items.add(expr());
          } while (accept(TokenType.COMMA));
          expect(TokenType.RPAREN, "',' or ')'");
          return new Expr.InList(position, left, items, negated);
        }
      default:
        {
          Expr low = additive();
          expectKeyword("AND");
          return new Expr.Between(position, left, low, additive(), negated);
        }
    }
  }

  private static BinaryOp comparison(TokenType type) {
    return switch (type) {
      case EQ -> BinaryOp.EQ;
      case NE -> BinaryOp.NE;
      case LT -> BinaryOp.LT;
      case LE -> BinaryOp.LE;
      case GT -> BinaryOp.GT;
      case GE -> BinaryOp.GE;
      default -> null;
    };
  }

  private Expr additive() {
    Expr left = multiplicative();
    while (at(TokenType.PLUS) || at(TokenType.MINUS)) {
      Token op = advance();
      left =
          new Expr.Binary(
              op.position(),
              op.type() == TokenType.PLUS ? BinaryOp.ADD : BinaryOp.SUB,
              left,
              multiplicative());
    }
    return left;
  }

  private Expr multiplicative() {
    Expr left = unary();
    while (at(TokenType.STAR) || at(TokenType.SLASH) || at(TokenType.PERCENT)) {
      Token op = advance();
      BinaryOp binary =
          switch (op.type()) {
            case STAR -> BinaryOp.MUL;
            case SLASH -> BinaryOp.DIV;
            default -> BinaryOp.MOD;
          };
      left = new Expr.Binary(op.position(), binary, left, unary());
    }
    return left;
  }

  private Expr unary() {
    Token token = peek();
    if (accept(TokenType.PLUS)) {
      return unary();
    }
    if (accept(TokenType.MINUS)) {
      Token next = peek();
      if (next.type() == TokenType.INTEGER) {
        advance();
        return new Expr.IntLiteral(token.position(), integer("-" + next.text(), next.position()));
      }
      return negate(token.position(), unary());
    }
    return primary();
  }

  /** Negating a number gives a number, so that every tree has one canonical printed form. */
  private static Expr negate(Position position, Expr operand) {
    if (operand instanceof Expr.IntLiteral literal && literal.value() != Long.MIN_VALUE) {
      return new Expr.IntLiteral(position, -literal.value());
    }
    if (operand instanceof Expr.DoubleLiteral literal) {
      return new Expr.DoubleLiteral(position, -literal.value());
    }
    return new Expr.Unary(position, UnaryOp.NEG, operand);
  }

  private Expr primary() {
    Token token = peek();
    Position position = token.position();
    switch (token.type()) {
      case INTEGER:
        advance();
        return new Expr.IntLiteral(position, integer(token.text(), position));
      case FLOAT:
        advance();
        return new Expr.DoubleLiteral(position, Double.parseDouble(token.text()));
      case STRING:
        advance();
        return new Expr.StringLiteral(position, token.text());
      case PARAM:
        advance();
        return new Expr.Parameter(position, parameters++);
      case LPAREN:
        {
          advance();
          rejectSubquery();
          Expr inner = expr();
          expect(TokenType.RPAREN, "')'");
          return inner;
        }
      case IDENT:
        return nameOrCall();
      case KEYWORD:
        switch (token.text()) {
          case "TRUE":
            advance();
            return new Expr.BoolLiteral(position, true);
          case "FALSE":
            advance();
            return new Expr.BoolLiteral(position, false);
          case "NULL":
            advance();
            return new Expr.NullLiteral(position);
          default:
            break;
        }
        break;
      default:
        break;
    }
    throw error("expression");
  }

  private Expr nameOrCall() {
    Ident first = ident("name");
    if (accept(TokenType.LPAREN)) {
      if (accept(TokenType.STAR)) {
        expect(TokenType.RPAREN, "')'");
        return new Expr.Call(first, List.of(), true, false);
      }
      boolean distinct = acceptKeyword("DISTINCT");
      List<Expr> args = new ArrayList<>();
      if (!at(TokenType.RPAREN)) {
        do {
          args.add(expr());
        } while (accept(TokenType.COMMA));
      }
      expect(TokenType.RPAREN, "',' or ')'");
      return new Expr.Call(first, args, false, distinct);
    }
    if (accept(TokenType.DOT)) {
      return new Expr.ColumnRef(first, ident("column name"));
    }
    return new Expr.ColumnRef(null, first);
  }

  private void rejectSubquery() {
    if (at("SELECT")) {
      throw new SqlSyntaxException("subqueries are not supported", peek().position());
    }
  }

  private long integer(String text, Position position) {
    try {
      return Long.parseLong(text);
    } catch (NumberFormatException e) {
      throw new SqlSyntaxException(
          "integer " + text + " does not fit in 64 bits; write it with a decimal point", position);
    }
  }

  // ---- token helpers ----

  private Token peek() {
    return tokens.get(index);
  }

  private Token peek(int ahead) {
    return tokens.get(Math.min(index + ahead, tokens.size() - 1));
  }

  private Token advance() {
    Token token = tokens.get(index);
    if (token.type() != TokenType.EOF) {
      index++;
    }
    return token;
  }

  private boolean at(TokenType type) {
    return peek().type() == type;
  }

  private boolean at(String keyword) {
    return peek().isKeyword(keyword);
  }

  private boolean accept(TokenType type) {
    if (at(type)) {
      advance();
      return true;
    }
    return false;
  }

  private boolean acceptKeyword(String keyword) {
    if (at(keyword)) {
      advance();
      return true;
    }
    return false;
  }

  private void expect(TokenType type, String what) {
    if (!accept(type)) {
      throw error(what);
    }
  }

  private void expectKeyword(String keyword) {
    if (!acceptKeyword(keyword)) {
      throw error(keyword);
    }
  }

  private Ident ident(String what) {
    Token token = peek();
    if (token.type() != TokenType.IDENT) {
      if (token.type() == TokenType.KEYWORD) {
        throw new SqlSyntaxException(
            "expected "
                + what
                + " but found keyword '"
                + token.text()
                + "' (write it in double quotes to use it as a name)",
            token.position());
      }
      throw error(what);
    }
    advance();
    return new Ident(token.text(), token.position());
  }

  private SqlSyntaxException error(String expected) {
    Token token = peek();
    return new SqlSyntaxException(
        "expected " + expected + " but found " + token.describe(), token.position());
  }
}
