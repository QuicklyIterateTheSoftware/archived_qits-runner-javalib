package eu.wohlben.qits.runner.toolkit;

import eu.wohlben.qits.runner.protocol.RunnerVocabulary;
import java.util.regex.Pattern;

/**
 * <b>Who a runner is, as one value</b> — the one thing an embedder supplies besides its {@link
 * RunnerDomain}. Every name the runner uses on its node, on the wire and in its environment is
 * derived from these roots and the runner id; none is configured name by name, so two runners on
 * one node cannot be told to share one.
 *
 * <p>For CI (qits-772) the values are {@code ci}, {@code QITS_CI_RUNNER_}, {@code qits.ci.runner},
 * {@code qits-ci-runner}, {@code qits/qits-ci-runner}, {@code /var/lib/qits-ci-runner}, {@code
 * /ci/api/runners/{id}/register}, {@code qits-ci-runner}, {@code CiRunnerBinary.VERSION}, {@code
 * 1}, {@code heldRuns}/{@code adoptedRuns} and {@code run} — each of which reproduces today's
 * spelling exactly.
 *
 * <p><b>The constructor belts are safety, not style.</b> A runner shares its node with other
 * runners and tenants: a label root under {@code qits.containers} (the namespace of the retired
 * qits-containers-service, whose volume collection swept by it) is refused so no runner takes it, and a name prefix of {@code
 * qits-containers} or {@code qits-buildkitd} would let a runner's teardown reach a name the node's
 * other tenants own. Refusing those roots here makes a shared name impossible to express rather
 * than merely unlikely.
 *
 * @param kind the runner kind, {@code [a-z][a-z0-9-]{1,30}} — {@code workspaces}
 * @param envPrefix every environment variable's prefix, {@code QITS_[A-Z0-9_]+_} — {@code
 *     QITS_WORKSPACES_RUNNER_}
 * @param labelRoot every docker label's root, {@code qits(\.[a-z0-9-]+)+} and never {@code
 *     qits.containers} or under it — {@code qits.workspaces.runner}
 * @param namePrefix every container and volume name's prefix, {@code qits-[a-z0-9-]+} and never
 *     {@code qits-containers*} or {@code qits-buildkitd*} — {@code qits-workspaces-runner}
 * @param imageRepository the runner's own image, without registry or tag — {@code
 *     qits/qits-workspaces-runner}
 * @param defaultStateDir where the state volume is mounted when {@code <envPrefix>STATE_DIR} says
 *     nothing — {@code /var/lib/qits-workspaces-runner}
 * @param registerPath the host's register door below its url, with {@code {id}} where the runner
 *     id goes — {@code /workspaces/api/runners/{id}/register}
 * @param serviceName the telemetry source the runner's own log is bucketed under ({@code
 *     _service/<serviceName>}) — {@code qits-workspaces-runner}
 * @param version the runner's own protocol jar's version ({@code RunnerBinaryVersion}), which is
 *     its image tag
 * @param capabilityVersion the protocol capability this runner speaks; an {@code Ack} in another
 *     one ends the process
 * @param vocabulary the runner's wire names for its held and adopted lists
 * @param workLabelSuffix the work-item label's last segment — {@code workspace}, CI's {@code run}
 */
