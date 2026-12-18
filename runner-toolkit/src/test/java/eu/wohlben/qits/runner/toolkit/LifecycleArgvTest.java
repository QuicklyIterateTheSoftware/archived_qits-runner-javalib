package eu.wohlben.qits.runner.toolkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.runner.protocol.RunnerVocabulary;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * The argv IS the sandbox, so it is asserted element for element. The CI-shaped identity below is
 * test-only: it proves the identity-derived argv spells exactly what qits-ci-runner-daemon's {@code
 * RunnerArgv} spelled at 2026.1003.50846, so qits-772 moves the CI runner onto it unchanged.
 */
class LifecycleArgvTest {

  static final RunnerIdentity CI =
      new RunnerIdentity(
          "ci",
          "QITS_CI_RUNNER_",
          "qits.ci.runner",
          "qits-ci-runner",
          "qits/qits-ci-runner",
          "/var/lib/qits-ci-runner",
          "/ci/api/runners/{id}/register",
          "qits-ci-runner",
          "2026.1003.50846",
          1,
          new RunnerVocabulary("heldRuns", "adoptedRuns"),
          "run");

  private static SelfSpec self(Map<String, String> labels) {
    return new SelfSpec(
        "0123456789ab",
        "sha256:old",
        Map.of(
            "QITS_CI_RUNNER_URL", "https://ci.qits.example.eu",
            "QITS_CI_RUNNER_ID", "3f2a9c1e-0000-4000-8000-000000000001",
            "QITS_CI_RUNNER_SLOTS", "2",
            "QITS_CI_RUNNER_REGISTRATION_TOKEN", "qits_tok_SPENT"),
        labels,
        List.of(
            "/var/run/docker.sock:/var/run/docker.sock",
            "qits-ci-runner-state-3f2a9c1e:/var/lib/qits-ci-runner"),
        List.of(),
        "unless-stopped",
        "default");
  }

  @Test
  void theSuccessorIsTheContainerContractWithANewImageNameAndVersionAndNoToken() {
    assertEquals(
        List.of(
            "docker",
            "run",
            "-d",
            "--name",
            "qits-ci-runner-3f2a9c1e-2026.929.1",
            "--restart",
            "unless-stopped",
            "--label",
            "qits.ci.runner.process=3f2a9c1e-0000-4000-8000-000000000001",
            "--label",
            "qits.ci.runner.version=2026.929.1",
            "-v",
            "/var/run/docker.sock:/var/run/docker.sock",
            "-v",
            "qits-ci-runner-state-3f2a9c1e:/var/lib/qits-ci-runner",
            "-e",
            "QITS_CI_RUNNER_ID=3f2a9c1e-0000-4000-8000-000000000001",
            "-e",
            "QITS_CI_RUNNER_SLOTS=2",
            "-e",
            "QITS_CI_RUNNER_URL=https://ci.qits.example.eu",
            "registry.qits.example.eu/qits/qits-ci-runner:2026.929.1"),
        LifecycleArgv.runSuccessor(
            CI,
            "docker",
            "3f2a9c1e-0000-4000-8000-000000000001",
            "2026.929.1",
            "registry.qits.example.eu/qits/qits-ci-runner:2026.929.1",
            self(
                Map.of(
                    "qits.ci.runner.process", "3f2a9c1e-0000-4000-8000-000000000001",
                    "qits.ci.runner.version", "2026.928.93942"))));
  }

  /**
   * The decommission helper removes every container labelled {@code <labelRoot>=<id>}. A runner
   * container that carried it would be removed by its own runner — so no runner container ever
   * does, even when the one it inherits from somehow did.
   */
  @Test
  void aRunnerContainerCanNeverMatchItsOwnSweep() {
    String sweep = DockerArgv.psByLabels("docker", Map.of(CI.ownerLabel(), "r1")).getLast();
    assertEquals("label=qits.ci.runner=r1", sweep);
    List<String> successor =
        LifecycleArgv.runSuccessor(
            CI,
            "docker",
            "r1",
            "2",
            "r/qits/qits-ci-runner:2",
            self(Map.of("qits.ci.runner", "r1", "qits.ci.runner.run", "run-1", "keep", "me")));
    for (int i = 0; i < successor.size() - 1; i++) {
      if (successor.get(i).equals("--label")) {
        String label = successor.get(i + 1);
        assertFalse(label.startsWith("qits.ci.runner="), label);
        assertFalse(label.startsWith("qits.ci.runner.run="), label);
      }
    }
    assertTrue(successor.contains("keep=me"), "an operator's own label is carried");
    assertTrue(successor.contains("qits.ci.runner.process=r1"));
    assertEquals(
        "label=qits.ci.runner.process=r1", LifecycleArgv.psProcess(CI, "docker", "r1").getLast());
  }

