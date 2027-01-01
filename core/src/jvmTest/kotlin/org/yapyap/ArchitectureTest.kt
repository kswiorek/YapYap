package org.yapyap

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The layer rules from `docs/guide.md`, checked on core's main sources:
 *
 * 1. **Dependencies** — a layer imports only the layers its row allows (§3). `logging`,
 *    `config` (layer-free settings types) and `persistence` (database infrastructure and
 *    generated queries) are usable everywhere, so they themselves import only `protocol` and
 *    `logging`; `wiring` may import anything.
 * 2. **Data ownership** — each generated `*Queries` class is used only by the package that owns
 *    its tables (§4), so a table cannot quietly gain a second writer.
 *
 * Known debt is listed in [knownDebt] by file and import: an entry there is a violation that is
 * scheduled to go, not an exception to the rule. A new violation fails this test; so does a
 * debt entry that no longer occurs (delete it).
 */
class ArchitectureTest {

    private val layers =
        listOf(
            "protocol",
            "transport",
            "crypto",
            "protection",
            "routing",
            "orchestrator",
            "media",
            "config",
            "persistence"
        )

    /** Top-level package → packages (or package prefixes) it may import. */
    private val allowed: Map<String, List<String>> = mapOf(
        "protocol" to emptyList(),
        "transport" to listOf("protocol"),
        "crypto" to listOf("protocol"),
        "protection" to listOf("crypto", "protocol"),
        // The router reads the local identity through crypto's read-only view (LocalIdentity).
        "routing" to listOf("transport", "protection", "protocol", "crypto.identity"),
        // The orchestrator talks to the router through its API and vocabulary, and implements the
        // ports the router declares for it (directory, sync content, ping frontiers, `routing/file/port`,
        // the call presence snapshot).
        "orchestrator" to listOf(
            "routing.router",
            "routing.message.port",
            "routing.file.port",
            "routing.call.port",
            "crypto",
            "protocol",
            // The media service's API: `OrchestratorRuntime.media`, and `CallMedia` (docs/modules/av/design.md §8.1).
            "media",
        ),
        // The media service sits between the transport and the orchestrator: it uses the transport's engine and
        // implements its `MediaTracks` port; the orchestrator uses its API. It never imports the orchestrator.
        "media" to listOf("transport", "protocol"),
        // Importable from every layer, so they must not import any layer back.
        "config" to listOf("protocol"),
        "persistence" to listOf("protocol"),
    )

    /**
     * Imports a layer may not use even though an allowed prefix covers them. A layer reads only
     * its own config; relations between two layers' values live in `wiring/ConfigInvariants`.
     */
    private val denied: Map<String, List<String>> = mapOf(
        "orchestrator" to listOf("routing.router.RouterConfig", "crypto.e2ee.CryptoSessionConfig"),
        "routing" to listOf("crypto.e2ee.CryptoSessionConfig"),
    )

    private val everywhere = listOf("logging", "config", "persistence")

    /** Packages every layer may import; the shared packages themselves get only logging. */
    private fun freeFor(layer: String): List<String> = if (layer in everywhere) listOf("logging") else everywhere

    /** Generated queries class → the only package prefix allowed to use it. */
    private val queryOwners: Map<String, String> = mapOf(
        "identityQueries" to "orchestrator.identity",
        "accountSettingsQueries" to "orchestrator",
        "roomQueries" to "orchestrator",
        "genesisQueries" to "orchestrator.store",
        "messageQueries" to "orchestrator.store",
        "messageDeliveryQueries" to "orchestrator.store",
        "readTipQueries" to "orchestrator.read",
        "metadataQueries" to "orchestrator.store",
        "syncQueries" to "orchestrator.store",
        "spaceQueries" to "orchestrator.store",
        "cryptoQueries" to "crypto.store",
        "outboxQueries" to "routing.store",
        "dedupQueries" to "routing.store",
        "syncAttemptQueries" to "routing.store",
        "routesQueries" to "routing.store",
        "fileQueries" to "orchestrator.file",
        "fileIncomingQueries" to "routing.store",
        "fileSealQueries" to "routing.store",
        "fileTransferQueries" to "routing.store",
        "pendingFilePullQueries" to "orchestrator.file",
        "filePullAttemptQueries" to "routing.store",
    )

    /** "file (relative to org/yapyap) -> imported name" pairs that are known, scheduled debt. */
    private val knownDebt: Set<String> = setOf(
    )

    private fun mainSources(): List<File> {
        val base = if (File("src").isDirectory) File("src") else File("core/src")
        assertTrue(base.isDirectory, "Cannot locate core sources from ${File(".").absolutePath}")
        return base.listFiles()!!
            .filter { it.isDirectory && it.name.endsWith("Main") }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
    }

    private fun relative(file: File): String = file.invariantSeparatorsPath.substringAfter("org/yapyap/")

    private fun packageOf(text: String): String? =
        Regex("""^package\s+org\.yapyap\.([\w.]+)""", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)

    private fun matches(name: String, prefix: String): Boolean = name == prefix || name.startsWith("$prefix.")

    @Test
    fun `layers import only what the dependency table allows`() {
        val violations = mutableListOf<String>()
        val debtSeen = mutableSetOf<String>()
        for (file in mainSources()) {
            val text = file.readText()
            val pkg = packageOf(text) ?: continue
            val layer = pkg.substringBefore('.')
            if (layer !in layers) continue
            for (import in Regex("""^import\s+org\.yapyap\.([\w.*]+)""", RegexOption.MULTILINE).findAll(text)) {
                val name = import.groupValues[1]
                val target = name.substringBefore('.')
                val isDenied = denied[layer].orEmpty().any { matches(name, it) }
                if (!isDenied && (target == layer || freeFor(layer).any { matches(name, it) })) continue
                // An import "org.yapyap.orchestrator" from "orchestrator.x" is in-layer; anything else is checked.
                if (!isDenied && allowed.getValue(layer)
                        .any { matches(name, it) || matches(name.removeSuffix(".*"), it) }
                ) continue
                val key = "${relative(file)} -> $name"
                if (key in knownDebt) debtSeen += key else violations += key
            }
        }
        val stale = knownDebt - debtSeen
        assertTrue(
            violations.isEmpty() && stale.isEmpty(),
            buildString {
                if (violations.isNotEmpty()) append(
                    "Imports the dependency table forbids:\n  ${
                        violations.joinToString(
                            "\n  "
                        )
                    }\n"
                )
                if (stale.isNotEmpty()) append(
                    "Known debt that no longer occurs (remove it from knownDebt):\n  ${
                        stale.joinToString(
                            "\n  "
                        )
                    }\n"
                )
            },
        )
    }

    @Test
    fun `generated queries are used only by the layer owning their tables`() {
        val violations = mutableListOf<String>()
        for (file in mainSources()) {
            val text = file.readText()
            val pkg = packageOf(text) ?: continue
            for (use in Regex("""\.(\w+Queries)\b""").findAll(text)) {
                val queries = use.groupValues[1]
                val owner = queryOwners[queries]
                if (owner == null) {
                    violations += "${relative(file)} uses $queries, which has no owner in queryOwners"
                } else if (!matches(pkg, owner)) {
                    violations += "${relative(file)} ($pkg) uses $queries, owned by $owner"
                }
            }
        }
        assertTrue(violations.isEmpty(), "Table ownership broken:\n  ${violations.distinct().joinToString("\n  ")}")
    }
}