public record RunnerIdentity(
    String kind,
    String envPrefix,
    String labelRoot,
    String namePrefix,
    String imageRepository,
    String defaultStateDir,
    String registerPath,
    String serviceName,
    String version,
    int capabilityVersion,
    RunnerVocabulary vocabulary,
    String workLabelSuffix) {

  private static final Pattern KIND = Pattern.compile("[a-z][a-z0-9-]{1,30}");
  private static final Pattern ENV_PREFIX = Pattern.compile("QITS_[A-Z0-9_]+_");
  private static final Pattern LABEL_ROOT = Pattern.compile("qits(\\.[a-z0-9-]+)+");
  private static final Pattern NAME_PREFIX = Pattern.compile("qits-[a-z0-9-]+");
  private static final Pattern IMAGE_REPOSITORY =
      Pattern.compile("[a-z0-9]+([._-][a-z0-9]+)*(/[a-z0-9]+([._-][a-z0-9]+)*)*");
  private static final Pattern STATE_DIR = Pattern.compile("/[A-Za-z0-9._/-]+");
  private static final Pattern REGISTER_PATH = Pattern.compile("/[A-Za-z0-9._~/{}-]*");
  private static final Pattern SERVICE_NAME = Pattern.compile("[a-z][a-z0-9-]{1,62}");
  private static final Pattern WORK_LABEL_SUFFIX = Pattern.compile("[a-z][a-z0-9-]{0,30}");
  private static final Pattern PURPOSE = Pattern.compile("[a-z][a-z0-9-]{0,40}");

  /** Where the runner id goes in {@link #registerPath}. */
  public static final String ID_PLACEHOLDER = "{id}";

  /**
   * Where a runner that {@link #readsHostCgroup()} finds the node's cgroup v2 tree inside its
   * container; {@code LifecycleArgv.HOST_CGROUP} is the same value. Declared here, not there, so
   * the install package a server links refers to nothing beyond this class.
   */
  public static final String HOST_CGROUP = "/qits/host-cgroup";

  /** The read-only bind, as {@code -v} and {@code HostConfig.Binds} both spell it. */
  public static final String HOST_CGROUP_BIND = "/sys/fs/cgroup:" + HOST_CGROUP + ":ro";

  /**
   * The node's kernel log, as a runner that {@link #readsKernelLog()} reads it inside its container
   * (qits-3206) — the same path on both sides. Declared here for the same reason as {@link
   * #HOST_CGROUP}: the install package refers to nothing beyond this class.
   */
  public static final String KERNEL_LOG = "/dev/kmsg";

  /** The device as {@code --device} takes it: the same path inside, read-only. */
  public static final String KERNEL_LOG_DEVICE = KERNEL_LOG + ":" + KERNEL_LOG + ":r";

  /**
   * The capability reading {@link #KERNEL_LOG} needs: with {@code kernel.dmesg_restrict} set, as
   * many distributions ship it, an open of {@code /dev/kmsg} without {@code CAP_SYSLOG} is refused.
   */
  public static final String KERNEL_LOG_CAPABILITY = "SYSLOG";

  /**
   * The node's hardware virtualisation device, as a runner that {@link #usesKvm()} sees it inside
   * its container (qits-2397) — the same path on both sides, as {@link #KERNEL_LOG} is.
   */
  public static final String KVM = "/dev/kvm";

  /**
   * The device as {@code --device} takes it: bare, so docker's default {@code rwm} — the runner
   * opens it read-write to probe it. No {@code --group-add} goes with it: the runner's process is
   * root inside its container (its image sets no {@code USER}, and neither the install script nor
   * a successor passes {@code --user}), so the device's mode and group never stand in its way. A
   * lease's non-root user is another matter, and the runner adds the device's gid to that itself.
   */
  public static final String KVM_DEVICE = KVM;

  /** The label root of the retired qits-containers-service; no runner's may be it or sit under it. */
  static final String CONTAINERS_LABEL_ROOT = "qits.containers";

  /** The name prefixes the node's other tenants own; no runner's may start with one. */
  static final String[] FOREIGN_NAME_PREFIXES = {"qits-containers", "qits-buildkitd"};

  public RunnerIdentity {
    require("kind", kind, KIND);
    require("envPrefix", envPrefix, ENV_PREFIX);
    require("labelRoot", labelRoot, LABEL_ROOT);
    if (labelRoot.equals(CONTAINERS_LABEL_ROOT)
        || labelRoot.startsWith(CONTAINERS_LABEL_ROOT + ".")) {
      throw new IllegalArgumentException(
          "labelRoot '"
              + labelRoot
              + "' is qits-containers-service's namespace, whose volume collection would take this"
              + " runner's volumes for its own");
    }
    require("namePrefix", namePrefix, NAME_PREFIX);
    for (String foreign : FOREIGN_NAME_PREFIXES) {
      if (namePrefix.startsWith(foreign)) {
        throw new IllegalArgumentException(
            "namePrefix '"
                + namePrefix
                + "' starts with "
                + foreign
                + ", a name another tenant of the node owns");
      }
    }
    require("imageRepository", imageRepository, IMAGE_REPOSITORY);
    require("defaultStateDir", defaultStateDir, STATE_DIR);
    require("registerPath", registerPath, REGISTER_PATH);
    if (!registerPath.contains(ID_PLACEHOLDER)) {
      throw new IllegalArgumentException(
          "registerPath '" + registerPath + "' has no " + ID_PLACEHOLDER + " for the runner id");
    }
    require("serviceName", serviceName, SERVICE_NAME);
    if (version == null || version.isBlank() || version.startsWith("$")) {
      throw new IllegalArgumentException("version is not a resolved version: '" + version + "'");
    }
    if (capabilityVersion < 1) {
      throw new IllegalArgumentException(
          "capabilityVersion must be at least 1, not " + capabilityVersion);
    }
    if (vocabulary == null) {
      throw new IllegalArgumentException("vocabulary is not set");
    }
    require("workLabelSuffix", workLabelSuffix, WORK_LABEL_SUFFIX);
  }

  /** {@code <envPrefix><name>} — every variable the runner reads is spelled through here. */
  public String env(String name) {
    return envPrefix + name;
  }

  /** The register door for {@code runnerId}: {@link #registerPath} with the id filled in. */
  public String registerPath(String runnerId) {
    return registerPath.replace(ID_PLACEHOLDER, runnerId);
  }

  /**
   * {@code <labelRoot>} — the ownership label every workload container and volume of this runner
   * carries, valued with the runner id. What the decommission helper removes by, and nothing else.
   */
  public String ownerLabel() {
    return labelRoot;
  }

  /** {@code <labelRoot>.<workLabelSuffix>} — which work item a workload belongs to. */
  public String workLabel() {
    return labelRoot + "." + workLabelSuffix;
  }

  /**
   * {@code <labelRoot>.process} — the runner's OWN container, valued with the runner id.
   * Deliberately not {@link #ownerLabel()}: a sweep of the owner label would otherwise remove the
   * runner itself.
   */
  public String processLabel() {
    return labelRoot + ".process";
  }

  /** {@code <labelRoot>.version} — which version a runner container runs. */
  public String versionLabel() {
    return labelRoot + ".version";
  }

  /**
   * {@code <labelRoot>.decommission} — the decommission helper's label, neither {@link
   * #processLabel()} nor {@link #ownerLabel()}, so the helper never matches its own selection.
   */
  public String decommissionLabel() {
    return labelRoot + ".decommission";
  }

  /** {@code <namePrefix>-<id8>-<version>} — the runner container of {@code version}. */
  public String containerName(String runnerId, String version) {
    return namePrefix + "-" + id8(runnerId) + "-" + version;
  }

  /** {@code <namePrefix>-<id8>-decommission} — one helper per runner. */
  public String helperName(String runnerId) {
    return namePrefix + "-" + id8(runnerId) + "-decommission";
  }

  /** {@code <namePrefix>-state-<id8>} — the volume holding {@code client.json}. */
  public String stateVolume(String runnerId) {
    return namePrefix + "-state-" + id8(runnerId);
  }

  /**
   * {@code <namePrefix>-<purpose>-<id8>} — a per-node volume the domain asks for ({@code
   * qits-workspaces-runner-dot-claude-1a2b3c4d}). The same spelling as {@link #nodeName}, kept as
   * its own method so a volume reads as one at the call site.
   */
  public String nodeVolume(String id, String purpose) {
    return nodeName(id, purpose);
  }

  /**
   * {@code <namePrefix>-<purpose>-<id8>} — any other named resource of this runner on its node: a
   * workload container, a builder, a network. The only way a domain spells a name, so every name
   * it creates passes the prefix belt its removal is held to.
   *
   * @param id the runner id, or a work item's — the name carries its first eight characters
   * @param purpose what the resource is for, {@code [a-z][a-z0-9-]{0,40}}
   */
  public String nodeName(String id, String purpose) {
    require("purpose", purpose, PURPOSE);
    return namePrefix + "-" + purpose + "-" + id8(id);
  }

  /**
   * Whether {@code name} is one this runner may remove by name: it starts with {@code
   * <namePrefix>-}. The decommission helper's belt, and every named removal's.
   */
  public boolean ownsName(String name) {
    return name != null && name.startsWith(namePrefix + "-");
  }

  /** The first eight characters of a runner id, as every derived name spells it. */
  static String id8(String runnerId) {
    if (runnerId == null || runnerId.isEmpty()) {
      throw new IllegalArgumentException(
          "a derived name needs an id to take its first eight characters from");
    }
    return runnerId.substring(0, Math.min(8, runnerId.length()));
  }

  /**
   * {@code <labelRoot>.self-update} — the capability label a runner with self-update switched off
   * advertises as {@code false}.
   */
  public String selfUpdateLabel() {
    return labelRoot + ".self-update";
  }

  /**
   * {@code <labelRoot>.} — the qits-containers-driver label namespace of this runner's workloads,
   * never {@code qits.containers.}.
   */
  public String driverNamespace() {
    return labelRoot + ".";
  }

  /**
   * How the runner names itself at the head of its log lines: {@code <kind>-runner}, which is CI's
   * {@code ci-runner} exactly.
   */
  public String logName() {
    return kind + "-runner";
  }

  /** The host service this runner registers with, as a person names it: {@code qits-<kind>}. */
  public String hostName() {
    return "qits-" + kind;
  }

  /**
   * Whether this runner's container binds the node's cgroup v2 tree read-only at {@link
   * LifecycleArgv#HOST_CGROUP} — {@link KnownRunnerNamespaces#HOST_CGROUP_READERS} lists the kinds
   * that do, by their roots. With docker's private cgroup namespace a container's own {@code
   * /sys/fs/cgroup} is its own cgroup only, so a runner that samples the node's and its workloads'
   * memory counters (qits-1818's OOM reporting) needs the host's tree under a path of its own. The
   * install script renders the bind and a self-update adds it to a successor whose predecessor
   * lacks it; for every other runner the container contract is unchanged.
   */
  public boolean readsHostCgroup() {
    for (KnownRunnerNamespaces.Root root : KnownRunnerNamespaces.HOST_CGROUP_READERS) {
      if (root.matches(this)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether this runner's container is handed the node's kernel log — {@code --device} {@link
   * #KERNEL_LOG_DEVICE} and {@code --cap-add} {@link #KERNEL_LOG_CAPABILITY} — where the node has
   * one. {@link KnownRunnerNamespaces#KERNEL_LOG_READERS} lists the kinds that are, by their roots
   * (qits-3206: the system runner ships kernel OOM and segfault lines to observability). Unlike
   * {@link #readsHostCgroup()} the flags depend on the host as well as the kind, because {@code
   * docker run --device /dev/kmsg} fails outright on a node without the device — an LXC container
   * often has none — and a runner start must never fail on it: the install script asks {@code [ -c
   * /dev/kmsg ]} on the host, and a self-update keeps them when the running container has the device
   * or a probe just showed the node can give it.
   */
  public boolean readsKernelLog() {
    for (KnownRunnerNamespaces.Root root : KnownRunnerNamespaces.KERNEL_LOG_READERS) {
      if (root.matches(this)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether this runner's container is handed the node's {@link #KVM} — {@code --device} {@link
   * #KVM_DEVICE} — where the node has one. {@link KnownRunnerNamespaces#KVM_USERS} lists the kinds
   * that are, by their roots (qits-2397: the system runner probes the device inside its own
   * container and hands it on to the leases that require it, so it can only offer what it was
   * given). Host-dependent exactly as {@link #readsKernelLog()} is: {@code docker run --device
   * /dev/kvm} fails outright on a node without it, so the install script asks {@code [ -c /dev/kvm
   * ]} on the host, and a self-update keeps it when the running container has it or a probe just
   * showed the node can give it.
   */
  public boolean usesKvm() {
    for (KnownRunnerNamespaces.Root root : KnownRunnerNamespaces.KVM_USERS) {
      if (root.matches(this)) {
        return true;
      }
    }
    return false;
  }

  private static void require(String what, String value, Pattern pattern) {
    if (value == null || !pattern.matcher(value).matches()) {
      throw new IllegalArgumentException(
          what + " '" + value + "' does not match " + pattern.pattern());
    }
  }
}
