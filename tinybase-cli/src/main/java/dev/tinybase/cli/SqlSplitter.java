package dev.tinybase.cli;

import java.util.ArrayList;
import java.util.List;

/**
 * Cuts typed text into statements at semicolons, ignoring semicolons inside string literals, quoted
 * names and comments, so that a statement can span several lines.
 */
final class SqlSplitter {

  /** The complete statements (without their semicolon) and the unfinished text after them. */
  record Split(List<String> statements, String rest) {}

  private enum State {
    CODE,
    STRING,
    NAME,
    LINE_COMMENT,
    BLOCK_COMMENT
  }

  private SqlSplitter() {}

  static Split split(String text) {
    List<String> statements = new ArrayList<>();
    State state = State.CODE;
    int start = 0;
    boolean meaningful = false;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      char next = i + 1 < text.length() ? text.charAt(i + 1) : '\0';
      switch (state) {
        case CODE -> {
          if (c == ';') {
            if (meaningful) {
              statements.add(text.substring(start, i).strip());
            }
            start = i + 1;
            meaningful = false;
          } else if (c == '-' && next == '-') {
            state = State.LINE_COMMENT;
            i++;
          } else if (c == '/' && next == '*') {
            state = State.BLOCK_COMMENT;
            i++;
          } else if (!Character.isWhitespace(c)) {
            meaningful = true;
            if (c == '\'') {
              state = State.STRING;
            } else if (c == '"') {
              state = State.NAME;
            }
          }
        }
        case STRING -> {
          if (c == '\'') {
            state = State.CODE;
          }
        }
        case NAME -> {
          if (c == '"') {
            state = State.CODE;
          }
        }
        case LINE_COMMENT -> {
          if (c == '\n') {
            state = State.CODE;
          }
        }
        case BLOCK_COMMENT -> {
          if (c == '*' && next == '/') {
            state = State.CODE;
            i++;
          }
        }
      }
    }
    String rest = meaningful || state != State.CODE ? text.substring(start) : "";
    return new Split(List.copyOf(statements), rest);
  }
}
