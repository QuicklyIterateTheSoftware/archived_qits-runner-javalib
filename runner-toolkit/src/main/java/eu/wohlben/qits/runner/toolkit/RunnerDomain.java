package eu.wohlben.qits.runner.toolkit;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.runner.protocol.DomainCodec;
import eu.wohlben.qits.runner.protocol.RunnerCapabilities;
import eu.wohlben.qits.runner.protocol.RunnerMessage;
import java.util.List;
import java.util.Map;

/**
 * <b>What a runner is for</b> — the one interface an embedder implements. The toolkit owns the loop
 * ({@link RunnerRuntime}): registration, the bearer, the socket, the lifecycle frames, slots,
 * health. The domain owns its own frames and its own containers, and answers the two questions only
 * it can: whether it is quiescent enough to hand over to a successor, and what survives a session
 * start.
 *
 * <p>The order the runtime calls these in, per session: {@link #onSessionStart}, then {@link
 * #capabilities} and {@link #helloExtensions} go out in the {@code Hello}; at the {@code Ack},
 * {@link #onDropped} (for the carried items the host did not adopt), then {@link #onAck}; every
 * domain frame to {@link #onMessage}, each only once the newest {@code Ack}'s {@link #onDropped}
 * and {@link #onAck} have returned (qits-2513); and {@link #onSessionLost} when the socket drops.
 * {@link #onDecommission} once, when the runner learns it was deleted.
 *
 * @param <D> the runner's own sealed message set
 */
public interface RunnerDomain<D extends RunnerMessage> {

  /** The runner's own frames' codec; the toolkit wraps it in a {@code RunnerCodec}. */
  DomainCodec<D> codec();

  /**
   * What this host can do, as the registration and every {@code Hello} say it. {@code host} is the
   * toolkit's view; the domain adds its labels and extensions. The toolkit adds {@code
   * <labelRoot>.self-update=false} itself when self-update is off.
   */
  RunnerCapabilities capabilities(HostFacts host);

  /** The domain's own {@code Hello} keys, written after the lifecycle keys in their order. */
  default Map<String, Object> helloExtensions() {
    return Map.of();
  }

  /**
   * A session is starting: called before the {@code Hello}, off the event loop, with the work items
   * carried across a lost socket (empty on a first connection). The place to reconcile the domain's
   * own containers; nothing the domain has not released is ever swept by the toolkit.
   */
  void onSessionStart(RunnerSession session, List<String> carried);

  /**
   * The host's {@code Ack}, after the toolkit's own handling of it and after {@link #onDropped}.
   * Off the event loop. No domain frame of the connection that arrived after this {@code Ack}
   * reaches {@link #onMessage} until this has returned or thrown (qits-2513), so the state it
   * settles is settled before the host's first frame of the session is answered. A re-sent {@code
   * Ack} holds the frames behind it the same way.
   */
  void onAck(Ack ack, RunnerSession session);

  /**
   * Carried items the host did not adopt: their slots are already freed, and their containers are
   * the domain's to remove. The session reserves nothing until this returns.
   */
  default void onDropped(List<String> workIds, RunnerSession session) {}

  /**
   * Every domain frame, on a worker thread of a cached pool. A connection's domain frames are
   * delivered only after the newest {@code Ack}'s {@link #onDropped} and {@link #onAck} have
   * returned (qits-2513): a frame the host sends right behind its {@code Ack} waits for them. Among
   * themselves frames stay concurrent and unordered — two can run at once, and the second sent can
   * run first — because an answer is a blocking docker call and serializing them would queue every
   * answer behind the slowest.
   */
  void onMessage(D message, RunnerSession session);

  /**
   * May the runner hand over to a successor NOW? CI answers "no held run"; a runner whose
   * containers outlive it answers "no operation in flight", because draining until it holds nothing
   * would never finish.
   */
  boolean quiescent();

  /** This runner was deleted: stop and remove the domain's own work before the helper runs. */
  void onDecommission(RunnerSession session);

  /**
   * Extra named resources the decommission helper removes, beyond what carries this runner's
   * labels. Each name must start with the identity's {@code <namePrefix>-}, or it is refused.
   */
  default List<TeardownItem> teardown() {
    return List.of();
  }

  /**
   * The domain's own garbage collection, run by the toolkit's housekeeping after its built-in
   * passes: after the first {@code Ack}, then every six hours. See {@link HousekeepingPass} for
   * what a pass may and may not do on a shared node.
   */
  default List<HousekeepingPass> housekeeping() {
    return List.of();
  }

  /**
   * The resolvers this runner's successor is started with — one {@code --dns} each, in order
   * ({@link LifecycleArgv#runSuccessor}). Asked afresh each time a successor's {@code docker run}
   * is built, so the answer may follow the node's state at that rollover (qits-2090): a resolver
   * that only exists while a tunnel is up is answered only while it is. Each entry must be an IP
   * literal, v4 or v6; anything else fails that attempt, which is retried as every other failed
   * start is. The default, and an answer that throws, is none: a successor never inherits its
   * predecessor's resolvers ({@link SelfSpec}). Off the event loop, on the self-update thread.
   */
  default List<String> successorDns() {
    return List.of();
  }

  /**
   * The resolvers and the networks this runner's successor is started with (qits-2775): what
   * {@code SelfUpdate} asks, afresh at each rollover, in place of {@link #successorDns}. Override it
   * to join the successor to a network as well, decided with its resolvers in one answer. The
   * default is {@link #successorDns} and no network, so a domain that overrides only that one
   * starts its successor exactly as before. An answer that throws is none. Off the event loop, on
   * the self-update thread.
   */
  default SuccessorNetworking successorNetworking() {
    return SuccessorNetworking.resolvers(successorDns());
  }

  /**
   * Whether this runner pulls an {@code Upgrade}'s image <em>before</em> it drains (qits-4786).
   * False, the default, is the runner as it always was: the {@code Upgrade} drains it at once, and
   * the pull follows. True keeps it serving while it pulls, so a pin to an image that cannot be
   * pulled costs it no work and a failed pull is only retried; once a pull succeeded, {@link
   * #onUpgradeReady} is called and the runner drains, then starts its successor when quiescent.
   * Asked once, when the runtime is built.
   */
  default boolean pullsBeforeDrain() {
    return false;
  }

  /**
   * A runner that {@link #pullsBeforeDrain} has pulled the image of the {@code Upgrade} to {@code
   * version}, and drains as soon as this returns — the moment to tell the host, with {@code
   * session.send(new UpgradeReady(version))}. Once per rollover target, off the event loop, on the
   * self-update thread; one that throws is logged and the drain goes ahead. Never called when
   * {@link #pullsBeforeDrain} is false.
   */
  default void onUpgradeReady(String version, RunnerSession session) {}

  /** The socket dropped: held items are carried, slots and backlog are zero until the next Ack. */
  default void onSessionLost() {}
}
