package eu.wohlben.qits.runner.toolkit;

import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.docker.HostRunArgv;
import eu.wohlben.qits.containers.driver.docker.SwarmArgv;
import eu.wohlben.qits.containers.driver.spec.ContainersIdentifiers;
import eu.wohlben.qits.containers.driver.spec.HostRunSpec;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Every docker command line a runner runs on its own node — replacing itself, removing itself,
 * cleaning up after itself — as pure functions: an identity and values in, a {@code List<String>}
 * out, asserted element for element in a docker-free suite. qits-ci-runner-daemon's {@code
 * RunnerArgv}, its self-update and teardown verbs, with every CI constant replaced by a name
 * derived from the {@link RunnerIdentity}.
 *
 * <p><b>The belts run here</b>, on every value that reaches an element: a value outside its charset
 * is an {@link IllegalArgumentException}. Nothing is ever assembled into a shell line.
 *
 * <p><b>The spelling is qits-containers-driver's</b> (qits-2302): every element is rendered by
 * {@link DockerArgv}, {@link SwarmArgv} or {@link HostRunArgv} ({@link HostRunSpec}), never written
 * here. This class keeps what is the runner's own — which verb, which values, in which order, and
 * its own belts, which run first so a refusal still names the toolkit's {@code what} — and hands
 * the checked values over; the library belts them again on the way out, its own way.
 *
 * <p><b>What is not here, on purpose.</b> No {@code --rm}: a self-removing container races the
 * diagnosis — with two exceptions, {@link #kernelLogProbe} and {@link #kvmProbe}, whose whole
 * diagnosis is their exit code and stderr, answered by the attached run itself (qits-3206,
 * qits-2397). No {@code name=} filter: docker
 * matches it as a substring, so it could select a neighbour's container; every listing is an exact
 * {@code label=} filter. No {@code -f} on {@code image rm} and no {@code -a} on a prune: docker
 * refusing an image a container still uses is the belt that keeps a co-located runner's stopped
 * containers safe. No {@code system}, {@code volume} or {@code container prune}: the node holds
 * other runners' and other people's things. And no named {@code volume rm} or {@code network rm} on
 * a name that does not start with {@code <namePrefix>-} ({@link #volumeRm}, {@link #teardown}).
 */
public final class LifecycleArgv {

  /** The host docker socket, on both sides of the bind — a constant, never a caller's path. */
  public static final String DOCKER_SOCKET = "/var/run/docker.sock";

  /**
   * Where a runner that {@linkplain RunnerIdentity#readsHostCgroup() reads the host's cgroups}
   * finds the node's cgroup v2 tree inside its container — a path of its own, because its {@code
   * /sys/fs/cgroup} is its own cgroup under docker's private cgroup namespace. What
   * qits-system-runner-daemon samples {@code memory.events}/{@code memory.peak} under (qits-1818).
   */
  public static final String HOST_CGROUP = RunnerIdentity.HOST_CGROUP;

  /** The bind itself — {@link RunnerIdentity#HOST_CGROUP_BIND}. */
  public static final String HOST_CGROUP_BIND = RunnerIdentity.HOST_CGROUP_BIND;

  /** The node's kernel log — {@link RunnerIdentity#KERNEL_LOG}. */
  public static final String KERNEL_LOG = RunnerIdentity.KERNEL_LOG;

  /** {@code --device}'s value for it — {@link RunnerIdentity#KERNEL_LOG_DEVICE}. */
  public static final String KERNEL_LOG_DEVICE = RunnerIdentity.KERNEL_LOG_DEVICE;

  /** {@code --cap-add}'s value for it — {@link RunnerIdentity#KERNEL_LOG_CAPABILITY}. */
  public static final String KERNEL_LOG_CAPABILITY = RunnerIdentity.KERNEL_LOG_CAPABILITY;

  /** The node's kvm device — {@link RunnerIdentity#KVM}. */
  public static final String KVM = RunnerIdentity.KVM;

  /** {@code --device}'s value for it — {@link RunnerIdentity#KVM_DEVICE}. */
  public static final String KVM_DEVICE = RunnerIdentity.KVM_DEVICE;

  /** Set on the decommission helper, to the runner id it removes: {@code <envPrefix>DECOMMISSION}. */
  public static final String DECOMMISSION = RunnerLauncher.DECOMMISSION;

  /** The state volume the helper removes last: {@code <envPrefix>DECOMMISSION_VOLUME}. */
  public static final String DECOMMISSION_VOLUME = "DECOMMISSION_VOLUME";

  /**
   * The domain's teardown items the helper removes: {@code <envPrefix>DECOMMISSION_TEARDOWN}, each
   * {@code <type>:<name>}, comma separated — {@code container:qits-x-runner-builder-1a2b3c4d}.
   * Absent when there are none, so a runner with no teardown starts a helper byte-identical to
   * CI's.
   */
  public static final String DECOMMISSION_TEARDOWN = "DECOMMISSION_TEARDOWN";

  private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}");
  private static final Pattern IMAGE = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._:/@+-]{0,511}");
  private static final Pattern ENV_KEY = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,255}");
  private static final Pattern LABEL_KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/-]{0,255}");
  private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

  private LifecycleArgv() {}

  /**
   * One line per runner container: id, version label, state and image — the last so a successor
   * can remove its predecessor's image once the container is gone.
   */
  static String processFormat(RunnerIdentity identity) {
    return "{{.ID}}|{{.Label \"" + identity.versionLabel() + "\"}}|{{.State}}|{{.Image}}";
  }

  /**
   * The runner's own container, whole — never {@code --format}: a Go template refuses to render a
   * key the container's shape omits ({@code HostConfig.Mounts} is absent on a container started
   * with {@code -v} binds only), where {@link SelfSpec#parse} reads the document defensively. Read
   * through {@link RunnerDocker#run}, whose stdout is kept from its head.
   */
  public static List<String> inspectSelf(String dockerBinary, String containerId) {
    return DockerArgv.inspect(dockerBinary, require(NAME, "container id", containerId));
  }

  /** The image the runner's own container was started from, whole — see {@link #inspectSelf}. */
  public static List<String> imageConfig(String dockerBinary, String image) {
    return DockerArgv.imageInspect(dockerBinary, requireImage(image));
  }

  /** The registry digests a pulled image is known under — what an expected digest is checked in. */
  public static List<String> repoDigests(String dockerBinary, String image) {
    return DockerArgv.imageInspectFormat(dockerBinary, requireImage(image), "{{json .RepoDigests}}");
  }

  /** Where a container is in its life: {@code running}, {@code exited}, {@code restarting}, … */
  public static List<String> state(String dockerBinary, String containerId) {
    // SwarmArgv's inspect is unbelted: the NAME belt here is the only one this id meets.
    return SwarmArgv.containerInspect(
        dockerBinary, require(NAME, "container id", containerId), "{{.State.Status}}");
  }

  /** The full image id a container runs — how the runner knows which image is its own. */
  public static List<String> containerImage(String dockerBinary, String containerId) {
    return SwarmArgv.containerInspect(
        dockerBinary, require(NAME, "container id", containerId), "{{.Image}}");
  }

  /** An image's full id; a nonzero answer is "not here". */
  public static List<String> imageInspect(String dockerBinary, String image) {
    return DockerArgv.imageInspectFormat(dockerBinary, requireImage(image), "{{.Id}}");
  }

  /**
   * Fetch the image under the docker client config in {@code configDir} — a throwaway registry
   * login ({@link RegistryLogin}), {@code docker --config <dir>} being the one way to hand a single
   * invocation a credential without writing it into the host's config — or with the host's own
   * config when it is null.
   */
  public static List<String> pull(String dockerBinary, Path configDir, String image) {
    String checked = requireImage(image);
    // --config is a global option, so the library puts it between the binary and the subcommand.
    return DockerArgv.pull(dockerBinary, configDir == null ? null : configDir.toString(), checked);
  }

  /**
   * Take the restart policy off a container, so the exit it is about to make is its last. The
   * retiring runner's own step out of the way of its successor.
   */
  public static List<String> noRestart(String dockerBinary, String containerId) {
    return DockerArgv.updateRestartNo(dockerBinary, require(NAME, "container id", containerId));
  }

  /**
   * Remove a container, running or not: an id this runner just listed by its own label, or a name
   * it derived from its identity ({@link RunnerIdentity#containerName}) — never a name a frame or
   * a domain supplied, which goes through {@link #teardown}'s prefix belt instead.
   */
  public static List<String> rm(String dockerBinary, String idOrDerivedName) {
    return DockerArgv.rm(dockerBinary, List.of(require(NAME, "container", idOrDerivedName)));
  }

  /**
   * Every runner container of this runner id — {@link RunnerIdentity#processLabel()}, never the
   * owner label — one line each in {@link #processFormat}. The filter is the last element.
   */
  public static List<String> psProcess(
      RunnerIdentity identity, String dockerBinary, String runnerId) {
    String filter = "label=" + identity.processLabel() + "=" + require(NAME, "runner id", runnerId);
    return DockerArgv.psFormatFirst(dockerBinary, true, processFormat(identity), List.of(filter));
  }

  /**
   * The successor's whole {@code docker run}: the container contract, with everything that does
   * not depend on the image taken from the running container ({@code self}) and only the name, the
   * image and the version label new.
   *
   * <ul>
   *   <li>The restart policy and the mounts are carried as they are — the docker socket and the
   *       state volume holding {@code client.json}, and whatever an operator added.
   *   <li>A runner that {@linkplain RunnerIdentity#readsHostCgroup() reads the host's cgroups} gets
   *       {@link #HOST_CGROUP_BIND} after the carried binds when no carried bind or mount already
   *       lands on {@link #HOST_CGROUP} — so a target installed before qits-1818 gains it at its
   *       next self-update, with no reinstall, and one that has it is not given it twice.
   *   <li>A runner that {@linkplain RunnerIdentity#readsKernelLog() reads the kernel log} gets
   *       {@code --device} {@link #KERNEL_LOG_DEVICE} and {@code --cap-add} {@link
   *       #KERNEL_LOG_CAPABILITY} right after that, but only where the node has the device: when
   *       the running container was handed it ({@link SelfSpec#kernelLog()}) or {@code
   *       nodeGivesKernelLog} says a probe just showed the node can ({@link #kernelLogProbe}). A
   *       node without it fails {@code docker run --device} outright, and a successor that cannot
   *       start is a rollover that never finishes (qits-3206).
   *   <li>A runner that {@linkplain RunnerIdentity#usesKvm() uses kvm} gets {@code --device} {@link
   *       #KVM_DEVICE} right after that, on the same terms: the running container has it ({@link
   *       SelfSpec#kvm()}) or {@code nodeGivesKvm} says a probe just showed the node can ({@link
   *       #kvmProbe}) (qits-2397). A runner sees {@code /dev/kvm} only when its own container was
   *       given it, so the probe — asked of the host's docker, not of the container's {@code /dev}
   *       — is what lets a runner installed before the opt-in gain it at its next rollover.
   *   <li>The network is carried only when it is not docker's default bridge.
   *   <li>The resolvers are never carried: {@code dns} is the list the runner decided for this
   *       rollover ({@code SelfUpdate}'s successor-DNS seam, {@link RunnerDomain#successorDns}),
   *       one {@code --dns} each, in order, right after the restart policy and the network. Each
   *       entry must be an IP literal, v4 or v6 ({@link ContainersIdentifiers#requireDnsServer}).
   *       An empty or null list writes no {@code --dns} at all — exactly the argv before qits-2090.
   *   <li>The environment is the one the container was <em>given</em> ({@link SelfSpec} subtracts
   *       the image's), and never {@code <envPrefix>REGISTRATION_TOKEN}: a successor starts
   *       registered.
   *   <li>Labels likewise, with the process and version labels set here and the workload labels
   *       ({@link RunnerIdentity#ownerLabel()}, {@link RunnerIdentity#workLabel()}) dropped should
   *       the old container somehow carry one — a runner its own sweep can match removes itself.
   * </ul>
   */
  public static List<String> runSuccessor(
      RunnerIdentity identity,
      String dockerBinary,
      String runnerId,
      String version,
      String image,
      SelfSpec self,
      List<String> dns,
      boolean nodeGivesKernelLog,
      boolean nodeGivesKvm) {
    // Today's belts, in today's order, before anything is handed over; the image's runs last.
    HostRunSpec.Builder run =
        HostRunSpec.detached(containerName(identity, runnerId, version), image);
    run.restart(oneLine("restart policy", self.restart()));
    if (self.network() != null
        && !self.network().isEmpty()
        && !self.network().equals("default")
        && !self.network().equals("bridge")) {
      run.network(require(NAME, "network", self.network()));
    }
    if (dns != null) {
      for (String server : dns) {
        run.dns(ContainersIdentifiers.requireDnsServer(server));
      }
    }
    Map<String, String> labels = new TreeMap<>();
    for (Map.Entry<String, String> label : self.labels().entrySet()) {
      String key = label.getKey();
      if (key.equals(identity.ownerLabel()) || key.equals(identity.workLabel())) {
        continue;
      }
      labels.put(require(LABEL_KEY, "label key", key), oneLine("label value", label.getValue()));
    }
    labels.put(identity.processLabel(), require(NAME, "runner id", runnerId));
    labels.put(identity.versionLabel(), requireVersion(version));
    for (Map.Entry<String, String> label : labels.entrySet()) {
      run.label(label.getKey(), label.getValue());
    }
    for (String bind : self.binds()) {
      run.volume(oneLine("bind", bind));
    }
    if (identity.readsHostCgroup() && !landsAt(self, HOST_CGROUP)) {
      run.volume(HOST_CGROUP_BIND);
    }
    if (identity.readsKernelLog() && (self.kernelLog() || nodeGivesKernelLog)) {
      run.device(KERNEL_LOG_DEVICE);
      run.capAdd(KERNEL_LOG_CAPABILITY);
    }
    if (identity.usesKvm() && (self.kvm() || nodeGivesKvm)) {
      run.device(KVM_DEVICE);
    }
    for (String mount : self.mounts()) {
      run.mount(oneLine("mount", mount));
    }
    String token = identity.env(RunnerSettings.REGISTRATION_TOKEN);
    for (Map.Entry<String, String> variable : new TreeMap<>(self.env()).entrySet()) {
      if (variable.getKey().equals(token)) {
        continue;
      }
      run.env(
          require(ENV_KEY, "environment key", variable.getKey()),
          oneLine("environment value", variable.getValue()));
    }
    requireImage(image);
    return HostRunArgv.render(dockerBinary, run.build());
  }

  /**
   * {@link #runSuccessor(RunnerIdentity, String, String, String, String, SelfSpec, List, boolean,
   * boolean)} with no probe of the node's kvm: the device only when the running container has it.
   */
  public static List<String> runSuccessor(
      RunnerIdentity identity,
      String dockerBinary,
      String runnerId,
      String version,
      String image,
      SelfSpec self,
      List<String> dns,
      boolean nodeGivesKernelLog) {
    return runSuccessor(
        identity, dockerBinary, runnerId, version, image, self, dns, nodeGivesKernelLog, false);
  }

  /**
   * {@link #runSuccessor(RunnerIdentity, String, String, String, String, SelfSpec, List, boolean)}
   * with no probe of the node's kernel log: the device only when the running container has it.
   */
  public static List<String> runSuccessor(
      RunnerIdentity identity,
      String dockerBinary,
      String runnerId,
      String version,
      String image,
      SelfSpec self,
      List<String> dns) {
    return runSuccessor(identity, dockerBinary, runnerId, version, image, self, dns, false);
  }

  /**
   * {@link #runSuccessor(RunnerIdentity, String, String, String, String, SelfSpec, List)} with no
   * resolvers: no {@code --dns} at all.
   */
  public static List<String> runSuccessor(
      RunnerIdentity identity,
      String dockerBinary,
      String runnerId,
      String version,
      String image,
      SelfSpec self) {
    return runSuccessor(identity, dockerBinary, runnerId, version, image, self, List.of());
  }

  /**
   * The same container as {@link #runSuccessor(RunnerIdentity, String, String, String, String,
   * SelfSpec, List)}, flag for flag, as a {@code docker create} (qits-2775): for a successor that
   * joins further networks ({@link #joinSuccessor}) before its start ({@link #startSuccessor}).
   */
  public static List<String> createSuccessor(
      RunnerIdentity identity,
      String dockerBinary,
      String runnerId,
      String version,
      String image,
      SelfSpec self,
      List<String> dns) {
    return createSuccessor(identity, dockerBinary, runnerId, version, image, self, dns, false);
  }

  /**
   * {@link #createSuccessor(RunnerIdentity, String, String, String, String, SelfSpec, List)}, with
   * the kernel log as {@link #runSuccessor(RunnerIdentity, String, String, String, String,
   * SelfSpec, List, boolean)} decides it.
   */
  public static List<String> createSuccessor(
      RunnerIdentity identity,
      String dockerBinary,
      String runnerId,
      String version,
      String image,
      SelfSpec self,
      List<String> dns,
      boolean nodeGivesKernelLog) {
    return createSuccessor(
        identity, dockerBinary, runnerId, version, image, self, dns, nodeGivesKernelLog, false);
  }

  /**
   * {@link #createSuccessor(RunnerIdentity, String, String, String, String, SelfSpec, List)}, with
   * the kernel log and kvm as {@link #runSuccessor(RunnerIdentity, String, String, String, String,
   * SelfSpec, List, boolean, boolean)} decides them.
   */
  public static List<String> createSuccessor(
      RunnerIdentity identity,
      String dockerBinary,
      String runnerId,
      String version,
      String image,
      SelfSpec self,
      List<String> dns,
      boolean nodeGivesKernelLog,
      boolean nodeGivesKvm) {
    // The run's own argv, its `run -d` made `create`: the driver's create builder belts the name
    // more narrowly than a run's, and a runner's name carries its version's dots.
    List<String> run =
        runSuccessor(
            identity,
            dockerBinary,
            runnerId,
            version,
            image,
            self,
            dns,
            nodeGivesKernelLog,
            nodeGivesKvm);
    if (run.size() < 3 || !run.get(1).equals("run") || !run.get(2).equals("-d")) {
      throw new IllegalStateException("a successor's run does not start with `run -d`: " + run);
    }
    List<String> create = new ArrayList<>(run.size() - 1);
    create.add(run.get(0));
    create.add("create");
    create.addAll(run.subList(3, run.size()));
    return List.copyOf(create);
  }

  /**
   * Whether this node can hand a container its kernel log (qits-3206): the successor's image, run
   * once with exactly the two flags a successor would get, in its version-printing mode ({@code
   * <envPrefix>PRINT_VERSION=true} — prints the version, exits 0, dials nothing), on no network.
   * Exit 0 is yes; docker's refusal of the device or the capability is no, with its reason on
   * stderr.
   *
   * <p><b>The one {@code --rm} here</b>, rendered by the driver's {@link HostRunArgv}, which
   * sanctions it for exactly this kind of one-shot probe: the answer is the attached run's own exit
   * code and stderr, so nothing is left to diagnose afterwards, and a detached probe would be one
   * more container for the runner to remember to remove.
   */
  public static List<String> kernelLogProbe(
      RunnerIdentity identity, String dockerBinary, String image) {
    HostRunSpec.Builder probe =
        HostRunSpec.removed(requireImage(image))
            .network("none")
            .device(KERNEL_LOG_DEVICE)
            .capAdd(KERNEL_LOG_CAPABILITY)
            .env(identity.env(RunnerSettings.PRINT_VERSION), "true");
    return HostRunArgv.render(dockerBinary, probe.build());
  }

  /**
   * Whether this node can hand a container its {@link #KVM} (qits-2397): {@link #kernelLogProbe}'s
   * one-shot with the one flag a successor would get, {@code --device} {@link #KVM_DEVICE}, in its
   * place. Docker refuses the device on a node without it, so exit 0 is yes. The second {@code
   * --rm} here, sanctioned on the same terms as the first.
   */
  public static List<String> kvmProbe(RunnerIdentity identity, String dockerBinary, String image) {
    HostRunSpec.Builder probe =
        HostRunSpec.removed(requireImage(image))
            .network("none")
            .device(KVM_DEVICE)
            .env(identity.env(RunnerSettings.PRINT_VERSION), "true");
    return HostRunArgv.render(dockerBinary, probe.build());
  }

  /**
   * Join a created successor to {@code network} before its start (qits-2775), by the id its {@code
   * docker create} printed: the driver's belt refuses a container name with dots, and a successor's
   * name carries its version.
   */
  public static List<String> joinSuccessor(
      String dockerBinary, String network, String successorId) {
    return DockerArgv.networkConnect(
        dockerBinary, require(NAME, "network", network), require(NAME, "successor id", successorId));
  }

  /** Start a created successor, by the id its {@code docker create} printed. */
  public static List<String> startSuccessor(String dockerBinary, String successorId) {
    return DockerArgv.start(dockerBinary, require(NAME, "successor id", successorId));
  }

  /**
   * The decommission helper's whole {@code docker run}: the runner's own image (by id — the one
   * this process is running, so no pull and no login), in helper mode through {@code
   * <envPrefix>DECOMMISSION}, with the docker socket, which is all it needs. No restart policy and
   * no network: it has one job, and talks only to the local daemon. <b>No {@code --rm}</b>: the
   * helper removes itself last, only once everything else is gone, so a helper that failed stays
   * with its log.
   *
   * <p>{@code volume} is passed only when there is one; {@code teardown} only when it is not
   * empty. Both are re-checked against the prefix by the helper itself ({@link
   * DecommissionHelper}), which is where a refusal is said.
   */
  public static List<String> runDecommissioner(
      RunnerIdentity identity,
      String dockerBinary,
      String runnerId,
      String image,
      String volume,
      List<TeardownItem> teardown) {
    HostRunSpec.Builder run =
        HostRunSpec.detached(helperName(identity, runnerId), image)
            .network("none")
            .label(identity.decommissionLabel(), require(NAME, "runner id", runnerId))
            .volume(DOCKER_SOCKET + ":" + DOCKER_SOCKET)
            .env(identity.env(DECOMMISSION), runnerId);
    if (volume != null) {
      run.env(identity.env(DECOMMISSION_VOLUME), require(NAME, "volume", volume));
    }
    if (teardown != null && !teardown.isEmpty()) {
      run.env(identity.env(DECOMMISSION_TEARDOWN), encodeTeardown(teardown));
    }
    requireImage(image);
    return HostRunArgv.render(dockerBinary, run.build());
  }

  /**
   * Remove a named volume — the decommissioned runner's state. <b>Refused unless the name starts
   * with {@code <namePrefix>-}</b>: a state volume an operator mounted under another name is the
   * operator's.
   */
  public static List<String> volumeRm(RunnerIdentity identity, String dockerBinary, String volume) {
    return DockerArgv.volumeRm(dockerBinary, requireOwned(identity, "volume", volume));
  }

  /**
   * Remove one of the domain's {@link TeardownItem}s by its exact name, with the verb its type
   * picks. <b>Refused unless the name starts with {@code <namePrefix>-}</b> — the belt that makes
   * CI's "remove the node's buildkitd" impossible to write for a runner that does not own it.
   */
  public static List<String> teardown(
      RunnerIdentity identity, String dockerBinary, TeardownItem item) {
    String name = requireOwned(identity, "teardown " + item.type().name().toLowerCase(java.util.Locale.ROOT), item.name());
    return switch (item.type()) {
      case CONTAINER -> DockerArgv.rm(dockerBinary, List.of(name));
      case VOLUME -> DockerArgv.volumeRm(dockerBinary, name);
      case NETWORK -> DockerArgv.networkRm(dockerBinary, name);
    };
  }

  /**
   * Every image on the host as {@code repository:tag|full id}, one per line — read by the leftover
   * runner-image sweep, which picks out the identity's image repository itself rather than trusting
   * a {@code reference} filter's glob to span a registry host with a port.
   */
  public static List<String> imageList(String dockerBinary) {
    return DockerArgv.imageLs(dockerBinary, "{{.Repository}}:{{.Tag}}|{{.ID}}");
  }

  /** Every container, running or not, created from {@code image} (an id or a reference). */
  public static List<String> psAncestor(String dockerBinary, String image) {
    return DockerArgv.psAncestor(dockerBinary, requireImage(image));
  }

  /**
   * Untag, and delete when it was the last tag, an image — never {@code -f}: docker refusing an
   * image a container still uses is the belt every garbage collection here leans on.
   */
  public static List<String> imageRm(String dockerBinary, String image) {
    return DockerArgv.imageRmRefs(dockerBinary, List.of(requireImage(image)));
  }

  /**
   * Dangling images only. Never {@code -a}: that would delete every image no container uses, and
   * the node is somebody's machine holding things this runner never pulled.
   */
  public static List<String> imagePruneDangling(String dockerBinary) {
    return DockerArgv.imagePruneDangling(dockerBinary);
  }

  /** {@link RunnerIdentity#containerName}, belted: the install script composes the same string. */
  public static String containerName(RunnerIdentity identity, String runnerId, String version) {
    return require(
        NAME,
        "container name",
        identity.containerName(require(NAME, "runner id", runnerId), requireVersion(version)));
  }

  /** {@link RunnerIdentity#helperName}, belted. */
  public static String helperName(RunnerIdentity identity, String runnerId) {
    return require(
        NAME, "container name", identity.helperName(require(NAME, "runner id", runnerId)));
  }

  /** A runner version, as a container name and a label value both take it. */
  public static String requireVersion(String version) {
    return require(VERSION, "runner version", version);
  }

  /** A runner id, as a label value and a derived name both take it. */
  public static String requireRunnerId(String runnerId) {
    return require(NAME, "runner id", runnerId);
  }

  /** A work item's id, as the work-item label's value takes it. */
  public static String requireWorkId(String workId) {
    return require(NAME, "work item id", workId);
  }

  /** The image belt. */
  public static String requireImage(String image) {
    return require(IMAGE, "image", image);
  }

  /** A name this runner owns: its charset, and the identity's {@code <namePrefix>-}. */
  static String requireOwned(RunnerIdentity identity, String what, String name) {
    require(NAME, what, name);
    if (!identity.ownsName(name)) {
      throw new IllegalArgumentException(
          what
              + " '"
              + name
              + "' does not start with "
              + identity.namePrefix()
              + "-, so it is not this runner's to remove");
    }
    return name;
  }

  /** {@code <type>:<name>,…} — see {@link #DECOMMISSION_TEARDOWN}. */
  static String encodeTeardown(List<TeardownItem> items) {
    List<String> encoded = new ArrayList<>();
    for (TeardownItem item : items) {
      encoded.add(
          item.type().name().toLowerCase(java.util.Locale.ROOT)
              + ":"
              + require(NAME, "teardown " + item.type().name().toLowerCase(java.util.Locale.ROOT), item.name()));
    }
    return String.join(",", encoded);
  }

  /**
   * The inverse of {@link #encodeTeardown}, for the helper. An entry it cannot read is refused
   * with the reason, never guessed at.
   */
  static List<TeardownItem> decodeTeardown(String value) {
    List<TeardownItem> items = new ArrayList<>();
    if (value == null || value.isBlank()) {
      return items;
    }
    for (String entry : value.strip().split(",")) {
      int colon = entry.indexOf(':');
      if (colon <= 0) {
        throw new IllegalArgumentException("teardown entry '" + entry + "' is not <type>:<name>");
      }
      TeardownItem.Type type;
      try {
        type = TeardownItem.Type.valueOf(entry.substring(0, colon).toUpperCase(java.util.Locale.ROOT));
      } catch (IllegalArgumentException unknown) {
        throw new IllegalArgumentException("teardown entry '" + entry + "' has no known type");
      }
      items.add(new TeardownItem(type, require(NAME, "teardown name", entry.substring(colon + 1))));
    }
    return items;
  }

  /** Belt-check a value against its charset; the message names what it was. */
  static String require(Pattern pattern, String what, String value) {
    if (value == null || !pattern.matcher(value).matches()) {
      throw new IllegalArgumentException("invalid " + what + ": '" + value + "'");
    }
    return value;
  }

  /**
   * Whether one of the container's binds ({@code source:target[:options]}) or mounts ({@code
   * …,target=<target>,…}) already lands on {@code target}: docker refuses a second mount there.
   */
  static boolean landsAt(SelfSpec self, String target) {
    for (String bind : self.binds()) {
      String[] parts = bind.split(":", -1);
      if (parts.length >= 2 && parts[1].equals(target)) {
        return true;
      }
    }
    for (String mount : self.mounts()) {
      for (String option : mount.split(",")) {
        if (option.equals("target=" + target)) {
          return true;
        }
      }
    }
    return false;
  }

  private static String oneLine(String what, String value) {
    if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
      throw new IllegalArgumentException("invalid " + what + ": it spans lines");
    }
    return value;
  }
}
