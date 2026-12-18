package eu.wohlben.qits.runner.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * <b>Byte identity with the CI runner's wire, against what {@code
 * eu.wohlben.qits:qits-ci-runner-protocol:2026.1003.50846} itself wrote</b> — the release the base
 * was moved from. Every case below was encoded once through CI's own {@code CiRunnerCodec} and
 * recorded, key order and null-valued keys included, in {@value #FIXTURE} (qits-4194 retired the
 * jar from this build; the recording is the jar's testimony, and it was checked identical against
 * {@code 2026.1025.143307}, the last version this test linked). Each frame is encoded through
 * {@link RunnerCodec} with a {@link CiShapedDomain}, and the map must equal the recording as an
 * ORDERED entry list, recursively (map equality alone would forgive a reordered key, and the JSON a
 * peer reads is written in this order); then the base must decode the recording to the same frame.
 *
 * <p><b>This test is qits-772's precondition</b>: moving qits-ci-runner-daemon and qits-ci-service
 * onto this jar must not change one byte that an installed runner or a deployed host reads. Never
 * loosen it — not to an unordered comparison, not by dropping a case, not by editing a recording to
 * match the base. The fixture is evidence of what CI wrote, not a snapshot to regenerate: a base
 * change that fails here is a wire change for every CI runner in the field. A new case needs a
 * recording made by CI's own codec at the same release, never one written by hand or by {@link
 * RunnerCodec}.
 *
 * <p>JSON has one number type, so numbers are compared by value ({@code slots} is an {@code int},
 * {@code idRange} a {@code long}, and both read back as {@link Long}); everything else — strings,
 * booleans, nulls, lists, nested maps and their key order — is compared exactly.
 *
 * <p>Labels carry at most one entry in these cases: CI's {@code Capabilities} copied them with
 * {@code Map.copyOf}, whose iteration order is salted per JVM, so CI itself had no stable order for
 * two labels to be recorded in.
 */
class CiWireCompatibilityTest {

  static final String FIXTURE = "ci-runner-wire-2026.1003.50846.json";

  private static final RunnerCodec<CiShapedDomain.NoCiFrames> CODEC = CiShapedDomain.codec();

  private static final Map<String, Object> RECORDED = recorded();

  private static final String VERSION = "2026.1003.50846";

  private static final String SHA =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  private static Map<String, String> mirrors() {
    Map<String, String> mirrors = new LinkedHashMap<>();
    mirrors.put("mirror.dev.localhost:8080", "mirror.qits.wohlben.eu");
    mirrors.put("registry.dev.localhost:8080", "registry.qits.wohlben.eu");
    return mirrors;
  }

