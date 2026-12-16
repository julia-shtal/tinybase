package dev.tinybase.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.zip.CRC32C;

/**
 * Reads and writes fixed-size pages of a single database file and manages page allocation.
 *
 * <p>Page 0 is the file header (magic, format version, page size, page count, catalog root and the
 * head of the free list). Freed pages form a singly linked list through their first payload int.
 * Every page written carries a CRC32C that is verified on every read. The header page and the free
 * list are maintained by the pager; other pages are read and written by the buffer pool.
 */
public final class Pager implements AutoCloseable {

  public static final int FORMAT_VERSION = 1;

  private static final byte[] MAGIC = "TINYBASE".getBytes(StandardCharsets.US_ASCII);
  private static final int MAGIC_OFFSET = PageLayout.HEADER_SIZE;
  private static final int VERSION_OFFSET = MAGIC_OFFSET + 8;
  private static final int PAGE_SIZE_OFFSET = VERSION_OFFSET + 4;
  private static final int PAGE_COUNT_OFFSET = PAGE_SIZE_OFFSET + 4;
  private static final int CATALOG_ROOT_OFFSET = PAGE_COUNT_OFFSET + 4;
  private static final int FREE_LIST_HEAD_OFFSET = CATALOG_ROOT_OFFSET + 4;
  private static final int FREE_NEXT_OFFSET = PageLayout.HEADER_SIZE;
  private static final int HEADER_PAGE_ID = 0;
  private static final int NO_PAGE = 0;

  private final FileChannel channel;
  private final FileLock lock;
  private final ByteBuffer scratch = ByteBuffer.allocate(PageLayout.PAGE_SIZE);
  private int pageCount;
  private int catalogRoot;
  private int freeListHead;
  private boolean closed;

  private Pager(FileChannel channel, FileLock lock) {
    this.channel = channel;
    this.lock = lock;
  }

