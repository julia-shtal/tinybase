package dev.tinybase.storage;

import java.nio.ByteBuffer;

/**
 * Byte layout shared by every page. All integers are big-endian.
 *
 * <pre>
 * offset size field
 *      0    4 CRC32C of bytes 4..PAGE_SIZE
 *      4    1 page type code
 *      5    3 reserved, zero
 *      8    8 page LSN
 *     16    . payload
 * </pre>
 */
public final class PageLayout {

  public static final int PAGE_SIZE = 4096;
  public static final int HEADER_SIZE = 16;

  static final int CHECKSUM_OFFSET = 0;
  static final int TYPE_OFFSET = 4;
  static final int LSN_OFFSET = 8;

  private PageLayout() {}

  public static PageType type(ByteBuffer page) {
    return PageType.fromCode(-1, page.get(TYPE_OFFSET));
  }

  public static void setType(ByteBuffer page, PageType type) {
    page.put(TYPE_OFFSET, type.code());
  }

  public static long lsn(ByteBuffer page) {
    return page.getLong(LSN_OFFSET);
  }

  public static void setLsn(ByteBuffer page, long lsn) {
    page.putLong(LSN_OFFSET, lsn);
  }

  /** Zeroes the page and writes a header of the given type. */
  static void init(ByteBuffer page, PageType type) {
    page.put(0, new byte[PAGE_SIZE]);
    setType(page, type);
  }
}
