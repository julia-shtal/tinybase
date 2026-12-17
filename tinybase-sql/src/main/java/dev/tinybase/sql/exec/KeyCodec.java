package dev.tinybase.sql.exec;

import dev.tinybase.sql.catalog.SqlType;
import dev.tinybase.storage.btree.BTree;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * Turns typed values into byte strings whose unsigned byte order equals the SQL order (NULL first),
 * so a B+tree keyed by them sorts rows by primary key or index columns.
 *
 * <p>Every value starts with a tag byte (0 = NULL, 1 = value). INT is the big-endian long with the
 * sign bit flipped; DOUBLE is the IEEE bit pattern adjusted so that the order is numeric; BOOL is
 * one byte; TEXT is UTF-8 with 0x00 written as 0x00 0xFF and ended by 0x00 0x00. Each encoding is
 * self-delimiting, so concatenated columns compare column by column and a prefix of columns can be
 * used as a range.
 */
final class KeyCodec {

  private static final int NULL_TAG = 0;
  private static final int VALUE_TAG = 1;

  private KeyCodec() {}

  /** Encodes the columns at {@code ordinals} of {@code row}. */
  static byte[] encode(Object[] row, List<Integer> ordinals, List<SqlType> types) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (int ordinal : ordinals) {
      write(out, row[ordinal], types.get(ordinal));
    }
    return out.toByteArray();
  }

  /** Concatenates two encoded parts, rejecting keys the tree cannot store. */
  static byte[] concat(byte[] a, byte[] b) {
    byte[] key = new byte[a.length + b.length];
    System.arraycopy(a, 0, key, 0, a.length);
    System.arraycopy(b, 0, key, a.length, b.length);
    return checkLength(key);
  }

  static byte[] checkLength(byte[] key) {
    if (key.length > BTree.MAX_KEY_SIZE) {
      throw new SqlExecutionException(
          "key of " + key.length + " bytes is longer than the limit of " + BTree.MAX_KEY_SIZE);
    }
    return key;
  }

  /** The encoding of one non-null value. */
  static byte[] encodeValue(Object value, SqlType type) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    write(out, value, type);
    return out.toByteArray();
  }

  /**
   * Returns the position after the encoded columns of an index entry that start at {@code pos},
   * where the row key begins.
   */
  static int skip(byte[] key, int pos, List<Integer> ordinals, List<SqlType> types) {
    int at = pos;
    for (int ordinal : ordinals) {
      if (key[at++] == NULL_TAG) {
        continue;
      }
      switch (types.get(ordinal)) {
        case INT, DOUBLE -> at += Long.BYTES;
        case BOOL -> at += 1;
        case TEXT -> {
          while (true) {
            byte b = key[at++];
            if (b == 0) {
              if (key[at++] == 0) {
                break;
              }
            }
          }
        }
        case UNKNOWN -> throw new SqlExecutionException("cannot index a value of unknown type");
      }
    }
    return at;
  }

  /** The key of a row in a table without primary key. */
  static byte[] rowid(long id) {
    return ByteBuffer.allocate(Long.BYTES).putLong(id).array();
  }

  static long rowidOf(byte[] key) {
    return ByteBuffer.wrap(key).getLong();
  }

  /** The smallest byte string above every string that starts with {@code prefix}, or null. */
  static byte[] prefixEnd(byte[] prefix) {
    int last = prefix.length - 1;
    while (last >= 0 && prefix[last] == (byte) 0xFF) {
      last--;
    }
    if (last < 0) {
      return null;
    }
    byte[] end = Arrays.copyOf(prefix, last + 1);
    end[last]++;
    return end;
  }

  private static void write(ByteArrayOutputStream out, Object value, SqlType type) {
    if (value == null) {
      out.write(NULL_TAG);
      return;
    }
    out.write(VALUE_TAG);
    switch (type) {
      case INT -> writeLong(out, (Long) value ^ Long.MIN_VALUE);
      case DOUBLE -> {
        long bits = Double.doubleToLongBits((Double) value);
        writeLong(out, bits < 0 ? ~bits : bits ^ Long.MIN_VALUE);
      }
      case BOOL -> out.write((Boolean) value ? 1 : 0);
      case TEXT -> {
        for (byte b : ((String) value).getBytes(StandardCharsets.UTF_8)) {
          out.write(b);
          if (b == 0) {
            out.write(0xFF);
          }
        }
        out.write(0);
        out.write(0);
      }
      case UNKNOWN -> throw new SqlExecutionException("cannot index a value of unknown type");
    }
  }

  private static void writeLong(ByteArrayOutputStream out, long value) {
    for (int shift = 56; shift >= 0; shift -= 8) {
      out.write((int) (value >>> shift));
    }
  }
}
