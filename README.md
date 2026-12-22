# qits-runner-javalib

The platform's **pull-based runner scaffolding as a library**: what every runner that installs
itself on an outside host — a workspaces runner, `qits-projects-desk-runner-daemon` (qits-767),
later the CI runner — needs in common, written once rather than copied per kind.

- **`eu.wohlben.qits:qits-runner-protocol`** — the runner lifecycle frames (`hello`, `ack`,
  `heartbeat`, `backlog`, `reserve`, `nothing`, `upgrade`, `upgradeReady`, `retire`, `quarantined`,
  `reinstated`)
  and `RunnerCodec`, which encodes those itself and hands every other frame to the runner's own
  `DomainCodec`. No dependency, ever.
- **`eu.wohlben.qits:qits-runner-toolkit`** — the daemon around a runner's domain: register-once,
  the bearer, the control socket, slot accounting, self-update, decommission, health, housekeeping,
  the runner's own log shipping, per-runner namespacing on a shared node, and the install-script
  template a server renders. Depends on the protocol, `io.vertx:vertx-core`,
  `org.jboss.logging:jboss-logging` and `eu.wohlben.qits:qits-containers-driver`. No CDI, no
  Quarkus, no Jackson databind, no reflection: it links into a static musl native image.

- **`eu.wohlben.qits:qits-runner-toolkit-contracts`** — test scope only: the consumer pacts of the
  REST calls the toolkit makes on its embedder's behalf (qits-1163). See "Pacting the toolkit's
  calls" below.

The first two are extracted from qits-ci-runner-daemon `2026.1003.50846`, generalised behind one embedder
contract (`RunnerIdentity` + `RunnerDomain`). qits-ci-runner-daemon already depends on this library
for its health-check machinery; moving the rest of its own runner onto `RunnerDomain` is qits-772.

The third module, `runner-harness`, is never published: it is a complete runner embedding the
toolkit, with a toy domain, and its suite runs that runner's whole life against a fake host. It is
the worked example below.

## Depending on it

A **runner** pins both, in the module that builds the daemon:

    <dependency>
        <groupId>eu.wohlben.qits</groupId>
        <artifactId>qits-runner-protocol</artifactId>
        <version><!-- a released calver --></version>
    </dependency>
    <dependency>
        <groupId>eu.wohlben.qits</groupId>
        <artifactId>qits-runner-toolkit</artifactId>
        <version><!-- the same calver --></version>
    </dependency>

A **server** that renders the install script (qits-workspaces-service for qits-624) pins **both
jars too, each with a `*:*` exclusion**:

    <dependency>
        <groupId>eu.wohlben.qits</groupId>
        <artifactId>qits-runner-toolkit</artifactId>
        <version>${qits.runner.version}</version>
        <exclusions><exclusion><groupId>*</groupId><artifactId>*</artifactId></exclusion></exclusions>
    </dependency>
    <dependency>
        <groupId>eu.wohlben.qits</groupId>
        <artifactId>qits-runner-protocol</artifactId>
        <version>${qits.runner.version}</version>
        <exclusions><exclusion><groupId>*</groupId><artifactId>*</artifactId></exclusion></exclusions>
    </dependency>

The exclusion on the toolkit keeps Vert.x, the containers driver and jboss-logging out of a Quarkus
service. It also strips the protocol jar, which a server still needs: `RunnerIdentity`'s constructor
takes a `RunnerVocabulary`, and that record lives in the protocol. Pinning the toolkit alone
compiles and then fails at runtime with a `NoClassDefFoundError` the first time an identity is
built. What a server may reach is `eu.wohlben.qits.runner.toolkit.install.InstallScript` and
`RunnerIdentity`, and `InstallPackageIsDependencyFreeTest` checks that their whole class closure
refers to nothing but `java.*`, each other and the protocol.

## Pacting the toolkit's calls (a daemon, qits-1163)

The toolkit makes three REST calls for its embedder: the token mint at qits-idp (`Bearer`, POST
`tokenUrl`), the log export to qits-observability (`Telemetry`, POST
`/observability/api/otel/v1/logs`) and the register door at the embedder's own host
(`Registration`, POST `RunnerIdentity.registerPath`). A call a library makes is pacted by **the
service that embeds it**, against the toolkit version that service pins: the daemon is the
consumer, the file is `pacts/<daemon>_qits-runner-javalib_<provider>.json`, and every interaction
carries `comments.references["qits-via"] = {repository: "qits-runner-javalib", artifact:
"eu.wohlben.qits:qits-runner-toolkit", version: <toolkit version>}`. This repository writes no pact
file of its own and declares no `contracts.pacts`.

