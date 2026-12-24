package dev.ryvn.kait.tools.code

import dev.ryvn.kait.KaitConfigurationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal const val LABEL = "dev.ryvn.kait.code"
internal const val DEADLINE_LABEL = "$LABEL.deadline"
private const val USER = "65534:65534"
/** Open files, core files, and bytes in the message queues that `--ipc none` leaves: each a soft and a hard limit. */
private val ULIMITS = mapOf("nofile" to 256L, "core" to 0L, "msgqueue" to 0L)

private const val TMP_OPTIONS = "rw,noexec,nosuid,nodev,size=16m"

/**
 * Unpacks the program, runs it for at most `$1` seconds, and sends back its exit code, its output and `/work/out`.
 * `.kait/full` becomes 1 when four kilobytes no longer fit after the program. Both flags are written before it and changed
 * in place, which needs no space.
 */
internal val WRAPPER = """
    cd /work && mkdir in out .kait && printf 000 >.kait/exit && printf 0 >.kait/full && tar -xf - || exit 1
    timeout -s KILL "${'$'}1" python3 main.py >.kait/stdout 2>.kait/stderr </dev/null
    printf %03d "${'$'}?" 1<>.kait/exit
    printf %04096d 0 2>/dev/null >.kait/probe; [ -s .kait/probe ] || printf 1 1<>.kait/full
    rm -f .kait/probe
    tar -cf - .kait/exit .kait/full .kait/stdout .kait/stderr out
""".trimIndent()

/** What a container needs besides `sh`; the probe prints each one the image lacks, or [READY]. */
internal val NEEDED_COMMANDS = listOf("tar", "timeout", "python3")
internal const val READY = "ready"
internal val PROBE = """
    lacks=
    for c in ${NEEDED_COMMANDS.joinToString(" ")}; do command -v "${'$'}c" >/dev/null 2>&1 || { echo "${'$'}c"; lacks=1; }; done
    [ -n "${'$'}lacks" ] || echo $READY
""".trimIndent()

/**
 * The docker client adds the proxies of its own configuration to every container it creates, and their addresses can hold a
 * password. It leaves out a name that is given, so each is given without a value.
 */
private val PROXY_VARIABLES = listOf("HTTP_PROXY", "HTTPS_PROXY", "FTP_PROXY", "NO_PROXY", "ALL_PROXY").let { it + it.map(String::lowercase) }

private fun DockerSettings.workOptions() = "rw,noexec,nosuid,nodev,size=$workSpace,uid=65534,gid=65534,mode=0700"

/** The arguments of `docker create`, in the documented order. None of them holds anything the model wrote. */
internal fun DockerSettings.createArguments(name: String, key: String, deadline: Long, imageId: String, script: List<String>): List<String> = listOf(
    "create",
    "--name", name,
    "--label", "$LABEL=1",
    "--label", "$DEADLINE_LABEL=$deadline",
    "--label", "$LABEL.key=$key",
    "--pull", "never",
    "--network", "none",
    "--read-only",
    "--tmpfs", "/work:${workOptions()}",
    "--tmpfs", "/tmp:$TMP_OPTIONS",
    "--workdir", "/work",
    "--env", "HOME=/work",
) + PROXY_VARIABLES.flatMap { listOf("--env", "$it=") } + listOf(
    "--user", USER,
    "--cap-drop", "ALL",
    "--security-opt", "no-new-privileges",
    "--security-opt", "seccomp=builtin",
    "--memory", "$memory",
    "--memory-swap", "$memory",
    "--pids-limit", "$processes",
    "--cpus", cpuLimit.toPlainString(),
    "--ulimit", "nofile=256:256",
    "--ulimit", "core=0",
    "--ulimit", "msgqueue=0:0",
    "--ipc", "none",
    "--init",
    "--log-driver", "none",
    "--interactive",
) + (if (runtime == null) emptyList() else listOf("--runtime", runtime)) + listOf("--entrypoint", "/bin/sh", imageId, "-c") + script

