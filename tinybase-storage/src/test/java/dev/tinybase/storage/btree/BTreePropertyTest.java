package dev.tinybase.storage.btree;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tinybase.storage.BufferPool;
import dev.tinybase.storage.Pager;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Milestone 2 acceptance: random operation sequences are applied to the tree and to a {@link
 * TreeMap}, every answer is compared, and the tree invariants are verified after every operation.
 */
class BTreePropertyTest {

  private static final Comparator<byte[]> UNSIGNED = Arrays::compareUnsigned;

  @TempDir Path dir;

  sealed interface Op permits Put, Delete, Get, Range {}

  record Put(byte[] key, byte[] value) implements Op {}

  record Delete(byte[] key) implements Op {}

  record Get(byte[] key) implements Op {}

  record Range(byte[] from, byte[] to) implements Op {}

  @Property(tries = 150)
  void randomOperationSequencesMatchATreeMapAndKeepInvariants(@ForAll("operations") List<Op> ops)
      throws IOException {
    Path temp = Files.createTempDirectory("tinybase-btree");
    try (Pager pager = Pager.open(temp.resolve("tree.tbdb"))) {
      run(ops, pager, BTree.MIN_FRAMES, 1);
    } finally {
      deleteRecursively(temp);
    }
  }

  @Test
  void aLongRandomRunWithManySplitsMergesAndOverflowsMatchesATreeMap() {
    try (Pager pager = Pager.open(dir.resolve("long.tbdb"))) {
      List<Op> ops = new ArrayList<>();
      Random random = new Random(20_261_216L);
      for (int i = 0; i < 25_000; i++) {
        ops.add(randomOp(random, 3_000, i < 12_000 ? 0.75 : 0.35));
      }
      run(ops, pager, 24, 250);
    }
  }

  @Test
  void reopeningBetweenOperationsLosesNothing() {
    Path file = dir.resolve("reopen.tbdb");
    TreeMap<byte[], byte[]> model = new TreeMap<>(UNSIGNED);
    Random random = new Random(7);
    int root;
    try (Pager pager = Pager.open(file)) {
      BufferPool pool = new BufferPool(pager, BTree.MIN_FRAMES);
      root = BTree.create(pool).rootPageId();
      pool.flushAll();
    }
    for (int round = 0; round < 30; round++) {
      try (Pager pager = Pager.open(file)) {
        BufferPool pool = new BufferPool(pager, BTree.MIN_FRAMES);
        BTree tree = BTree.open(pool, root);
        for (int i = 0; i < 300; i++) {
          apply(randomOp(random, 800, 0.6), tree, model);
        }
        assertThat(tree.verify().entries()).isEqualTo(model.size());
        pool.flushAll();
      }
    }
    try (Pager pager = Pager.open(file)) {
      BTree tree = BTree.open(new BufferPool(pager, BTree.MIN_FRAMES), root);
      assertSameContent(tree, model);
    }
  }

  @Provide
  Arbitrary<List<Op>> operations() {
    Arbitrary<byte[]> keys =
        Arbitraries.integers()
            .between(0, 400)
            .flatMap(n -> Arbitraries.integers().between(0, 120).map(extra -> keyOf(n, extra)));
    Arbitrary<byte[]> values =
        Arbitraries.frequencyOf(
                Tuple.of(8, Arbitraries.integers().between(0, 60)),
                Tuple.of(3, Arbitraries.integers().between(61, 800)),
                Tuple.of(1, Arbitraries.integers().between(769, 9_000)))
            .map(BTreeTest::pattern);
    Arbitrary<Op> put = keys.flatMap(k -> values.map(v -> new Put(k, v)));
    Arbitrary<Op> delete = keys.map(Delete::new);
    Arbitrary<Op> get = keys.map(Get::new);
    Arbitrary<Op> range = keys.flatMap(a -> keys.map(b -> new Range(a, b)));
    return Arbitraries.frequencyOf(
            Tuple.of(6, put), Tuple.of(4, delete), Tuple.of(2, get), Tuple.of(1, range))
        .list()
        .ofMinSize(1)
        .ofMaxSize(600);
  }

