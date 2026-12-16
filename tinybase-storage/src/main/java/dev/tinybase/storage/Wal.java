package dev.tinybase.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32C;

/**
 * A redo-only write-ahead log. A transaction is logged only when it commits: one {@code PAGE}
 * record per changed byte range of a page (page id, offset, new bytes) followed by a {@code COMMIT}
 * record, all written with a single call and forced to disk before the commit returns. Data pages
 * of an uncommitted transaction never reach the data file (no-steal), so there is nothing to undo.
 *
 * <p>File layout: a 16-byte header (magic and the LSN of the first record) and then records {@code
 * length(4) | crc32c(4) | type(1) | payload}, where the checksum covers type and payload. The LSN
 * of a record is the LSN of the file start plus its offset, so it grows across resets. Reading
 * stops at the first record that is incomplete or fails its checksum, which is how a torn write at
 * the end of the log is recognized; a transaction without a complete {@code COMMIT} is ignored.
 */
public final class Wal implements AutoCloseable {

  /** One changed byte range of a page. */
  record PageChange(int pageId, int offset, byte[] bytes) {}

  private static final byte[] MAGIC = "TBWAL001".getBytes(StandardCharsets.US_ASCII);
  private static final int HEADER_SIZE = 16;
  private static final int RECORD_HEADER = 8;
  private static final byte PAGE = 1;
  private static final byte COMMIT = 2;

  private final FileChannel channel;
  private final boolean sync;
  private long baseLsn;
  private long size;

  private Wal(FileChannel channel, boolean sync, long baseLsn, long size) {
    this.channel = channel;
    this.sync = sync;
    this.baseLsn = baseLsn;
    this.size = size;
  }

  /**
   * Replays the committed transactions of the log at {@code path} into the data file and empties
   * the log. Call before using the pager. Does nothing if there is no log.
   *
   * @return the number of transactions replayed
   */
  static int recover(Pager pager, Path path) {
    if (!path.toFile().exists()) {
      return 0;
    }
    int replayed = 0;
    try (FileChannel channel =
        FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
      List<PageChange> pending = new ArrayList<>();
      long position = HEADER_SIZE;
      long end = channel.size();
      ByteBuffer page = ByteBuffer.allocate(PageLayout.PAGE_SIZE);
      while (end >= HEADER_SIZE) {
        byte[] body = readRecord(channel, position, end);
        if (body == null) {
          break;
        }
        position += RECORD_HEADER + body.length;
        if (body[0] == PAGE) {
          pending.add(decodePage(body));
        } else if (body[0] == COMMIT) {
          apply(pager, pending, page);
          pending.clear();
          replayed++;
        } else {
          break;
        }
      }
      if (replayed > 0) {
        pager.reloadHeader();
      }
      pager.sync();
      channel.truncate(0);
    } catch (IOException e) {
      throw new StorageException("cannot recover from " + path, e);
    }
    return replayed;
  }

  /** Opens the log, creating it when missing. It must be empty or freshly recovered. */
  public static Wal open(Path path, boolean sync) {
    try {
      FileChannel channel =
          FileChannel.open(
              path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
      boolean existing = channel.size() >= HEADER_SIZE;
      long base = 0;
      if (existing) {
        ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE);
        channel.read(header, 0);
        base = header.getLong(MAGIC.length);
      }
      Wal wal = new Wal(channel, sync, base, existing ? channel.size() : HEADER_SIZE);
      if (!existing) {
        wal.writeHeader();
      }
      return wal;
    } catch (IOException e) {
      throw new StorageException("cannot open " + path, e);
    }
  }

  /** The LSN the next record will get. */
  synchronized long nextLsn() {
    return baseLsn + size;
  }

  /** Bytes used by the log including its header. */
  public synchronized long size() {
    return size;
  }

  /** Appends the changes of one transaction and a commit record, and forces them to disk. */
  synchronized void commit(List<PageChange> changes) {
    int total = RECORD_HEADER + 1 + Long.BYTES;
    for (PageChange change : changes) {
      total += RECORD_HEADER + 1 + 4 + 2 + 2 + change.bytes().length;
    }
    ByteBuffer out = ByteBuffer.allocate(total);
    for (PageChange change : changes) {
      ByteBuffer body = ByteBuffer.allocate(1 + 4 + 2 + 2 + change.bytes().length);
      body.put(PAGE)
          .putInt(change.pageId())
          .putShort((short) change.offset())
          .putShort((short) change.bytes().length)
          .put(change.bytes());
      frame(out, body.array());
    }
    frame(out, ByteBuffer.allocate(1 + Long.BYTES).put(COMMIT).putLong(nextLsn()).array());
    out.flip();
    try {
      while (out.hasRemaining()) {
        channel.write(out, size + out.position());
      }
      if (sync) {
        channel.force(false);
      }
    } catch (IOException e) {
      throw new StorageException("cannot append to the write-ahead log", e);
    }
    size += total;
  }

  /** Empties the log after a checkpoint; LSNs keep growing. */
  synchronized void reset() {
    try {
      baseLsn += size;
      channel.truncate(0);
      writeHeader();
    } catch (IOException e) {
      throw new StorageException("cannot reset the write-ahead log", e);
    }
  }

  @Override
  public synchronized void close() {
    try {
      channel.close();
    } catch (IOException e) {
      throw new StorageException("cannot close the write-ahead log", e);
    }
  }

  private synchronized void writeHeader() throws IOException {
    ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE);
    header.put(MAGIC).putLong(baseLsn).flip();
    channel.write(header, 0);
    if (sync) {
      channel.force(true);
    }
    size = HEADER_SIZE;
  }

  private static void frame(ByteBuffer out, byte[] body) {
    CRC32C crc = new CRC32C();
    crc.update(body);
    out.putInt(body.length).putInt((int) crc.getValue()).put(body);
  }

  /** Reads the record at {@code position}, or returns null if it is incomplete or damaged. */
  private static byte[] readRecord(FileChannel channel, long position, long end)
      throws IOException {
    if (position + RECORD_HEADER > end) {
      return null;
    }
    ByteBuffer header = ByteBuffer.allocate(RECORD_HEADER);
    channel.read(header, position);
    int length = header.getInt(0);
    if (length < 1 || position + RECORD_HEADER + length > end) {
      return null;
    }
    ByteBuffer body = ByteBuffer.allocate(length);
    while (body.hasRemaining()) {
      if (channel.read(body, position + RECORD_HEADER + body.position()) < 0) {
        return null;
      }
    }
    CRC32C crc = new CRC32C();
    crc.update(body.array());
    return (int) crc.getValue() == header.getInt(4) ? body.array() : null;
  }

  private static PageChange decodePage(byte[] body) {
    ByteBuffer in = ByteBuffer.wrap(body, 1, body.length - 1);
    int pageId = in.getInt();
    int offset = in.getShort() & 0xFFFF;
    int length = in.getShort() & 0xFFFF;
    byte[] bytes = new byte[length];
    in.get(bytes);
    return new PageChange(pageId, offset, bytes);
  }

  private static void apply(Pager pager, List<PageChange> changes, ByteBuffer page) {
    for (PageChange change : changes) {
      pager.readLenient(change.pageId(), page);
      page.put(change.offset(), change.bytes());
      pager.writeRaw(change.pageId(), page);
    }
  }
}
