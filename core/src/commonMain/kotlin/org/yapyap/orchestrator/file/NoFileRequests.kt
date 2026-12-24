package org.yapyap.orchestrator.file

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.routing.file.port.FileCoverage
import org.yapyap.routing.file.port.FileRequestSource

/**
 * The file requests of a headless relay (docs/modules/headless/plan.md §5): nobody looks at files there, so it wants none and
 * serves none. A pull stored earlier is dropped when it comes due, since nothing is wanted.
 */
internal class NoFileRequests : FileRequestSource {
    override suspend fun heldCoverage(fileId: FileId): FileCoverage? = null
    override suspend fun requestCandidates(fileId: FileId): List<AccountId> = emptyList()
    override suspend fun requestTotalBytes(fileId: FileId): Long? = null
    override suspend fun canServe(fileId: FileId, requester: AccountId): Boolean = false
}
