package dev.tinybase.pg;

import java.nio.charset.StandardCharsets;

/**
 * Reads the fields of one message. Every read is checked against the end of the message, so a
 * message that is shorter than its fields claim ends the connection instead of reading garbage.
 */
final class Reader {

  private final byte[] data;
  private int position;

  Reader(byte[] data) {
    this.data = data;
  }

  private void require(long count) {
    if (count < 0 || position + count > data.length) {
      throw PgException.violation("invalid message format");
    }
  }

  int byteValue() {
    require(1);
    return data[position++] & 0xFF;
  }

  /** A signed 16-bit number. */
  int int16() {
    require(2);
    int value = (short) (((data[position] & 0xFF) << 8) | (data[position + 1] & 0xFF));
    position += 2;
    return value;
  }

  int int32() {
    require(4);
    int value = 0;
    for (int i = 0; i < 4; i++) {
      value = (value << 8) | (data[position + i] & 0xFF);
    }
    position += 4;
    return value;
  }

  byte[] bytes(int count) {
    require(count);
    byte[] value = new byte[count];
    System.arraycopy(data, position, value, 0, count);
    position += count;
    return value;
  }

  /** A string up to the next zero byte. */
  String cstr() {
    int end = position;
    while (end < data.length && data[end] != 0) {
      end++;
    }
    if (end >= data.length) {
      throw PgException.violation("invalid message format");
    }
    String value = new String(data, position, end - position, StandardCharsets.UTF_8);
    position = end + 1;
    return value;
  }

  boolean atEnd() {
    return position >= data.length;
  }

  /** Fails unless the whole message was read. */
  void finish() {
    if (!atEnd()) {
      throw PgException.violation("invalid message format");
    }
  }
}
