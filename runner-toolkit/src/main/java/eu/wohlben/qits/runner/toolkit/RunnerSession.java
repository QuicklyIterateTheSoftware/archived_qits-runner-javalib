package eu.wohlben.qits.runner.toolkit;

import eu.wohlben.qits.containers.driver.ContainersDriver;
import eu.wohlben.qits.runner.protocol.RunnerMessage;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/**
 * <b>What the toolkit hands the domain</b>: the runner's handle on its socket, its slots and its
 * node. One per process, the same across reconnects — a frame sent while the socket is down fails
 * rather than queueing, and the domain learns of the drop through {@link
 * RunnerDomain#onSessionLost}.
 *
 * <p>{@link #taken} and {@link #released} are the slot ledger's only inputs from the domain, and
 * each may send a {@code Reserve} on the domain's behalf: the domain says what holds a slot, the
 * toolkit decides when to ask for more.
 */
public final class RunnerSession {

  /** The runtime's side of the session; the domain only ever sees the methods below. */
  interface Ops {
    CompletionStage<Void> send(RunnerMessage message);

    void taken(String workId);

    void released(String workId);

    List<String> held();

    boolean quarantined();

    CompletionStage<String> bearer();

    NodeRecords nodeRecords(String serviceName, Map<String, String> resource);
  }

  private final RunnerIdentity identity;
  private final RunnerSettings settings;
  private final RunnerDocker docker;
  private final RegistryLogin registry;
  private final OwnResources own;
  private final Ops ops;

  RunnerSession(
      RunnerIdentity identity,
      RunnerSettings settings,
      RunnerDocker docker,
      RegistryLogin registry,
      Ops ops) {
    this.identity = identity;
    this.settings = settings;
    this.docker = docker;
    this.registry = registry;
    this.own = new OwnResources(identity, settings.runnerId(), docker);
    this.ops = ops;
  }

  /** Send a frame — lifecycle or the domain's own. Fails when the socket is not open. */
  public CompletionStage<Void> send(RunnerMessage message) {
    return ops.send(message);
  }

  /** {@code workId} now holds a slot. May send the next {@code Reserve}. */
  public void taken(String workId) {
    ops.taken(workId);
  }

  /** {@code workId} no longer holds its slot. May send the next {@code Reserve}. */
  public void released(String workId) {
    ops.released(workId);
  }

  /** The work items holding a slot now, in the order they were taken. */
  public List<String> held() {
    return ops.held();
  }

  /** Whether the host's last word on quarantine was {@code Quarantined}. Policy is the host's. */
  public boolean quarantined() {
    return ops.quarantined();
  }

  public RunnerIdentity identity() {
    return identity;
  }

  public String runnerId() {
    return settings.runnerId();
  }

  public Path stateDir() {
    return settings.stateDir();
  }

  /**
   * The runner-namespaced qits-containers driver: {@code <dockerBinary>} under the label namespace
   * {@code <labelRoot>.} ({@link RunnerIdentity#driverNamespace()}), never {@code qits.containers.},
   * so no other embedder's collection, nor the retired qits-containers-service's namespace, ever
   * claims a runner's workloads or volumes.
   */
  public ContainersDriver driver() {
    return docker.driver();
  }

  /**
   * What on the node is this runner's: the labels a workload must carry ({@link
   * OwnResources#labels}, passed as the driver's {@code labels} argument), the listings by {@code
   * <labelRoot>=<runnerId>}, and the session-start sweep ({@link OwnResources#reconcile}).
   */
  public OwnResources own() {
    return own;
  }

  /**
   * Pulls under the runner's own registry login — a throwaway {@code docker --config} holding its
   * client pair, deleted after the pull — so a workload image comes from {@code
   * registry.qits.<domain>} without the host's docker config ever being written. The same login a
   * self-update's pull is made under.
   */
  public RegistryLogin registry() {
    return registry;
  }

  /** The runner's access token — the cached one, or a fresh mint. Never logged, never stored. */
  public Supplier<CompletionStage<String>> bearer() {
    return ops::bearer;
  }

  /**
   * A shipper of {@link NodeRecord}s into a bucket of their own (qits-3206): records about the node
   * — a docker container event, a kernel OOM line — rather than lines of the runner's own log. They
   * are posted to the runner's telemetry endpoint with the runner's bearer, under the OTLP resource
   * {@code service.name=<serviceName>}, {@code service.version=<the runner's version>}, {@code
   * host.arch}, {@code os.type}, and then {@code resource}'s entries in order — so qits-observability
   * files them under {@code _service/<serviceName>}, never under the runner's own {@link
   * RunnerIdentity#serviceName()}.
   *
   * <p>Records shipped before the runner has its bearer wait in a bounded queue, as its own log
   * lines do, and the runtime flushes every shipper when it stops. When the runner's telemetry is
   * off (no endpoint) the answer ships nothing. The same {@code serviceName} answers the same
   * instance.
   *
   * @param serviceName {@code [a-z0-9][a-z0-9-]{0,99}}, and not the runner's own service name
   * @param resource further resource attributes; may be empty or null, may not set one of the four
   *     above
   * @throws IllegalArgumentException for a service name outside that shape or the runner's own, a
   *     resource that sets one of the four, or a service name already asked for with a different
   *     resource
   */
  public NodeRecords nodeRecords(String serviceName, Map<String, String> resource) {
    return ops.nodeRecords(serviceName, resource);
  }
}