`runner-toolkit-contracts` holds what every embedder shares — the rows per feature (`TOKEN`,
`LOG_EXPORT`, `REGISTER`), drives that make each call through the REAL toolkit classes against the
pact mock server, and `RunnerToolkitPact.VIA` — on top of `eu.wohlben.qits:qits-pact-consumer`. A
daemon adds it in test scope **at the same version as `qits-runner-toolkit`** (it refuses a
classpath where they differ), plus its register host's golden masters; qits-idp's and
qits-observability's come with it:

    <dependency>
        <groupId>eu.wohlben.qits</groupId>
        <artifactId>qits-runner-toolkit-contracts</artifactId>
        <version>${qits.runner.version}</version>
        <scope>test</scope>
    </dependency>
    <dependency>
        <groupId>eu.wohlben.qits</groupId>
        <artifactId>qits-workspaces-golden-masters</artifactId>  <!-- or qits-projects-goservice-golden-masters -->
        <version><!-- a released calver --></version>
        <scope>test</scope>
    </dependency>

and declares the features its real use sends, in one test:

    // qits-workspaces-runner-daemon
    @TestFactory
    Stream<DynamicTest> theToolkitsCalls() {
      return RunnerToolkitPact.forConsumer("qits-workspaces-runner-daemon")
          .register(RunnerToolkitPact.WORKSPACES, "registerRunner", WorkspacesRunnerIdentity.IDENTITY)
          .token()
          .logExport()
          .tests();
    }

    // qits-projects-desk-runner-daemon
    @TestFactory
    Stream<DynamicTest> theToolkitsCalls() {
      return RunnerToolkitPact.forConsumer("qits-projects-desk-runner-daemon")
          .register(RunnerToolkitPact.PROJECTS, "registerDeskRunner", DeskRunnerIdentity.IDENTITY)
          .token()
          .logExport()
          .tests();
    }

`tests()` yields, as dynamic tests:

- **the guard**: the declared features are exactly those the daemon's compiled main classes
  (`target/classes`) can send — read off their constant pools. `RunnerLauncher` wires all three,
  `RunnerRuntime` registers and mints, `Registration`/`Bearer`/`Telemetry` are their own feature.
  An undeclared call fails it, and so does a declared one the daemon never makes;
- **each pact file**: `ConsumerPact.compareOrWritePactFile()` (rewrite with `-Dgolden.update=true`)
  and the references check — skipped while none of that provider's rows is recorded;
- **each row**, through its drive — skipped with `needs provider state '<state>' for <operationId>
  in <provider>` while the provider has not recorded that state. The register drive sends the
  daemon's own `RunnerIdentity.registerPath`, so a path the host does not serve fails the pact.

The pieces are public for a suite that wants them separately: `pacts()` (one `ConsumerPact` per
provider, each `.via(VIA)`), `rows()` (`ToolkitRow.run()`), `assertDeclaresWhatTheMainClassesUse(Path)`,
and the row lists `RunnerToolkitPact.tokenRows()`/`logExportRows()`/`registerRows(operationId)`.

The module's own suite runs every row through the drives under a dummy consumer, against the
published golden masters and against fixture recordings of every state, and writes nothing.

## The embedder's contract

An embedder writes four things and is handed the rest:

| The embedder writes | The toolkit gives |
|---|---|
| one `RunnerIdentity` (twelve values: kind, env prefix, label root, name prefix, image repository, default state dir, register path, service name, version, capability version, vocabulary, work-label suffix) | every label, container, volume and variable name derived from it, and the constructor belts that refuse a shared one |
| a sealed `XxxMessage extends RunnerMessage`, its `DomainCodec`, a `RunnerVocabulary` | `RunnerCodec`: the ten lifecycle frames, close 1008 `RUNNER_DELETED`, `WireMaps`, `RunnerBinaryVersion` |
| a `RunnerDomain<D>` | the `RunnerRuntime` loop and a `RunnerSession`: `send`, `taken`/`released`, `held`, `quarantined`, `driver()`, `own()`, `registry()`, `bearer()`, `stateDir()`, `nodeRecords()` |
| a `main` calling `RunnerLauncher.main` | `health`, `<prefix>PRINT_VERSION`, the decommission helper mode, settings parsed from the environment, the exit codes |

Never provided: anything on the server's side — its runner registry, socket endpoint, quarantine
state machine, entity, migrations. Each service keeps its own.

### The worked example: the harness runner

`runner-harness/src/main/java/eu/wohlben/qits/runner/harness/` is a whole runner in five classes,
and exactly the shape a workspaces runner or `qits-projects-desk-runner-daemon` fills in.

**1. The identity** (`HarnessIdentity`). In a real runner these are constants in its own protocol
jar, so the daemon and its server build the same value:

    public static final String VERSION =
        RunnerBinaryVersion.read(HarnessIdentity.class, "harness-binary.properties");

    public static final RunnerIdentity IDENTITY =
        new RunnerIdentity(
            "harness",                                // kind
            "QITS_HARNESS_RUNNER_",                   // env prefix
            "qits.harness.runner",                    // label root
            "qits-harness-runner",                    // name prefix
            "qits/qits-harness-runner",               // image repository
            "/var/lib/qits-harness-runner",           // default state dir
            "/harness/api/runners/{id}/register",     // register door
            "qits-harness-runner",                    // telemetry service name
            VERSION,                                  // the image tag
            1,                                        // capability version
            new RunnerVocabulary("heldItems", "adoptedItems"),
            "item");                                  // work-label suffix