  @Test
  void aSuccessorOnAnOperatorsNetworkStaysOnIt() {
    SelfSpec onNet =
        new SelfSpec(
            "i",
            "sha256:old",
            Map.of(),
            Map.of(),
            List.of(),
            List.of("type=volume,source=x,target=/x"),
            "always",
            "qits-net");
    List<String> argv = LifecycleArgv.runSuccessor(CI, "docker", "r1", "2", "r/i:2", onNet);
    assertEquals(
        List.of(
            "docker", "run", "-d", "--name", "qits-ci-runner-r1-2", "--restart", "always",
            "--network", "qits-net", "--label", "qits.ci.runner.process=r1", "--label",
            "qits.ci.runner.version=2", "--mount", "type=volume,source=x,target=/x", "r/i:2"),
        argv);
  }

  /**
   * qits-2090: the resolvers the runner decided for this rollover, one {@code --dns} each, in their
   * order, right after the restart policy and the network.
   */
  @Test
  void theSuccessorsResolversFollowTheRestartPolicyAndNetworkInOrder() {
    SelfSpec onNet =
        new SelfSpec(
            "i", "sha256:old", Map.of(), Map.of(), List.of(), List.of(), "always", "qits-net");
    assertEquals(
        List.of(
            "docker", "run", "-d", "--name", "qits-ci-runner-r1-2", "--restart", "always",
            "--network", "qits-net", "--dns", "100.96.0.1", "--dns", "192.168.188.1", "--label",
            "qits.ci.runner.process=r1", "--label", "qits.ci.runner.version=2", "r/i:2"),
        LifecycleArgv.runSuccessor(
            CI, "docker", "r1", "2", "r/i:2", onNet, List.of("100.96.0.1", "192.168.188.1")));

    List<String> onBridge =
        LifecycleArgv.runSuccessor(
            CI, "docker", "r1", "2", "r/i:2", self(Map.of()), List.of("fd00::53"));
    assertEquals(
        List.of("--restart", "unless-stopped", "--dns", "fd00::53", "--label"),
        onBridge.subList(5, 10),
        "on the default bridge the resolvers follow the restart policy directly: " + onBridge);
  }

  @Test
  void noResolversIsTodaysArgv() {
    SelfSpec self = self(Map.of("k", "v"));
    List<String> today = LifecycleArgv.runSuccessor(CI, "docker", "r1", "2", "r/i:2", self);
    assertEquals(
        today, LifecycleArgv.runSuccessor(CI, "docker", "r1", "2", "r/i:2", self, List.of()));
    assertEquals(today, LifecycleArgv.runSuccessor(CI, "docker", "r1", "2", "r/i:2", self, null));
    assertFalse(today.contains("--dns"), today.toString());
  }

  /**
   * qits-2775: a successor that joins a network is the same container as a create, then one join
   * per network, then a start.
   */
  @Test
  void aCreatedSuccessorIsTheRunFlagForFlagThenJoinedThenStarted() {
    SelfSpec self = self(Map.of("k", "v"));
    List<String> dns = List.of("10.231.2.106", "185.12.64.1");
    List<String> run = LifecycleArgv.runSuccessor(CI, "docker", "r1", "2", "r/i:2", self, dns);
    List<String> create =
        LifecycleArgv.createSuccessor(CI, "docker", "r1", "2", "r/i:2", self, dns);

    assertEquals(List.of("docker", "run", "-d"), run.subList(0, 3));
    assertEquals(List.of("docker", "create"), create.subList(0, 2));
    assertEquals(run.subList(3, run.size()), create.subList(2, create.size()));
    String id = "0123456789ab";
    assertEquals(
        List.of("docker", "network", "connect", "qits-private", id),
        LifecycleArgv.joinSuccessor("docker", "qits-private", id));
    assertEquals(List.of("docker", "start", id), LifecycleArgv.startSuccessor("docker", id));
    for (String bad : List.of("evil;rm", "", "-net", "a b")) {
      assertThrows(
          IllegalArgumentException.class, () -> LifecycleArgv.joinSuccessor("docker", bad, id), bad);
      assertThrows(
          IllegalArgumentException.class,
          () -> LifecycleArgv.joinSuccessor("docker", "qits-private", bad),
          bad);
    }
  }

