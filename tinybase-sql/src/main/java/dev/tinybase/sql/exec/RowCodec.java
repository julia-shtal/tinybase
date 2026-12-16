package dev.tinybase.sql.exec;

import dev.tinybase.sql.catalog.SqlType;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Row format: a null bitmap (bit set = NULL), then the fixed-width fields of the non-null INT,
 * DOUBLE and BOOL columns in column order, then for the non-null TEXT columns the end offset of
 * each string (4 bytes, relative to the start of the string data) followed by the UTF-8 data.
 */
final class RowCodec {

  private RowCodec() {}

  static byte[] encode(Object[] row, List<SqlType> types) {
    int count = types.size();
    int bitmap = (count + 7) / 8;
    int fixed = 0;
    int texts = 0;
    int textBytes = 0;
    byte[][] encoded = new byte[count][];
    for (int i = 0; i < count; i++) {
      if (row[i] == null) {
        continue;
      }
      switch (types.get(i)) {
        case INT, DOUBLE -> fixed += Long.BYTES;
        case BOOL -> fixed += 1;
        case TEXT -> {
          encoded[i] = ((String) row[i]).getBytes(StandardCharsets.UTF_8);
          texts++;
          textBytes += encoded[i].length;
        }
        case UNKNOWN -> throw new SqlExecutionException("cannot store a value of unknown type");
      }
    }
    ByteBuffer out = ByteBuffer.allocate(bitmap + fixed + 4 * texts + textBytes);
    for (int i = 0; i < count; i++) {
      if (row[i] == null) {
        int at = i / 8;
        out.put(at, (byte) (out.get(at) | (1 << (i % 8))));
      }
    }
    out.position(bitmap);
    for (int i = 0; i < count; i++) {
      if (row[i] == null) {
        continue;
      }
      switch (types.get(i)) {
        case INT -> out.putLong((Long) row[i]);
        case DOUBLE -> out.putDouble((Double) row[i]);
        case BOOL -> out.put((byte) ((Boolean) row[i] ? 1 : 0));
        default -> {}
      }
    }
    int end = 0;
    for (int i = 0; i < count; i++) {
      if (encoded[i] != null) {
        end += encoded[i].length;
        out.putInt(end);
      }
    }
    for (int i = 0; i < count; i++) {
      if (encoded[i] != null) {
        out.put(encoded[i]);
      }
    }
    return out.array();
  }

  static Object[] decode(byte[] data, List<SqlType> types) {
    int count = types.size();
    int bitmap = (count + 7) / 8;
    ByteBuffer in = ByteBuffer.wrap(data);
    Object[] row = new Object[count];
    boolean[] isNull = new boolean[count];
    int texts = 0;
    int position = bitmap;
    for (int i = 0; i < count; i++) {
      isNull[i] = (data[i / 8] & (1 << (i % 8))) != 0;
      if (isNull[i]) {
        continue;
      }
      switch (types.get(i)) {
        case INT -> {
          row[i] = in.getLong(position);
          position += Long.BYTES;
        }
        case DOUBLE -> {
          row[i] = in.getDouble(position);
          position += Long.BYTES;
        }
        case BOOL -> row[i] = data[position++] != 0;
        case TEXT -> texts++;
        case UNKNOWN -> throw new SqlExecutionException("cannot read a value of unknown type");
      }
    }
    int offsets = position;
    int dataStart = offsets + 4 * texts;
    int previous = 0;
    int seen = 0;
    for (int i = 0; i < count; i++) {
      if (!isNull[i] && types.get(i) == SqlType.TEXT) {
        int end = in.getInt(offsets + 4 * seen++);
        row[i] = new String(data, dataStart + previous, end - previous, StandardCharsets.UTF_8);
        previous = end;
      }
    }
    return row;
  }
}
