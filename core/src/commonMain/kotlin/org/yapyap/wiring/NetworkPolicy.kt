package org.yapyap.wiring

import net.peanuuutz.tomlkt.Toml
import net.peanuuutz.tomlkt.getLiteralOrNull
import net.peanuuutz.tomlkt.toLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * The policy file a device fetches when neither its user nor its network names one (docs/modules/updates.md §2.2): the
 * upstream repository's, which sets nothing until its owner adds values.
 */
internal const val DEFAULT_NETWORK_POLICY_URL: String =
    "https://kswiorek.github.io/YapYap/network.toml"

/** The policy file format this build reads (`schema` in the file); any other is rejected whole. */
internal const val NETWORK_POLICY_SCHEMA: Long = 1L

/**
 * Where and how the network's policy file is fetched (docs/modules/updates.md §2). Everything here is on the policy fetch
 * path, so none of it is a network value (§1.3): a policy can never stop its own replacement from arriving.
 */
internal data class NetworkPolicyConfig(
    /** The policy file to fetch instead of the network's (the `networkPolicyUrl` setting); empty: the network's. */
    val url: String = "",
    /** How often an accepted policy is fetched again. */
    val refreshInterval: Duration = 6.hours,
    /** Wait after a fetch that failed or a file that was rejected, before the next try. */
    val retryDelay: Duration = 15.minutes,
    /** One fetch's budget over Tor: for connecting, for the answer to start, and for the whole body. */
    val fetchTimeout: Duration = 2.minutes,
    /** The largest policy file read; a longer one is refused, so a wrong url cannot fill memory. */
    val maxBytes: Int = 64 * 1024,
) {
    init {
        require(url.isEmpty() || url.startsWith("https://")) { "the network policy url must be https" }
        require(refreshInterval > Duration.ZERO) { "refreshInterval must be > 0" }
        require(retryDelay > Duration.ZERO) { "retryDelay must be > 0" }
        require(fetchTimeout > Duration.ZERO) { "fetchTimeout must be > 0" }
        require(maxBytes > 0) { "maxBytes must be > 0" }
    }
}

/** A policy file read as text: its network values, or why it cannot be used. */
internal sealed interface PolicyParse {
    /** The values the file sets, keyed by field id; keys this build does not know are left out. */
    data class Parsed(val overrides: Overrides) : PolicyParse

    data class UnknownSchema(val schema: Long?) : PolicyParse

    data class Malformed(val reason: String) : PolicyParse
}

/**
 * Reads a policy file: flat TOML, `schema = 1` and one key per network field, keyed by its setting id. Unknown keys
 * are ignored (a newer release's values); a key whose value does not parse makes the whole file [PolicyParse.Malformed].
 */
internal fun parseNetworkPolicy(text: String): PolicyParse {
    val table = try {
        Toml.parseToTomlTable(text)
    } catch (e: Exception) {
        return PolicyParse.Malformed(e.message ?: "not TOML")
    }
    val schema = try {
        table.getLiteralOrNull("schema")?.toLong()
    } catch (e: Exception) {
        null
    }
    if (schema != NETWORK_POLICY_SCHEMA) return PolicyParse.UnknownSchema(schema)
    val overrides = buildMap {
        for (field in FIELDS.filter { it.source == FieldSource.NETWORK }) {
            val literal = table.getLiteralOrNull(field.id) ?: continue
            val value = try {
                field.fromToml(literal)
            } catch (e: Exception) {
                return PolicyParse.Malformed("${field.id}: ${e.message ?: "unreadable value"}")
            }
            put(field.id, value)
        }
    }
    return PolicyParse.Parsed(overrides)
}
