package dev.tinybase.it;

import static org.assertj.core.api.Assertions.assertThat;

import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import org.junit.jupiter.api.Test;

/**
 * Proves that JUnit 5, AssertJ and jqwik are wired into the build; replaced by real tests in M1.
 */
class ToolchainSmokeTest {

  @Test
  void runsOnJava21OrNewer() {
    assertThat(Runtime.version().feature()).isGreaterThanOrEqualTo(21);
  }

  @Property
  void longAdditionIsCommutative(@ForAll long a, @ForAll long b) {
    assertThat(a + b).isEqualTo(b + a);
  }
}
