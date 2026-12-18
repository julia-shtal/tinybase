package dev.tinybase.pg;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** A growing byte buffer with the encodings of the protocol: big-endian numbers and C strings. */
final class Buf {

  private byte[] data = new byte[64];
  private int size;

  private void ensure(int extra) {
    if (size + extra > data.length) {
      data = Arrays.copyOf(data, Math.max(data.length * 2, size + extra));
    }
  }

  Buf byteValue(int value) {
    ensure(1);
    data[size++] = (byte) value;
    return this;
  }

  Buf int16(int value) {
    ensure(2);
    data[size++] = (byte) (value >> 8);
    data[size++] = (byte) value;
    return this;
  }

  Buf int32(int value) {
    ensure(4);
    for (int shift = 24; shift >= 0; shift -= 8) {
      data[size++] = (byte) (value >> shift);
    }
    return this;
  }

  Buf int64(long value) {
    ensure(8);
    for (int shift = 56; shift >= 0; shift -= 8) {
      data[size++] = (byte) (value >> shift);
    }
    return this;
  }

  Buf bytes(byte[] value) {
    ensure(value.length);
    System.arraycopy(value, 0, data, size, value.length);
    size += value.length;
    return this;
  }

  /** A string followed by a zero byte. */
  Buf cstr(String value) {
    return bytes(value.getBytes(StandardCharsets.UTF_8)).byteValue(0);
  }

  int size() {
    return size;
  }

  byte[] array() {
    return data;
  }
}
