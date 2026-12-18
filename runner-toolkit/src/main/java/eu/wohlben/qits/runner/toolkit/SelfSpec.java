package eu.wohlben.qits.runner.toolkit;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the runner's own container was started with, as far as a successor inherits it — read from
 * {@code docker inspect} of itself, never from the install script's template. The container is the
 * record of what the person (or the previous rollover) actually ran, so a runner an operator started
 * with an extra variable or mount hands both on without anything here knowing about them.
 *
 * <p><b>The whole document, parsed defensively, never a {@code --format} template.</b> {@link
 * LifecycleArgv#inspectSelf} and {@link LifecycleArgv#imageConfig} run a bare {@code docker inspect} /
 * {@code docker image inspect} — the full JSON array docker always answers, one element for the one
 * id asked for — and every field below is read with docker's own capitalised spelling ({@code
 * Config.Env}, {@code HostConfig.Mounts}, …) and a default for when it is missing. That default is
 * the whole reason this class parses JSON instead of asking docker's {@code --format} to: a Go
 * template there runs over the JSON re-parsed into a generic map, and a key the container's shape
 * omits — {@code HostConfig.Mounts} is absent, not an empty array, on a container started with
 * {@code -v} binds only — is a missing map key the template refuses to render at all. Every read
 * here instead falls through {@link JsonObject#getJsonArray} / {@link JsonObject#getJsonObject},
 * which answer {@code null} for an absent key exactly as readily as for one holding JSON {@code
 * null}, so there is only ever one case to handle: empty.
 *
 * <p><b>The image's own contribution is subtracted.</b> {@code Config.Env} and {@code
 * Config.Labels} are the container's merged view: the image's {@code ENV}/{@code LABEL} lines plus
 * what {@code docker run} added. Carrying the merge would pin the <em>old</em> image's {@code PATH}
 * or {@code DOCKER_VERSION} onto the new image, so an entry exactly equal to the old image's is
 * dropped and the new image brings its own.
 *
 * <p><b>{@code HostConfig.Dns} is deliberately not read</b> (qits-2090): a successor never
 * inherits its predecessor's resolvers — they are decided afresh at each rollover ({@link
 * RunnerDomain#successorDns}) — so a node whose tunnel went away converges at the next rollover
 * instead of carrying a dead resolver forever.
 *
 * @param env what the container was given, by key
 * @param labels likewise, minus the image's
 * @param binds {@code HostConfig.Binds}: each {@code -v} as it was written
 * @param mounts {@code HostConfig.Mounts}, rendered as {@code --mount} values
 * @param restart the restart policy as {@code --restart} spells it
 * @param network {@code HostConfig.NetworkMode}
 * @param kernelLog whether {@code HostConfig.Devices} holds an entry whose {@code PathOnHost} is
 *     {@link RunnerIdentity#KERNEL_LOG} — the running container was handed the node's kernel log, so
 *     the node has one (qits-3206). Devices are otherwise not carried: this is the one a runner kind
 *     can opt into, and {@link LifecycleArgv#runSuccessor} writes it afresh.
 * @param kvm whether {@code HostConfig.Devices} holds an entry whose {@code PathOnHost} is {@link
 *     RunnerIdentity#KVM} — the running container was handed the node's kvm device, so the node has
 *     one (qits-2397). Written afresh by {@link LifecycleArgv#runSuccessor}, like {@code kernelLog}.
 */
public record SelfSpec(
    String id,
    String image,
    Map<String, String> env,
    Map<String, String> labels,
    List<String> binds,
    List<String> mounts,
    String restart,
    String network,
    boolean kernelLog,
    boolean kvm) {

  /** A container without kvm — every one before qits-2397, and every other kind's. */
  public SelfSpec(
      String id,
      String image,
      Map<String, String> env,
      Map<String, String> labels,
      List<String> binds,
      List<String> mounts,
      String restart,
      String network,
      boolean kernelLog) {
    this(id, image, env, labels, binds, mounts, restart, network, kernelLog, false);
  }

  /** A container without the kernel log — every one before qits-3206, and every other kind's. */
  public SelfSpec(
      String id,
      String image,
      Map<String, String> env,
      Map<String, String> labels,
      List<String> binds,
      List<String> mounts,
      String restart,
      String network) {
    this(id, image, env, labels, binds, mounts, restart, network, false);
  }

  /**
   * Parse {@link LifecycleArgv#inspectSelf}'s answer, subtracting {@link LifecycleArgv#imageConfig}'s.
   *
   * @throws IllegalArgumentException when either answer is not the JSON array {@code docker
   *     inspect} produces for exactly one id
   */
  public static SelfSpec parse(String containerJson, String imageJson) {
    JsonObject container = firstObject(containerJson, "docker inspect");
    JsonObject image = firstObject(imageJson, "docker image inspect");
    JsonObject containerConfig = container.getJsonObject("Config");
    JsonObject hostConfig = container.getJsonObject("HostConfig");
    JsonObject imageConfig = image.getJsonObject("Config");

    Set<String> imageEnv =
        new LinkedHashSet<>(strings(imageConfig == null ? null : imageConfig.getJsonArray("Env")));
    Map<String, String> env = new LinkedHashMap<>();
    for (String entry :
        strings(containerConfig == null ? null : containerConfig.getJsonArray("Env"))) {
      int split = entry.indexOf('=');
      if (split <= 0 || imageEnv.contains(entry)) {
        continue;
      }
      env.put(entry.substring(0, split), entry.substring(split + 1));
    }
    Map<String, String> imageLabels =
        labels(imageConfig == null ? null : imageConfig.getJsonObject("Labels"));
    Map<String, String> labels = new LinkedHashMap<>();
    for (Map.Entry<String, String> label :
        labels(containerConfig == null ? null : containerConfig.getJsonObject("Labels")).entrySet()) {
      if (!label.getValue().equals(imageLabels.get(label.getKey()))) {
        labels.put(label.getKey(), label.getValue());
      }
    }
    List<String> mounts = new ArrayList<>();
    JsonArray declared = hostConfig == null ? null : hostConfig.getJsonArray("Mounts");
    if (declared != null) {
      for (Object item : declared) {
        if (item instanceof JsonObject mount) {
          mounts.add(mount(mount));
        }
      }
    }
    Object devices = hostConfig == null ? null : hostConfig.getValue("Devices");
    return new SelfSpec(
        container.getString("Id", ""),
        container.getString("Image", ""),
        Map.copyOf(env),
        Map.copyOf(labels),
        List.copyOf(strings(hostConfig == null ? null : hostConfig.getJsonArray("Binds"))),
        List.copyOf(mounts),
        restart(hostConfig == null ? null : hostConfig.getJsonObject("RestartPolicy")),
        hostConfig == null ? "" : hostConfig.getString("NetworkMode", ""),
        hasDevice(devices, RunnerIdentity.KERNEL_LOG),
        hasDevice(devices, RunnerIdentity.KVM));
  }

  /** Whether one of {@code HostConfig.Devices} maps the host's {@code hostPath}. */
  private static boolean hasDevice(Object devices, String hostPath) {
    if (!(devices instanceof JsonArray list)) {
      return false;
    }
    for (Object item : list) {
      if (item instanceof JsonObject device && hostPath.equals(device.getValue("PathOnHost"))) {
        return true;
      }
    }
    return false;
  }

  /**
   * The image id {@link LifecycleArgv#imageConfig} should be asked about — read out of {@link
   * LifecycleArgv#inspectSelf}'s own answer before {@link #parse} needs the image's answer too, since
   * the image inspect the caller makes next depends on it.
   */
  static String imageIdOf(String containerJson) {
    return firstObject(containerJson, "docker inspect").getString("Image", "");
  }

  /**
   * The one element {@code docker inspect <id>} (or {@code docker image inspect <id>}) answers for a
   * single id, as a JSON array — never {@code null}, never more than one entry.
   */
  private static JsonObject firstObject(String json, String what) {
    JsonArray array;
    try {
      array = new JsonArray(json == null ? "" : json.strip());
    } catch (RuntimeException e) {
      throw new IllegalArgumentException(what + " did not answer JSON: " + e.getMessage());
    }
    if (array.isEmpty() || !(array.getValue(0) instanceof JsonObject object)) {
      throw new IllegalArgumentException(what + " answered no object: " + json);
    }
    return object;
  }

  /**
   * {@code --restart}'s spelling of a {@code RestartPolicy}. Docker reports "no policy" as an empty
   * name, which {@code --restart} does not accept, so it is spelled {@code no}.
   */
  private static String restart(JsonObject policy) {
    if (policy == null) {
      return "no";
    }
    String name = policy.getString("Name", "");
    if (name.isEmpty()) {
      return "no";
    }
    Integer retries = policy.getInteger("MaximumRetryCount", 0);
    return name.equals("on-failure") && retries != null && retries > 0 ? name + ":" + retries : name;
  }

  /** A {@code HostConfig.Mounts} entry as {@code --mount} takes it. */
  private static String mount(JsonObject mount) {
    StringBuilder out =
        new StringBuilder("type=")
            .append(mount.getString("Type", "volume"))
            .append(",source=")
            .append(mount.getString("Source", ""))
            .append(",target=")
            .append(mount.getString("Target", ""));
    if (mount.getBoolean("ReadOnly", false)) {
      out.append(",readonly");
    }
    return out.toString();
  }

  private static List<String> strings(JsonArray array) {
    List<String> out = new ArrayList<>();
    if (array != null) {
      for (Object item : array) {
        if (item instanceof String value) {
          out.add(value);
        }
      }
    }
    return out;
  }

  private static Map<String, String> labels(JsonObject object) {
    Map<String, String> out = new LinkedHashMap<>();
    if (object != null) {
      for (String key : object.fieldNames()) {
        Object value = object.getValue(key);
        out.put(key, value == null ? "" : String.valueOf(value));
      }
    }
    return out;
  }
}