  /** Opens the database file, creating it with an empty header if it does not exist. */
  public static Pager open(Path path) {
    FileChannel channel = null;
    try {
      channel =
          FileChannel.open(
              path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
      FileLock lock = lockExclusively(channel, path);
      Pager pager = new Pager(channel, lock);
      pager.initialize();
      return pager;
    } catch (IOException e) {
      closeQuietly(channel);
      throw new StorageException("cannot open " + path, e);
    } catch (RuntimeException e) {
      closeQuietly(channel);
      throw e;
    }
  }

  private synchronized void initialize() throws IOException {
    if (channel.size() == 0) {
      pageCount = 1;
      writeHeader();
      sync();
    } else {
      loadHeader();
    }
  }

  private static FileLock lockExclusively(FileChannel channel, Path path) throws IOException {
    FileLock lock;
    try {
      lock = channel.tryLock();
    } catch (OverlappingFileLockException e) {
      throw new StorageException(path + " is already open in this process");
    }
    if (lock == null) {
      throw new StorageException(path + " is in use by another process");
    }
    return lock;
  }

  private static void closeQuietly(FileChannel channel) {
    if (channel != null) {
      try {
        channel.close();
      } catch (IOException ignored) {
        // the original failure is the one worth reporting
      }
    }
  }

  /** Number of pages in the file, including the header page and free pages. */
  public synchronized int pageCount() {
    return pageCount;
  }

  /** Root page of the catalog, or 0 if none has been set. */
  public synchronized int catalogRoot() {
    return catalogRoot;
  }

  public synchronized void setCatalogRoot(int pageId) {
    requireOpen();
    if (pageId != NO_PAGE) {
      requireDataPageId(pageId);
    }
    catalogRoot = pageId;
    writeHeader();
  }

  /** Reads page {@code pageId} into {@code dst} and verifies its checksum. */
  public synchronized void readPage(int pageId, ByteBuffer dst) {
    requireOpen();
    requireDataPageId(pageId);
    readVerified(pageId, dst);
  }

  /** Stamps the checksum into {@code src} and writes it as page {@code pageId}. */
  public synchronized void writePage(int pageId, ByteBuffer src) {
    requireOpen();
    requireDataPageId(pageId);
    writeStamped(pageId, src);
  }

  /**
   * Returns the id of a page that is free for use, taking the head of the free list or extending
   * the file. The page's content is unspecified until the caller writes it.
   */
  public synchronized int allocate() {
    requireOpen();
    if (freeListHead != NO_PAGE) {
      int pageId = freeListHead;
      readVerified(pageId, scratch);
      if (PageLayout.type(scratch) != PageType.FREE) {
        throw new CorruptPageException(pageId, "free list points to a page that is not free");
      }
      freeListHead = scratch.getInt(FREE_NEXT_OFFSET);
      writeHeader();
      return pageId;
    }
    int pageId = pageCount;
    PageLayout.init(scratch, PageType.FREE);
    writeStamped(pageId, scratch);
    pageCount++;
    writeHeader();
    return pageId;
  }

  /**
   * Puts a page on the free list. The caller must not free a page twice and must have dropped any
   * cached copy.
   */
  public synchronized void free(int pageId) {
    requireOpen();
    requireDataPageId(pageId);
    PageLayout.init(scratch, PageType.FREE);
    scratch.putInt(FREE_NEXT_OFFSET, freeListHead);
    writeStamped(pageId, scratch);
    freeListHead = pageId;
    writeHeader();
  }

  /** Walks the free list and returns its length; fails on a cycle or a bad link. */
  public synchronized int freePageCount() {
    requireOpen();
    int count = 0;
    int pageId = freeListHead;
    while (pageId != NO_PAGE) {
      if (++count > pageCount) {
        throw new CorruptPageException(pageId, "free list has a cycle");
      }
      readVerified(pageId, scratch);
      if (PageLayout.type(scratch) != PageType.FREE) {
        throw new CorruptPageException(pageId, "free list points to a page that is not free");
      }
      pageId = scratch.getInt(FREE_NEXT_OFFSET);
    }
    return count;
  }

  /** Forces all written data to stable storage. */
  public synchronized void sync() {
    requireOpen();
    try {
      channel.force(true);
    } catch (IOException e) {
      throw new StorageException("cannot sync database file", e);
    }
  }

  @Override
  public synchronized void close() {
    if (closed) {
      return;
    }
    closed = true;
    try {
      channel.force(true);
      lock.release();
      channel.close();
    } catch (IOException e) {
      throw new StorageException("cannot close database file", e);
    }
  }

  private void requireOpen() {
    if (closed) {
      throw new IllegalStateException("pager is closed");
    }
  }

  private void requireDataPageId(int pageId) {
    if (pageId <= HEADER_PAGE_ID || pageId >= pageCount) {
      throw new IllegalArgumentException("page id " + pageId + " is outside 1.." + (pageCount - 1));
    }
  }

  private void readVerified(int pageId, ByteBuffer dst) {
    requireFullPage(dst);
    dst.clear();
    long position = (long) pageId * PageLayout.PAGE_SIZE;
    try {
      while (dst.hasRemaining()) {
        int n = channel.read(dst, position + dst.position());
        if (n < 0) {
          throw new CorruptPageException(pageId, "file is truncated");
        }
      }
    } catch (IOException e) {
      throw new StorageException("cannot read page " + pageId, e);
    }
    int stored = dst.getInt(PageLayout.CHECKSUM_OFFSET);
    int computed = checksum(dst);
    if (stored != computed) {
      throw new CorruptPageException(
          pageId,
          String.format("checksum mismatch (stored %08x, computed %08x)", stored, computed));
    }
  }

  private void writeStamped(int pageId, ByteBuffer src) {
    requireFullPage(src);
    src.putInt(PageLayout.CHECKSUM_OFFSET, checksum(src));
    src.clear();
    long position = (long) pageId * PageLayout.PAGE_SIZE;
    try {
      while (src.hasRemaining()) {
        channel.write(src, position + src.position());
      }
    } catch (IOException e) {
      throw new StorageException("cannot write page " + pageId, e);
    }
  }

  private static void requireFullPage(ByteBuffer page) {
    if (page.capacity() != PageLayout.PAGE_SIZE) {
      throw new IllegalArgumentException(
          "buffer capacity " + page.capacity() + " is not the page size");
    }
  }

  private static int checksum(ByteBuffer page) {
    CRC32C crc = new CRC32C();
    crc.update(page.duplicate().clear().position(PageLayout.TYPE_OFFSET));
    return (int) crc.getValue();
  }

  private synchronized void writeHeader() {
    PageLayout.init(scratch, PageType.HEADER);
    scratch.put(MAGIC_OFFSET, MAGIC);
    scratch.putInt(VERSION_OFFSET, FORMAT_VERSION);
    scratch.putInt(PAGE_SIZE_OFFSET, PageLayout.PAGE_SIZE);
    scratch.putInt(PAGE_COUNT_OFFSET, pageCount);
    scratch.putInt(CATALOG_ROOT_OFFSET, catalogRoot);
    scratch.putInt(FREE_LIST_HEAD_OFFSET, freeListHead);
    writeStamped(HEADER_PAGE_ID, scratch);
  }

  private synchronized void loadHeader() throws IOException {
    long size = channel.size();
    if (size < PageLayout.PAGE_SIZE || size % PageLayout.PAGE_SIZE != 0) {
      throw new CorruptPageException(
          HEADER_PAGE_ID, "file size " + size + " is not a multiple of the page size");
    }
    readVerified(HEADER_PAGE_ID, scratch);
    byte[] magic = new byte[MAGIC.length];
    scratch.get(MAGIC_OFFSET, magic);
    if (!Arrays.equals(magic, MAGIC)) {
      throw new CorruptPageException(HEADER_PAGE_ID, "not a TinyBase database file");
    }
    int version = scratch.getInt(VERSION_OFFSET);
    if (version != FORMAT_VERSION) {
      throw new CorruptPageException(HEADER_PAGE_ID, "unsupported format version " + version);
    }
    int pageSize = scratch.getInt(PAGE_SIZE_OFFSET);
    if (pageSize != PageLayout.PAGE_SIZE) {
      throw new CorruptPageException(HEADER_PAGE_ID, "unsupported page size " + pageSize);
    }
    pageCount = scratch.getInt(PAGE_COUNT_OFFSET);
    catalogRoot = scratch.getInt(CATALOG_ROOT_OFFSET);
    freeListHead = scratch.getInt(FREE_LIST_HEAD_OFFSET);
    if (pageCount < 1 || (long) pageCount * PageLayout.PAGE_SIZE > size) {
      throw new CorruptPageException(
          HEADER_PAGE_ID,
          "header claims "
              + pageCount
              + " pages but the file holds "
              + size / PageLayout.PAGE_SIZE);
    }
  }
}
