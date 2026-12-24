package org.yapyap.config

import kotlin.time.Instant

public sealed interface UpdateResult {
    public data object Success : UpdateResult
    public data class Failure(val reason: String) : UpdateResult
}

/** The network policy this device follows (docs/modules/updates.md §2): where it comes from and how its last fetch went. */
public data class NetworkPolicyStatus(
    /**
     * The policy file fetched: the `networkPolicyUrl` setting when set, otherwise the one the network's admins named,
     * otherwise the upstream default; null while the network's is not known yet (the chain not folded since start).
     */
    val url: String?,
    /** When a file from [url] was last accepted since this start; null before the first. */
    val lastAccepted: Instant?,
    /** Why the last try did not land a policy; null once one lands. The policy in force stays until a file lands. */
    val problem: NetworkPolicyProblem?,
)

/** Why a policy fetch landed nothing. */
public sealed interface NetworkPolicyProblem {
    /** No answer worth reading: Tor has no SOCKS listener, a connect, TLS or HTTP failure, a body over the limit. */
    public data class FetchFailed(val detail: String) : NetworkPolicyProblem

    /** The file is in a format this build does not read; [schema] is what it declared, null when none. */
    public data class UnknownSchema(val schema: Long?) : NetworkPolicyProblem

    /** The file is not TOML, or a value in it does not parse. */
    public data class Malformed(val detail: String) : NetworkPolicyProblem

    /** The file parsed, but [reasons] name values out of bounds or breaking the config's invariants. */
    public data class Rejected(val reasons: List<String>) : NetworkPolicyProblem
}
