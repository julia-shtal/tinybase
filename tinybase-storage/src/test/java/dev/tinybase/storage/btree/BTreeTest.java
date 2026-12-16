package dev.tinybase.storage.btree;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tinybase.storage.BufferPool;
import dev.tinybase.storage.CorruptPageException;
import dev.tinybase.storage.PageLayout;
import dev.tinybase.storage.PageType;
import dev.tinybase.storage.Pager;
import dev.tinybase.storage.PinnedPage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BTreeTest {

  @TempDir Path dir;

  private Pager pager;
  private BufferPool pool;
  private BTree tree;

  @BeforeEach
  void open() {
    pager = Pager.open(dir.resolve("tree.tbdb"));
    pool = new BufferPool(pager, 32);
    tree = BTree.create(pool);
  }

  @AfterEach
  void close() {
    pager.close();
  }

  @Test
  void emptyTreeHasNothingToFind() {
    assertThat(tree.get(key(1))).isEmpty();
    assertThat(tree.delete(key(1))).isFalse();
    assertThat(keys(tree.scan())).isEmpty();
    assertThat(tree.verify()).isEqualTo(new BTreeStats(0, 1, 1, 0, 0));
  }

  @Test
  void putGetAndReplace() {
    assertThat(tree.put(key(7), bytes("seven"))).isTrue();
    assertThat(tree.get(key(7))).hasValue(bytes("seven"));

    assertThat(tree.put(key(7), bytes("SEVEN"))).isFalse();
    assertThat(tree.get(key(7))).hasValue(bytes("SEVEN"));
    assertThat(tree.verify().entries()).isEqualTo(1);
  }

  @Test
  void emptyKeyAndEmptyValueAreAllowed() {
    tree.put(new byte[0], new byte[0]);

    assertThat(tree.get(new byte[0])).hasValue(new byte[0]);
  }

  @Test
  void keysSortAsUnsignedBytesAndShortPrefixesFirst() {
    byte[][] keys = {{(byte) 0xFF}, {0x01, 0x00}, {0x01}, {0x00}, {}};
    for (byte[] key : keys) {
      tree.put(key, key);
    }

    assertThat(keys(tree.scan()))
        .containsExactly(new byte[0], new byte[] {0}, new byte[] {1}, new byte[] {1, 0}, keys[0]);
  }

  @Test
  void manyInsertsSplitTheTreeAndKeepTheRootInPlace() {
    int root = tree.rootPageId();
    for (int i = 0; i < 5_000; i++) {
      tree.put(key(i), value(i));
    }

    BTreeStats stats = tree.verify();
    assertThat(stats.entries()).isEqualTo(5_000);
    assertThat(stats.height()).isGreaterThanOrEqualTo(3);
    assertThat(tree.rootPageId()).isEqualTo(root);
    for (int i = 0; i < 5_000; i += 97) {
      assertThat(tree.get(key(i))).hasValue(value(i));
    }
    assertThat(tree.get(key(5_000))).isEmpty();
  }

  @Test
  void descendingAndRandomInsertOrdersAreEquivalent() {
    List<Integer> order = new ArrayList<>();
    for (int i = 0; i < 3_000; i++) {
      order.add(i);
    }
    for (int i = 2_999; i >= 0; i--) {
      tree.put(key(i), key(i));
    }
    BTree shuffled = BTree.create(pool);
    Collections.shuffle(order, new Random(1));
    for (int i : order) {
      shuffled.put(key(i), key(i));
    }

    assertThat(keys(tree.scan())).hasSize(3_000).containsExactlyElementsOf(keys(shuffled.scan()));
    tree.verify();
    shuffled.verify();
  }

  @Test
  void rangeScanHonoursInclusiveStartAndExclusiveEnd() {
    for (int i = 0; i < 1_000; i += 2) {
      tree.put(key(i), key(i));
    }

    assertThat(keys(tree.range(key(100), key(110))))
        .containsExactly(key(100), key(102), key(104), key(106), key(108));
    assertThat(keys(tree.range(key(101), key(107)))).containsExactly(key(102), key(104), key(106));
    assertThat(keys(tree.range(key(990), null))).hasSize(5);
    assertThat(keys(tree.range(null, key(6)))).containsExactly(key(0), key(2), key(4));
    assertThat(keys(tree.range(key(2000), null))).isEmpty();
    assertThat(keys(tree.range(key(500), key(100)))).isEmpty();
  }

  @Test
  void cursorStateIsCheckedAndExhaustionIsSticky() {
    tree.put(key(1), key(1));
    BTreeCursor cursor = tree.scan();

    assertThatThrownBy(cursor::key).isInstanceOf(IllegalStateException.class);
    assertThat(cursor.next()).isTrue();
    assertThat(cursor.key()).isEqualTo(key(1));
    assertThat(cursor.value()).isEqualTo(key(1));
    assertThat(cursor.next()).isFalse();
    assertThat(cursor.next()).isFalse();
    assertThatThrownBy(cursor::value).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void cursorSurvivesModificationsBetweenCalls() {
    for (int i = 0; i < 2_000; i += 2) {
      tree.put(key(i), key(i));
    }
    BTreeCursor cursor = tree.scan();
    List<byte[]> seen = new ArrayList<>();
    while (cursor.next()) {
      seen.add(cursor.key());
      int current = Integer.parseInt(new String(cursor.key(), StandardCharsets.US_ASCII));
      tree.delete(key(current));
      if (current < 1_000) {
        tree.put(key(current + 1), key(current + 1));
      }
    }

    assertThat(seen).hasSize(1_000 + 500);
    assertThat(seen.get(0)).isEqualTo(key(0));
    assertThat(seen.get(1)).isEqualTo(key(1));
    assertThat(seen.get(2)).isEqualTo(key(2));
    tree.verify();
  }

  @Test
  void deletingEverythingShrinksTheTreeBackToOneLeafAndReusesPages() {
    for (int i = 0; i < 4_000; i++) {
      tree.put(key(i), bytes("v" + i));
    }
    int pagesAtPeak = pager.pageCount();
    List<Integer> order = new ArrayList<>();
    for (int i = 0; i < 4_000; i++) {
      order.add(i);
    }
    Collections.shuffle(order, new Random(2));
    for (int n = 0; n < order.size(); n++) {
      assertThat(tree.delete(key(order.get(n)))).isTrue();
      if (n % 250 == 0) {
        tree.verify();
      }
    }

    assertThat(tree.verify()).isEqualTo(new BTreeStats(0, 1, 1, 0, 0));
    assertThat(tree.delete(key(1))).isFalse();
    for (int i = 0; i < 4_000; i++) {
      tree.put(key(i), bytes("v" + i));
    }
    assertThat(pager.pageCount()).isEqualTo(pagesAtPeak);
  }

  @Test
  void deleteFromTheFrontAndFromTheBackKeepsTheTreeValid() {
    for (int i = 0; i < 3_000; i++) {
      tree.put(key(i), key(i));
    }
    for (int i = 0; i < 1_500; i++) {
      tree.delete(key(i));
      tree.delete(key(2_999 - i));
    }

    assertThat(tree.verify().entries()).isZero();
  }

  @Test
  void largeValuesGoToOverflowPagesAndComeBackIntact() {
    byte[] medium = pattern(BTree.MAX_INLINE_VALUE + 1);
    byte[] large = pattern(100_000);
    tree.put(key(1), medium);
    tree.put(key(2), large);
    tree.put(key(3), pattern(BTree.MAX_INLINE_VALUE));

    assertThat(tree.get(key(1))).hasValue(medium);
    assertThat(tree.get(key(2))).hasValue(large);
    assertThat(tree.get(key(3))).hasValue(pattern(BTree.MAX_INLINE_VALUE));
    BTreeStats stats = tree.verify();
    assertThat(stats.overflowPages()).isEqualTo(1 + (100_000 + 4075) / 4076);
    BTreeCursor cursor = tree.scan();
    assertThat(cursor.next()).isTrue();
    assertThat(cursor.value()).isEqualTo(medium);
  }

  @Test
  void replacingAndDeletingOverflowValuesReleasesTheirPages() {
    tree.put(key(1), pattern(50_000));
    int pagesWithValue = pager.pageCount();

    tree.put(key(1), pattern(60_000));
    tree.put(key(1), bytes("tiny"));
    assertThat(tree.verify().overflowPages()).isZero();
    int peak = pager.pageCount();
    assertThat(peak).isGreaterThan(pagesWithValue);

    tree.put(key(1), pattern(50_000));
    assertThat(pager.pageCount()).isEqualTo(peak);
    assertThat(tree.delete(key(1))).isTrue();
    assertThat(tree.verify().totalPages()).isEqualTo(1);
  }

  @Test
  void keysAtTheSizeLimitWorkAndLongerKeysAreRejected() {
    for (int i = 0; i < 300; i++) {
      byte[] big = new byte[BTree.MAX_KEY_SIZE];
      big[0] = (byte) (i >> 8);
      big[1] = (byte) i;
      tree.put(big, pattern(i % 900));
    }
    assertThat(tree.verify().entries()).isEqualTo(300);

    byte[] tooLong = new byte[BTree.MAX_KEY_SIZE + 1];
    assertThatThrownBy(() -> tree.put(tooLong, new byte[0]))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("513");
    assertThatThrownBy(() -> tree.get(tooLong)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> tree.delete(tooLong)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> tree.put(null, new byte[0])).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> tree.put(key(1), null)).isInstanceOf(NullPointerException.class);
  }

  @Test
  void longRandomKeysSurviveHeavyRedistribution() {
    // Long keys make separators big; deleting every other entry forces merges and redistribution,
    // which rewrite separators in parents that may already be full.
    Random random = new Random(3);
    List<byte[]> keys = new ArrayList<>();
    for (int i = 0; i < 1_500; i++) {
      byte[] k = new byte[100 + random.nextInt(400)];
      random.nextBytes(k);
      keys.add(k);
      tree.put(k, pattern(random.nextInt(700)));
    }
    for (int i = 0; i < keys.size(); i += 2) {
      tree.delete(keys.get(i));
      if (i % 100 == 0) {
        tree.verify();
      }
    }

    assertThat(tree.verify().entries()).isEqualTo(750);
  }

  @Test
  void aTreeSurvivesFlushAndReopen() {
    for (int i = 0; i < 2_000; i++) {
      tree.put(key(i), i % 10 == 0 ? pattern(5_000) : key(i));
    }
    int root = tree.rootPageId();
    pool.flushAll();
    pager.close();

    pager = Pager.open(dir.resolve("tree.tbdb"));
    pool = new BufferPool(pager, 32);
    BTree reopened = BTree.open(pool, root);

    assertThat(reopened.verify().entries()).isEqualTo(2_000);
    assertThat(reopened.get(key(1_231))).hasValue(key(1_231));
    assertThat(reopened.get(key(1_240))).hasValue(pattern(5_000));
  }

  @Test
  void openRejectsPagesThatAreNotTreeRoots() {
    int pageId;
    try (PinnedPage page = pool.allocate(PageType.DATA)) {
      pageId = page.pageId();
    }

    assertThatThrownBy(() -> BTree.open(pool, pageId)).isInstanceOf(CorruptPageException.class);
  }

  @Test
  void verifyReportsBrokenKeyOrder() {
    for (int i = 0; i < 10; i++) {
      tree.put(key(i), key(i));
    }
    try (PinnedPage page = pool.fetch(tree.rootPageId())) {
      Node node = new Node(page.buffer());
      int offset = node.slot(3);
      page.buffer().put(offset + Node.CELL_HEADER, (byte) '9');
      page.markDirty();
    }

    assertThatThrownBy(tree::verify)
        .isInstanceOf(CorruptPageException.class)
        .hasMessageContaining("strictly ascending");
  }

  @Test
  void verifyReportsATruncatedOverflowChain() {
    tree.put(key(1), pattern(20_000));
    int head;
    try (PinnedPage page = pool.fetch(tree.rootPageId())) {
      head = new Node(page.buffer()).overflowHead(0);
    }
    try (PinnedPage page = pool.fetch(head)) {
      page.buffer().putInt(PageLayout.HEADER_SIZE, 0);
      page.markDirty();
    }

    assertThatThrownBy(tree::verify).isInstanceOf(CorruptPageException.class);
    assertThatThrownBy(() -> tree.get(key(1))).isInstanceOf(CorruptPageException.class);
  }

  @Test
  void aSmallPoolIsEnoughForADeepTree() {
    BufferPool small = new BufferPool(pager, BTree.MIN_FRAMES);
    BTree deep = BTree.create(small);
    for (int i = 0; i < 20_000; i++) {
      deep.put(key(i), pattern(200));
    }
    for (int i = 0; i < 20_000; i += 3) {
      deep.delete(key(i));
    }

    assertThat(deep.verify().height()).isGreaterThanOrEqualTo(3);
    assertThat(small.pinnedCount()).isZero();
  }

  // ---- helpers ----

  static byte[] key(int i) {
    return String.format("%08d", i).getBytes(StandardCharsets.US_ASCII);
  }

  static byte[] value(int i) {
    return bytes(("value-" + i + "-").repeat(30));
  }

  @Test
  void lastKeyIsTheLargestKey() {
    assertThat(tree.lastKey()).isEmpty();
    for (int i = 0; i < 2000; i++) {
      tree.put(key(i), bytes("v" + i));
    }

    assertThat(tree.lastKey()).hasValue(key(1999));
    tree.delete(key(1999));
    assertThat(tree.lastKey()).hasValue(key(1998));
  }

  @Test
  void destroyReturnsEveryPageToTheFreeList() {
    int pagesBefore = pager.pageCount() - pager.freePageCount();
    BTree big = BTree.create(pool);
    for (int i = 0; i < 3000; i++) {
      big.put(key(i), bytes("value " + i));
    }
    big.put(key(5000), pattern(20_000));
    assertThat(big.verify().overflowPages()).isPositive();

    big.destroy();

    assertThat(pager.pageCount() - pager.freePageCount()).isEqualTo(pagesBefore);
  }

  static byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  static byte[] pattern(int length) {
    byte[] data = new byte[length];
    for (int i = 0; i < length; i++) {
      data[i] = (byte) (i * 31 + length);
    }
    return data;
  }

  private static List<byte[]> keys(BTreeCursor cursor) {
    List<byte[]> keys = new ArrayList<>();
    while (cursor.next()) {
      keys.add(cursor.key());
    }
    return keys;
  }
}
