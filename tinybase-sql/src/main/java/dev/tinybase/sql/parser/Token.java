package dev.tinybase.sql.parser;

import dev.tinybase.sql.Position;

/**
 * One lexical element. {@code text} is the upper-case word for keywords, the lower-case name for
 * identifiers, the decoded content for strings and the source text for everything else.
 */
record Token(TokenType type, String text, Position position) {

  boolean isKeyword(String keyword) {
    return type == TokenType.KEYWORD && text.equals(keyword);
  }

  /** How the token is named in an error message. */
  String describe() {
    return switch (type) {
      case EOF -> "end of input";
      case STRING -> "string '" + text + "'";
      case IDENT -> "name '" + text + "'";
      case PARAM -> "'?'";
      default -> "'" + text + "'";
    };
  }
}
