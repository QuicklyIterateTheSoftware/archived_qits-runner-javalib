package eu.wohlben.qits.runner.protocol;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The CI runner as the base sees it, for {@link CiWireCompatibilityTest}: vocabulary {@code
 * heldRuns}/{@code adoptedRuns}, {@code registryMirrors} in {@link Ack}'s extensions (always, a
 * null one as a key with null — CI writes it that way), {@code idRange} in the capabilities'
 * extensions (only when known), and no domain frames, since only the lifecycle frames are compared.
 * Plus the two builders that put CI's fields where the base carries them, which is the whole of
 * what qits-772 has to write on that side.
 */
final class CiShapedDomain implements DomainCodec<CiShapedDomain.NoCiFrames> {

  static final RunnerVocabulary VOCABULARY = new RunnerVocabulary("heldRuns", "adoptedRuns");

  static final String REGISTRY_MIRRORS = "registryMirrors";
  static final String ID_RANGE = "idRange";

  /** CI's {@code Capabilities.FULL_ID_RANGE}: every uid/gid a 32-bit id space holds. */
  static final long FULL_ID_RANGE = 4294967295L;

  /** CI's own frames are not under test here. */
  interface NoCiFrames extends RunnerMessage {}

  static RunnerCodec<NoCiFrames> codec() {
    return new RunnerCodec<>(VOCABULARY, new CiShapedDomain());
  }

  /** CI's {@code Ack}: {@code registryMirrors} always written, a null one as a key with null. */
  static Ack ack(
      int capabilityVersion, int slots, Map<String, String> registryMirrors, List<String> adopted) {
    Map<String, Object> extensions = new LinkedHashMap<>();
    extensions.put(REGISTRY_MIRRORS, registryMirrors);
    return new Ack(capabilityVersion, slots, adopted, extensions);
  }

  /** CI's {@code Capabilities}: {@code idRange} written only when known. */
  static RunnerCapabilities capabilities(
      boolean docker, String arch, String os, Map<String, String> labels, Long idRange) {
    Map<String, Object> extensions = new LinkedHashMap<>();
    if (idRange != null) {
      extensions.put(ID_RANGE, idRange);
    }
    return new RunnerCapabilities(docker, arch, os, labels, extensions);
  }

  @Override
  public Class<NoCiFrames> messageType() {
    return NoCiFrames.class;
  }

  @Override
  public Set<String> types() {
    return Set.of();
  }

  @Override
  public Map<String, Object> encode(NoCiFrames message) {
    throw new AssertionError("no domain frames");
  }

  @Override
  public NoCiFrames decode(String type, Map<String, Object> map) {
    throw new AssertionError("no domain frames");
  }
}