  static Stream<Arguments> frames() {
    var caps = CiShapedDomain.capabilities(true, "amd64", "linux", Map.of("site", "home"), null);
    var capsWithRange =
        CiShapedDomain.capabilities(
            true, "arm64", "linux", Map.of(), CiShapedDomain.FULL_ID_RANGE);
    var capsNarrow =
        CiShapedDomain.capabilities(false, "amd64", "linux", Map.of("disk", "ssd"), 65536L);
    return Stream.of(
        Arguments.of("Hello, no held runs", new Hello(VERSION, 1, 2, caps)),
        Arguments.of(
            "Hello, held runs",
            new Hello(VERSION, 1, 2, caps, List.of("run-1", "run-2"), Map.of())),
        Arguments.of(
            "Hello, capabilities without idRange",
            new Hello(
                VERSION, 1, 1, CiShapedDomain.capabilities(true, "amd64", "linux", Map.of(), null))),
        Arguments.of("Hello, capabilities with idRange", new Hello(VERSION, 1, 4, capsWithRange)),
        Arguments.of(
            "Hello, narrow idRange and held runs",
            new Hello(VERSION, 1, 4, capsNarrow, List.of("run-9"), Map.of())),
        Arguments.of("Hello, no capabilities", new Hello(VERSION, 1, 1, null)),
        Arguments.of("Ack, registryMirrors null", CiShapedDomain.ack(1, 3, null, null)),
        Arguments.of("Ack, registryMirrors set", CiShapedDomain.ack(1, 3, mirrors(), null)),
        Arguments.of("Ack, registryMirrors empty", CiShapedDomain.ack(1, 3, Map.of(), null)),
        Arguments.of("Ack, adoptedRuns absent", CiShapedDomain.ack(1, 3, mirrors(), null)),
        Arguments.of("Ack, adoptedRuns empty", CiShapedDomain.ack(1, 3, null, List.of())),
        Arguments.of(
            "Ack, adoptedRuns set",
            CiShapedDomain.ack(1, 0, mirrors(), List.of("run-1", "run-2"))),
        Arguments.of(
            "Upgrade, with sha256",
            new Upgrade(VERSION, "registry.qits.wohlben.eu/qits/qits-ci-runner:" + VERSION, SHA)),
        Arguments.of(
            "Upgrade, without sha256",
            new Upgrade(
                VERSION, "registry.qits.wohlben.eu/qits/qits-ci-runner@sha256:" + SHA, null)),
        Arguments.of(
            "Retire, SUPERSEDED",
            new Retire("superseded by " + VERSION, Retire.Kind.SUPERSEDED)),
        Arguments.of("Retire, DELETED", new Retire("deleted by admin", Retire.Kind.DELETED)),
        Arguments.of(
            "Quarantined",
            new Quarantined("3 runner-caused failures in a row", "2026-10-03T12:00:00Z")),
        Arguments.of("Reinstated", new Reinstated("admin")),
        Arguments.of("Backlog", new Backlog(7)),
        Arguments.of("Reserve", new Reserve()),
        Arguments.of("Nothing", new Nothing()),
        Arguments.of("Heartbeat", new Heartbeat()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("frames")
  void theBaseWritesWhatCiWroteAndReadsItBack(String name, LifecycleMessage base) {
    @SuppressWarnings("unchecked")
    Map<String, Object> ciWire = (Map<String, Object>) RECORDED.get(name);
    assertNotNull(ciWire, "no recording of CI's wire for " + name);

    Map<String, Object> baseWire = CODEC.encode(base);
    assertEquals(entries(ciWire), entries(baseWire), "the ordered wire map differs from CI's");

    assertEquals(base, CODEC.decode(ciWire), "the base read CI's frame differently");
  }

  @Test
  void everyRecordingIsACaseAndEveryCaseARecordingInTheSameOrder() {
    List<String> cases = frames().map(a -> (String) a.get()[0]).toList();
    assertEquals(List.copyOf(RECORDED.keySet()), cases);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> recorded() {
    try (InputStream in = CiWireCompatibilityTest.class.getResourceAsStream(FIXTURE)) {
      assertNotNull(in, FIXTURE + " is not on the test classpath");
      return (Map<String, Object>) OrderedJson.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new AssertionError("cannot read " + FIXTURE, e);
    }
  }

  /**
   * A map as its ordered entry list, recursively, so key order is part of the comparison; a number
   * as a {@code long}, which is all the JSON a peer reads can tell apart.
   */
  private static Object entries(Object value) {
    if (value instanceof Map<?, ?> map) {
      List<Object> list = new ArrayList<>();
      for (Map.Entry<?, ?> e : map.entrySet()) {
        list.add(Map.entry(e.getKey(), new Holder(entries(e.getValue()))));
      }
      return list;
    }
    if (value instanceof List<?> items) {
      List<Object> list = new ArrayList<>();
      for (Object item : items) {
        list.add(entries(item));
      }
      return list;
    }
    if (value instanceof Integer || value instanceof Long || value instanceof Short) {
      return ((Number) value).longValue();
    }
    if (value instanceof Number number) {
      throw new AssertionError("a lifecycle frame carries no " + number.getClass().getName());
    }
    return value;
  }

  /** {@code Map.entry} refuses a null value, and a null value is a key CI writes. */
  private record Holder(Object value) {}
}
