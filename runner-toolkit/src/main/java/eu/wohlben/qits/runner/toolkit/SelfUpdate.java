package eu.wohlben.qits.runner.toolkit;

import eu.wohlben.qits.runner.protocol.Retire;
import eu.wohlben.qits.runner.protocol.Upgrade;
import io.vertx.core.json.JsonArray;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * Self-update: a runner is a container, and becoming another version is starting another container
 * and getting out of its way. There is no supervisor process — docker's restart policy supervises,
 * and the runner already holds the host's docker socket.
 *
 * <pre>
 *   Upgrade{version, image, sha256}  → drain (no more Reserve)          [unless pulling first]
 *                                    → pull image under a throwaway login, check its digest
 *                                    → (pulling first) the domain's word, then drain
 *   the domain is quiescent          → docker run the successor: own parameters, new image/name/label
 *   Retire within the watch          → docker update --restart=no self, close, exit 0
 *   no Retire within the watch       → docker rm -f the successor, stay draining, retry later
 * </pre>
 *
 * and, in the successor, after its first {@code Ack}: remove the exited predecessors, then their
 * images ({@link RunnerImages}) — a node would otherwise keep every runner version it ever ran.
 *
 * <p><b>Quiescence is the domain's question</b> ({@link RunnerDomain#quiescent()}), asked again
 * every {@link Settings#pollMillis} and whenever a slot is freed or the socket drops. CI answers
 * "no held run"; a runner whose workload containers outlive it answers "no operation in flight",
 * because a drain until it holds nothing would never finish.
 *
 * <p><b>The rollback is the watch.</b> A successor that cannot connect never says {@code Hello} in
 * the pinned version, so the host never sends {@code Retire}, and the old process removes it and
 * carries on draining. Nothing is stopped before the new one has proven itself on the wire.
 *
 * <p><b>Retries back off to every ten minutes.</b> A registry that is down, an image that is not
 * pushed yet, a docker that refuses: none of those is fixed by asking again at once.
 *
 * <p><b>One rollover, one chain</b> (qits-4786). At most one retry or recheck is ever scheduled,
 * and every attempt carries the generation of the target it was started for: a new {@code Upgrade}
 * — another version, or this runner's own, which calls a pending rollover off — cancels what was
 * scheduled and makes whatever is still in flight for the old target do nothing. A {@link #poke}
 * during a backoff waits for it, rather than pulling again at once and starting a second chain.
 *
 * <p><b>Pull before drain is opt-in</b> ({@link RunnerDomain#pullsBeforeDrain}). By default the
 * runner drains the moment the {@code Upgrade} arrives, as it always has. A runner that opts in
 * keeps serving while the image is pulled, so a pin to an image that cannot be pulled costs it no
 * work; only a pull that succeeded tells the domain ({@link RunnerDomain#onUpgradeReady}) and
 * drains.
 *
 * <p>All docker work runs on one thread of its own, so a pull that takes a minute holds up no frame.
 */
public final class SelfUpdate {

  private static final Logger LOG = Logger.getLogger(SelfUpdate.class);

  /** Timings. {@link #defaults} is production's; the suite shrinks every one. */
  public record Settings(
      long firstRetryMillis,
      long maxRetryMillis,
      long successorTimeoutMillis,
      long predecessorWaitMillis,
      long pollMillis) {

    /** 30 s doubling to 10 min; the watch as configured; a minute for a predecessor to leave. */
    public static Settings defaults(long successorTimeoutSeconds) {
      return new Settings(30_000, 600_000, successorTimeoutSeconds * 1000, 60_000, 1_000);
    }
  }

  private final RunnerIdentity identity;
  private final RunnerDocker docker;
  private final String runnerId;
  private final Optional<String> self;
  private final Settings settings;
  private final RegistryLogin login;
  private final BooleanSupplier quiescent;
  private final RunnerImages runnerImages;
  private final Supplier<SuccessorNetworking> networking;
  private final String who;
  private final AtomicBoolean predecessorsSwept = new AtomicBoolean();
  private final ScheduledThreadPoolExecutor executor;
  private final Intake intake;

  /** The domain's word once the image is pulled, or null when this runner drains on the Upgrade. */
  private final Consumer<String> pulledFirst;

  // Guarded by `this`.
  private Upgrade target;
  private boolean pulled;
  private String successor;
  private ScheduledFuture<?> watch;
  private int failures;

  /** The one retry or recheck scheduled, or null: never two, so there is only ever one chain. */
  private ScheduledFuture<?> next;

  /** {@link #next} is a retry's backoff, which a {@link #poke} does not cut short. */
  private boolean backingOff;

  /** Moved by every new target and every call-off; an attempt of an older one does nothing. */
  private long generation;

  /** The intake was drained for the rollover under way, so calling it off serves again. */
  private boolean drained;

  /**
   * What a rollover does to the runner's intake of work: the runtime's {@link SlotLedger}. {@link
   * #serve} only ever follows a {@link #drain} of a rollover that was called off.
   */
  interface Intake {
    Intake NONE =
        new Intake() {
          @Override
          public void drain() {}

          @Override
          public void serve() {}
        };

    void drain();

    void serve();
  }

  /** A self-update whose successors are started with no {@code --dns}. */
  public SelfUpdate(
      RunnerIdentity identity,
      RunnerDocker docker,
      String runnerId,
      Optional<String> self,
      Settings settings,
      RegistryLogin login,
      BooleanSupplier quiescent,
      RunnerImages runnerImages) {
    this(
        identity,
        docker,
        runnerId,
        self,
        settings,
        login,
        quiescent,
        runnerImages,
        () -> SuccessorNetworking.NONE);
  }

  /**
   * @param networking the resolvers a successor is started with and the networks it joins before
   *     its start ({@link RunnerDomain#successorNetworking}), asked afresh each time a successor's
   *     argv is built. An answer that throws is logged and read as none — a rollover never fails on
   *     it; a resolver that is not an IP literal, or a network name outside docker's charset, fails
   *     that attempt like any other underivable parameter.
   */
  public SelfUpdate(
      RunnerIdentity identity,
      RunnerDocker docker,
      String runnerId,
      Optional<String> self,
      Settings settings,
      RegistryLogin login,
      BooleanSupplier quiescent,
      RunnerImages runnerImages,
      Supplier<SuccessorNetworking> networking) {
    this(
        identity,
        docker,
        runnerId,
        self,
        settings,
        login,
        quiescent,
        runnerImages,
        networking,
        Intake.NONE,
        null);
  }

  /**
   * @param intake drained when the rollover becomes real, served again when it is called off
   * @param pulledFirst null to drain on the {@code Upgrade} itself, as every runner did before
   *     qits-4786; otherwise the runner keeps serving while it pulls, and this is told the version
   *     once the pull succeeded, just before the drain
   */
  SelfUpdate(
      RunnerIdentity identity,
      RunnerDocker docker,
      String runnerId,
      Optional<String> self,
      Settings settings,
      RegistryLogin login,
      BooleanSupplier quiescent,
      RunnerImages runnerImages,
      Supplier<SuccessorNetworking> networking,
      Intake intake,
      Consumer<String> pulledFirst) {
    this.intake = intake == null ? Intake.NONE : intake;
    this.pulledFirst = pulledFirst;
    this.identity = identity;
    this.docker = docker;
    this.runnerId = runnerId;
    this.self = self;
    this.settings = settings;
    this.login = login;
    this.quiescent = quiescent;
    this.runnerImages = runnerImages;
    this.networking = networking == null ? () -> SuccessorNetworking.NONE : networking;
    this.who = identity.logName();
    this.executor =
        new ScheduledThreadPoolExecutor(
            1,
            runnable -> {
              Thread thread = new Thread(runnable, who + "-self-update");
              thread.setDaemon(true);
              return thread;
            });
    // A shutdown drops every retry, recheck and watch not yet due.
    this.executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
  }

  /**
   * The host asked for {@code upgrade.version()}. Unless this runner pulls first, this drains its
   * intake at once — before it returns, so not one more Reserve goes out — then starts the pull
   * and, once the domain is quiescent, the successor. A repeat of the version already under way —
   * the host sends one on every reconnect — changes nothing; another version replaces it; this
   * runner's own version calls a rollover off that has not started its successor yet.
   */
  public void upgrade(Upgrade upgrade) {
    try {
      LifecycleArgv.requireVersion(upgrade.version());
      LifecycleArgv.requireImage(upgrade.image());
    } catch (IllegalArgumentException refused) {
      if (pulledFirst == null) {
        intake.drain();
      }
      LOG.warnf(
          "%s cannot act on an Upgrade: %s; it %s",
          who, refused.getMessage(), pulledFirst == null ? "stays draining" : "keeps serving");
      return;
    }
    if (upgrade.version().equals(identity.version())) {
      callOff();
      return;
    }
    boolean drain = false;
    synchronized (this) {
      if (target != null && target.version().equals(upgrade.version())) {
        return;
      }
      if (successor != null) {
        LOG.infof(
            "%s ignored an upgrade to %s: its successor %s is taking over",
            who, upgrade.version(), successor);
        return;
      }
      if (target != null) {
        LOG.infof(
            "%s replaces its rollover to %s with one to %s", who, target.version(), upgrade.version());
      }
      cancelNext();
      generation++;
      target = upgrade;
      pulled = false;
      failures = 0;
      if (pulledFirst == null && !drained) {
        drained = true;
        drain = true;
      }
    }
    if (drain) {
      intake.drain();
    }
    LOG.infof(
        "%s upgrade to %s requested; %s",
        who,
        upgrade.version(),
        pulledFirst == null ? "draining" : "pulling it while it keeps serving");
    if (self.isEmpty()) {
      LOG.warnf(
          "%s is not running in a docker container, so it cannot start a successor; it %s until it"
              + " is replaced by hand",
          who, pulledFirst == null ? "stays draining" : "keeps serving");
      return;
    }
    poke();
  }

  /**
   * An {@code Upgrade} naming this runner's own version: the pin is back where it is. A rollover
   * still pulling or waiting is called off — its retry cancelled, anything in flight for it
   * disowned, the intake served again if it was drained for it. One whose successor is already
   * starting goes on: that container may already be saying Hello.
   */
  private void callOff() {
    String calledOff;
    boolean serve;
    synchronized (this) {
      if (target == null) {
        LOG.infof("%s was asked to upgrade to %s, which it already is", who, identity.version());
        return;
      }
      if (successor != null) {
        LOG.infof(
            "%s was asked to stay at %s, but its successor %s for %s is already starting: too late"
                + " to call the rollover off",
            who, identity.version(), successor, target.version());
        return;
      }
      calledOff = target.version();
      cancelNext();
      generation++;
      target = null;
      pulled = false;
      failures = 0;
      serve = drained && !executor.isShutdown();
      drained = false;
    }
    LOG.infof(
        "%s: the rollover to %s was called off: the pin is back at %s",
        who, calledOff, identity.version());
    if (serve) {
      intake.serve();
    }
  }

  /** Cancel the retry or recheck scheduled, if any. Under the lock. */
  private void cancelNext() {
    if (next != null) {
      next.cancel(false);
      next = null;
    }
    backingOff = false;
  }

  /**
   * Something that could let the self-update proceed happened — a slot freed, a socket closed:
   * look at quiescence now. Never during a retry's backoff, which is the one chain this rollover
   * has; that retry is due on its own.
   */
  public void poke() {
    long gen;
    synchronized (this) {
      if (target == null || successor != null || backingOff) {
        return;
      }
      gen = generation;
    }
    try {
      executor.execute(() -> attempt(gen, false));
    } catch (RejectedExecutionException shutDown) {
      // On the way out; nothing left to roll over.
    }
  }

  /**
   * The host says a runner of the pinned version has taken over. Answers whether this process
   * should now leave: yes when no upgrade was ever asked for (an operator's retirement) or when
   * this process's successor is running; no when an upgrade is under way with no successor of it
   * alive — the connection the host saw is then not this runner's successor, and leaving would
   * leave the host with nothing.
   */
  public boolean retire(Retire retire) {
    synchronized (this) {
      if (target == null) {
        LOG.infof("%s retired by the host (%s)", who, retire.reason());
        return true;
      }
      if (successor != null) {
        if (watch != null) {
          watch.cancel(false);
          watch = null;
        }
        LOG.infof("%s retired by the host (%s); %s has taken over", who, retire.reason(), successor);
        return true;
      }
      LOG.warnf(
          "%s ignored a Retire (%s): its upgrade to %s has no successor running",
          who, retire.reason(), target.version());
      return false;
    }
  }

  /**
   * The exit path's docker half: take this container's restart policy away, so the exit that
   * follows is its last. A failure is logged and the exit goes ahead anyway — docker restarting
   * this container is then the one consequence, and the successor's predecessor sweep removes it.
   */
  public void leave() {
    if (self.isEmpty()) {
      return;
    }
    RunnerDocker.Result updated = docker.run(LifecycleArgv.noRestart(docker.binary(), self.get()));
    if (!updated.ok()) {
      LOG.warnf("%s could not take its own restart policy away: %s", who, updated.detail());
    }
  }

  /**
   * Once per process, after its first {@code Ack}: remove this runner's containers of any other
   * version — the predecessor that just handed over, and any older one a failed exit left behind.
   * A predecessor still running is given {@link Settings#predecessorWaitMillis} to exit on its own
   * {@code Retire} first. Never this process's own container: its version label is this process's
   * version, and it is also recognised by id.
   *
   * <p>Then each removed predecessor's image, best-effort and only once every container is gone.
   */
  public void removePredecessors() {
    if (!predecessorsSwept.compareAndSet(false, true)) {
      return;
    }
    RunnerDocker.Result listed =
        docker.run(LifecycleArgv.psProcess(identity, docker.binary(), runnerId));
    if (!listed.ok()) {
      LOG.warnf("%s could not list its predecessors: %s", who, listed.detail());
      return;
    }
    Set<String> images = new LinkedHashSet<>();
    for (String line : listed.stdout().split("\\R")) {
      String[] fields = line.strip().split("\\|", -1);
      if (fields.length < 3 || fields[0].isBlank()) {
        continue;
      }
      String id = fields[0].strip();
      String version = fields[1].strip();
      String state = fields[2].strip();
      if (version.equals(identity.version())
          || self.map(s -> SelfContainer.same(s, id)).orElse(false)) {
        continue;
      }
      try {
        if (state.equals("running") || state.equals("restarting")) {
          state = awaitExit(identity, docker, id, settings.predecessorWaitMillis(), settings.pollMillis());
        }
        RunnerDocker.Result gone = docker.run(LifecycleArgv.rm(docker.binary(), id));
        if (gone.ok()) {
          LOG.infof("%s removed its predecessor %s (%s, %s)", who, id, version, state);
          if (fields.length > 3 && !fields[3].isBlank()) {
            images.add(fields[3].strip());
          }
        } else {
          LOG.warnf("%s could not remove its predecessor %s: %s", who, id, gone.detail());
        }
      } catch (IllegalArgumentException notAnId) {
        LOG.warnf("%s ignored a line docker ps answered: %s", who, notAnId.getMessage());
      }
    }
    for (String image : images) {
      runnerImages.remove(image, "its predecessor's image");
    }
  }

  /**
   * Stop the self-update thread: no attempt, retry or watch starts after this, and an attempt in
   * flight starts no successor. Never an interrupt — an interrupted docker call returns while the
   * docker process it forked runs on, unwatched — so the call in flight finishes under its deadline
   * and {@link #awaitTermination} is how the runtime knows the thread is done.
   */
  public void shutdown() {
    executor.shutdown();
  }

  /** Wait up to {@code nanos} for the attempt in flight to finish; true when the thread is done. */
  boolean awaitTermination(long nanos) throws InterruptedException {
    return executor.awaitTermination(nanos, TimeUnit.NANOSECONDS);
  }

  /** The last resort, past the wait: interrupt the attempt, whatever it is waiting on. */
  void shutdownNow() {
    executor.shutdownNow();
  }

  /**
   * Wait up to {@code waitMillis} for a runner container to stop running, polling its state;
   * answers the last state seen ({@code gone} when docker no longer knows it). Shared with the
   * decommission helper, which waits for the runner it removes the same way.
   */
  static String awaitExit(
      RunnerIdentity identity, RunnerDocker docker, String id, long waitMillis, long pollMillis) {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
    String state = "running";
    while (System.nanoTime() < deadline) {
      RunnerDocker.Result answered = docker.run(LifecycleArgv.state(docker.binary(), id));
      state = answered.ok() ? answered.stdout().strip() : "gone";
      if (!state.equals("running") && !state.equals("restarting")) {
        return state;
      }
      try {
        Thread.sleep(pollMillis);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return state;
      }
    }
    LOG.warnf(
        "%s container %s is still %s after %ds; removing it anyway",
        identity.logName(), id, state, waitMillis / 1000);
    return state;
  }

  /**
   * One step of the rollover for the target of generation {@code gen}: pull, then — quiescent —
   * the successor. {@code scheduled} when it is {@link #next} coming due; a poke's otherwise.
   */
  private void attempt(long gen, boolean scheduled) {
    Upgrade upgrade;
    boolean havePulled;
    synchronized (this) {
      if (gen != generation || target == null || successor != null || self.isEmpty()) {
        return;
      }
      if (scheduled) {
        next = null;
        backingOff = false;
      } else if (backingOff) {
        // A poke queued before the backoff began: the retry is the chain.
        return;
      }
      upgrade = target;
      havePulled = pulled;
    }
    if (!havePulled) {
      Optional<String> failure = pull(upgrade);
      if (failure.isPresent()) {
        retry(gen, upgrade, failure.get());
        return;
      }
      synchronized (this) {
        if (gen != generation) {
          return;
        }
        pulled = true;
      }
      LOG.infof("%s pulled %s", who, upgrade.image());
      if (pulledFirst != null && !drainPulled(gen, upgrade)) {
        return;
      }
    }
    if (executor.isShutdown()) {
      // Halted, or the process is ending, while the pull ran: no successor from here on.
      return;
    }
    if (!quiescent()) {
      // A freed slot and a closed socket both poke; the poll is for a domain whose quiescence
      // changes without either — a workspace runner's last in-flight stop finishing.
      LOG.debugf("%s waits for its domain to be quiescent before starting %s", who, upgrade.version());
      scheduleNext(gen, settings.pollMillis(), false);
      return;
    }
    Optional<String> failure = startSuccessor(gen, upgrade);
    if (failure.isPresent()) {
      retry(gen, upgrade, failure.get());
    }
  }

  /**
   * A runner that pulls first has its image: tell the domain, then drain. False when the rollover
   * was called off or replaced meanwhile, and this attempt is over.
   */
  private boolean drainPulled(long gen, Upgrade upgrade) {
    try {
      pulledFirst.accept(upgrade.version());
    } catch (RuntimeException e) {
      LOG.warnf(
          "%s's domain failed on the pulled upgrade to %s: %s; it drains anyway",
          who, upgrade.version(), e.getMessage());
    }
    synchronized (this) {
      if (gen != generation) {
        return false;
      }
      if (!drained) {
        drained = true;
        // Under the lock, so a call-off either sees it drained and serves again, or comes first
        // and this drain never happens. The ledger calls back into nothing.
        intake.drain();
        LOG.infof("%s has pulled %s and drains for it now", who, upgrade.version());
      }
    }
    return true;
  }

  private boolean quiescent() {
    try {
      return quiescent.getAsBoolean();
    } catch (RuntimeException e) {
      LOG.warnf("%s's domain could not say whether it is quiescent: %s", who, e.getMessage());
      return false;
    }
  }

  /**
   * Schedule the one next attempt of generation {@code gen}: a retry ({@code backoff}) replaces
   * whatever was scheduled; a recheck of quiescence is dropped when something is already due.
   */
  private void scheduleNext(long gen, long delayMillis, boolean backoff) {
    synchronized (this) {
      if (gen != generation) {
        return;
      }
      if (!backoff && next != null && !next.isDone()) {
        return;
      }
      cancelNext();
      try {
        next = executor.schedule(() -> attempt(gen, true), delayMillis, TimeUnit.MILLISECONDS);
        backingOff = backoff;
      } catch (RejectedExecutionException shutDown) {
        // On the way out.
      }
    }
  }

  private void retry(long gen, Upgrade upgrade, String why) {
    synchronized (this) {
      if (gen != generation || target != upgrade) {
        return;
      }
      failures++;
      long doubled = settings.firstRetryMillis() << Math.min(failures - 1, 20);
      long delay = Math.min(settings.maxRetryMillis(), Math.max(1, doubled));
      // Under the lock, with the schedule: a call-off can never land between this line and it.
      LOG.warnf(
          "%s could not roll over to %s: %s; still %s, retrying in %ds",
          who,
          upgrade.version(),
          why,
          drained ? "draining" : "serving",
          Math.max(1, delay / 1000));
      scheduleNext(gen, delay, true);
    }
  }

  /** Pull the image under this runner's own login, and check its digest when the host sent one. */
  Optional<String> pull(Upgrade upgrade) {
    Optional<String> failure = login.pull(upgrade.image());
    if (failure.isPresent()) {
      return failure;
    }
    return verifyDigest(upgrade);
  }

  private Optional<String> verifyDigest(Upgrade upgrade) {
    if (upgrade.sha256() == null || upgrade.sha256().isBlank()) {
      return Optional.empty();
    }
    String expected = upgrade.sha256().strip().toLowerCase(Locale.ROOT);
    if (!expected.startsWith("sha256:")) {
      expected = "sha256:" + expected;
    }
    RunnerDocker.Result digests =
        docker.run(LifecycleArgv.repoDigests(docker.binary(), upgrade.image()));
    if (!digests.ok()) {
      return Optional.of("could not read the pulled image's digest: " + digests.detail());
    }
    JsonArray known;
    try {
      known = new JsonArray(digests.stdout().strip());
    } catch (RuntimeException e) {
      return Optional.of("docker answered no digest list for " + upgrade.image());
    }
    for (Object digest : known) {
      if (digest instanceof String repoDigest && repoDigest.endsWith("@" + expected)) {
        return Optional.empty();
      }
    }
    return Optional.of(
        "the pulled image is not " + expected + " (docker knows it as " + known.encode() + ")");
  }

  private Optional<String> startSuccessor(long gen, Upgrade upgrade) {
    String selfId = self.orElseThrow();
    RunnerDocker.Result inspected = docker.run(LifecycleArgv.inspectSelf(docker.binary(), selfId));
    if (!inspected.ok() || inspected.stdoutTruncated()) {
      return Optional.of("could not inspect its own container: " + inspected.detail());
    }
    String name = LifecycleArgv.containerName(identity, runnerId, upgrade.version());
    SuccessorNetworking placement = successorNetworking();
    List<String> argv;
    try {
      String imageId = SelfSpec.imageIdOf(inspected.stdout());
      RunnerDocker.Result image = docker.run(LifecycleArgv.imageConfig(docker.binary(), imageId));
      if (!image.ok() || image.stdoutTruncated()) {
        return Optional.of("could not inspect its own image: " + image.detail());
      }
      SelfSpec spec = SelfSpec.parse(inspected.stdout(), image.stdout());
      // Asked only when it can change the argv: an opted-in kind whose container lacks the device.
      boolean nodeGivesKernelLog =
          identity.readsKernelLog() && !spec.kernelLog() && nodeGivesKernelLog(upgrade.image());
      // Likewise kvm (qits-2397), asked of the node's docker: the container's own /dev has kvm only
      // when it was given it, so a runner installed before the opt-in would never find it there.
      boolean nodeGivesKvm = identity.usesKvm() && !spec.kvm() && nodeGivesKvm(upgrade.image());
      // No network to join is today's `docker run -d`, byte for byte; with one, a create, the
      // joins and a start, so the successor's process never runs before its joins (qits-2775).
      argv =
          placement.networks().isEmpty()
              ? LifecycleArgv.runSuccessor(
                  identity,
                  docker.binary(),
                  runnerId,
                  upgrade.version(),
                  upgrade.image(),
                  spec,
                  placement.dns(),
                  nodeGivesKernelLog,
                  nodeGivesKvm)
              : LifecycleArgv.createSuccessor(
                  identity,
                  docker.binary(),
                  runnerId,
                  upgrade.version(),
                  upgrade.image(),
                  spec,
                  placement.dns(),
                  nodeGivesKernelLog,
                  nodeGivesKvm);
    } catch (RuntimeException e) {
      return Optional.of("could not derive its successor's parameters: " + e.getMessage());
    }
    if (executor.isShutdown()) {
      return Optional.empty();
    }
    synchronized (this) {
      if (gen != generation) {
        // Called off or replaced while its parameters were derived: no successor, no retry.
        return Optional.empty();
      }
      // Recorded before the run, not after: the successor can say Hello — and the host send this
      // process Retire — before `docker run -d` has even returned here.
      successor = name;
    }
    // A leftover under the name — an earlier attempt that docker created and could not start — is
    // this runner's by the naming contract, and would make the run below a name conflict.
    docker.run(LifecycleArgv.rm(docker.binary(), name));
    RunnerDocker.Result started = docker.run(argv);
    if (!started.ok()) {
      synchronized (this) {
        successor = null;
      }
      return Optional.of(
          "docker " + (placement.networks().isEmpty() ? "run" : "create")
              + " of its successor failed: " + started.detail());
    }
    if (!placement.networks().isEmpty()) {
      Optional<String> notStarted = joinAndStart(started.stdout(), placement.networks());
      if (notStarted.isPresent()) {
        // It never ran: removed, so no restart policy brings it up behind this runner's back.
        docker.run(LifecycleArgv.rm(docker.binary(), name));
        synchronized (this) {
          successor = null;
        }
        return notStarted;
      }
    }
    synchronized (this) {
      if (successor != null && watch == null) {
        try {
          watch =
              executor.schedule(
                  this::timedOut, settings.successorTimeoutMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException shutDown) {
          // On the way out.
        }
      }
    }
    LOG.infof(
        "%s started its successor %s on %s%s; waiting up to %ds for it to take over",
        who,
        name,
        upgrade.image(),
        placement.networks().isEmpty() ? "" : ", joined to " + placement.networks(),
        settings.successorTimeoutMillis() / 1000);
    return Optional.empty();
  }

  /**
   * Whether this node can hand the successor its kernel log (qits-3206): one {@link
   * LifecycleArgv#kernelLogProbe} of the pulled image, under the ordinary docker deadline. Anything
   * but exit 0 — docker refusing the device on a node without {@code /dev/kmsg}, a timeout, no
   * docker binary — is no, said in one line, and the successor starts without the device: the
   * kernel log is something a target can do without, a rollover is not.
   */
  private boolean nodeGivesKernelLog(String image) {
    RunnerDocker.Result probed;
    try {
      probed = docker.run(LifecycleArgv.kernelLogProbe(identity, docker.binary(), image));
    } catch (RuntimeException e) {
      probed = new RunnerDocker.Result(-1, "", e.toString(), false, false);
    }
    if (probed.ok()) {
      LOG.infof(
          "%s's node gives its kernel log: its successor starts with --device %s",
          who, LifecycleArgv.KERNEL_LOG_DEVICE);
      return true;
    }
    LOG.infof(
        "%s's node gives no kernel log (%s); its successor starts without %s",
        who, brief(probed), LifecycleArgv.KERNEL_LOG);
    return false;
  }

  /**
   * Whether this node can hand the successor {@code /dev/kvm} (qits-2397): one {@link
   * LifecycleArgv#kvmProbe} of the pulled image, read exactly as {@link #nodeGivesKernelLog}'s —
   * anything but exit 0 is no, said in one line, and the successor starts without the device.
   */
  private boolean nodeGivesKvm(String image) {
    RunnerDocker.Result probed;
    try {
      probed = docker.run(LifecycleArgv.kvmProbe(identity, docker.binary(), image));
    } catch (RuntimeException e) {
      probed = new RunnerDocker.Result(-1, "", e.toString(), false, false);
    }
    if (probed.ok()) {
      LOG.infof(
          "%s's node gives kvm: its successor starts with --device %s",
          who, LifecycleArgv.KVM_DEVICE);
      return true;
    }
    LOG.infof(
        "%s's node gives no kvm (%s); its successor starts without %s",
        who, brief(probed), LifecycleArgv.KVM);
    return false;
  }

  /** docker's first line, and not much of it: the reason, not its whole stderr. */
  private static String brief(RunnerDocker.Result probed) {
    String detail = probed.detail();
    String first =
        detail == null
            ? ""
            : detail.lines().map(String::strip).filter(l -> !l.isEmpty()).findFirst().orElse("");
    if (first.isEmpty()) {
      return "docker exited " + probed.exitCode();
    }
    return first.length() <= 200 ? first : first.substring(0, 200) + "…";
  }

  /**
   * The created successor, by the id {@code docker create} printed: each join in order, then the
   * start. Empty when it runs, else why not.
   */
  private Optional<String> joinAndStart(String createOutput, List<String> networks) {
    List<String> lines =
        createOutput == null
            ? List.of()
            : createOutput.lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
    String id = lines.isEmpty() ? "" : lines.getLast();
    List<List<String>> joins = new ArrayList<>();
    List<String> start;
    try {
      for (String network : networks) {
        joins.add(LifecycleArgv.joinSuccessor(docker.binary(), network, id));
      }
      start = LifecycleArgv.startSuccessor(docker.binary(), id);
    } catch (RuntimeException e) {
      return Optional.of("could not join or start its created successor: " + e.getMessage());
    }
    for (int i = 0; i < joins.size(); i++) {
      RunnerDocker.Result joined = docker.run(joins.get(i));
      if (!joined.ok()) {
        return Optional.of(
            "docker could not join its successor to " + networks.get(i) + ": " + joined.detail());
      }
    }
    RunnerDocker.Result started = docker.run(start);
    if (!started.ok()) {
      return Optional.of("docker start of its successor failed: " + started.detail());
    }
    return Optional.empty();
  }

  /** The seam's answer for this rollover; one that throws, or answers null, is none. */
  private SuccessorNetworking successorNetworking() {
    try {
      SuccessorNetworking answer = networking.get();
      return answer == null ? SuccessorNetworking.NONE : answer;
    } catch (RuntimeException e) {
      LOG.warnf(
          "%s could not decide its successor's resolvers and networks (%s); it starts it with"
              + " none",
          who, e.toString());
      return SuccessorNetworking.NONE;
    }
  }

  private void timedOut() {
    String name;
    Upgrade upgrade;
    long gen;
    synchronized (this) {
      if (successor == null) {
        return;
      }
      name = successor;
      upgrade = target;
      gen = generation;
      successor = null;
      watch = null;
    }
    RunnerDocker.Result gone = docker.run(LifecycleArgv.rm(docker.binary(), name));
    if (!gone.ok()) {
      LOG.warnf("%s could not remove its successor %s: %s", who, name, gone.detail());
    }
    retry(
        gen,
        upgrade,
        "its successor "
            + name
            + " did not take over within "
            + settings.successorTimeoutMillis() / 1000
            + "s and was removed");
  }

  /** For the suite: the version a rollover is under way to, or null. */
  synchronized String target() {
    return target == null ? null : target.version();
  }

  /** For the suite: the successor being watched, or null. */
  synchronized String successor() {
    return successor;
  }
}
