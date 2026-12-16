package dev.tinybase.sql.exec;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** Reads and writes rows of runtime values for temporary files; each value has a tag byte. */
final class RowIo {

  private static final int NULL = 0;
  private static final int LONG = 1;
  private static final int DOUBLE = 2;
  private static final int TEXT = 3;
  private static final int TRUE = 4;
  private static final int FALSE = 5;

  private RowIo() {}

  static void write(DataOutputStream out, Object[] row) throws IOException {
    out.writeInt(row.length);
    for (Object value : row) {
      switch (value) {
        case null -> out.writeByte(NULL);
        case Long l -> {
          out.writeByte(LONG);
          out.writeLong(l);
        }
        case Double d -> {
          out.writeByte(DOUBLE);
          out.writeDouble(d);
        }
        case String s -> {
          out.writeByte(TEXT);
          byte[] bytes = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
          out.writeInt(bytes.length);
          out.write(bytes);
        }
        case Boolean b -> out.writeByte(b ? TRUE : FALSE);
        default ->
            throw new SqlExecutionException("cannot spill value of " + value.getClass().getName());
      }
    }
  }

  /** Reads the next row; throws {@link java.io.EOFException} at the end of the stream. */
  static Object[] read(DataInputStream in) throws IOException {
    Object[] row = new Object[in.readInt()];
    for (int i = 0; i < row.length; i++) {
      int tag = in.readByte();
      row[i] =
          switch (tag) {
            case NULL -> null;
            case LONG -> in.readLong();
            case DOUBLE -> in.readDouble();
            case TEXT -> {
              byte[] bytes = new byte[in.readInt()];
              in.readFully(bytes);
              yield new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            }
            case TRUE -> true;
            case FALSE -> false;
            default -> throw new IOException("bad tag " + tag + " in run file");
          };
    }
    return row;
  }
}
