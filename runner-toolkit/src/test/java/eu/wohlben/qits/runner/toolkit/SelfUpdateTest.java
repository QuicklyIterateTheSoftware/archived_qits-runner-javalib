package eu.wohlben.qits.runner.toolkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.protocol.Retire;
import eu.wohlben.qits.runner.protocol.Upgrade;
import eu.wohlben.qits.runner.toolkit.testing.FakeDocker;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link SelfUpdate} in isolation: the self-update image pull is the runner's own commissioned
 * client pair, never the short-lived bearer it dials the control socket with — see {@link
 * RegistryLogin} for why a JWT is refused by the edge's docker realm — and a successor removes its
 * predecessors and their images.
 */
@EnabledOnOs(OS.LINUX)
class SelfUpdateTest {

  private static final ClientCredentials CLIENT =
      new ClientCredentials(
          "toy-runner-r1",
          "s3cr3t-client-secret",
          "https://idp.example/token",
          "aud",
          "wss://toy.example/socket",
          "hash");

  private static final SelfUpdate.Settings FAST = new SelfUpdate.Settings(100, 400, 3_000, 3_000, 50);

  private static RunnerDocker docker(FakeDocker fake) {
    return new RunnerDocker(Toy.IDENTITY, fake.binary(), Duration.ofSeconds(10));
  }

  private static SelfUpdate selfUpdate(FakeDocker fake, Optional<String> self) {
    RunnerDocker docker = docker(fake);
    return new SelfUpdate(
        Toy.IDENTITY,
        docker,
        "r1",
        self,
        FAST,
        new RegistryLogin(Toy.IDENTITY, docker, () -> CLIENT),
        () -> true,
        new RunnerImages(Toy.IDENTITY, docker, self));
  }

  @Test
  void aPullLogsInWithTheRunnersOwnClientPairNeverAJwt(@TempDir Path dir) throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    docker.answer("pull", 0, "", "");

    Optional<String> failure =
        selfUpdate(docker, Optional.empty())
            .pull(
                new Upgrade(
                    "2026.1.2", "registry.example:5000/qits/qits-toy-runner:2026.1.2", null));

    assertTrue(failure.isEmpty(), failure::toString);
    List<String> config = docker.configs().getFirst();
    String expectedAuth =
        Base64.getEncoder()
            .encodeToString(
                (CLIENT.clientId() + ":" + CLIENT.secret()).getBytes(StandardCharsets.UTF_8));
    JsonObject document = new JsonObject(config.get(1));
    String actualAuth =
        document.getJsonObject("auths").getJsonObject("registry.example:5000").getString("auth");
    assertEquals(expectedAuth, actualAuth);
    assertFalse(
        new String(Base64.getDecoder().decode(actualAuth), StandardCharsets.UTF_8)
            .startsWith("token:"),
        "the login is the client pair, not a bearer token");

