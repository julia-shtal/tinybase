package dev.tinybase.storage.btree;

import dev.tinybase.storage.PageLayout;
import dev.tinybase.storage.PageType;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A B+tree page viewed as a slotted page.
 *
 * <pre>
 * offset size field
 *     16    2 cell count
 *     18    2 content start: offset of the lowest cell
 *     20    2 garbage: bytes inside the content area that belong to deleted cells
 *     22    2 reserved
 *     24    4 link: next leaf (leaf) or rightmost child (interior); 0 = none
 *     28    . slot array, 2 bytes per cell, in key order
 *     .     . free space
 *     .     . cells, growing downwards from the end of the page
 * </pre>
 *
 * Cells are {@code keyLen(2) | word(4) | key | payload}. In an interior node the word is the child
 * page holding keys below the cell's key and there is no payload. In a leaf the word is the value
 * length (its top bit marks an overflow value) and the payload is the value, or the first overflow
 * page for an overflow value.
 *
 * <p>The class is a view: it holds no state besides the page buffer, so a fresh {@code Node} can be
 * created for any pinned page.
 */
final class Node {

  static final int CELL_HEADER = 6;
  static final int SLOT_SIZE = 2;
  static final int CAPACITY = PageLayout.PAGE_SIZE - 28;

  private static final int COUNT = 16;
  private static final int CONTENT = 18;
  private static final int GARBAGE = 20;
  private static final int LINK = 24;
  static final int SLOTS = 28;
  private static final int OVERFLOW_FLAG = 0x8000_0000;

  private final ByteBuffer page;
  private final byte[] bytes;

  Node(ByteBuffer page) {
    this.page = page;
    this.bytes = page.array();
  }

  /** Turns the page into an empty node of the given type. */
  void format(PageType type) {
    page.put(PageLayout.HEADER_SIZE, new byte[PageLayout.PAGE_SIZE - PageLayout.HEADER_SIZE]);
    PageLayout.setType(page, type);
    setContentStart(PageLayout.PAGE_SIZE);
  }

  boolean isLeaf() {
    return PageLayout.type(page) == PageType.BTREE_LEAF;
  }

  int count() {
    return u16(COUNT);
  }

  int link() {
    return page.getInt(LINK);
  }

  void setLink(int pageId) {
    page.putInt(LINK, pageId);
  }

  /** Bytes taken by cells and slots. */
  int usedBytes() {
    return CAPACITY - freeBytes();
  }

  /** Total reusable bytes, counting space held by deleted cells. */
  int freeBytes() {
    return contentStart() - (SLOTS + SLOT_SIZE * count()) + u16(GARBAGE);
  }

  // ---- reading cells ----

  int keyLength(int i) {
    return u16(slot(i));
  }

  byte[] key(int i) {
    int offset = slot(i) + CELL_HEADER;
    return Arrays.copyOfRange(bytes, offset, offset + keyLength(i));
  }

  /** Compares the key of cell {@code i} with {@code key}, bytes as unsigned values. */
  int compare(int i, byte[] key) {
    int offset = slot(i) + CELL_HEADER;
    return Arrays.compareUnsigned(bytes, offset, offset + keyLength(i), key, 0, key.length);
  }

  /** Binary search with the contract of {@link Arrays#binarySearch}: {@code -(insertion)-1}. */
  int search(byte[] key) {
    int low = 0;
    int high = count() - 1;
    while (low <= high) {
      int mid = (low + high) >>> 1;
      int order = compare(mid, key);
      if (order < 0) {
        low = mid + 1;
      } else if (order > 0) {
        high = mid - 1;
      } else {
        return mid;
      }
    }
    return -(low + 1);
  }

  /** Index of the first cell whose key is not smaller than {@code key}. */
  int lowerBound(byte[] key) {
    int found = search(key);
    return found >= 0 ? found : -found - 1;
  }

  /** Interior only: the child to follow for {@code key}; {@code count()} means the rightmost. */
  int childIndex(byte[] key) {
    int found = search(key);
    return found >= 0 ? found + 1 : -found - 1;
  }

  /** Interior only: child {@code i}, where {@code i == count()} is the rightmost child. */
  int child(int i) {
    return i == count() ? link() : page.getInt(slot(i) + 2);
  }

  void setChild(int i, int pageId) {
    if (i == count()) {
      setLink(pageId);
    } else {
      page.putInt(slot(i) + 2, pageId);
    }
  }

  /** Leaf only: whether the value of cell {@code i} lives in an overflow chain. */
  boolean isOverflow(int i) {
    return (page.getInt(slot(i) + 2) & OVERFLOW_FLAG) != 0;
  }

  /** Leaf only: length of the value of cell {@code i}, wherever it is stored. */
  int valueLength(int i) {
    return page.getInt(slot(i) + 2) & ~OVERFLOW_FLAG;
  }

  /** Leaf only: the value of a cell whose value is not in overflow pages. */
  byte[] inlineValue(int i) {
    int offset = slot(i) + CELL_HEADER + keyLength(i);
    return Arrays.copyOfRange(bytes, offset, offset + valueLength(i));
  }

  /** Leaf only: first page of the overflow chain of cell {@code i}. */
  int overflowHead(int i) {
    return page.getInt(slot(i) + CELL_HEADER + keyLength(i));
  }