The version is a `${project.version}`-filtered resource read through `RunnerBinaryVersion`, which
refuses a missing or unfiltered value: the jar's version is the image tag, so a server's pin of the
protocol jar is the pin of the image it hands out.

The constructor refuses a label root at or under `qits.containers` (the namespace of the retired
qits-containers-service, whose volume collection took volumes by it; no live embedder uses it) and a name prefix starting with `qits-containers` or
`qits-buildkitd` (another tenant of the node owns those). A new kind also joins
`KnownRunnerNamespaces` in the commit that introduces it; a test refuses any root that is a prefix
of another.

**2. The frames** (`HarnessMessage`, `HarnessCodec`). A sealed set of its own, extending the
base's non-sealed `RunnerMessage` — a `permits` list cannot span artifacts, so the codec is handed
in, not inherited:

    public sealed interface HarnessMessage extends RunnerMessage
        permits Take, Started, Release, Released { … }
    // host → runner: take{itemId, image}, release{itemId}
    // runner → host: started{itemId, containerId}, released{itemId}

The codec reads every field through `WireMaps`, so a domain frame tolerates what a lifecycle frame
does, and throws on a missing field; `RunnerCodec` reports that as `MALFORMED`. A domain `type`
equal to a lifecycle type is refused when the `RunnerCodec` is built. `take` and `released` exist in
more than one runner with different payloads; that is fine, because each socket has exactly one
domain codec.

**3. The domain** (`HarnessDomain implements RunnerDomain<HarnessMessage>`), built from the parsed
`RunnerSettings` (its constructor is the factory `RunnerLauncher` calls):

- `onMessage(take)`: `session.taken(itemId)`, then `session.registry().pull(image)` — a pull under
  the runner's own client pair in a throwaway `docker --config`, never the host's docker config —
  then `session.driver().run(spec, identity.nodeName(itemId, "item"), session.own().labels(itemId),
  …)`, then `session.send(new Started(…))`. The labels go in the driver's own-namespace `labels`
  argument, never `ContainerSpec.extraLabels`: the work-item key sits inside `<labelRoot>.`, and the
  driver refuses an extra label there. The derived name must also pass the driver's own
  container-name rule (a DNS label), so the harness refuses an item id that cannot name a container
  before it takes the slot.
- `onMessage(release)`: remove that container, `session.released(itemId)`, answer `released`.
- `quiescent()`: no take or release half done. This is the domain's call, and the important one: CI
  answers "no held run"; a runner whose containers outlive its process answers "no operation in
  flight", because draining until it holds nothing would never finish.
- `onSessionStart(session, carried)`: `session.own().reconcile(Set.copyOf(carried))` — the keep set
  is the domain's decision (CI: the carried runs; workspaces: the server's desired list). The toolkit
  never sweeps a workload the domain has not released.
- `onDropped(items)`: the carried items the host's `Ack` did not adopt; their containers are the
  domain's to remove.
- `onDecommission(session)`: stop the held items' containers; the helper removes them afterwards.
- `housekeeping()`: one `HousekeepingPass` (it keeps the scratch volume on the node). A pass may
  touch only what carries the runner's labels or names; never `system prune`, `image prune -a`,
  `volume prune` or `container prune`.
- `successorDns()` (not overridden; default none): the resolvers a successor is started with,
  asked at each rollover — see "Rendering the install script" below.
- `successorNetworking()` (not overridden; default `successorDns()` and no network): the resolvers
  and the networks a successor is started with, in one answer per rollover (qits-2775).
- `teardown()`: one `TeardownItem` — `VOLUME qits-harness-runner-scratch-<id8>`. It carries no
  runner label, so only the item reaches it at decommission. An item whose name does not start with
  `<namePrefix>-` is refused, which is what makes "remove the node's buildkitd" impossible to write
  for a runner that does not own it.

**4. The entry** (`HarnessMain`):

    public static void main(String[] args) {
      Vertx vertx = Vertx.vertx();
      int code;
      try {
        code = RunnerLauncher.main(HarnessIdentity.IDENTITY, HarnessDomain::new, vertx, args);
      } finally {
        vertx.close();
      }
      System.exit(code);
    }

A Quarkus command-mode embedder makes the same call from its one `@QuarkusMain` with the managed
`Vertx`.

**5. The suite** (`HarnessRunnerTest`) uses only the toolkit's public API and its
`eu.wohlben.qits.runner.toolkit.testing` package, which ships in the main jar so an embedder's
suite gets the same fixtures:

