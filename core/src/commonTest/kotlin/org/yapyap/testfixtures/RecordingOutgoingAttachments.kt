package org.yapyap.testfixtures

import kotlinx.coroutines.CoroutineScope
import org.yapyap.orchestrator.file.OutgoingAttachments
import org.yapyap.orchestrator.file.PrepareResult
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.envelopes.DagPayload

/** Imports succeed with one fixed-size attachment per file unless [refusal] is set; records the pin lifecycle and the pushes started. */
internal class RecordingOutgoingAttachments : OutgoingAttachments {
    var refusal: SendRefusal? = null
    val prepareCalls = mutableListOf<List<PickedFile>>()
    val released = mutableListOf<DagPayload.Attachment>()
    val confirmed = mutableListOf<DagPayload.Attachment>()
    val pushes = mutableListOf<Pair<FileId, AccountId>>()

    override fun start(scope: CoroutineScope) = Unit
    override fun estimatedEncodedBytes(files: List<PickedFile>): Int = 0

    override suspend fun prepare(
        files: List<PickedFile>,
        onProgress: (index: Int, hashedBytes: Long, totalBytes: Long) -> Unit,
    ): List<PrepareResult> {
        prepareCalls += files
        return files.mapIndexed { index, file ->
            refusal?.let { PrepareResult.Refused(it) } ?: PrepareResult.Prepared(
                DagPayload.Attachment(
                    fileId = fileIdOfName(file.fileName),
                    fileName = file.fileName,
                    mimeType = file.mimeType,
                    totalBytes = 100L + index,
                    pixelSize = file.mediaSize?.let { DagPayload.PixelSize(it.width, it.height) },
                ),
            )
        }
    }

    override suspend fun release(attachments: List<DagPayload.Attachment>) {
        released += attachments
    }

    override suspend fun confirm(attachments: List<DagPayload.Attachment>) {
        confirmed += attachments
    }

    override suspend fun startPushes(fileIds: Collection<FileId>, members: Collection<AccountId>) {
        for (fileId in fileIds) for (member in members) pushes += fileId to member
    }
}


/** A stable, well-formed file id derived from [name]. */
internal fun fileIdOfName(name: String) = FileId(name.hashCode().toUInt().toString(16).padStart(8, '0').repeat(8))