  int cellSize(int i) {
    int offset = slot(i);
    int size = CELL_HEADER + u16(offset);
    if (isLeaf()) {
      size += isOverflow(i) ? 4 : valueLength(i);
    }
    return size;
  }

  byte[] cell(int i) {
    int offset = slot(i);
    return Arrays.copyOfRange(bytes, offset, offset + cellSize(i));
  }

  List<byte[]> cells() {
    int n = count();
    List<byte[]> cells = new ArrayList<>(n + 1);
    for (int i = 0; i < n; i++) {
      cells.add(cell(i));
    }
    return cells;
  }

  // ---- changing cells ----

  /**
   * Inserts a cell at slot {@code pos}; returns false, leaving the page unchanged, if it is full.
   */
  boolean insert(int pos, byte[] cell) {
    int need = cell.length + SLOT_SIZE;
    if (freeBytes() < need) {
      return false;
    }
    if (contentStart() - (SLOTS + SLOT_SIZE * count()) < need) {
      setCells(cells());
    }
    int n = count();
    int offset = contentStart() - cell.length;
    page.put(offset, cell);
    int slotAt = SLOTS + SLOT_SIZE * pos;
    System.arraycopy(bytes, slotAt, bytes, slotAt + SLOT_SIZE, SLOT_SIZE * (n - pos));
    setU16(slotAt, offset);
    setU16(COUNT, n + 1);
    setContentStart(offset);
    return true;
  }

  void remove(int pos) {
    int n = count();
    setU16(GARBAGE, u16(GARBAGE) + cellSize(pos));
    int slotAt = SLOTS + SLOT_SIZE * pos;
    System.arraycopy(bytes, slotAt + SLOT_SIZE, bytes, slotAt, SLOT_SIZE * (n - pos - 1));
    setU16(COUNT, n - 1);
    if (n == 1) {
      setContentStart(PageLayout.PAGE_SIZE);
      setU16(GARBAGE, 0);
    }
  }

  /** Replaces all cells; they must fit. The link is kept. */
  void setCells(List<byte[]> cells) {
    int offset = PageLayout.PAGE_SIZE;
    for (int i = 0; i < cells.size(); i++) {
      byte[] cell = cells.get(i);
      offset -= cell.length;
      page.put(offset, cell);
      setU16(SLOTS + SLOT_SIZE * i, offset);
    }
    setU16(COUNT, cells.size());
    setContentStart(offset);
    setU16(GARBAGE, 0);
  }

  // ---- cell encoding ----

  static byte[] leafCell(byte[] key, byte[] value) {
    byte[] cell = new byte[CELL_HEADER + key.length + value.length];
    ByteBuffer.wrap(cell).putShort((short) key.length).putInt(value.length).put(key).put(value);
    return cell;
  }

  static byte[] overflowCell(byte[] key, int valueLength, int firstPage) {
    byte[] cell = new byte[CELL_HEADER + key.length + 4];
    ByteBuffer.wrap(cell)
        .putShort((short) key.length)
        .putInt(valueLength | OVERFLOW_FLAG)
        .put(key)
        .putInt(firstPage);
    return cell;
  }

  static byte[] interiorCell(byte[] key, int child) {
    byte[] cell = new byte[CELL_HEADER + key.length];
    ByteBuffer.wrap(cell).putShort((short) key.length).putInt(child).put(key);
    return cell;
  }

  static byte[] keyOf(byte[] cell) {
    int length = ((cell[0] & 0xFF) << 8) | (cell[1] & 0xFF);
    return Arrays.copyOfRange(cell, CELL_HEADER, CELL_HEADER + length);
  }

  static int childOf(byte[] interiorCell) {
    return ByteBuffer.wrap(interiorCell).getInt(2);
  }

  static int footprint(byte[] cell) {
    return cell.length + SLOT_SIZE;
  }

  /**
   * Index at which a run of cells is cut in two halves of about the same byte size; both halves
   * keep at least one cell.
   */
  static int splitPoint(List<byte[]> cells) {
    int total = 0;
    for (byte[] cell : cells) {
      total += footprint(cell);
    }
    int seen = 0;
    for (int i = 0; i < cells.size(); i++) {
      seen += footprint(cells.get(i));
      if (seen * 2 >= total) {
        return Math.max(1, Math.min(i + 1, cells.size() - 1));
      }
    }
    return cells.size() - 1;
  }

  /** Index of the cell that moves up when an interior run is cut; both sides keep a cell. */
  static int promotedIndex(List<byte[]> cells) {
    return Math.max(1, Math.min(splitPoint(cells) - 1, cells.size() - 2));
  }

  static int footprint(List<byte[]> cells) {
    int total = 0;
    for (byte[] cell : cells) {
      total += footprint(cell);
    }
    return total;
  }

  // ---- raw access ----

  int slot(int i) {
    return u16(SLOTS + SLOT_SIZE * i);
  }

  private int contentStart() {
    return u16(CONTENT);
  }

  private void setContentStart(int offset) {
    setU16(CONTENT, offset);
  }

  private int u16(int offset) {
    return page.getShort(offset) & 0xFFFF;
  }

  private void setU16(int offset, int value) {
    page.putShort(offset, (short) value);
  }
}