- `FakeRunnerHost(vertx, identity, codec)` — a real in-JVM Vert.x server with the identity's
  register door, the token endpoint (it answers 401 to any `Authorization` header, as the live edge
  does), the control socket and the log collector, each scriptable (`script`, `send`, `await`,
  `closeSocket`, `tokenStatus`, …).
- `FakeDocker(dir)` — a shell script the production process seam forks as docker. It records every
  argv, answers from files (`answer`, `answerFor`, `hang`, `holdOpen`) or from a small state model
  of labelled containers and volumes (`containers()`, `volumes()`), and gives two tenants of one
  node a binary each (`binaryFor`, `callsBy`). An attached `run --rm` answers under a key of its
  own, `run-rm`, so a probe is scripted apart from the `run -d` of the same image, and leaves no
  container in the model; `holdOpen` keeps a scripted stream such as `docker events` open after its
  lines.
- `new RunnerRuntime<>(vertx, identity, settings, domain, host, Telemetry.off(),
  new RunnerRuntime.NodeOptions(Optional.of(selfId), selfUpdateSettings, decommissionSettings,
  housekeepingSettings, clock))` — the runtime with a container the suite names and the node's
  clocks shrunk; `RunnerSettings.withTiming` shrinks the socket's. Production uses
  `NodeOptions.defaults`, through `RunnerLauncher`.

Its ten cases are the whole life: register-once and a new token, client_secret_post, `Hello`/`Ack`,
backlog/reserve/take/release, a lost socket and adoption, an upgrade waiting on quiescence, a
deleted `Retire` and the helper's removal order, 1008 `RUNNER_DELETED`, the `invalid_client`
streak that stops the runner and removes nothing, `health`, and the version probe. A copy of it is
the right start for a new runner's suite.

### The order the runtime calls the domain

Per session: `onSessionStart(session, carried)` (off the event loop, before the `Hello`);
`capabilities(host)` and `helloExtensions()` go out in the `Hello`; at the `Ack`, the toolkit
settles the carried items, `onDropped(notAdopted)`, then counts the slots and calls `onAck`; every
domain frame to `onMessage`, on a cached worker pool — each only after the newest `Ack`'s
`onDropped` and `onAck` have returned (qits-2513), and unordered among themselves;
`onSessionLost()` when the socket drops (held items become carried). On an `Upgrade`: drain, pull,
digest check, poll `quiescent()`, start the successor, and leave on its `Retire{SUPERSEDED}`. On `Retire{DELETED}` or a 1008 `RUNNER_DELETED`
close — the platform's two explicit words — `onDecommission(session)` once, then `client.json` is
deleted, the restart policy taken away, the helper started, exit 0. A believed `invalid_client`
streak is **not** one of them (qits-1592): a revoked credential is not a deletion, so the runner
drains, takes its restart policy away and exits 0 like a superseded retire, and removes nothing —
no `onDecommission`, no helper, no container, no volume, not `client.json`; the domain is
not called. Purging such a runner takes an explicit `Retire{DELETED}`.

### Environment, health and exit codes

Every variable is `<envPrefix><NAME>`: `URL`, `ID` (both required), `REGISTRATION_TOKEN` (needed
until there is a `client.json`, and again to rotate it), `STATE_DIR`, `SLOTS`, `DOCKER_BINARY`,
`DOCKER_TIMEOUT` (120s default; every docker call but a pull), `PULL_TIMEOUT` (1800s default; a
pull's own wider budget — a cold pull of a large image routinely outlives `DOCKER_TIMEOUT` without
docker itself being stuck), `ROLLOVER_TIMEOUT`, `SELF_UPDATE`, `TELEMETRY_URL`; `PRINT_VERSION=1`
prints the version and exits 0; `DECOMMISSION=<id>` (with `DECOMMISSION_VOLUME` and
`DECOMMISSION_TEARDOWN`) is helper mode. `<binary> health` exits 0 while the heartbeat file is
younger than 60 s and 1 before the first `Ack`. Exit codes: 0 done, 2 misconfigured, 3 registration
unreachable, 4 capability mismatch, 5 registration refused, 6 state unusable.

## Health checks

A host asks a runner for a health check and the runner answers with every named check's outcome.
The machinery is lifted from qits-workspaces-runner-daemon so every runner kind shares it — the CI
runner included, which is not on `RunnerRuntime` yet. It lives in two packages:

- `eu.wohlben.qits.runner.protocol.health` — `CheckResult(name, ok, detail, data)`,
  `HealthReport(ok, detail, requestId, checks)` and `HealthWire`: the `Type`/`Field` constants and
  `encodeCheck(requestId)`, `encodeChecked(report)`, `decodeCheck(map)`, `decodeChecked(map)`. The
  wire is byte-identical to the workspaces codec's: `type` first, then the fields;
  `requestId` and `checks` are left off when absent.
