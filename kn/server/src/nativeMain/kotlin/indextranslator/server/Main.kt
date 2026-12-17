package indextranslator.server

import indextranslator.core.Config
import indextranslator.core.ConfigException
import indextranslator.core.exists
import indextranslator.core.log
import indextranslator.server.translation.Models
import indextranslator.server.translation.preflight
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.io.files.Path
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    if ("--help" in args || "-h" in args) {
        print(Config.helpText())
        return
    }
    val config = try {
        Config.load(Config.environment(), args.toList(), repositoryRoot())
    } catch (e: ConfigException) {
        log("server", "cannot start. ${e.message}")
        exitProcess(1)
    }
    // The models are known here, not to Config
    if (Models.find(config.defaultModel) == null) {
        log("server", "cannot start. DEFAULT_MODEL \"${config.defaultModel}\" is not a known model")
        exitProcess(1)
    }
    preflight(config)?.let { problem ->
        log("server", "cannot start. $problem")
        exitProcess(1)
    }
    val app = App(config)
    val server = embeddedServer(CIO, port = config.port, host = config.host) { indexTranslator(app) }
    server.monitor.subscribe(ApplicationStarted) {
        log(
            "server",
            "listening on http://${config.host}:${config.port}/api/v1 (default model ${config.defaultModel}, context ${config.ctxSize})",
        )
    }
    server.start(wait = true)
}

/**
 * The repository the default directories (`models/`, `voices/`) are in: the working directory, or its parent when the
 * server is started from kn/.
 */
private fun repositoryRoot(): Path =
    listOf(Path("."), Path("..")).firstOrNull { Path(it, "models").exists() } ?: Path(".")
