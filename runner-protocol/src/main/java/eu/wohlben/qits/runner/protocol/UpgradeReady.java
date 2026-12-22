package eu.wohlben.qits.runner.protocol;

/**
 * Runner → host: "I have pulled the image of the {@link Upgrade} you sent, and I am draining for it
 * now" (qits-4786). Sent only by a runner that pulls before it drains: it keeps serving while the
 * pull runs, so a pin to an image that cannot be pulled costs it no work, and this frame tells the
 * host the moment the rollover becomes real — from here on it takes no more work and starts its
 * successor once quiescent.
 *
 * <p>Additive, like {@link Quarantined}: a host whose codec has no arm for {@code "upgradeReady"}
 * drops it as an unknown type and stays connected. {@link Upgrade} itself is unchanged.
 *
 * @param version the {@link Upgrade#version()} whose image was pulled; always written, null when
 *     null.
 */
public record UpgradeReady(String version) implements LifecycleMessage {}