- `eu.wohlben.qits.runner.toolkit.health` — `RunnerHealthCheck` (`name()`, an optional
  `deadline()`, `run(HealthContext)`), the `HealthChecks` registry, `HealthContext`, `SessionFacts`
  and `DefaultHealthChecks`.

`HealthChecks` runs every check in registration order, each on its own thread under its own
deadline (or the registry's default). A check that throws, hangs or answers nothing fails by
itself, and every other check is still run and reported. Names are unique.
`HealthChecks.answer(requestId, outcomes)` is ok only when every check is. Its detail reads `all N
checks passed`, or else `<name>: <detail>` for each failure, joined with `; `.

**The defaults**, each a factory so an embedder puts it where its own wire order needs it:

| Check | Data | Ok when |
|---|---|---|
| `DefaultHealthChecks.docker()` | `{serverVersion}` | `docker version` answers a server version |
| `DefaultHealthChecks.nodeInventory(identity, runnerId, runnerVersion, absent)` | `{containers, volumes, runnerContainer}` | every listing and inspect of the runner's own labelled objects was answered |
| `DefaultHealthChecks.session()` | `{connected, connectedSince, slots, held}` | connected |

All three are read-only. `absent` is docker's wording for an object that went between the listing
and its inspect. Pass null for `DefaultHealthChecks::dockerSaysAbsent`.
`HealthChecks.withDefaults(defaultDeadline, new NodeFacts(identity, runnerId, version))` registers
the three in that order, for an embedder that has no order of its own to keep. The workspaces
runner does have one (docker, workspaceImage, selfTest, nodeInventory, login, session,
workspaceMemory), so it registers each check where it belongs.

**The context.** A check reads `ctx.docker()` (a `DockerCommand`), `ctx.session()` and
`ctx.lookup(Type.class)`. You build it in one of two ways:

- `HealthContext.of(dockerCommand, factsSupplier, Map.of(Type.class, service, …))`, for any
  embedder. A docker client that is not a `RunnerDocker` adapts with
  `DockerCommand.of(binary, deadline, (argv, d) -> …)`.
- `HealthContext.of(session, runnerDocker, factsSupplier)`, for an embedder on `RunnerRuntime`.
  `held` then comes from the session's slot ledger, and `lookup(RunnerSession.class)` returns the
  session.

**Adding a check.** Plainly:

    checks.register(RunnerHealthCheck.named("scratch", null, ctx -> Result.ok("…", Map.of(…))));

In a Quarkus embedder the checks can be ArC beans that the entry point collects:

    @Singleton class ScratchCheck implements RunnerHealthCheck { … }

    @Inject @All List<RunnerHealthCheck> extra;   // in Main
    checks.registerAll(extra);

ArC resolves `@All` at build time, so the native image needs no reflection for it. The toolkit
itself stays free of CDI. `runner-harness`'s `HarnessHealthChecksTest` is the worked example.

**`healthCheck`/`healthChecked` stay domain frames.** They are not lifecycle frames, for two
reasons. qits-projects-desk-runner-daemon already uses both type strings with a different payload.
And a record shipped here cannot appear in an embedder's sealed `permits` list. So each embedder
keeps its own thin frame records and has its `DomainCodec` arms delegate to `HealthWire`:

    case HealthChecked m -> HealthWire.encodeChecked(new HealthReport(m.ok(), m.detail(), m.requestId(), m.checks()));
    case Type.HEALTH_CHECKED -> fromReport(HealthWire.decodeChecked(map));

## Derived names

For runner id `<id>`, `<id8>` its first eight characters. Nothing else exists: the toolkit lists
and removes only by an exact `label=` filter or a name it derived, never by `name=` (docker matches
that as a substring).

| What | Derived as | Harness | Workspaces (qits-624) | CI (qits-772, today's spelling) | qits-system-runner (qits-1524) |
|---|---|---|---|---|---|
| ownership label (workloads, volumes) | `<labelRoot>=<id>` | `qits.harness.runner` | `qits.workspaces.runner` | `qits.ci.runner` | `qits.system.runner` |
| work-item label | `<labelRoot>.<workLabelSuffix>=<work id>` | `qits.harness.runner.item` | `qits.workspaces.runner.workspace` | `qits.ci.runner.run` | `qits.system.runner.lease` |
| runner process label | `<labelRoot>.process=<id>` | `qits.harness.runner.process` | `qits.workspaces.runner.process` | `qits.ci.runner.process` | `qits.system.runner.process` |
| version label | `<labelRoot>.version=<v>` | `qits.harness.runner.version` | `qits.workspaces.runner.version` | `qits.ci.runner.version` | `qits.system.runner.version` |
| helper label | `<labelRoot>.decommission=<id>` | `qits.harness.runner.decommission` | `qits.workspaces.runner.decommission` | `qits.ci.runner.decommission` | `qits.system.runner.decommission` |
| self-update capability label | `<labelRoot>.self-update` | `qits.harness.runner.self-update` | `qits.workspaces.runner.self-update` | `qits.ci.runner.self-update` | `qits.system.runner.self-update` |
| driver label namespace | `<labelRoot>.` | `qits.harness.runner.` | `qits.workspaces.runner.` | `qits.ci.runner.` | `qits.system.runner.` |
| runner container | `<namePrefix>-<id8>-<version>` | `qits-harness-runner-<id8>-<v>` | `qits-workspaces-runner-<id8>-<v>` | `qits-ci-runner-<id8>-<v>` | `qits-system-runner-<id8>-<v>` |
| helper container | `<namePrefix>-<id8>-decommission` | `qits-harness-runner-<id8>-decommission` | `qits-workspaces-runner-<id8>-decommission` | `qits-ci-runner-<id8>-decommission` | `qits-system-runner-<id8>-decommission` |
| state volume | `<namePrefix>-state-<id8>` | `qits-harness-runner-state-<id8>` | `qits-workspaces-runner-state-<id8>` | `qits-ci-runner-state-<id8>` | `qits-system-runner-state-<id8>` |
| a per-node volume (`nodeVolume(id, purpose)`) | `<namePrefix>-<purpose>-<id8>` | `qits-harness-runner-scratch-<id8>` | `qits-workspaces-runner-dot-claude-<id8>` | — | `qits-system-runner-dot-claude-<id8>` |
| any other named resource (`nodeName(id, purpose)`) | `<namePrefix>-<purpose>-<id8>` | `qits-harness-runner-item-<item8>` | — | its builder, if qits-772 renames it | its builder, `qits-system-runner-buildkitd-<id8>` |
| environment | `<envPrefix><NAME>` | `QITS_HARNESS_RUNNER_URL`, … | `QITS_WORKSPACES_RUNNER_URL`, … | `QITS_CI_RUNNER_URL`, … | `QITS_SYSTEM_RUNNER_URL`, … |
| state dir in the container | `defaultStateDir` | `/var/lib/qits-harness-runner` | `/var/lib/qits-workspaces-runner` | `/var/lib/qits-ci-runner` | `/var/lib/qits-system-runner` |
| image | `<registry>/<imageRepository>:<version>` | `qits/qits-harness-runner` | `qits/qits-workspaces-runner` | `qits/qits-ci-runner` | `qits/qits-system-runner` |
| log bucket | `_service/<serviceName>` | `_service/qits-harness-runner` | `_service/qits-workspaces-runner` | `_service/qits-ci-runner` | `_service/qits-system-runner` |

Node-wide commands are limited to `image prune -f` (dangling only) and `image rm` without `-f`,
both safe beside a neighbour because docker refuses to remove an image a container still uses.

CI's builder volume is already spelled `qits-ci-runner-buildkitd-state` (`BuildPlane.STATE_VOLUME`),
with the prefix. `qits-buildkitd-state`, without it, belongs to qits-containers' own platform
builder — a different volume the CI runner never touches.

## Node records (qits-3206)

The runner's own log goes to `_service/<serviceName>` (`Telemetry`). A domain that reports on its
node — the system runner's docker events and kernel OOM/segfault lines — ships those to a bucket of
their own through the session:

    NodeRecords target =
        session.nodeRecords("qits-target-" + targetId, Map.of("qits.target.id", targetId));
    target.ship(new NodeRecord(epochNanos, NodeRecord.Level.WARN, "oom-kill …", attributes));

The OTLP resource is `service.name=<serviceName>`, `service.version` (the runner's version),
`host.arch`, `os.type`, then the caller's entries; a record's `attributes` follow it as record
attributes, in order. A service name is `[a-z0-9][a-z0-9-]{0,99}`, never the runner's own, and the
resource may not set one of the four keys above. The same name answers the same shipper. It posts
to the runner's telemetry URL with the runner's bearer, and the log's rules hold: `ship` never
blocks or throws, the queue is bounded and drops its oldest (the count is shipped as one WARN
record), one request is in flight, a failed batch is dropped, and the runner log says once when
"node record(s)" of that service name stop shipping and once when they recover. Records shipped
before the runner has a bearer wait for it; the runtime flushes every shipper when it stops. With
telemetry off the shipper drops everything.

`NodeRecord.Level` is `INFO` or `WARN` and nothing else: qits-observability files every ERROR
record as an error issue, and what the node did is not a fault of the runner's.

## Rendering the install script (a server)

A runner is installed by one pasted line: it downloads a script the server renders and pipes it
into `sudo env <prefix>URL=… <prefix>ID=… <prefix>REGISTRATION_TOKEN=… <prefix>SLOTS=… sh`. The
template ships in the toolkit (`install/runner-install.sh.tmpl`); the server owns the door
(`GET <service>/api/runners/install.sh`), its roles, its addresses and its version pin:

    InstallScript.requireCarriable(token);                       // straight after minting it
    String script = InstallScript.script(
        WorkspacesRunnerIdentity.IDENTITY,                       // the runner protocol jar's
        new InstallScript.InstallPage("the Workspaces UI's Runners page", List.of()),
        registryHost);                                           // registry.qits.<domain>
    String line = InstallScript.line(
        WorkspacesRunnerIdentity.IDENTITY, serviceBase, "/workspaces/api/runners/install.sh",
        runnerId, token, slots);

The script logs in with the token in a throwaway docker config, pulls, removes the containers
labelled `<labelRoot>.process=<id>`, keeps the state volume but deletes `client.json` from it (the
rotation path), and starts the runner on the default bridge — never `qits-net`. Its `docker run`
and the toolkit's successor argv (`LifecycleArgv.runSuccessor`) are one contract, asserted together
by `InstallScriptContractTest`, so they cannot drift.

**The host cgroup bind is a kind's opt-in** (qits-1818). A runner whose roots are listed in
`KnownRunnerNamespaces.HOST_CGROUP_READERS` (`RunnerIdentity.readsHostCgroup()`) — today only
`SYSTEM`, the target runner — also gets `-v /sys/fs/cgroup:/qits/host-cgroup:ro`
(`LifecycleArgv.HOST_CGROUP_BIND`) after the state volume: under docker's private cgroup namespace
its own `/sys/fs/cgroup` is only its own cgroup, and qits-system-runner-daemon reads the node's and
each lease container's `memory.events`/`memory.peak` under `LifecycleArgv.HOST_CGROUP` to report
OOM kills. The install script renders it for that kind only (every other kind's script is byte for
byte what it was), and `runSuccessor` adds it when the predecessor's binds and mounts have nothing
at `/qits/host-cgroup`, so a target installed earlier gains it at its next self-update without a
reinstall. The decommission helper never gets it: it needs the socket only.

**The kernel log is a kind's opt-in too, and the host's** (qits-3206). A runner whose roots are
listed in `KnownRunnerNamespaces.KERNEL_LOG_READERS` (`RunnerIdentity.readsKernelLog()`) — today
only `SYSTEM` — reads `/dev/kmsg`, which takes `--device /dev/kmsg:/dev/kmsg:r --cap-add SYSLOG`
(`LifecycleArgv.KERNEL_LOG_DEVICE`, `KERNEL_LOG_CAPABILITY`), right after the cgroup bind. Unlike the
bind these depend on the node: `docker run --device /dev/kmsg` fails outright where the device does
not exist (an LXC node, often), and a runner start must never fail on it. So the install script adds
the two flags only when `[ -c /dev/kmsg ]` on the host it runs on, and `runSuccessor` adds them when
the running container has the device (`SelfSpec.kernelLog()`, read off `HostConfig.Devices`) or a
probe just said the node can give it. The probe runs once per rollover attempt, after the pull, only
for an opted-in kind whose container lacks the device: `docker run --rm --network none` with the two
flags and `<envPrefix>PRINT_VERSION=true` on the successor's image (`LifecycleArgv.kernelLogProbe`,
the toolkit's one `--rm`). Exit 0 gives the successor the flags; anything else — a refusal, the
docker deadline, no docker — starts it without them and says why in one INFO line. Every other
kind's script and argv are byte for byte what they were.

**So is the node's kvm device** (qits-2397). A runner whose roots are listed in
`KnownRunnerNamespaces.KVM_USERS` (`RunnerIdentity.usesKvm()`) — today only `SYSTEM`, which probes
`/dev/kvm` inside its own container and hands it on to the leases that require it — gets `--device
/dev/kvm` (`LifecycleArgv.KVM_DEVICE`) right after the kernel-log flags, on exactly the kernel log's
terms: the install script adds it only when `[ -c /dev/kvm ]` on the host, and `runSuccessor` adds it
when the running container has it (`SelfSpec.kvm()`) or a `LifecycleArgv.kvmProbe` of the pulled
image (the kernel-log probe with `--device /dev/kvm` in place of its two flags) exits 0. The probe
asks the node's docker, not the container's `/dev`, because a runner sees `/dev/kvm` only when its
own container was given it. No `--group-add` goes with it: the runner's process is root in its
container (the image sets no `USER`; neither the script nor a successor passes `--user`); the
non-root user of a lease is the runner's to add to the device's group.

The rollover: an installed system runner gains kvm at the **second** release after its embedder
takes this version — the first release is the one whose runner carries the new `SelfUpdate` and runs
the probe, so it is that runner's successor that starts with the device — or at once on a reinstall
with a script rendered from this version.

**The successor's resolvers are decided, never inherited** (qits-2090). `SelfSpec` does not read
`HostConfig.Dns`; instead `runSuccessor` writes one `--dns <ip>` per entry of the list the runner
decides at that rollover, in order, right after `--restart` and the optional `--network`. The list
comes from the domain's `RunnerDomain.successorDns()` (default: none), asked afresh each time a
successor's argv is built — the `Supplier<List<String>>` the `SelfUpdate` constructor takes. Each
entry must be an IP literal (`ContainersIdentifiers.requireDnsServer`); anything else fails that
attempt like any other underivable parameter. An answer that throws is logged and read as none, so
a rollover never fails on it. With no resolvers the argv is byte for byte what it was, which is
what `InstallScriptContractTest` pins; a node whose tunnel went away converges at its next
rollover.

**A successor can join networks too** (qits-2775). `RunnerDomain.successorNetworking()` answers
the resolvers and the networks together — the `Supplier<SuccessorNetworking>` the `SelfUpdate`
constructor takes; its default is `successorDns()` and no network. With no network the successor is
the `docker run -d` above, byte for byte. With networks it is `createSuccessor` (the same argv, `run
-d` made `create`), one `docker network connect <network> <id>` per network in order, by the id the
create printed, then `docker start <id>`: the joins land before its process runs, so it only ever
sees docker's embedded DNS. A join or start that fails removes the successor, which never ran, and
the attempt is retried. The successor's own network stays the one it had (on the default bridge,
none is written), so a joined network is never carried: the next rollover asks again.

**One rollover, one chain; a pin put back calls it off** (qits-4786). A failed pull or start is
retried by exactly one scheduled attempt at a time — a freed slot or a closed socket during the
backoff does not pull again early. An `Upgrade` to another version replaces the pending one (its
retry cancelled, its backoff reset). An `Upgrade` naming the runner's own version while a rollover
has not started its successor yet calls it off: the retry is cancelled, nothing in flight for it
acts any more, the log says `the rollover to X was called off: the pin is back at Y`, and a ledger
drained for it serves again (`SlotLedger.serve()`). Once the successor is starting it is too late,
and the rollover goes on.

**Pulling before draining is opt-in** (qits-4786). By default the ledger drains the moment the
`Upgrade` arrives, as it always has. A domain that overrides `RunnerDomain.pullsBeforeDrain()` to
answer true keeps serving while the image is pulled — a failed pull leaves it serving and is
retried — and once a pull succeeded the toolkit calls `RunnerDomain.onUpgradeReady(version,
session)`, then drains, then waits for quiescence and starts the successor. That hook is where a
runner tells the host, with `session.send(new UpgradeReady(version))` — the runner→host frame
`{"type":"upgradeReady","version":"…"}`, its version always written.

## Rules for changing the protocol

**The frozen frames.** `Upgrade{version, image, sha256}` and `Retire{reason, kind}` are what every
installed runner of every kind, at any age, must still read: they are how a host replaces or
removes a runner it can no longer otherwise talk to. A change to either is additive only — a new
optional field, never a renamed or retyped one, and never a capability bump. `Hello.runnerVersion`
is frozen for the same reason: it is how a host recognises a runner it must upgrade. A capability
bump is each runner's own `RunnerIdentity.capabilityVersion`, never a base constant.

**Adding a lifecycle frame or field:**

1. A record in `runner-protocol`, added to `LifecycleMessage`'s `permits` list.
2. `RunnerWire.Type`/`Field` constants — never a bare string at a call site.
3. Encode and decode arms in `RunnerCodec`, and the round-trip list in `RunnerCodecTest` (the
   "every permitted subclass is covered" test fails until all of them exist).
4. A frame CI also speaks keeps CI's byte-identical spelling and key order:
   `CiWireCompatibilityTest` encodes through this codec and compares, key order and null-valued
   keys included, against `ci-runner-wire-2026.1003.50846.json` — what CI's own codec wrote at that
   release, recorded once (qits-4194) so the build no longer links CI's jar.
5. Handle it in `RunnerRuntime` (lifecycle frames never reach `RunnerDomain.onMessage`).
6. Release this repository, then bump the dependency in each embedder and handle the new case
   there.

**qits-772 depends on two tests.** Moving qits-ci-runner-daemon onto this library is safe only
while `CiWireCompatibilityTest` (runner-protocol: the base frames are byte-identical to CI's) and
`RunnerIdentityTest.theCiShapedIdentityDerivesTodaysCiSpellingsExactly` (runner-toolkit: a CI-shaped
identity derives every label, name and variable today's CI runner uses) stay green. Neither may be
weakened or deleted to make a change pass; a red one means installed CI runners would stop being
recognised by their own host or would lose track of their own containers.

## Building

    flock /tmp/qits-maven.lock ./mvnw -B -ntp -s .qits-maven-settings.xml verify

A clone alone builds green: no docker, no network beyond the maven mirror, no credentials. The
release request's QA gate (`maven-library`) runs the same `verify`, every module's suite included.
See `AGENTS.md` for the working rules.