  private static void run(List<Op> ops, Pager pager, int frames, int verifyEvery) {
    BufferPool pool = new BufferPool(pager, frames);
    BTree tree = BTree.create(pool);
    TreeMap<byte[], byte[]> model = new TreeMap<>(UNSIGNED);
    int step = 0;
    for (Op op : ops) {
      apply(op, tree, model);
      if (++step % verifyEvery == 0) {
        assertThat(tree.verify().entries()).isEqualTo(model.size());
      }
      assertThat(pool.pinnedCount()).isZero();
    }
    assertThat(tree.verify().entries()).isEqualTo(model.size());
    assertSameContent(tree, model);
  }

  private static void apply(Op op, BTree tree, TreeMap<byte[], byte[]> model) {
    switch (op) {
      case Put put -> {
        boolean added = !model.containsKey(put.key());
        model.put(put.key(), put.value());
        assertThat(tree.put(put.key(), put.value())).isEqualTo(added);
      }
      case Delete delete -> {
        boolean present = model.remove(delete.key()) != null;
        assertThat(tree.delete(delete.key())).isEqualTo(present);
      }
      case Get get -> {
        Optional<byte[]> actual = tree.get(get.key());
        byte[] expected = model.get(get.key());
        assertThat(actual.map(BTreePropertyTest::describe))
            .isEqualTo(Optional.ofNullable(expected).map(BTreePropertyTest::describe));
      }
      case Range range -> {
        NavigableMap<byte[], byte[]> expected =
            UNSIGNED.compare(range.from(), range.to()) <= 0
                ? model.subMap(range.from(), true, range.to(), false)
                : new TreeMap<>(UNSIGNED);
        assertThat(describe(tree.range(range.from(), range.to())))
            .containsExactlyElementsOf(describe(expected));
      }
    }
  }

  private static void assertSameContent(BTree tree, TreeMap<byte[], byte[]> model) {
    assertThat(describe(tree.scan())).containsExactlyElementsOf(describe(model));
    for (Map.Entry<byte[], byte[]> entry : model.entrySet()) {
      assertThat(tree.get(entry.getKey()).map(BTreePropertyTest::describe))
          .hasValue(describe(entry.getValue()));
    }
  }

  /** Arrays compare by identity inside collections, so entries are compared by description. */
  private static String describe(byte[] bytes) {
    return bytes.length + "/" + Arrays.hashCode(bytes);
  }

  private static List<String> describe(Map<byte[], byte[]> entries) {
    return entries.entrySet().stream()
        .map(e -> HexFormat.of().formatHex(e.getKey()) + "=" + describe(e.getValue()))
        .toList();
  }

  private static List<String> describe(BTreeCursor cursor) {
    List<String> entries = new ArrayList<>();
    while (cursor.next()) {
      entries.add(HexFormat.of().formatHex(cursor.key()) + "=" + describe(cursor.value()));
    }
    return entries;
  }

  private static Op randomOp(Random random, int keySpace, double putShare) {
    byte[] key = keyOf(random.nextInt(keySpace), random.nextInt(4) == 0 ? random.nextInt(200) : 0);
    double roll = random.nextDouble();
    if (roll < putShare) {
      int length =
          switch (random.nextInt(10)) {
            case 0 -> 769 + random.nextInt(12_000);
            case 1, 2, 3 -> random.nextInt(760);
            default -> random.nextInt(40);
          };
      return new Put(key, BTreeTest.pattern(length));
    }
    if (roll < putShare + 0.1) {
      return new Get(key);
    }
    if (roll < putShare + 0.12) {
      return new Range(key, keyOf(random.nextInt(keySpace), 0));
    }
    return new Delete(key);
  }

  /** A key of {@code 4 + extra} bytes whose order follows {@code n} first. */
  private static byte[] keyOf(int n, int extra) {
    byte[] key = new byte[4 + extra];
    key[0] = (byte) (n >> 8);
    key[1] = (byte) n;
    key[2] = (byte) (n % 7 == 0 ? 0xFF : 0x00);
    key[3] = (byte) extra;
    Arrays.fill(key, 4, key.length, (byte) (n ^ extra));
    return key;
  }

  private static void deleteRecursively(Path root) throws IOException {
    try (Stream<Path> files = Files.walk(root)) {
      files
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.delete(path);
                } catch (IOException e) {
                  throw new UncheckedIOException(e);
                }
              });
    }
  }
}