/** The first field in which `docker inspect` says something else than [createArguments] asked, or null. */
internal fun DockerSettings.differenceIn(container: JsonObject, imageId: String): String? {
    fun text(path: String) = (container.at(path) as? JsonPrimitive)?.contentOrNull
    fun list(path: String) = when (val value = container.at(path)) {
        null, JsonNull -> emptyList()
        is JsonArray -> value.map { (it as? JsonPrimitive)?.contentOrNull ?: it.toString() }
        else -> listOf(value.toString())
    }
    val tmpfs = (container.at("HostConfig.Tmpfs") as? JsonObject)?.mapValues { (it.value as? JsonPrimitive)?.contentOrNull }
    val ulimits = (container.at("HostConfig.Ulimits") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
    val ulimit = ULIMITS.entries.firstOrNull { (name, value) ->
        ulimits.filter { it["Name"] == JsonPrimitive(name) }.map { setOf(it["Soft"], it["Hard"]) } != listOf(setOf(JsonPrimitive(value)))
    }
    val proxy = list("Config.Env").firstOrNull { it.substringBefore('=') in PROXY_VARIABLES && it.substringAfter('=', "").isNotEmpty() }
    return listOf(
        "HostConfig.NetworkMode" to (text("HostConfig.NetworkMode") == "none"),
        "HostConfig.ReadonlyRootfs" to (text("HostConfig.ReadonlyRootfs") == "true"),
        "HostConfig.Binds" to list("HostConfig.Binds").isEmpty(),
        "HostConfig.Mounts" to list("HostConfig.Mounts").isEmpty(),
        "Mounts" to (container.at("Mounts") is JsonArray && list("Mounts").isEmpty()),
        "HostConfig.Tmpfs" to (tmpfs == mapOf("/work" to workOptions(), "/tmp" to TMP_OPTIONS)),
        "HostConfig.CapAdd" to list("HostConfig.CapAdd").isEmpty(),
        "HostConfig.CapDrop" to (list("HostConfig.CapDrop") == listOf("ALL")),
        "HostConfig.SecurityOpt" to (list("HostConfig.SecurityOpt").toSet() == setOf("no-new-privileges", "seccomp=builtin")),
        "HostConfig.Privileged" to (text("HostConfig.Privileged") == "false"),
        "HostConfig.Memory" to (text("HostConfig.Memory") == "$memory"),
        "HostConfig.MemorySwap" to (text("HostConfig.MemorySwap") == "$memory"),
        "HostConfig.PidsLimit" to (text("HostConfig.PidsLimit") == "$processes"),
        "HostConfig.NanoCpus" to (text("HostConfig.NanoCpus") == cpuLimit.movePointRight(9).toBigInteger().toString()),
        "HostConfig.Ulimits (${ulimit?.key})" to (ulimit == null),
        "HostConfig.IpcMode" to (text("HostConfig.IpcMode") == "none"),
        "HostConfig.LogConfig.Type" to (text("HostConfig.LogConfig.Type") == "none"),
        "HostConfig.Runtime" to (runtime == null || text("HostConfig.Runtime") == runtime),
        "Config.User" to (text("Config.User") == USER),
        "Config.Env (${proxy?.substringBefore('=')})" to (proxy == null),
        "Image" to (text("Image") == imageId),
    ).firstOrNull { (_, same) -> !same }?.first
}

/** The value at a dotted path, or null. */
internal fun JsonObject.at(path: String): JsonElement? =
    path.split('.').fold(this as JsonElement?) { value, key -> (value as? JsonObject)?.get(key) }

internal fun notAsAsked(problem: String): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E243",
    "The container docker created is not what was asked: $problem. It was removed and no program ran in it. Check the daemon's " +
        "configuration, the docker client's and the image; the sandbox runs nothing with less than it asked for.",
)
