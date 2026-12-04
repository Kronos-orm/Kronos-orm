@file:Import("../../scripts/common.main.kts")

import java.util.ArrayDeque
import kotlin.system.exitProcess

if (args.size == 1 && args.single() in setOf("--help", "-h")) {
    println("Usage: run-kmp-gradle-gate.main.kts COMMAND [ARGUMENT ...]")
    exitProcess(0)
}

// Preserve streaming build output and expose the useful cause in the GitHub check.
cli {
    require(args.isNotEmpty()) { "Usage: run-kmp-gradle-gate.main.kts COMMAND [ARGUMENT ...]" }
    val requested = args.toList() + System.getenv("KRONOS_CONSUMER_EVIDENCE_DIR")?.let { directory ->
        val output = java.nio.file.Path.of(directory).resolve("gradle-${java.util.UUID.randomUUID()}.jsonl")
        listOf("--init-script", repositoryRoot.resolve(".github/scripts/consumer-artifacts.init.gradle").toString(),
            "-Dkronos.consumer.evidence=$output", ":kronosRecordConsumedArtifacts")
    }.orEmpty()
    val command = if (windows && requested.take(2) == listOf("bash", "./gradlew")) {
        listOf(System.getenv("COMSPEC") ?: "cmd.exe", "/d", "/c", "gradlew.bat") + requested.drop(2)
    } else requested
    val tail = ArrayDeque<String>()
    val diagnostics = ArrayDeque<String>()
    val explanation = mutableListOf<String>()
    var inExplanation = false
    fun remember(queue: ArrayDeque<String>, line: String, limit: Int) {
        queue.addLast(line)
        if (queue.size > limit) queue.removeFirst()
    }
    val cwd = java.nio.file.Path.of(System.getProperty("user.dir"))
    var attempt = 1
    var result = run(command, cwd = cwd, check = false, capture = true, onLine = { line ->
        println(line)
        remember(tail, line.trimEnd(), 30)
        if (line.startsWith("e: ")) remember(diagnostics, line.trimEnd(), 20)
        if (line.startsWith("* What went wrong:")) inExplanation = true
        else if (line.startsWith("* Try:")) inExplanation = false
        if (inExplanation && explanation.size < 30) explanation += line.trimEnd()
    })
    while (result.exitCode != 0 && attempt < 3 && isTransientDependencyFailure(result.output)) {
        val delay = transientDependencyRetryDelaySeconds(attempt)
        println("::warning title=Transient dependency download failure::Retrying Gradle gate in ${delay}s (attempt ${attempt + 1}/3)")
        Thread.sleep(delay * 1000)
        attempt++
        result = run(command, cwd = cwd, check = false, capture = true, onLine = { line ->
            println(line)
            remember(tail, line.trimEnd(), 30)
            if (line.startsWith("e: ")) remember(diagnostics, line.trimEnd(), 20)
            if (line.startsWith("* What went wrong:")) inExplanation = true
            else if (line.startsWith("* Try:")) inExplanation = false
            if (inExplanation && explanation.size < 30) explanation += line.trimEnd()
        })
    }
    val code = result.exitCode
    if (code != 0) {
        val summary = (diagnostics.toList() + explanation).ifEmpty { tail.toList() }.joinToString("\n").takeLast(12000)
        println("::error title=KMP Gradle gate failed::" + summary.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A"))
    }
    exitProcess(code)
}
