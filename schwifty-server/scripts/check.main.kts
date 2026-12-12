#!/usr/bin/env kotlinr
/** Check the stack locally; --host schwifty also audits the server over SSH. */
@file:DependsOn("org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.13.0")

import java.nio.file.Path
import kotlin.io.path.*
import kotlin.system.exitProcess
import kotlinx.serialization.json.*

require(args.isEmpty() || args.contentEquals(arrayOf("--live")) ||
    (args.size == 2 && args[0] == "--host" && args[1].matches(Regex("[A-Za-z0-9][A-Za-z0-9_.@-]*")))) {
    "Usage: check.main.kts [--live | --host schwifty]"
}
val host = if (args.firstOrNull() == "--host") args[1] else null
val live = args.isNotEmpty()
fun quote(value: String) = "'" + value.replace("'", "'\"'\"'") + "'"
data class CommandResult(val code: Int, val output: String)
fun command(vararg arguments: String, remote: Boolean = false): CommandResult {
    val argv = if (remote && host != null) listOf("ssh", "--", host,
        "cd /home/pi/heapy-configuration/schwifty-server && " + arguments.joinToString(" ", transform = ::quote))
        else arguments.toList()
    val process = ProcessBuilder(argv).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    val output = process.inputStream.bufferedReader().use { it.readText().trim() }
    return CommandResult(process.waitFor(), output)
}
fun output(vararg arguments: String, remote: Boolean = false): String {
    val result = command(*arguments, remote = remote)
    check(result.code == 0) { "${arguments.first()} failed (exit ${result.code})" }
    return result.output
}
fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
fun JsonObject.obj(key: String) = this[key] as? JsonObject ?: JsonObject(emptyMap())
fun JsonObject.array(key: String) = this[key] as? JsonArray ?: JsonArray(emptyList())

val root = Path.of(output("git", "rev-parse", "--show-toplevel"))
val project = root.resolve("schwifty-server")
val compose = arrayOf("docker", "compose", "--env-file", project.resolve(".env-template").toString(),
    "-f", project.resolve("compose.yaml").toString())
// Never print resolved environments: live configuration contains secrets.
val model = Json.parseToJsonElement(output(*compose, "config", "--no-interpolate",
    "--no-path-resolution", "--format", "json")).jsonObject
val services = model.obj("services")
val errors = mutableListOf<String>()
for ((name, element) in services) {
    val service = element.jsonObject
    val image = service.text("image")
    if (image.isEmpty()) errors += "$name: declare an image"
    if (image.startsWith("ghcr.io/irus/") || image.startsWith("ghcr.io/heapy/")) {
        val latestOnly = name in setOf("kodkod", "heapy_io_kinetica_docs")
        if (!image.endsWith(if (latestOnly) ":latest" else ":main")) {
            errors += "$name: use the published rolling application tag"
        }
        val updates = service.obj("labels").text("kodkod.update.enable") == "true" ||
            service.array("labels").any { it.jsonPrimitive.content == "kodkod.update.enable=true" }
        if (name != "kodkod" && !updates) {
            errors += "$name: Kodkod image updates are disabled"
        }
    }
    val build = service.obj("build")
    if ((service.text("pull_policy") == "never" || image.startsWith("heapy/")) && build.isEmpty()) {
        errors += "$name: local image has no Compose build context"
    }
    val context = build.text("context")
    if (context.isNotEmpty() && "://" !in context) {
        val dockerfile = project.resolve(context).resolve(build.text("dockerfile").ifEmpty { "Dockerfile" })
        if (!dockerfile.isRegularFile()) errors += "$name: missing Dockerfile ${root.relativize(dockerfile)}"
    }
    for (mountElement in service.array("volumes")) {
        val mount = mountElement.jsonObject
        val source = mount.text("source")
        if (mount.text("type") != "bind" || !source.startsWith(".")) continue
        val path = root.relativize(project.resolve(source).normalize()).toString()
        val tracked = output("git", "-C", root.toString(), "ls-files", "--", path).isNotEmpty()
        val ignored = command("git", "-C", root.toString(), "check-ignore", path, "$path/").code == 0
        if (!tracked && !ignored) errors += "$name: bind mount is neither tracked nor explicitly ignored: $path"
    }
}
val untracked = output("git", "-C", root.toString(), "ls-files", "--others", "--exclude-standard", "--", "schwifty-server")
if (untracked.isNotEmpty()) errors += "Untracked files:\n$untracked"

if (live) {
    val serverRoot = if (host != null) "/home/pi/heapy-configuration" else root.toString()
    val serverCompose = "$serverRoot/schwifty-server/compose.yaml"
    output("docker", "compose", "-f", serverCompose, "config", "-q", remote = true)
    val liveModel = Json.parseToJsonElement(output("docker", "compose", "-f", serverCompose,
        "config", "--format", "json", remote = true)).jsonObject
    val status = output("git", "-C", serverRoot, "status", "--porcelain", "--", "schwifty-server", ".gitignore", remote = true)
    if (status.isNotEmpty()) errors += "Server checkout is not clean:\n$status"
    if (output("git", "-C", serverRoot, "rev-parse", "HEAD", remote = true) !=
        output("git", "-C", root.toString(), "rev-parse", "HEAD")) {
        errors += "Local and server Git revisions differ"
    }
    val liveServices = liveModel.obj("services")
    if (liveServices.keys != services.keys) errors += "Local and server service lists differ"
    val ids = output("docker", "ps", "-aq", remote = true).lines().filter { it.isNotEmpty() }
    val containers = if (ids.isEmpty()) JsonArray(emptyList()) else
        Json.parseToJsonElement(output("docker", "inspect", *ids.toTypedArray(), remote = true)).jsonArray
    val found = mutableSetOf<String>()
    for (element in containers) {
        val container = element.jsonObject
        val labels = container.obj("Config").obj("Labels")
        val service = labels.text("com.docker.compose.service")
        if (labels.text("com.docker.compose.project") != "schwifty-server" || service !in services || service !in liveServices) {
            errors += "${container.text("Name")}: container is not declared in this Compose project"
            continue
        }
        found += service
        val expectedImage = liveServices.getValue(service).jsonObject.text("image")
        val expected = command("docker", "image", "inspect", expectedImage, "--format", "{{.Id}}", remote = true)
        if (expected.code != 0 || container.text("Image") != expected.output) {
            errors += "$service: running image differs from the Compose image"
        }
        val state = container.obj("State")
        if (state.text("Status") != "running" || state.obj("Health").text("Status") == "unhealthy") {
            errors += "$service: container is stopped or unhealthy"
        }
    }
    for (service in services.keys - found) {
        if (services.getValue(service).jsonObject.array("profiles").isEmpty()) errors += "$service: container is missing"
    }
}
if (errors.isNotEmpty()) {
    System.err.println(errors.joinToString("\n"))
    exitProcess(1)
}
println("OK: ${services.size} Compose services; no untracked files" + if (live) "; all containers running" else "")