    List<String> pull =
        docker.calls().stream().filter(c -> c.contains("pull")).findFirst().orElseThrow();
    assertFalse(Files.exists(Path.of(pull.get(1))), "the throwaway config directory is removed");
    assertTrue(
        Path.of(pull.get(1)).getFileName().toString().startsWith("qits-toy-runner-pull-"),
        pull::toString);
  }

  @Test
  void aPullFailureNeverEchoesTheClientSecret(@TempDir Path dir) throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    docker.answer(
        "pull",
        1,
        "",
        "unauthorized: the identity provider refused these credentials for " + CLIENT.secret());

    Optional<String> failure =
        selfUpdate(docker, Optional.empty())
            .pull(
                new Upgrade(
                    "2026.1.2", "registry.example:5000/qits/qits-toy-runner:2026.1.2", null));

    assertTrue(failure.isPresent());
    assertFalse(failure.get().contains(CLIENT.secret()), failure::get);
    assertTrue(failure.get().contains("[redacted]"), failure::get);
  }

  /**
   * A cold pull routinely outlives the general {@code DOCKER_TIMEOUT} without docker itself being
   * stuck: {@link RegistryLogin#pull}, which this self-update's pull runs under, uses {@link
   * RunnerDocker#pullDeadline()} rather than the docker's general one.
   */
  @Test
  void aColdPullLongerThanTheGeneralDeadlineStillSucceedsUnderThePullDeadline(@TempDir Path dir)
      throws Exception {
    FakeDocker fake = new FakeDocker(dir).hang("pull", 2);
    RunnerDocker docker =
        new RunnerDocker(
            Toy.IDENTITY, fake.binary(), Duration.ofSeconds(1), Duration.ofSeconds(10));
    SelfUpdate selfUpdate =
        new SelfUpdate(
            Toy.IDENTITY,
            docker,
            "r1",
            Optional.empty(),
            FAST,
            new RegistryLogin(Toy.IDENTITY, docker, () -> CLIENT),
            () -> true,
            new RunnerImages(Toy.IDENTITY, docker, Optional.empty()));

    Optional<String> failure =
        selfUpdate.pull(
            new Upgrade("2026.1.2", "registry.example:5000/qits/qits-toy-runner:2026.1.2", null));

    assertTrue(failure.isEmpty(), failure::toString);
  }

  @Test
  void aSupersededRetirementTouchesNothingButItsOwnRestartPolicy(@TempDir Path dir)
      throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    SelfUpdate selfUpdate = selfUpdate(docker, Optional.of("selfid"));

    selfUpdate.leave();
    // No upgrade was ever asked for, so this is the operator's own retirement — the SUPERSEDED
    // path.
    assertTrue(selfUpdate.retire(new Retire("operator retirement", Retire.Kind.SUPERSEDED)));

    assertEquals(List.of(List.of("update", "--restart=no", "selfid")), docker.calls());
  }

  private static final String OLD_IMAGE = "registry.example:5000/qits/qits-toy-runner:2026.1.0";

  @Test
  void theSuccessorRemovesItsPredecessorsImageOnceTheContainerIsGone(@TempDir Path dir)
      throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    docker.answerFor(
        "ps",
        "label=qits.toy.runner.process=r1",
        0,
        "0123456789ab|"
            + Toy.VERSION
            + "|running|registry.example:5000/qits/qits-toy-runner:"
            + Toy.VERSION
            + "\n"
            + "aaaaaaaaaaaa|2026.1.0|exited|"
            + OLD_IMAGE
            + "\n",
        "");
    docker.answerFor("inspect", "0123456789ab", 0, "sha256:own\n", "");
    docker.answerFor("image-inspect", OLD_IMAGE, 0, "sha256:old\n", "");
    docker.container("aaaaaaaaaaaa", Map.of("qits.toy.runner.process", "r1"));

    selfUpdate(docker, Optional.of("0123456789ab")).removePredecessors();

    List<List<String>> calls = docker.calls();
    int removedContainer = calls.indexOf(List.of("rm", "-f", "aaaaaaaaaaaa"));
    int removedImage = calls.indexOf(List.of("image", "rm", OLD_IMAGE));
    assertTrue(removedContainer >= 0, calls::toString);
    assertTrue(
        removedImage > removedContainer, () -> "the image goes after its container: " + calls);
    assertTrue(
        calls.contains(List.of("ps", "-a", "-q", "--filter", "ancestor=sha256:old")),
        () -> "it asks whether any container still uses it: " + calls);
    assertEquals(1, docker.calls("image").stream().filter(c -> c.get(1).equals("rm")).count());
    assertFalse(calls.contains(List.of("rm", "-f", "0123456789ab")), "never itself");
  }

  @Test
  void aPredecessorImageDockerRefusesToRemoveIsLeftAndNothingFails(@TempDir Path dir)
      throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    docker.answerFor(
        "ps",
        "label=qits.toy.runner.process=r1",
        0,
        "aaaaaaaaaaaa|2026.1.0|exited|" + OLD_IMAGE + "\n",
        "");
    docker.answerFor("inspect", "0123456789ab", 0, "sha256:own\n", "");
    docker.answerFor("image-inspect", OLD_IMAGE, 0, "sha256:old\n", "");
    docker.container("aaaaaaaaaaaa", Map.of("qits.toy.runner.process", "r1"));
    docker.answer("image-rm", 1, "", "conflict: unable to remove repository reference");

    selfUpdate(docker, Optional.of("0123456789ab")).removePredecessors();

    assertTrue(docker.calls().contains(List.of("image", "rm", OLD_IMAGE)));
  }

  @Test
  void aPredecessorOnTheRunningImageKeepsIt(@TempDir Path dir) throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    docker.answerFor(
        "ps",
        "label=qits.toy.runner.process=r1",
        0,
        "aaaaaaaaaaaa|2026.1.0|exited|" + OLD_IMAGE + "\n",
        "");
    docker.answerFor("inspect", "0123456789ab", 0, "sha256:same\n", "");
    docker.answerFor("image-inspect", OLD_IMAGE, 0, "sha256:same\n", "");
    docker.container("aaaaaaaaaaaa", Map.of("qits.toy.runner.process", "r1"));

    selfUpdate(docker, Optional.of("0123456789ab")).removePredecessors();

    assertTrue(docker.calls().contains(List.of("rm", "-f", "aaaaaaaaaaaa")));
    assertTrue(
        docker.calls("image").stream().noneMatch(c -> c.get(1).equals("rm")),
        () -> "never the running image: " + docker.calls("image"));
  }

  private static final String SELF = "0123456789ab";
  private static final String NEXT = "2026.1.2";
  private static final String NEXT_IMAGE = "registry.example:5000/qits/qits-toy-runner:" + NEXT;

  /**
   * The runner's own container as docker answers its inspect — with {@code HostConfig.Dns} set,
   * as on a predecessor that was itself started with resolvers — and its image's config.
   */
  private static void runnerContainer(FakeDocker docker) throws Exception {
    docker.answerFor(
        "inspect",
        SELF,
        0,
        new JsonArray()
                .add(
                    new JsonObject()
                        .put("Id", SELF + "0".repeat(52))
                        .put("Image", "sha256:old")
                        .put(
                            "Config",
                            new JsonObject()
                                .put("Env", List.of("QITS_TOY_RUNNER_ID=r1"))
                                .put("Labels", Map.of("qits.toy.runner.process", "r1")))
                        .put(
                            "HostConfig",
                            new JsonObject()
                                .put("Binds", List.of("/var/run/docker.sock:/var/run/docker.sock"))
                                .put("Dns", List.of("100.96.0.1", "192.168.188.1"))
                                .put("RestartPolicy", Map.of("Name", "unless-stopped"))
                                .put("NetworkMode", "default")))
                .encode()
            + "\n",
        "");
    docker.answerFor(
        "image-inspect",
        "sha256:old",
        0,
        new JsonArray().add(new JsonObject().put("Id", "sha256:old")).encode() + "\n",
        "");
    docker.answer("pull", 0, "", "");
  }

  /** Drive one upgrade to its successor's {@code docker run}, and answer that run's argv. */
  private static List<String> successorRun(FakeDocker docker, Supplier<List<String>> dns)
      throws Exception {
    rollOver(docker, () -> SuccessorNetworking.resolvers(dns.get()), "run");
    return docker.calls("run").getFirst();
  }

  /** Drive one upgrade until docker sees {@code verb}, with the domain's answer {@code seam}. */
  private static void rollOver(FakeDocker docker, Supplier<SuccessorNetworking> seam, String verb)
      throws Exception {
    runnerContainer(docker);
    RunnerDocker runner = docker(docker);
    SelfUpdate selfUpdate =
        new SelfUpdate(
            Toy.IDENTITY,
            runner,
            "r1",
            Optional.of(SELF),
            FAST,
            new RegistryLogin(Toy.IDENTITY, runner, () -> CLIENT),
            () -> true,
            new RunnerImages(Toy.IDENTITY, runner, Optional.of(SELF)),
            seam);
    try {
      selfUpdate.upgrade(new Upgrade(NEXT, NEXT_IMAGE, null));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
      while (docker.calls(verb).isEmpty() && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      assertFalse(docker.calls(verb).isEmpty(), () -> "no " + verb + " reached: " + docker.calls());
    } finally {
      // Never shutdownNow: an interrupt SIGKILLs only the fake docker's sh, and the children it
      // already forked go on writing the temp dir while JUnit deletes it (qits-2219).
      selfUpdate.shutdown();
      assertTrue(
          selfUpdate.awaitTermination(TimeUnit.SECONDS.toNanos(15)),
          "the self-update thread finished its docker call");
    }
  }

  /** qits-2090: the seam's answer, asked at the rollover, is the successor's resolvers. */
  @Test
  void theSeamsResolversReachTheSuccessorInOrder(@TempDir Path dir) throws Exception {
    AtomicInteger asked = new AtomicInteger();
    List<String> run =
        successorRun(
            new FakeDocker(dir),
            () -> {
              asked.incrementAndGet();
              return List.of("100.96.0.1", "fd00::53");
            });

    assertEquals(
        List.of("--restart", "unless-stopped", "--dns", "100.96.0.1", "--dns", "fd00::53"),
        run.subList(4, 10),
        run::toString);
    assertEquals(1, asked.get(), "asked once, when the successor's argv is built");
  }

  /**
   * A predecessor started with resolvers does not hand them on: with the seam answering none, the
   * successor has no {@code --dns}, so a node whose tunnel went away converges at this rollover.
   */
  @Test
  void aPredecessorsResolversAreNeverInherited(@TempDir Path dir) throws Exception {
    List<String> run = successorRun(new FakeDocker(dir), List::of);

    assertFalse(run.contains("--dns"), run::toString);
    assertEquals(NEXT_IMAGE, run.getLast());
  }

  @Test
  void aSeamThatThrowsStartsTheSuccessorWithNoResolvers(@TempDir Path dir) throws Exception {
    List<String> run =
        successorRun(
            new FakeDocker(dir),
            () -> {
              throw new IllegalStateException("the tunnel's state is unreadable");
            });

    assertFalse(run.contains("--dns"), run::toString);
    assertEquals("qits-toy-runner-r1-" + NEXT, run.get(3), "the rollover went ahead");
    assertEquals(NEXT_IMAGE, run.getLast());
  }

  /** The id {@code docker create} prints for the successor. */
  private static final String CREATED = "f".repeat(64);

  /**
   * qits-2775: a seam that names a network makes the successor a create with the seam's resolvers,
   * joined to each network in order, and only then started: no {@code docker run} at all.
   */
  @Test
  void aSuccessorThatJoinsANetworkIsCreatedJoinedThenStarted(@TempDir Path dir) throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    docker.answer("create", 0, CREATED + "\n", "");
    AtomicInteger asked = new AtomicInteger();
    rollOver(
        docker,
        () -> {
          asked.incrementAndGet();
          return new SuccessorNetworking(
              List.of("10.231.2.106", "185.12.64.1"), List.of("qits-private"));
        },
        "start");

    String name = "qits-toy-runner-r1-" + NEXT;
    List<List<String>> calls = docker.calls();
    List<String> create = docker.calls("create").getFirst();
    List<String> join = List.of("network", "connect", "qits-private", CREATED);
    List<String> start = List.of("start", CREATED);
    assertEquals(
        List.of(
            "create", "--name", name, "--restart", "unless-stopped", "--dns", "10.231.2.106",
            "--dns", "185.12.64.1"),
        create.subList(0, 9),
        create::toString);
    assertEquals(NEXT_IMAGE, create.getLast());
    assertFalse(create.contains("--network"), "its own network stays the default bridge");
    assertTrue(
        calls.indexOf(create) < calls.indexOf(join) && calls.indexOf(join) < calls.indexOf(start),
        calls::toString);
    assertTrue(docker.calls("run").isEmpty(), calls::toString);
    assertEquals(1, asked.get(), "asked once, when the successor's argv is built");
  }

  /** A join docker refuses removes the successor, which never started. */
  @Test
  void aRefusedJoinRemovesTheSuccessorUnstarted(@TempDir Path dir) throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    docker.answer("create", 0, CREATED + "\n", "");
    docker.answer("network-connect", 1, "", "Error: No such network: qits-private");
    String name = "qits-toy-runner-r1-" + NEXT;
    rollOver(
        docker,
        () -> new SuccessorNetworking(List.of("10.231.2.106", "1.1.1.1"), List.of("qits-private")),
        "network");
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    List<String> rm = List.of("rm", "-f", name);
    while (docker.calls().stream().filter(rm::equals).count() < 2
        && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }

    List<List<String>> calls = docker.calls();
    assertTrue(
        calls.stream().filter(rm::equals).count() >= 2, "the leftover rm, then this one: " + calls);
    assertTrue(docker.calls("start").isEmpty(), calls::toString);
  }

  // ---- one chain, a call-off, pull before drain (qits-4786) ------------------------------------

  private static final String OTHER = "2026.1.3";
  private static final String OTHER_IMAGE = "registry.example:5000/qits/qits-toy-runner:" + OTHER;
  private static final String MANIFEST_UNKNOWN =
      "Error response from daemon: manifest for " + NEXT_IMAGE + " not found: manifest unknown";

  /**
   * A self-update in its own container whose intake and the domain's word land in {@code events}
   * in order: {@code drain}, {@code serve}, {@code ready:<version>}. {@code pullFirst} opts in.
   */
  private static SelfUpdate rolling(FakeDocker docker, List<String> events, boolean pullFirst)
      throws Exception {
    runnerContainer(docker);
    RunnerDocker runner = docker(docker);
    return new SelfUpdate(
        Toy.IDENTITY,
        runner,
        "r1",
        Optional.of(SELF),
        FAST,
        new RegistryLogin(Toy.IDENTITY, runner, () -> CLIENT),
        () -> true,
        new RunnerImages(Toy.IDENTITY, runner, Optional.of(SELF)),
        () -> SuccessorNetworking.NONE,
        new SelfUpdate.Intake() {
          @Override
          public void drain() {
            events.add("drain");
          }

          @Override
          public void serve() {
            events.add("serve");
          }
        },
        pullFirst ? version -> events.add("ready:" + version) : null);
  }

  private static void stop(SelfUpdate selfUpdate) throws InterruptedException {
    selfUpdate.shutdown();
    assertTrue(
        selfUpdate.awaitTermination(TimeUnit.SECONDS.toNanos(15)),
        "the self-update thread finished its docker call");
  }

  private static long pulls(FakeDocker docker, String image) {
    return docker.calls("pull").stream().filter(c -> c.contains(image)).count();
  }

  private static long lines(List<String> said, String fragment) {
    synchronized (said) {
      return said.stream().filter(l -> l.contains(fragment)).count();
    }
  }

  private static void await(java.util.function.BooleanSupplier condition, Supplier<String> what)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertTrue(condition.getAsBoolean(), what);
  }

  /**
   * The regression: a pin to an image that was deleted fails its pull, and the pin is cleared —
   * the host sends this runner's own version. That calls the rollover off: no pull of the cleared
   * version again, however long past the longest backoff, no successor if the tag comes back, and
   * the intake drained for it serves again.
   */
  @Test
  void anUpgradeBackToItsOwnVersionCallsAFailingRolloverOffForGood(@TempDir Path dir)
      throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    List<String> events = new CopyOnWriteArrayList<>();
    SelfUpdate selfUpdate = rolling(docker, events, false);
    docker.answer("pull", 1, "", MANIFEST_UNKNOWN);
    List<String> said = captureSelfUpdateLines();
    try {
      selfUpdate.upgrade(new Upgrade(NEXT, NEXT_IMAGE, null));
      await(() -> lines(said, "could not roll over to " + NEXT) >= 1, said::toString);
      assertEquals(1, lines(said, "could not roll over to"), said::toString);

      selfUpdate.upgrade(new Upgrade(Toy.IDENTITY.version(), NEXT_IMAGE, null));
      long pulled = pulls(docker, NEXT_IMAGE);
      docker.answer("pull", 0, "", "");
      // Well past the longest backoff (400 ms), twice over.
      Thread.sleep(3 * FAST.maxRetryMillis());

      assertEquals(pulled, pulls(docker, NEXT_IMAGE), docker.calls()::toString);
      assertEquals(1, lines(said, "could not roll over to"), said::toString);
      assertTrue(docker.calls("run").isEmpty(), "the tag came back, and nothing installs it");
      assertEquals(null, selfUpdate.target());
      assertTrue(
          said.contains(
              Toy.IDENTITY.logName()
                  + ": the rollover to "
                  + NEXT
                  + " was called off: the pin is back at "
                  + Toy.IDENTITY.version()),
          said::toString);
      assertEquals(
          List.of("drain", "serve"), events, "drained on the Upgrade, served on the call-off");
    } finally {
      releaseSelfUpdateLines();
      stop(selfUpdate);
    }
  }

  /** A second version replaces the first: its retry goes, and one chain retries the second. */
  @Test
  void anUpgradeToAnotherVersionReplacesThePendingOneAndLeavesOneChain(@TempDir Path dir)
      throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    List<String> events = new CopyOnWriteArrayList<>();
    SelfUpdate selfUpdate = rolling(docker, events, false);
    docker.answer("pull", 1, "", MANIFEST_UNKNOWN);
    List<String> said = captureSelfUpdateLines();
    try {
      selfUpdate.upgrade(new Upgrade(NEXT, NEXT_IMAGE, null));
      await(() -> lines(said, "could not roll over to " + NEXT) >= 1, said::toString);
      selfUpdate.upgrade(new Upgrade(OTHER, OTHER_IMAGE, null));
      long first = pulls(docker, NEXT_IMAGE);
      // Into the steady backoff: 100, 200, then 400 ms each.
      Thread.sleep(800);
      long before = pulls(docker, OTHER_IMAGE);
      Thread.sleep(4 * FAST.maxRetryMillis());
      long inWindow = pulls(docker, OTHER_IMAGE) - before;

      assertEquals(first, pulls(docker, NEXT_IMAGE), "nothing pulls the replaced version again");
      assertTrue(inWindow >= 2 && inWindow <= 5, () -> inWindow + " pulls: " + docker.calls());
      assertEquals(OTHER, selfUpdate.target());
      assertEquals(List.of("drain"), events, "drained once, never served");
    } finally {
      releaseSelfUpdateLines();
      stop(selfUpdate);
    }
  }

  /** A freed slot or a closed socket during a retry's backoff waits for it: no second chain. */
  @Test
  void aPokeDuringARetrysBackoffStartsNoSecondChain(@TempDir Path dir) throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    SelfUpdate selfUpdate = rolling(docker, new CopyOnWriteArrayList<>(), false);
    docker.answer("pull", 1, "", MANIFEST_UNKNOWN);
    List<String> said = captureSelfUpdateLines();
    try {
      selfUpdate.upgrade(new Upgrade(NEXT, NEXT_IMAGE, null));
      await(() -> lines(said, "could not roll over to " + NEXT) >= 1, said::toString);
      Thread.sleep(800);
      long before = pulls(docker, NEXT_IMAGE);
      long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(4 * FAST.maxRetryMillis());
      while (System.nanoTime() < until) {
        selfUpdate.poke();
        Thread.sleep(20);
      }
      long inWindow = pulls(docker, NEXT_IMAGE) - before;

      assertTrue(inWindow >= 2 && inWindow <= 5, () -> inWindow + " pulls: " + docker.calls());
    } finally {
      releaseSelfUpdateLines();
      stop(selfUpdate);
    }
  }

  /** A call-off after the successor started is too late: the rollover goes on, and says so. */
  @Test
  void anUpgradeBackToItsOwnVersionOnceTheSuccessorStartsIsTooLate(@TempDir Path dir)
      throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    List<String> events = new CopyOnWriteArrayList<>();
    SelfUpdate selfUpdate = rolling(docker, events, false);
    docker.hang("run", 1);
    List<String> said = captureSelfUpdateLines();
    try {
      selfUpdate.upgrade(new Upgrade(NEXT, NEXT_IMAGE, null));
      await(() -> selfUpdate.successor() != null, docker.calls()::toString);
      selfUpdate.upgrade(new Upgrade(Toy.IDENTITY.version(), NEXT_IMAGE, null));

      assertEquals(NEXT, selfUpdate.target());
      assertEquals(1, lines(said, "too late to call the rollover off"), said::toString);
      assertEquals(List.of("drain"), events);
    } finally {
      releaseSelfUpdateLines();
      stop(selfUpdate);
    }
  }

  /**
   * Pull before drain: a failing pull leaves the runner serving and retries; the pull that
   * succeeds tells the domain once, with the version, then drains, then starts the successor.
   */
  @Test
  void aRunnerThatPullsFirstServesUntilThePullSucceedsThenSaysSoAndDrains(@TempDir Path dir)
      throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    List<String> events = new CopyOnWriteArrayList<>();
    SelfUpdate selfUpdate = rolling(docker, events, true);
    docker.answer("pull", 1, "", MANIFEST_UNKNOWN);
    List<String> said = captureSelfUpdateLines();
    try {
      selfUpdate.upgrade(new Upgrade(NEXT, NEXT_IMAGE, null));
      assertEquals(List.of(), events, "not drained by the Upgrade");
      await(() -> lines(said, "could not roll over to " + NEXT) >= 2, said::toString);
      assertEquals(List.of(), events, "still serving while the pull fails");
      assertTrue(lines(said, "still serving, retrying") >= 1, said::toString);

      docker.answer("pull", 0, "", "");
      await(() -> !docker.calls("run").isEmpty(), docker.calls()::toString);

      assertEquals(List.of("ready:" + NEXT, "drain"), events);
    } finally {
      releaseSelfUpdateLines();
      stop(selfUpdate);
    }
  }

  /** Pulling first, a call-off before the pull succeeded never drained, so nothing is served. */
  @Test
  void aRunnerThatPullsFirstCallsOffWithoutEverDraining(@TempDir Path dir) throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    List<String> events = new CopyOnWriteArrayList<>();
    SelfUpdate selfUpdate = rolling(docker, events, true);
    docker.answer("pull", 1, "", MANIFEST_UNKNOWN);
    List<String> said = captureSelfUpdateLines();
    try {
      selfUpdate.upgrade(new Upgrade(NEXT, NEXT_IMAGE, null));
      await(() -> lines(said, "could not roll over to " + NEXT) >= 1, said::toString);
      selfUpdate.upgrade(new Upgrade(Toy.IDENTITY.version(), NEXT_IMAGE, null));
      docker.answer("pull", 0, "", "");
      Thread.sleep(3 * FAST.maxRetryMillis());

      assertEquals(List.of(), events);
      assertTrue(docker.calls("run").isEmpty(), docker.calls()::toString);
    } finally {
      releaseSelfUpdateLines();
      stop(selfUpdate);
    }
  }

  /** Without the opt-in the Upgrade drains before it returns, before any pull — as always. */
  @Test
  void aRunnerThatDoesNotPullFirstDrainsOnTheUpgradeItself(@TempDir Path dir) throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    List<String> events = new CopyOnWriteArrayList<>();
    SelfUpdate selfUpdate = rolling(docker, events, false);
    docker.hang("pull", 1);
    try {
      selfUpdate.upgrade(new Upgrade(NEXT, NEXT_IMAGE, null));
      assertEquals(List.of("drain"), events);
      selfUpdate.upgrade(new Upgrade(NEXT, NEXT_IMAGE, null));
      assertEquals(List.of("drain"), events, "a repeat changes nothing");
    } finally {
      stop(selfUpdate);
    }
  }

  // ---- the kernel log (qits-3206) ----------------------------------------------------------------

  private static final String SYSTEM_IMAGE = "registry.example:5000/qits/qits-system-runner:" + NEXT;

  /** A system-shaped runner's own container, its {@code HostConfig.Devices} as given (or absent). */
  private static void systemContainer(FakeDocker docker, JsonArray devices) throws Exception {
    JsonObject hostConfig =
        new JsonObject()
            .put(
                "Binds",
                List.of(
                    "/var/run/docker.sock:/var/run/docker.sock",
                    "qits-system-runner-state-r1:/var/lib/qits-system-runner",
                    "/sys/fs/cgroup:/qits/host-cgroup:ro"))
            .put("RestartPolicy", Map.of("Name", "unless-stopped"))
            .put("NetworkMode", "default");
    if (devices != null) {
      hostConfig.put("Devices", devices);
    }
    docker.answerFor(
        "inspect",
        SELF,
        0,
        new JsonArray()
                .add(
                    new JsonObject()
                        .put("Id", SELF + "0".repeat(52))
                        .put("Image", "sha256:old")
                        .put(
                            "Config",
                            new JsonObject()
                                .put("Env", List.of("QITS_SYSTEM_RUNNER_ID=r1"))
                                .put("Labels", Map.of("qits.system.runner.process", "r1")))
                        .put("HostConfig", hostConfig))
                .encode()
            + "\n",
        "");
    docker.answerFor(
        "image-inspect",
        "sha256:old",
        0,
        new JsonArray().add(new JsonObject().put("Id", "sha256:old")).encode() + "\n",
        "");
    docker.answer("pull", 0, "", "");
  }

  /** Roll a system-shaped runner over until its successor's {@code run -d}; answer that argv. */
  private static List<String> systemSuccessor(FakeDocker docker, Duration deadline)
      throws Exception {
    return systemSuccessor(docker, docker.binary(), deadline);
  }

  /** {@link #systemSuccessor(FakeDocker, Duration)} through {@code binary}, a wrapper of the fake. */
  private static List<String> systemSuccessor(FakeDocker docker, String binary, Duration deadline)
      throws Exception {
    RunnerDocker runner = new RunnerDocker(Shapes.SYSTEM, binary, deadline);
    SelfUpdate selfUpdate =
        new SelfUpdate(
            Shapes.SYSTEM,
            runner,
            "r1",
            Optional.of(SELF),
            FAST,
            new RegistryLogin(Shapes.SYSTEM, runner, () -> CLIENT),
            () -> true,
            new RunnerImages(Shapes.SYSTEM, runner, Optional.of(SELF)));
    try {
      selfUpdate.upgrade(new Upgrade(NEXT, SYSTEM_IMAGE, null));
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
      while (detachedRuns(docker).isEmpty() && System.nanoTime() < until) {
        Thread.sleep(20);
      }
      assertFalse(detachedRuns(docker).isEmpty(), () -> "no successor: " + docker.calls());
      return detachedRuns(docker).getFirst();
    } finally {
      selfUpdate.shutdown();
      assertTrue(
          selfUpdate.awaitTermination(TimeUnit.SECONDS.toNanos(15)),
          "the self-update thread finished its docker call");
    }
  }

  private static List<List<String>> detachedRuns(FakeDocker docker) {
    return docker.calls("run").stream().filter(c -> c.get(1).equals("-d")).toList();
  }

  private static List<List<String>> probes(FakeDocker docker) {
    return docker.calls("run").stream().filter(c -> c.get(1).equals("--rm")).toList();
  }

  private static final List<String> PROBE =
      List.of(
          "run", "--rm", "--network", "none", "--device", "/dev/kmsg:/dev/kmsg:r", "--cap-add",
          "SYSLOG", "-e", "QITS_SYSTEM_RUNNER_PRINT_VERSION=true", SYSTEM_IMAGE);

  private static final List<String> KVM_PROBE =
      List.of(
          "run", "--rm", "--network", "none", "--device", "/dev/kvm", "-e",
          "QITS_SYSTEM_RUNNER_PRINT_VERSION=true", SYSTEM_IMAGE);

  private static final List<String> KERNEL_LOG_FLAGS =
      List.of("--device", "/dev/kmsg:/dev/kmsg:r", "--cap-add", "SYSLOG");

  /** Where the two flags sit in a system successor: right after the host-cgroup bind. */
  private static void assertFlagsAfterTheCgroupBind(List<String> run) {
    int bind = run.indexOf("/sys/fs/cgroup:/qits/host-cgroup:ro");
    assertTrue(bind > 0, run::toString);
    assertEquals(KERNEL_LOG_FLAGS, run.subList(bind + 1, bind + 5), run::toString);
  }

  /** The successor's image, probed on a node that has the device: its successor gets it. */
  @Test
  void aProbeThatRunsGivesTheSuccessorTheKernelLog(@TempDir Path dir) throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    systemContainer(docker, null);
    // Nothing scripted for the probe: the fake's state model answers an attached run --rm with 0.

    List<String> run = systemSuccessor(docker, Duration.ofSeconds(10));

    assertEquals(
        List.of(PROBE, KVM_PROBE), probes(docker), "probed once each, with the pulled image");
    List<List<String>> calls =
        docker.calls().stream().map(FakeDocker::withoutConfig).toList();
    int pulled = calls.indexOf(docker.calls("pull").getFirst());
    assertTrue(
        pulled >= 0
            && pulled < calls.indexOf(PROBE)
            && calls.indexOf(PROBE) < calls.indexOf(KVM_PROBE)
            && calls.indexOf(KVM_PROBE) < calls.indexOf(run),
        "pull, probes, successor: " + calls);
    assertFlagsAfterTheCgroupBind(run);
    int bind = run.indexOf("/sys/fs/cgroup:/qits/host-cgroup:ro");
    assertEquals(List.of("--device", "/dev/kvm"), run.subList(bind + 5, bind + 7), run::toString);
    assertTrue(
        docker.containers().keySet().stream().noneMatch(n -> n.startsWith("fake-")),
        "the probe left no container: " + docker.containers());
  }

  /**
   * A node docker refuses the device on — an LXC container without {@code /dev/kmsg} — rolls over
   * all the same, without it, and says why in one line.
   */
  @Test
  void aRefusedProbeStartsTheSuccessorWithoutTheKernelLogAndSaysWhy(@TempDir Path dir)
      throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    systemContainer(docker, new JsonArray());
    docker.answer(
        "run-rm",
        125,
        "",
        "docker: Error response from daemon: error gathering device information while adding"
            + " custom device \"/dev/kmsg\": no such file or directory.\n"
            + "See 'docker run --help'.\n");
    List<String> said = captureSelfUpdateLines();

    List<String> run;
    try {
      run = systemSuccessor(docker, Duration.ofSeconds(10));
    } finally {
      releaseSelfUpdateLines();
    }

    assertEquals(List.of(PROBE, KVM_PROBE), probes(docker));
    assertFalse(run.contains("--device") || run.contains("--cap-add"), run::toString);
    assertEquals(SYSTEM_IMAGE, run.getLast());
    assertTrue(
        said.contains(
            "targets-runner's node gives no kernel log (docker: Error response from daemon: error"
                + " gathering device information while adding custom device \"/dev/kmsg\": no such"
                + " file or directory.); its successor starts without /dev/kmsg"),
        said::toString);
  }

  /** A probe that outlives the docker deadline is a no, and delays the rollover by that much only. */
  @Test
  void aProbeThatHangsIsANoAtTheDockerDeadline(@TempDir Path dir) throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    systemContainer(docker, null);
    docker.hang("run-rm", 3);

    List<String> run = systemSuccessor(docker, Duration.ofSeconds(1));

    assertEquals(List.of(PROBE, KVM_PROBE), probes(docker));
    assertFalse(run.contains("--device"), run::toString);
    // The fake's sleep outlives the killed sh by up to two seconds; it writes nothing.
  }

  /** A container that already has the device hands it on: no probe at all. */
  @Test
  void aContainerThatHasTheKernelLogIsNotProbedAndHandsItOn(@TempDir Path dir) throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    systemContainer(
        docker,
        new JsonArray()
            .add(
                new JsonObject()
                    .put("PathOnHost", "/dev/kmsg")
                    .put("PathInContainer", "/dev/kmsg")
                    .put("CgroupPermissions", "r")));
    docker.answer("run-rm", 125, "", "no /dev/kvm here");

    List<String> run = systemSuccessor(docker, Duration.ofSeconds(10));

    assertEquals(List.of(KVM_PROBE), probes(docker), "kvm, which it lacks, is still asked");
    assertFlagsAfterTheCgroupBind(run);
    assertFalse(run.contains("/dev/kvm"), run::toString);
  }

  // ---- kvm (qits-2397) --------------------------------------------------------------------------

  /**
   * A node docker refuses {@code /dev/kmsg} on but gives {@code /dev/kvm}: the two probes are
   * independent, and the successor gets kvm alone — right after the cgroup bind — and says so.
   */
  @Test
  void theKvmProbeIsDecidedApartFromTheKernelLog(@TempDir Path dir) throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    systemContainer(docker, null);
    // The fake keys both probes on run-rm+<image>; a wrapper tells them apart by their argv: it
    // lets the fake record the call, then refuses the kernel-log device as a node without it does.
    Path wrapper = dir.resolve("docker-without-kmsg");
    Files.writeString(
        wrapper,
        "#!/bin/sh\n'"
            + docker.binary()
            + "' \"$@\"; code=$?\n"
            + "case \" $* \" in *\" --rm \"*\" /dev/kmsg:/dev/kmsg:r \"*)"
            + " echo 'docker: no /dev/kmsg' >&2; exit 125;; esac\n"
            + "exit $code\n");
    Files.setPosixFilePermissions(
        wrapper, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
    List<String> said = captureSelfUpdateLines();

    List<String> run;
    try {
      run = systemSuccessor(docker, wrapper.toString(), Duration.ofSeconds(10));
    } finally {
      releaseSelfUpdateLines();
    }

    assertEquals(List.of(PROBE, KVM_PROBE), probes(docker));
    int bind = run.indexOf("/sys/fs/cgroup:/qits/host-cgroup:ro");
    assertEquals(List.of("--device", "/dev/kvm"), run.subList(bind + 1, bind + 3), run::toString);
    assertFalse(run.contains("--cap-add") || run.contains("/dev/kmsg:/dev/kmsg:r"), run::toString);
    assertTrue(
        said.contains(
            "targets-runner's node gives kvm: its successor starts with --device /dev/kvm"),
        said::toString);
  }

  /** A container that already has {@code /dev/kvm} hands it on without a kvm probe. */
  @Test
  void aContainerThatHasKvmIsNotProbedForItAndHandsItOn(@TempDir Path dir) throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    systemContainer(
        docker,
        new JsonArray()
            .add(
                new JsonObject()
                    .put("PathOnHost", "/dev/kvm")
                    .put("PathInContainer", "/dev/kvm")
                    .put("CgroupPermissions", "rwm")));
    docker.answer("run-rm", 125, "", "no /dev/kmsg here");

    List<String> run = systemSuccessor(docker, Duration.ofSeconds(10));

    assertEquals(List.of(PROBE), probes(docker), docker.calls()::toString);
    int bind = run.indexOf("/sys/fs/cgroup:/qits/host-cgroup:ro");
    assertEquals(List.of("--device", "/dev/kvm"), run.subList(bind + 1, bind + 3), run::toString);
  }

  /** A kind that does not read the kernel log never probes, whatever docker would answer. */
  @Test
  void aKindThatDoesNotReadTheKernelLogNeverProbes(@TempDir Path dir) throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    List<String> run = successorRun(docker, List::of);

    assertEquals(List.of(), probes(docker), docker.calls()::toString);
    assertFalse(run.contains("--device"), run::toString);
  }

  /** The lines {@link SelfUpdate} logs while it is attached to that logger. */
  private static final class Lines extends java.util.logging.Handler {
    final List<String> said = java.util.Collections.synchronizedList(new java.util.ArrayList<>());

    @Override
    public void publish(java.util.logging.LogRecord record) {
      said.add(
          record instanceof org.jboss.logmanager.ExtLogRecord ext
              ? ext.getFormattedMessage()
              : record.getMessage());
    }

    @Override
    public void flush() {}

    @Override
    public void close() {}
  }

  private final Lines selfUpdateLines = new Lines();

  /** Every line {@link SelfUpdate} logs from now on, until {@link #releaseSelfUpdateLines}. */
  private List<String> captureSelfUpdateLines() {
    java.util.logging.Logger.getLogger(SelfUpdate.class.getName()).addHandler(selfUpdateLines);
    return selfUpdateLines.said;
  }

  private void releaseSelfUpdateLines() {
    java.util.logging.Logger.getLogger(SelfUpdate.class.getName()).removeHandler(selfUpdateLines);
  }
}
