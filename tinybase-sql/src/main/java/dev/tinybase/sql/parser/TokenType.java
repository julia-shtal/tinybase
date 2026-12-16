package dev.tinybase.sql.parser;

enum TokenType {
  IDENT,
  KEYWORD,
  INTEGER,
  FLOAT,
  STRING,
  PARAM,
  LPAREN,
  RPAREN,
  COMMA,
  SEMICOLON,
  DOT,
  STAR,
  PLUS,
  MINUS,
  SLASH,
  PERCENT,
  EQ,
  NE,
  LT,
  LE,
  GT,
  GE,
  EOF
}
