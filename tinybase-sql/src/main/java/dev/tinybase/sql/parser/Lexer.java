package dev.tinybase.sql.parser;

import dev.tinybase.sql.Position;
import dev.tinybase.sql.SqlSyntaxException;
import dev.tinybase.sql.ast.Keywords;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Splits SQL text into tokens. Names are case-insensitive and folded to lower case; double quotes
 * allow any characters in a name. Strings use single quotes with two quotes as an escaped quote. A
 * double dash starts a comment to the end of the line; slash-star starts a block comment.
 */
final class Lexer {

  private final String sql;
  private int index;
  private int line = 1;
  private int column = 1;

  private Lexer(String sql) {
    this.sql = sql;
  }

  static List<Token> tokenize(String sql) {
    Lexer lexer = new Lexer(sql);
    List<Token> tokens = new ArrayList<>();
    Token token;
    do {
      token = lexer.next();
      tokens.add(token);
    } while (token.type() != TokenType.EOF);
    return tokens;
  }

  private Token next() {
    skipBlanksAndComments();
    Position start = position();
    if (index >= sql.length()) {
      return new Token(TokenType.EOF, "", start);
    }
    char c = sql.charAt(index);
    if (isNameStart(c)) {
      return word(start);
    }
    if (isDigit(c) || (c == '.' && isDigit(peek(1)))) {
      return number(start);
    }
    return switch (c) {
      case '\'' -> string(start);
      case '"' -> quotedName(start);
      case '(' -> symbol(TokenType.LPAREN, 1, start);
      case ')' -> symbol(TokenType.RPAREN, 1, start);
      case ',' -> symbol(TokenType.COMMA, 1, start);
      case ';' -> symbol(TokenType.SEMICOLON, 1, start);
      case '.' -> symbol(TokenType.DOT, 1, start);
      case '*' -> symbol(TokenType.STAR, 1, start);
      case '+' -> symbol(TokenType.PLUS, 1, start);
      case '-' -> symbol(TokenType.MINUS, 1, start);
      case '/' -> symbol(TokenType.SLASH, 1, start);
      case '%' -> symbol(TokenType.PERCENT, 1, start);
      case '?' -> symbol(TokenType.PARAM, 1, start);
      case '=' -> symbol(TokenType.EQ, peek(1) == '=' ? 2 : 1, start);
      case '<' -> less(start);
      case '>' -> peek(1) == '=' ? symbol(TokenType.GE, 2, start) : symbol(TokenType.GT, 1, start);
      case '!' -> {
        if (peek(1) != '=') {
          throw new SqlSyntaxException("unexpected character '!' (did you mean '!='?)", start);
        }
        yield symbol(TokenType.NE, 2, start);
      }
      default -> throw new SqlSyntaxException("unexpected character '" + printable(c) + "'", start);
    };
  }

  private Token less(Position start) {
    if (peek(1) == '=') {
      return symbol(TokenType.LE, 2, start);
    }
    return peek(1) == '>' ? symbol(TokenType.NE, 2, start) : symbol(TokenType.LT, 1, start);
  }

  private Token word(Position start) {
    int from = index;
    while (index < sql.length() && isNamePart(sql.charAt(index))) {
      advance();
    }
    String text = sql.substring(from, index);
    return Keywords.isKeyword(text)
        ? new Token(TokenType.KEYWORD, text.toUpperCase(Locale.ROOT), start)
        : new Token(TokenType.IDENT, text.toLowerCase(Locale.ROOT), start);
  }

  private Token number(Position start) {
    int from = index;
    boolean isFloat = false;
    while (isDigit(peek(0))) {
      advance();
    }
    if (peek(0) == '.') {
      isFloat = true;
      advance();
      while (isDigit(peek(0))) {
        advance();
      }
    }
    if (peek(0) == 'e' || peek(0) == 'E') {
      int sign = peek(1) == '+' || peek(1) == '-' ? 1 : 0;
      if (isDigit(peek(1 + sign))) {
        isFloat = true;
        advance();
        if (sign == 1) {
          advance();
        }
        while (isDigit(peek(0))) {
          advance();
        }
      }
    }
    if (isNameStart(peek(0))) {
      throw new SqlSyntaxException(
          "malformed number '" + sql.substring(from, index + 1) + "'", start);
    }
    String text = sql.substring(from, index);
    if (isFloat && Double.isInfinite(Double.parseDouble(text))) {
      throw new SqlSyntaxException("number '" + text + "' is out of range", start);
    }
    return new Token(isFloat ? TokenType.FLOAT : TokenType.INTEGER, text, start);
  }

  private Token string(Position start) {
    return new Token(TokenType.STRING, quoted('\'', "string, missing closing '", start), start);
  }

  private Token quotedName(Position start) {
    String name = quoted('"', "quoted name, missing closing \"", start);
    if (name.isEmpty()) {
      throw new SqlSyntaxException("a quoted name cannot be empty", start);
    }
    return new Token(TokenType.IDENT, name.toLowerCase(Locale.ROOT), start);
  }

  /** Reads up to the closing quote; a doubled quote stands for one quote character. */
  private String quoted(char quote, String unterminated, Position start) {
    advance();
    StringBuilder text = new StringBuilder();
    while (true) {
      if (index >= sql.length()) {
        throw new SqlSyntaxException("unterminated " + unterminated, start);
      }
      char c = sql.charAt(index);
      advance();
      if (c != quote) {
        text.append(c);
      } else if (peek(0) == quote) {
        text.append(quote);
        advance();
      } else {
        return text.toString();
      }
    }
  }

  private Token symbol(TokenType type, int length, Position start) {
    String text = sql.substring(index, index + length);
    for (int i = 0; i < length; i++) {
      advance();
    }
    return new Token(type, text, start);
  }

  private void skipBlanksAndComments() {
    while (index < sql.length()) {
      char c = sql.charAt(index);
      if (Character.isWhitespace(c)) {
        advance();
      } else if (c == '-' && peek(1) == '-') {
        while (index < sql.length() && sql.charAt(index) != '\n') {
          advance();
        }
      } else if (c == '/' && peek(1) == '*') {
        skipBlockComment();
      } else {
        return;
      }
    }
  }

  private void skipBlockComment() {
    Position start = position();
    advance();
    advance();
    while (!(peek(0) == '*' && peek(1) == '/')) {
      if (index >= sql.length()) {
        throw new SqlSyntaxException("unterminated comment, missing */", start);
      }
      advance();
    }
    advance();
    advance();
  }

  private void advance() {
    if (sql.charAt(index) == '\n') {
      line++;
      column = 1;
    } else {
      column++;
    }
    index++;
  }

  private char peek(int ahead) {
    int at = index + ahead;
    return at < sql.length() ? sql.charAt(at) : '\0';
  }

  private Position position() {
    return new Position(line, column);
  }

  private static boolean isDigit(char c) {
    return c >= '0' && c <= '9';
  }

  private static boolean isNameStart(char c) {
    return c == '_' || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
  }

  private static boolean isNamePart(char c) {
    return isNameStart(c) || isDigit(c);
  }

  private static String printable(char c) {
    return Character.isISOControl(c) ? String.format("\\u%04x", (int) c) : String.valueOf(c);
  }
}