  @Test
  void aResolverThatIsNotAnIpLiteralIsRefused() {
    for (String bad : List.of("evil;rm", "host.example", "1.2.3.256", "", "100.96.0.1 -v")) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              LifecycleArgv.runSuccessor(
                  CI, "docker", "r1", "2", "r/i:2", self(Map.of()), List.of("100.96.0.1", bad)),
          bad);
    }
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LifecycleArgv.runSuccessor(
                CI,
                "docker",
                "r1",
                "2",
                "r/i:2",
                self(Map.of()),
                java.util.Arrays.asList("100.96.0.1", null)));
  }

  /**
   * qits-1818: a runner that reads the host's cgroups gains the read-only bind at its self-update
   * when its predecessor was installed without it — after the carried binds, before the mounts —
   * and is never given it twice, whether the predecessor carries it as a bind or as a mount.
   */
  @Test
  void aCgroupReadingSuccessorGainsTheHostCgroupBindOnce() {
    List<String> binds =
        List.of(
            "/var/run/docker.sock:/var/run/docker.sock",
            "qits-system-runner-state-3f2a9c1e:/var/lib/qits-system-runner");
    List<String> mounts = List.of("type=volume,source=x,target=/x");
    List<String> gained =
        LifecycleArgv.runSuccessor(
            Shapes.SYSTEM, "docker", "r1", "2", "r/i:2", systemSelf(binds, mounts));
    assertEquals(
        List.of(
            "docker", "run", "-d", "--name", "qits-system-runner-r1-2", "--restart",
            "unless-stopped", "--label", "qits.system.runner.process=r1", "--label",
            "qits.system.runner.version=2", "-v", "/var/run/docker.sock:/var/run/docker.sock", "-v",
            "qits-system-runner-state-3f2a9c1e:/var/lib/qits-system-runner", "-v",
            "/sys/fs/cgroup:/qits/host-cgroup:ro", "--mount", "type=volume,source=x,target=/x",
            "r/i:2"),
        gained);

    List<String> withBind = new java.util.ArrayList<>(binds);
    withBind.add(LifecycleArgv.HOST_CGROUP_BIND);
    List<String> kept =
        LifecycleArgv.runSuccessor(
            Shapes.SYSTEM, "docker", "r1", "2", "r/i:2", systemSelf(withBind, mounts));
    assertEquals(gained, kept, "a predecessor that has the bind hands it on as it is, once");

    List<String> asMount =
        LifecycleArgv.runSuccessor(
            Shapes.SYSTEM,
            "docker",
            "r1",
            "2",
            "r/i:2",
            systemSelf(binds, List.of("type=bind,source=/sys/fs/cgroup,target=/qits/host-cgroup")));
    assertFalse(
        asMount.contains(LifecycleArgv.HOST_CGROUP_BIND),
        "a mount already on " + LifecycleArgv.HOST_CGROUP + " got a second one: " + asMount);
  }

  @Test
  void aRunnerThatDoesNotReadTheHostCgroupsIsNeverGivenTheBind() {
    for (RunnerIdentity other : List.of(CI, Shapes.WORKSPACES, Toy.IDENTITY)) {
      List<String> argv =
          LifecycleArgv.runSuccessor(other, "docker", "r1", "2", "r/i:2", self(Map.of()));
      assertTrue(argv.stream().noneMatch(a -> a.contains("cgroup")), argv.toString());
    }
    List<String> helper =
        LifecycleArgv.runDecommissioner(Shapes.SYSTEM, "docker", "r1", "sha256:i", null, List.of());
    assertTrue(
        helper.stream().noneMatch(a -> a.contains("cgroup")),
        "the decommission helper needs the socket only: " + helper);
  }

  private static final List<String> SYSTEM_BINDS =
      List.of(
          "/var/run/docker.sock:/var/run/docker.sock",
          "qits-system-runner-state-3f2a9c1e:/var/lib/qits-system-runner");

  /**
   * qits-3206: a runner that reads the kernel log gets the device and the capability right after
   * the host-cgroup bind — but only where the node has the device: its running container has it,
   * or a probe just said so. Otherwise its argv is exactly what it was.
   */
  @Test
  void aKernelLogReadingSuccessorGetsTheDeviceOnlyWhereTheNodeHasOne() {
    List<String> mounts = List.of("type=volume,source=x,target=/x");
    SelfSpec without = systemSelf(SYSTEM_BINDS, mounts);
    SelfSpec with = systemSelf(SYSTEM_BINDS, mounts, true);
    List<String> plain =
        List.of(
            "docker", "run", "-d", "--name", "qits-system-runner-r1-2", "--restart",
            "unless-stopped", "--label", "qits.system.runner.process=r1", "--label",
            "qits.system.runner.version=2", "-v", "/var/run/docker.sock:/var/run/docker.sock", "-v",
            "qits-system-runner-state-3f2a9c1e:/var/lib/qits-system-runner", "-v",
            "/sys/fs/cgroup:/qits/host-cgroup:ro", "--mount", "type=volume,source=x,target=/x",
            "r/i:2");
    List<String> withDevice =
        List.of(
            "docker", "run", "-d", "--name", "qits-system-runner-r1-2", "--restart",
            "unless-stopped", "--label", "qits.system.runner.process=r1", "--label",
            "qits.system.runner.version=2", "-v", "/var/run/docker.sock:/var/run/docker.sock", "-v",
            "qits-system-runner-state-3f2a9c1e:/var/lib/qits-system-runner", "-v",
            "/sys/fs/cgroup:/qits/host-cgroup:ro", "--device", "/dev/kmsg:/dev/kmsg:r",
            "--cap-add", "SYSLOG", "--mount", "type=volume,source=x,target=/x", "r/i:2");

    assertEquals(
        plain,
        LifecycleArgv.runSuccessor(
            Shapes.SYSTEM, "docker", "r1", "2", "r/i:2", without, List.of(), false),
        "no device on the container and no probe: nothing a node without one would refuse");
    assertEquals(
        plain, LifecycleArgv.runSuccessor(Shapes.SYSTEM, "docker", "r1", "2", "r/i:2", without));
    assertEquals(
        withDevice,
        LifecycleArgv.runSuccessor(
            Shapes.SYSTEM, "docker", "r1", "2", "r/i:2", without, List.of(), true),
        "the probe said the node can");
    assertEquals(
        withDevice,
        LifecycleArgv.runSuccessor(Shapes.SYSTEM, "docker", "r1", "2", "r/i:2", with),
        "the running container has it: carried without a probe");
    assertEquals(
        withDevice,
        LifecycleArgv.runSuccessor(
            Shapes.SYSTEM, "docker", "r1", "2", "r/i:2", with, List.of(), true),
        "once, not twice");

    List<String> create =
        LifecycleArgv.createSuccessor(
            Shapes.SYSTEM, "docker", "r1", "2", "r/i:2", without, List.of(), true);
    assertEquals(withDevice.subList(3, withDevice.size()), create.subList(2, create.size()));
    assertEquals(
        plain.subList(3, plain.size()),
        LifecycleArgv.createSuccessor(
                Shapes.SYSTEM, "docker", "r1", "2", "r/i:2", without, List.of())
            .subList(2, plain.size() - 1));
  }

  @Test
  void aRunnerThatDoesNotReadTheKernelLogIsNeverGivenTheDevice() {
    for (RunnerIdentity other : List.of(CI, Shapes.WORKSPACES, Toy.IDENTITY)) {
      SelfSpec plain = self(Map.of());
      SelfSpec withDevice =
          new SelfSpec(
              plain.id(),
              plain.image(),
              plain.env(),
              plain.labels(),
              plain.binds(),
              plain.mounts(),
              plain.restart(),
              plain.network(),
              true);
      List<String> today = LifecycleArgv.runSuccessor(other, "docker", "r1", "2", "r/i:2", plain);
      assertEquals(
          today,
          LifecycleArgv.runSuccessor(
              other, "docker", "r1", "2", "r/i:2", withDevice, List.of(), true),
          other.kind());
      assertTrue(
          today.stream().noneMatch(a -> a.contains("kmsg") || a.equals("--cap-add")),
          today.toString());
    }
    List<String> helper =
        LifecycleArgv.runDecommissioner(Shapes.SYSTEM, "docker", "r1", "sha256:i", null, List.of());
    assertTrue(
        helper.stream().noneMatch(a -> a.contains("kmsg")),
        "the decommission helper needs the socket only: " + helper);
  }

  /**
   * The probe is the successor's image in its version-printing mode, with exactly the two flags,
   * on no network, removed by docker when it ends — the one {@code --rm} the toolkit renders.
   */
  @Test
  void theKernelLogProbeRunsTheImagesVersionProbeWithTheTwoFlags() {
    assertEquals(
        List.of(
            "docker", "run", "--rm", "--network", "none", "--device", "/dev/kmsg:/dev/kmsg:r",
            "--cap-add", "SYSLOG", "-e", "QITS_SYSTEM_RUNNER_PRINT_VERSION=true", "r/i:2"),
        LifecycleArgv.kernelLogProbe(Shapes.SYSTEM, "docker", "r/i:2"));
    assertTrue(RunnerSettings.printsVersion("true"), "the value the image's probe accepts");
    for (String bad : List.of("", "evil;rm", "-v", "a b")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> LifecycleArgv.kernelLogProbe(Shapes.SYSTEM, "docker", bad),
          bad);
    }
  }

  /**
   * qits-2397: a runner that uses kvm gets {@code --device /dev/kvm} right after the kernel-log
   * flags, on the kernel log's terms — its running container has it, or a probe just said the node
   * can — and the two are decided independently, since a node may have either without the other.
   */
  @Test
  void aKvmUsingSuccessorGetsTheDeviceOnlyWhereTheNodeHasOne() {
    List<String> mounts = List.of("type=volume,source=x,target=/x");
    SelfSpec without = systemSelf(SYSTEM_BINDS, mounts);
    SelfSpec withKvm = systemSelf(SYSTEM_BINDS, mounts, false, true);
    SelfSpec withBoth = systemSelf(SYSTEM_BINDS, mounts, true, true);
    List<String> head =
        List.of(
            "docker", "run", "-d", "--name", "qits-system-runner-r1-2", "--restart",
            "unless-stopped", "--label", "qits.system.runner.process=r1", "--label",
            "qits.system.runner.version=2", "-v", "/var/run/docker.sock:/var/run/docker.sock", "-v",
            "qits-system-runner-state-3f2a9c1e:/var/lib/qits-system-runner", "-v",
            "/sys/fs/cgroup:/qits/host-cgroup:ro");
    List<String> tail = List.of("--mount", "type=volume,source=x,target=/x", "r/i:2");
    List<String> kvmOnly = new java.util.ArrayList<>(head);
    kvmOnly.addAll(List.of("--device", "/dev/kvm"));
    kvmOnly.addAll(tail);
    List<String> both = new java.util.ArrayList<>(head);
    both.addAll(
        List.of(
            "--device", "/dev/kmsg:/dev/kmsg:r", "--cap-add", "SYSLOG", "--device", "/dev/kvm"));
    both.addAll(tail);
    List<String> plain = new java.util.ArrayList<>(head);
    plain.addAll(tail);

    assertEquals(
        plain,
        LifecycleArgv.runSuccessor(
            Shapes.SYSTEM, "docker", "r1", "2", "r/i:2", without, List.of(), false, false));
    assertEquals(
        plain,
        LifecycleArgv.runSuccessor(
            Shapes.SYSTEM, "docker", "r1", "2", "r/i:2", without, List.of(), false),
        "the overload before qits-2397 probes no kvm");
    assertEquals(
        kvmOnly,
        LifecycleArgv.runSuccessor(
            Shapes.SYSTEM, "docker", "r1", "2", "r/i:2", without, List.of(), false, true),
        "the probe said the node can");
    assertEquals(
        kvmOnly,
        LifecycleArgv.runSuccessor(Shapes.SYSTEM, "docker", "r1", "2", "r/i:2", withKvm),
        "the running container has it: carried without a probe");
    assertEquals(
        both,
        LifecycleArgv.runSuccessor(
            Shapes.SYSTEM, "docker", "r1", "2", "r/i:2", withBoth, List.of(), true, true),
        "once each, kvm after the kernel log");
    assertEquals(
        both,
        LifecycleArgv.runSuccessor(
            Shapes.SYSTEM, "docker", "r1", "2", "r/i:2", without, List.of(), true, true));

    List<String> create =
        LifecycleArgv.createSuccessor(
            Shapes.SYSTEM, "docker", "r1", "2", "r/i:2", without, List.of(), true, true);
    assertEquals(both.subList(3, both.size()), create.subList(2, create.size()));

    for (RunnerIdentity other : List.of(CI, Shapes.WORKSPACES, Toy.IDENTITY)) {
      SelfSpec p = self(Map.of());
      SelfSpec hasKvm =
          new SelfSpec(
              p.id(), p.image(), p.env(), p.labels(), p.binds(), p.mounts(), p.restart(),
              p.network(), false, true);
      assertEquals(
          LifecycleArgv.runSuccessor(other, "docker", "r1", "2", "r/i:2", p),
          LifecycleArgv.runSuccessor(
              other, "docker", "r1", "2", "r/i:2", hasKvm, List.of(), false, true),
          other.kind());
    }
    assertTrue(
        LifecycleArgv.runDecommissioner(Shapes.SYSTEM, "docker", "r1", "sha256:i", null, List.of())
            .stream()
            .noneMatch(a -> a.contains("kvm")),
        "the decommission helper needs the socket only");
  }

  /** The kvm probe is the kernel-log probe with {@code --device /dev/kvm} in place of its flags. */
  @Test
  void theKvmProbeRunsTheImagesVersionProbeWithTheDevice() {
    assertEquals(
        List.of(
            "docker", "run", "--rm", "--network", "none", "--device", "/dev/kvm", "-e",
            "QITS_SYSTEM_RUNNER_PRINT_VERSION=true", "r/i:2"),
        LifecycleArgv.kvmProbe(Shapes.SYSTEM, "docker", "r/i:2"));
    for (String bad : List.of("", "evil;rm", "-v", "a b")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> LifecycleArgv.kvmProbe(Shapes.SYSTEM, "docker", bad),
          bad);
    }
  }

  private static SelfSpec systemSelf(
      List<String> binds, List<String> mounts, boolean kernelLog, boolean kvm) {
    return new SelfSpec(
        "0123456789ab",
        "sha256:old",
        Map.of(),
        Map.of("qits.system.runner.process", "r1", "qits.system.runner.version", "1"),
        binds,
        mounts,
        "unless-stopped",
        "default",
        kernelLog,
        kvm);
  }

  private static SelfSpec systemSelf(List<String> binds, List<String> mounts, boolean kernelLog) {
    return new SelfSpec(
        "0123456789ab",
        "sha256:old",
        Map.of(),
        Map.of("qits.system.runner.process", "r1", "qits.system.runner.version", "1"),
        binds,
        mounts,
        "unless-stopped",
        "default",
        kernelLog);
  }

  private static SelfSpec systemSelf(List<String> binds, List<String> mounts) {
    return new SelfSpec(
        "0123456789ab",
        "sha256:old",
        Map.of(),
        Map.of("qits.system.runner.process", "r1", "qits.system.runner.version", "1"),
        binds,
        mounts,
        "unless-stopped",
        "default");
  }

  /**
   * qits-2302: a running container's facts as docker reports them — a label key with a {@code /}
   * in it, a bind with SELinux's {@code :Z} beside {@code ro}, a long-form {@code --mount} — are
   * carried through the library's renderer exactly as the toolkit carried them by hand.
   */
  @Test
  void aSlashedLabelKeyARelabelledBindAndALongMountAreCarriedAsTheyAre() {
    SelfSpec carried =
        new SelfSpec(
            "i",
            "sha256:old",
            Map.of("TZ", "Europe/Berlin"),
            Map.of("io.example/owner", "ops", "com.example.note", ""),
            List.of("/srv/runner-conf:/etc/runner:ro,Z", "qits-ci-runner-state-r1:/var/lib/qits-ci-runner"),
            List.of("type=volume,source=cache,target=/cache,readonly"),
            "on-failure:5",
            "bridge");
    assertEquals(
        List.of(
            "docker", "run", "-d", "--name", "qits-ci-runner-r1-2", "--restart", "on-failure:5",
            "--label", "com.example.note=", "--label", "io.example/owner=ops", "--label",
            "qits.ci.runner.process=r1", "--label", "qits.ci.runner.version=2", "-v",
            "/srv/runner-conf:/etc/runner:ro,Z", "-v",
            "qits-ci-runner-state-r1:/var/lib/qits-ci-runner", "--mount",
            "type=volume,source=cache,target=/cache,readonly", "-e", "TZ=Europe/Berlin", "r/i:2"),
        LifecycleArgv.runSuccessor(CI, "docker", "r1", "2", "r/i:2", carried));
  }

  /** The toolkit's own belts still run first, so a refusal still names the toolkit's words. */
  @Test
  void theToolkitsBeltsRefuseBeforeTheLibrarySeesAValue() {
    IllegalArgumentException label =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                LifecycleArgv.runSuccessor(
                    CI, "docker", "r1", "2", "r/i:2", self(Map.of("bad key", "v"))));
    assertEquals("invalid label key: 'bad key'", label.getMessage());
    IllegalArgumentException image =
        assertThrows(
            IllegalArgumentException.class,
            () -> LifecycleArgv.runDecommissioner(CI, "docker", "r1", "-x", null, List.of()));
    assertEquals("invalid image: '-x'", image.getMessage());
    IllegalArgumentException state =
        assertThrows(IllegalArgumentException.class, () -> LifecycleArgv.state("docker", "-f"));
    assertEquals("invalid container id: '-f'", state.getMessage());
  }

  @Test
  void aVersionOutsideItsCharsetNamesNoContainer() {
    assertThrows(
        IllegalArgumentException.class,
        () -> LifecycleArgv.containerName(CI, "r1", "2;rm -rf /"));
    assertThrows(IllegalArgumentException.class, () -> LifecycleArgv.containerName(CI, "r1", ""));
    assertEquals(
        "qits-ci-runner-abcdefgh-1.2", LifecycleArgv.containerName(CI, "abcdefghijk", "1.2"));
    assertEquals(
        "qits-toy-runner-abcdefgh-1.2",
        LifecycleArgv.containerName(Toy.IDENTITY, "abcdefghijk", "1.2"),
        "every runner its own prefix");
  }

  @Test
  void theSelfUpdateReadsAreWholeDocumentsAndOneLineAnswers() {
    assertEquals(List.of("docker", "inspect", "0123456789ab"), LifecycleArgv.inspectSelf("docker", "0123456789ab"));
    assertEquals(
        List.of("docker", "image", "inspect", "sha256:old"),
        LifecycleArgv.imageConfig("docker", "sha256:old"));
    assertEquals(
        List.of("docker", "image", "inspect", "--format", "{{json .RepoDigests}}", "r/i:2"),
        LifecycleArgv.repoDigests("docker", "r/i:2"));
    assertEquals(
        List.of("docker", "inspect", "--format", "{{.State.Status}}", "abc"),
        LifecycleArgv.state("docker", "abc"));
    assertEquals(
        List.of("docker", "update", "--restart=no", "abc"), LifecycleArgv.noRestart("docker", "abc"));
    assertEquals(
        List.of("docker", "--config", "/tmp/login", "pull", "r/i:2"),
        LifecycleArgv.pull("docker", Path.of("/tmp/login"), "r/i:2"));
    assertEquals(List.of("docker", "pull", "r/i:2"), LifecycleArgv.pull("docker", null, "r/i:2"));
    assertEquals(
        List.of(
            "docker",
            "ps",
            "-a",
            "--format",
            "{{.ID}}|{{.Label \"qits.ci.runner.version\"}}|{{.State}}|{{.Image}}",
            "--filter",
            "label=qits.ci.runner.process=r1"),
        LifecycleArgv.psProcess(CI, "docker", "r1"));
    assertThrows(IllegalArgumentException.class, () -> LifecycleArgv.inspectSelf("docker", "-f"));
    assertThrows(IllegalArgumentException.class, () -> LifecycleArgv.noRestart("docker", "--all"));
  }

  @Test
  void theDecommissionHelperIsTheRunnersOwnImageInHelperModeWithTheSocketAndNothingElse() {
    assertEquals(
        List.of(
            "docker",
            "run",
            "-d",
            "--name",
            "qits-ci-runner-c4374992-decommission",
            "--network",
            "none",
            "--label",
            "qits.ci.runner.decommission=c4374992-0000-4000-8000-000000000000",
            "-v",
            "/var/run/docker.sock:/var/run/docker.sock",
            "-e",
            "QITS_CI_RUNNER_DECOMMISSION=c4374992-0000-4000-8000-000000000000",
            "-e",
            "QITS_CI_RUNNER_DECOMMISSION_VOLUME=qits-ci-runner-state-c4374992",
            "sha256:0123abcd"),
        LifecycleArgv.runDecommissioner(
            CI,
            "docker",
            "c4374992-0000-4000-8000-000000000000",
            "sha256:0123abcd",
            "qits-ci-runner-state-c4374992",
            List.of()));
    List<String> noVolume =
        LifecycleArgv.runDecommissioner(CI, "docker", "r1", "sha256:0123abcd", null, List.of());
    assertTrue(noVolume.stream().noneMatch(a -> a.contains("VOLUME")), noVolume::toString);
    assertFalse(noVolume.contains("--rm"), "the helper removes itself only once it succeeded");
    assertFalse(
        noVolume.stream()
            .anyMatch(a -> a.startsWith("qits.ci.runner.process") || a.startsWith("qits.ci.runner=")),
        "a helper carrying a label it removes by would remove itself mid-job");
    assertEquals(
        List.of("docker", "volume", "rm", "qits-ci-runner-state-r1"),
        LifecycleArgv.volumeRm(CI, "docker", "qits-ci-runner-state-r1"));
    assertThrows(IllegalArgumentException.class, () -> LifecycleArgv.volumeRm(CI, "docker", "-f"));
    assertThrows(
        IllegalArgumentException.class,
        () -> LifecycleArgv.runDecommissioner(CI, "docker", "r1", "sha256:x", "--privileged", List.of()));
  }

  @Test
  void theDecommissionHelperCarriesTheDomainsTeardownItemsOnlyWhenThereAreAny() {
    List<TeardownItem> items =
        List.of(
            new TeardownItem(TeardownItem.Type.CONTAINER, "qits-toy-runner-builder-r1"),
            new TeardownItem(TeardownItem.Type.NETWORK, "qits-toy-runner-net-r1"));
    List<String> argv =
        LifecycleArgv.runDecommissioner(Toy.IDENTITY, "docker", "r1", "sha256:x", null, items);
    assertTrue(
        argv.contains(
            "QITS_TOY_RUNNER_DECOMMISSION_TEARDOWN="
                + "container:qits-toy-runner-builder-r1,network:qits-toy-runner-net-r1"),
        argv::toString);
    assertEquals(
        items,
        LifecycleArgv.decodeTeardown(
            "container:qits-toy-runner-builder-r1,network:qits-toy-runner-net-r1"));
    assertTrue(
        LifecycleArgv.runDecommissioner(Toy.IDENTITY, "docker", "r1", "sha256:x", null, List.of())
            .stream()
            .noneMatch(a -> a.contains("TEARDOWN")));
    assertThrows(IllegalArgumentException.class, () -> LifecycleArgv.decodeTeardown("image:x"));
  }

  @Test
  void aNamedRemovalOutsideTheRunnersPrefixIsRefusedAtTheArgv() {
    assertEquals(
        List.of("docker", "rm", "-f", "qits-toy-runner-builder-r1"),
        LifecycleArgv.teardown(
            Toy.IDENTITY,
            "docker",
            new TeardownItem(TeardownItem.Type.CONTAINER, "qits-toy-runner-builder-r1")));
    for (TeardownItem.Type type : TeardownItem.Type.values()) {
      IllegalArgumentException refused =
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  LifecycleArgv.teardown(
                      Toy.IDENTITY, "docker", new TeardownItem(type, "qits-ci-runner-buildkitd")));
      assertTrue(refused.getMessage().contains("qits-toy-runner-"), refused::getMessage);
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> LifecycleArgv.volumeRm(Toy.IDENTITY, "docker", "qits-buildkitd-state"));
    assertThrows(
        IllegalArgumentException.class,
        () -> LifecycleArgv.volumeRm(Toy.IDENTITY, "docker", "qits-toy-runnerx-state"),
        "the prefix is a whole segment, not a substring");
  }

  @Test
  void theNodeWideImageVerbsNeverForceAndNeverPruneAll() {
    assertEquals(List.of("docker", "image", "rm", "r/i:1"), LifecycleArgv.imageRm("docker", "r/i:1"));
    assertEquals(List.of("docker", "image", "prune", "-f"), LifecycleArgv.imagePruneDangling("docker"));
    assertEquals(
        List.of("docker", "ps", "-a", "-q", "--filter", "ancestor=sha256:old"),
        LifecycleArgv.psAncestor("docker", "sha256:old"));
    assertEquals(
        List.of("docker", "image", "ls", "--no-trunc", "--format", "{{.Repository}}:{{.Tag}}|{{.ID}}"),
        LifecycleArgv.imageList("docker"));
  }

  /**
   * Every argv the toolkit builds, over a fixture identity: none prunes everything, none prunes the
   * system, a volume or a container, none filters by name, none self-removes. The set of methods is
   * read off the class, so a verb added without being listed here fails this test.
   */
  @Test
  void noArgvTheToolkitBuildsContainsPruneMinusAOrSystemPrune() {
    RunnerIdentity id = Toy.IDENTITY;
    SelfSpec self = self(Map.of("k", "v"));
    Map<String, List<String>> every = new LinkedHashMap<>();
    every.put("inspectSelf", LifecycleArgv.inspectSelf("docker", "c1"));
    every.put("imageConfig", LifecycleArgv.imageConfig("docker", "sha256:old"));
    every.put("repoDigests", LifecycleArgv.repoDigests("docker", "r/i:2"));
    every.put("state", LifecycleArgv.state("docker", "c1"));
    every.put("containerImage", LifecycleArgv.containerImage("docker", "c1"));
    every.put("imageInspect", LifecycleArgv.imageInspect("docker", "r/i:2"));
    every.put("pull", LifecycleArgv.pull("docker", Path.of("/tmp/x"), "r/i:2"));
    every.put("noRestart", LifecycleArgv.noRestart("docker", "c1"));
    every.put("rm", LifecycleArgv.rm("docker", "c1"));
    every.put("psProcess", LifecycleArgv.psProcess(id, "docker", "r1"));
    every.put("runSuccessor", LifecycleArgv.runSuccessor(id, "docker", "r1", "2", "r/i:2", self));
    every.put(
        "createSuccessor",
        LifecycleArgv.createSuccessor(id, "docker", "r1", "2", "r/i:2", self, List.of()));
    every.put("joinSuccessor", LifecycleArgv.joinSuccessor("docker", "qits-private", "c1"));
    every.put("startSuccessor", LifecycleArgv.startSuccessor("docker", "c1"));
    every.put("kernelLogProbe", LifecycleArgv.kernelLogProbe(id, "docker", "r/i:2"));
    every.put("kvmProbe", LifecycleArgv.kvmProbe(id, "docker", "r/i:2"));
    every.put(
        "runDecommissioner",
        LifecycleArgv.runDecommissioner(
            id,
            "docker",
            "r1",
            "sha256:old",
            id.stateVolume("r1"),
            List.of(new TeardownItem(TeardownItem.Type.VOLUME, id.namePrefix() + "-x-r1"))));
    every.put("volumeRm", LifecycleArgv.volumeRm(id, "docker", id.stateVolume("r1")));
    every.put(
        "teardown",
        LifecycleArgv.teardown(
            id, "docker", new TeardownItem(TeardownItem.Type.NETWORK, id.namePrefix() + "-n-r1")));
    every.put("imageList", LifecycleArgv.imageList("docker"));
    every.put("psAncestor", LifecycleArgv.psAncestor("docker", "sha256:old"));
    every.put("imageRm", LifecycleArgv.imageRm("docker", "r/i:1"));
    every.put("imagePruneDangling", LifecycleArgv.imagePruneDangling("docker"));

    Set<String> argvMethods =
        Arrays.stream(LifecycleArgv.class.getDeclaredMethods())
            .filter(m -> Modifier.isStatic(m.getModifiers()) && Modifier.isPublic(m.getModifiers()))
            .filter(m -> m.getReturnType() == List.class)
            .map(Method::getName)
            .collect(Collectors.toCollection(TreeSet::new));
    assertEquals(argvMethods, new TreeSet<>(every.keySet()), "every argv verb is listed here");

    every.forEach(
        (verb, argv) -> {
          if (argv.contains("prune")) {
            assertFalse(argv.contains("-a") || argv.contains("--all"), verb + ": " + argv);
            assertEquals("image", argv.get(argv.indexOf("prune") - 1), verb + ": " + argv);
          }
          assertFalse(argv.contains("system"), verb + ": " + argv);
          // The two exceptions, qits-3206 and qits-2397: attached one-shots whose answer is their
          // exit code.
          assertEquals(
              verb.equals("kernelLogProbe") || verb.equals("kvmProbe"),
              argv.contains("--rm"),
              verb + ": " + argv);
          assertTrue(argv.stream().noneMatch(a -> a.startsWith("name=")), verb + ": " + argv);
          if (argv.size() > 2 && argv.get(1).equals("image") && argv.get(2).equals("rm")) {
            assertFalse(argv.contains("-f") || argv.contains("--force"), verb + ": " + argv);
          }
        });
  }
}
