package org.yapyap.wiring

/** iOS has no Tor transport yet (mobile plan): nothing to fetch through. */
internal actual fun torFetcher(): TorFetcher = TorFetcher { _, _, _, _ ->
    TorFetch.Failed("not built on iOS yet")
}
