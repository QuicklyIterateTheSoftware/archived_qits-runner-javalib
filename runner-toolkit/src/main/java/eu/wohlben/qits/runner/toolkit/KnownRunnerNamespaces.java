package eu.wohlben.qits.runner.toolkit;

import java.util.List;

/**
 * The roots of every runner kind on the estate, in one list — so that two kinds sharing one node
 * cannot be given roots where one reaches into the other. {@link RunnerIdentity}'s belts keep a
 * runner out of the node's other tenants' namespaces ({@code qits.containers}, {@code
 * qits-containers}, {@code qits-buildkitd}); this list is what keeps runners out of each other's,
 * and its test asserts that no root here is a prefix of another, by label, by name or by
 * environment.
 *
 * <p><b>A new runner kind joins this list in the same commit that introduces it</b> — qits-767's
 * {@code projects-desk} joined. A kind missing here is a kind nobody checked against its
 * neighbours.
 *
 * <p>Roots, not identities: an identity also carries a version and a vocabulary, which belong to
 * the embedder's own protocol jar and would make this toolkit depend on every one of them.
 */
public final class KnownRunnerNamespaces {

  /**
   * One runner kind's roots, as its {@link RunnerIdentity} spells them.
   *
   * @param kind {@link RunnerIdentity#kind()}
   * @param envPrefix {@link RunnerIdentity#envPrefix()}
   * @param labelRoot {@link RunnerIdentity#labelRoot()}
   * @param namePrefix {@link RunnerIdentity#namePrefix()}
   */
  public record Root(String kind, String envPrefix, String labelRoot, String namePrefix) {

    /** Whether {@code identity} has exactly these roots. */
    public boolean matches(RunnerIdentity identity) {
      return kind.equals(identity.kind())
          && envPrefix.equals(identity.envPrefix())
          && labelRoot.equals(identity.labelRoot())
          && namePrefix.equals(identity.namePrefix());
    }
  }

  /** qits-ci-runner-daemon's roots, today's spellings exactly (qits-772 moves it onto these). */
  public static final Root CI =
      new Root("ci", "QITS_CI_RUNNER_", "qits.ci.runner", "qits-ci-runner");

  /** qits-workspaces-runner-daemon's (qits-624). */
  public static final Root WORKSPACES =
      new Root(
          "workspaces",
          "QITS_WORKSPACES_RUNNER_",
          "qits.workspaces.runner",
          "qits-workspaces-runner");

  /** qits-projects-desk-runner-daemon's (qits-767). */
  public static final Root PROJECTS_DESK =
      new Root(
          "projects-desk",
          "QITS_PROJECTS_DESK_RUNNER_",
          "qits.projects.desk.runner",
          "qits-projects-desk-runner");

  /** The harness runner this repository proves the toolkit with (qits-869). Never published. */
  public static final Root HARNESS =
      new Root("harness", "QITS_HARNESS_RUNNER_", "qits.harness.runner", "qits-harness-runner");

  /**
   * qits-system-runner-daemon's (qits-1524), the one runner for targets, leases and typed slots
   * that qits-1481 builds; its kind is {@code targets}, not {@code system}, because that is what
   * it runs.
   */
  public static final Root SYSTEM =
      new Root("targets", "QITS_SYSTEM_RUNNER_", "qits.system.runner", "qits-system-runner");

  /** Every kind on the estate. */
  public static final List<Root> ALL = List.of(CI, WORKSPACES, PROJECTS_DESK, HARNESS, SYSTEM);

  /**
   * The kinds whose runner container reads the node's cgroup v2 tree, read-only ({@link
   * RunnerIdentity#readsHostCgroup()}): only {@link #SYSTEM}, which samples the node's and each
   * lease container's {@code memory.events} and {@code memory.peak} so a target reports its OOM
   * kills (qits-1818). Opt-in by kind, not by default: no other runner has a use for the host's
   * cgroups, and a kind not listed here starts exactly the container it always did.
   */
  public static final List<Root> HOST_CGROUP_READERS = List.of(SYSTEM);

  /**
   * The kinds whose runner container reads the node's kernel log ({@link
   * RunnerIdentity#readsKernelLog()}): only {@link #SYSTEM}, which ships the kernel's OOM-killer
   * and segfault lines from {@code /dev/kmsg} to its target's bucket (qits-3206). Opt-in by kind like
   * {@link #HOST_CGROUP_READERS}, and conditional on the host besides: the device is handed over
   * only where the node has one, so a node without it still starts the runner.
   */
  public static final List<Root> KERNEL_LOG_READERS = List.of(SYSTEM);

  /**
   * The kinds whose runner container is handed the node's {@code /dev/kvm} ({@link
   * RunnerIdentity#usesKvm()}): only {@link #SYSTEM}, whose leases may require hardware
   * virtualisation and which can give a lease only a device its own container sees (qits-2397).
   * Opt-in by kind and conditional on the host, exactly as {@link #KERNEL_LOG_READERS}.
   */
  public static final List<Root> KVM_USERS = List.of(SYSTEM);

  private KnownRunnerNamespaces() {}
}
