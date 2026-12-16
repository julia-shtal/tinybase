package dev.tinybase.storage;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Milestone 1 acceptance: random page writes and reads under a 16-frame pool, compared with an
 * in-memory model, with checksums verified on every disk read and on a final scan of the file.
 */
class BufferPoolStressTest {

  private static final int FRAMES = 16;
  private static final int MAX_PAGES = 200;
  private static final int MAX_PINNED = 8;

  @TempDir Path dir;

  @Test
  void randomOperationsUnderSixteenFramesMatchTheModel() {
    Stats stats = new Stressor(dir.resolve("stress.tbdb"), 20_241_216L).run(60_000);

    assertThat(stats.evictions).isGreaterThan(10_000);
    assertThat(stats.reopens).isPositive();
    assertThat(stats.frees).isPositive();
  }

  @Property(tries = 25)
  void anySeedMatchesTheModel(@ForAll long seed) throws IOException {
    Path temp = Files.createTempDirectory("tinybase-stress");
    try {
      new Stressor(temp.resolve("stress.tbdb"), seed).run(2_000);
    } finally {
      try (Stream<Path> files = Files.walk(temp)) {
        files.sorted(Comparator.reverseOrder()).forEach(BufferPoolStressTest::delete);
      }
    }
  }

  private static void delete(Path path) {
    try {
      Files.delete(path);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static final class Stats {
    long evictions;
    int reopens;
    int frees;
  }

  private static final class Stressor {
    private final Path file;
    private final Random random;
    private final Map<Integer, byte[]> model = new HashMap<>();
    private final Map<Integer, PinnedPage> pinned = new HashMap<>();
    private final Stats stats = new Stats();
    private Pager pager;
    private BufferPool pool;

    Stressor(Path file, long seed) {
      this.file = file;
      this.random = new Random(seed);
    }

    Stats run(int operations) {
      open();
      for (int i = 0; i < operations; i++) {
        int dice = random.nextInt(100);
        if (dice < 42) {
          readRandomPage();
        } else if (dice < 70) {
          overwriteRandomPage();
        } else if (dice < 80) {
          allocatePage();
        } else if (dice < 85) {
          freeRandomPage();
        } else if (dice < 98) {
          togglePin();
        } else if (dice < 99) {
          pool.flushAll();
        } else {
          reopen();
        }
      }
      releaseAllPins();
      stats.evictions += pool.evictions();
      pool.flushAll();
      pager.close();
      verifyFileOnDisk();
      return stats;
    }

    private void open() {
      pager = Pager.open(file);
      pool = new BufferPool(pager, FRAMES);
    }

    private void reopen() {
      releaseAllPins();
      stats.evictions += pool.evictions();
      pool.flushAll();
      pager.close();
      stats.reopens++;
      open();
    }

    private void readRandomPage() {
      Integer id = randomLivePage();
      if (id == null) {
        return;
      }
      try (PinnedPage page = pool.fetch(id)) {
        assertPayload(page, model.get(id));
      }
    }

    private void overwriteRandomPage() {
      Integer id = randomLivePage();
      if (id == null || pinned.containsKey(id)) {
        return;
      }
      byte[] payload = randomPayload();
      try (PinnedPage page = pool.fetch(id)) {
        page.buffer().put(PageLayout.HEADER_SIZE, payload);
        PageLayout.setLsn(page.buffer(), random.nextLong());
        page.markDirty();
      }
      model.put(id, payload);
    }

    private void allocatePage() {
      if (model.size() >= MAX_PAGES) {
        return;
      }
      byte[] payload = randomPayload();
      try (PinnedPage page = pool.allocate(PageType.DATA)) {
        assertThat(model).doesNotContainKey(page.pageId());
        page.buffer().put(PageLayout.HEADER_SIZE, payload);
        page.markDirty();
        model.put(page.pageId(), payload);
      }
    }

    private void freeRandomPage() {
      Integer id = randomLivePage();
      if (id == null || pinned.containsKey(id)) {
        return;
      }
      pool.free(id);
      model.remove(id);
      stats.frees++;
    }

    private void togglePin() {
      if (!pinned.isEmpty() && (pinned.size() >= MAX_PINNED || random.nextBoolean())) {
        Integer id = new ArrayList<>(pinned.keySet()).get(random.nextInt(pinned.size()));
        PinnedPage page = pinned.remove(id);
        assertPayload(page, model.get(id));
        page.close();
        return;
      }
      Integer id = randomLivePage();
      if (id != null && !pinned.containsKey(id)) {
        pinned.put(id, pool.fetch(id));
      }
    }

    private void releaseAllPins() {
      for (Map.Entry<Integer, PinnedPage> entry : pinned.entrySet()) {
        assertPayload(entry.getValue(), model.get(entry.getKey()));
        entry.getValue().close();
      }
      pinned.clear();
      assertThat(pool.pinnedCount()).isZero();
    }

    private Integer randomLivePage() {
      if (model.isEmpty()) {
        return null;
      }
      List<Integer> ids = new ArrayList<>(model.keySet());
      return ids.get(random.nextInt(ids.size()));
    }

    private byte[] randomPayload() {
      byte[] payload = new byte[PageLayout.PAGE_SIZE - PageLayout.HEADER_SIZE];
      random.nextBytes(payload);
      return payload;
    }

    private static void assertPayload(PinnedPage page, byte[] expected) {
      byte[] actual = new byte[expected.length];
      page.buffer().get(PageLayout.HEADER_SIZE, actual);
      assertThat(actual).as("content of page %d", page.pageId()).isEqualTo(expected);
    }

    /** Reads every page through the pager, which verifies each checksum. */
    private void verifyFileOnDisk() {
      try (Pager reopened = Pager.open(file)) {
        ByteBuffer buffer = ByteBuffer.allocate(PageLayout.PAGE_SIZE);
        for (int id = 1; id < reopened.pageCount(); id++) {
          reopened.readPage(id, buffer);
          byte[] expected = model.get(id);
          if (expected != null) {
            byte[] actual = new byte[expected.length];
            buffer.get(PageLayout.HEADER_SIZE, actual);
            assertThat(actual).as("content of page %d on disk", id).isEqualTo(expected);
          } else {
            assertThat(PageLayout.type(buffer)).isEqualTo(PageType.FREE);
          }
        }
        assertThat(reopened.freePageCount()).isEqualTo(reopened.pageCount() - 1 - model.size());
      }
    }
  }
}
