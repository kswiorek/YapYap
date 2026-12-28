package org.yapyap.orchestrator.message

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceUntilIdle
import org.yapyap.orchestrator.file.PrepareResult
import org.yapyap.orchestrator.runtime.message.Message
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.OutgoingSendState
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MAX_FILE_NAME_CHARS
import org.yapyap.protocol.MAX_MIME_TYPE_CHARS
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessageAttachment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

/** Sends with picked files: what is prepared, appended, pushed and reported. */
class DefaultMessagingServiceAttachmentsTest {
    /** What [FRAME_TEXT] with one picked `f.bin` is estimated to take. */
    private val frameBytes = FRAME_TEXT.encodeToByteArray().size +
        MessageAttachment.encodedSizeFor("f.bin", null, hasPixelSize = false)

    /** Valid attachment metadata (within the shared caps) that is much longer than the pick. */
    private val oversizedStored = MessageAttachment(
        FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
        "n".repeat(MAX_FILE_NAME_CHARS - ".bin".length) + ".bin",
        "a".repeat(MAX_MIME_TYPE_CHARS),
        1024L,
    )

    @Test
    fun sendMessage_withPickedFiles_importsPublishesAndPushesSmallFiles() = messagingTest {
        val result = service.sendMessage(
            roomId,
            Message(
                content = "look at this",
                pickedFiles = listOf(
                    picked("photo.jpg", "image/jpeg"),
                ),
            ),
        )

        val preparing = assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        // The report survives the landing: it is removed only when the GUI acknowledges it.
        val report = assertNotNull(service.outgoingSends.value[preparing.sendId])
        // The message carries the imported attachment.
        val stored = stored().single()
        val attachments = (stored as DagPayload.Text).attachments
        assertEquals(1, attachments.size)
        assertEquals("photo.jpg", attachments.single().fileName)
        assertEquals(1024L, attachments.single().totalBytes)
        assertEquals(OutgoingSendState.Sent(stored.messageId), report.state)
        assertEquals(listOf("photo.jpg"), report.files.map { it.fileName })
        assertNull(report.files.single().refusal)
        // The display item carries the attachment as the message states it.
        val attachment = attachments.single()
        assertEquals(
            listOf(
                MessageAttachment(
                    attachment.fileId,
                    attachment.fileName,
                    attachment.mimeType,
                    attachment.totalBytes
                )
            ),
            assertIs<MessageDisplayItem.Text>(service.getMessage(stored.messageId)).attachments,
        )
        // Small files push to every member (local + remote).
        assertEquals(
            setOf(localAccount, remoteAccount),
            files.recorded.pushes.map { it.second }.toSet(),
        )
    }

    @Test
    fun sendMessage_withLargePickedFile_publishesAndHandsThePushToRouting() = messagingTest {
        files.prepareResult = { files, _ ->
                files.map { PrepareResult.Prepared(preparedAttachment(it, 100L * 1024 * 1024)) }
            }

        val result = service.sendMessage(
            roomId,
            Message(
                content = "big one",
                pickedFiles = listOf(
                    picked("big.bin", "application/octet-stream", keepCopy = false),
                ),
            ),
        )

        assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        // Sending no longer skips large files: every attachment goes to the carrier, which
        // silently no-ops a push above the network's small-file limit (large files are pull-only).
        assertEquals(
            setOf(localAccount, remoteAccount),
            files.recorded.pushes.map { it.second }.toSet(),
        )
    }

    @Test
    fun sendMessage_withFiles_startsPushesAfterTheTextFanOut() = messagingTest {
        val order = mutableListOf<String>()
        files.onStartPushes = { order += "push" }
        carrier.onSend = { order += "text" }

        val result = service.sendMessage(
            roomId,
            Message(
                content = "text first",
                pickedFiles = listOf(
                    picked("a.bin"),
                ),
            ),
        )

        assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        val firstPush = order.indexOf("push")
        assertTrue(firstPush > 0, "the pushes start after the text fan-out: $order")
        assertEquals(
            listOf("text", "text"),
            order.subList(0, firstPush),
            "every member got the text before any push started: $order",
        )
        assertEquals(1, order.count { it == "push" }, "startPushes runs once for the message: $order")
    }

    @Test
    fun startAndStop_neverTouchOutgoingAttachments() = messagingTest {
        service.stop()
        advanceUntilIdle()

        // The service owns neither the startup pass nor a tmp cleanup job.
        assertFalse(files.started)
        assertEquals(0, files.prepareCalls)
        assertTrue(files.recorded.released.isEmpty())
        assertTrue(files.recorded.confirmed.isEmpty())
        assertTrue(files.recorded.pushes.isEmpty())
    }

    @Test
    fun sendMessage_overTheFrameBudget_refusesBeforeAnyImport() =
        messagingTest(maxContentBytes = frameBytes - 1) {
            val result = service.sendMessage(roomId, withFiles(FRAME_TEXT, "f.bin"))

            assertEquals(SendMessageResult.Refused(SendRefusal.TooLarge), result)
            assertEquals(0, files.prepareCalls, "the frame is checked before any import")
            assertEquals(0, stored().size)
            assertTrue(service.outgoingSends.value.isEmpty(), "nothing was accepted, so there is no report")
        }

    @Test
    fun sendMessage_exactlyAtTheFrameBudget_isAccepted() = messagingTest(maxContentBytes = frameBytes) {
        assertIs<SendMessageResult.Preparing>(service.sendMessage(roomId, withFiles(FRAME_TEXT, "f.bin")))
        advanceUntilIdle()

        assertEquals(1, files.prepareCalls)
        assertEquals(1, stored().size, "a message that fits the frame lands")
    }

    @Test
    fun sendMessage_manyFiles_withinTheFrameBudget_isAccepted() = messagingTest {
        // No attachment count: the removed 16-entry limit no longer bounds a send.
        val many = List(20) { picked("f$it.bin") }

        val result = service.sendMessage(roomId, Message("many", pickedFiles = many))

        assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        val stored = stored().single() as DagPayload.Text
        assertEquals(20, stored.attachments.size)
    }

    /**
     * The pre-import estimate uses the picked metadata, but the wire carries the stored
     * descriptor's name and MIME type. When those encode larger and push the message over the
     * budget, the append path must re-check and refuse before anything is written.
     */
    @Test
    fun sendMessage_storedMetadataEncodesLarger_thanTheEstimate_refusesTooLargeAndReleases() =
        messagingTest(maxContentBytes = frameBytes) {
            // The premise: the estimate fits exactly, the stored metadata does not.
            assertTrue(FRAME_TEXT.encodeToByteArray().size + oversizedStored.encodedSize() > frameBytes)
            files.prepareResult = { _, _ -> listOf(PrepareResult.Prepared(oversizedStored)) }

            val result = service.sendMessage(roomId, withFiles(FRAME_TEXT, "f.bin"))

            val preparing = assertIs<SendMessageResult.Preparing>(result)
            advanceUntilIdle()

            assertEquals(0, stored().size, "the over-budget message is never appended")
            assertTrue(sentTargets.isEmpty(), "nothing is fanned out")
            val report = assertNotNull(service.outgoingSends.value[preparing.sendId])
            assertEquals(OutgoingSendState.Failed(SendRefusal.TooLarge), report.state)
            assertEquals(listOf(oversizedStored), files.recorded.released, "the prepared copies are released")
            assertTrue(files.recorded.confirmed.isEmpty(), "nothing is confirmed")
        }

    @Test
    fun sendMessage_prepareThrows_reportsSendFailed_andAppendsNothing() = messagingTest {
        files.prepareResult = { _, _ -> throw IllegalStateException("the store is gone") }

        val result = service.sendMessage(
            roomId,
            Message(
                "explode",
                pickedFiles = listOf(
                    picked("a.bin"),
                    picked("b.bin"),
                ),
            ),
        )
        val preparing = assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()

        assertEquals(0, stored().size, "an unexpected prepare failure appends nothing")
        assertTrue(sentTargets.isEmpty())
        val report = assertNotNull(service.outgoingSends.value[preparing.sendId], "the report survives the failure")
        assertEquals(OutgoingSendState.Failed(SendRefusal.SendFailed), report.state)
        assertTrue(files.recorded.released.isEmpty(), "prepare threw before it handed any attachment back")
    }

    @Test
    fun sendMessage_failedAppend_reportsTheRefusal_andReleasesTheCopy() = messagingTest {
        dagEngine.ingest(
            incomingText("waiting for prev", listOf(MessageId(Uuid.random()))),
        )

        val result = service.sendMessage(
            roomId,
            Message(
                "with file",
                pickedFiles = listOf(
                    picked("a.bin")
                )
            ),
        )
        val preparing = assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        assertEquals(1, files.recorded.released.size, "failed append releases the imported copy")
        assertTrue(files.recorded.confirmed.isEmpty(), "nothing landed, so nothing is confirmed")
        assertEquals(1, stored().size, "nothing appended")
        val report = assertNotNull(service.outgoingSends.value[preparing.sendId])
        assertEquals(OutgoingSendState.Failed(SendRefusal.HistoryIncomplete), report.state)
    }

    @Test
    fun sendMessage_unreadableFile_isRefusalNotException() = messagingTest {
        files.prepareResult = { files, _ -> files.map { PrepareResult.Refused(SendRefusal.FileUnreadable) } }
        val before = stored().size

        val result = service.sendMessage(
            roomId,
            Message(
                "bad",
                pickedFiles = listOf(
                    picked("missing.bin")
                )
            ),
        )
        // Async: Preparing at once, then the background prepare refuses.
        val preparing = assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        assertEquals(before, stored().size, "unreadable file never appends")
        val report = assertNotNull(service.outgoingSends.value[preparing.sendId])
        assertEquals(OutgoingSendState.Failed(null), report.state, "every file refused, no send-level reason")
        assertEquals(SendRefusal.FileUnreadable, report.files.single().refusal)
    }

    @Test
    fun sendMessage_partlyRefused_appendsThePreparedFile_andReportsBoth() = messagingTest {
        files.prepareResult = { files, _ ->
                listOf(
                    PrepareResult.Prepared(preparedAttachment(files[0])),
                    PrepareResult.Refused(SendRefusal.NoSpace),
                )
            }

        val result = service.sendMessage(
            roomId,
            Message(
                "partial",
                pickedFiles = listOf(
                    picked("ok.bin"),
                    picked("bad.bin"),
                ),
            ),
        )
        val preparing = assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()

        // Partial success: the message lands with the prepared file only.
        val stored = stored().single() as DagPayload.Text
        assertEquals("partial", stored.text)
        assertEquals(listOf("ok.bin"), stored.attachments.map { it.fileName })
        // The report lists every picked file, the refused one with its reason.
        val report = assertNotNull(service.outgoingSends.value[preparing.sendId])
        assertEquals(OutgoingSendState.Sent(stored.messageId), report.state)
        assertEquals(listOf("ok.bin", "bad.bin"), report.files.map { it.fileName })
        assertNull(report.files[0].refusal)
        assertEquals(SendRefusal.NoSpace, report.files[1].refusal)
        // Only the prepared file is pushed and confirmed; a refusal is not a release.
        assertEquals(listOf("ok.bin"), files.recorded.confirmed.map { it.fileName })
        assertTrue(files.recorded.released.isEmpty())
    }

    @Test
    fun sendMessage_everyFileRefused_appendsNothingEvenWithText() = messagingTest {
        files.prepareResult = { files, _ -> files.map { PrepareResult.Refused(SendRefusal.NoSpace) } }

        val result = service.sendMessage(
            roomId,
            Message(
                "text about the files",
                pickedFiles = listOf(
                    picked("a.bin"),
                    picked("b.bin"),
                ),
            ),
        )
        val preparing = assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()

        assertEquals(0, stored().size, "no file landed, so not even the text is sent")
        assertTrue(sentTargets.isEmpty())
        // The text stays in the report for the composer.
        val report = assertNotNull(service.outgoingSends.value[preparing.sendId])
        assertEquals(OutgoingSendState.Failed(null), report.state)
        assertEquals("text about the files", report.content)
        assertEquals(listOf("a.bin", "b.bin"), report.files.map { it.fileName })
        assertTrue(report.files.all { it.refusal == SendRefusal.NoSpace })
        // The failed report also persists until the GUI acknowledges it.
        service.acknowledgeSend(preparing.sendId)
        assertNull(service.outgoingSends.value[preparing.sendId])
    }

    @Test
    fun sendMessage_twoConcurrentSends_keepSeparateReportsAndFiles() = messagingTest {
        val firstGate = CompletableDeferred<Unit>()
        files.prepareResult = { files, _ ->
                // The first send parks mid-hash while the second runs to completion.
                if (files.single().fileName == "first.bin") firstGate.await()
                files.map { PrepareResult.Prepared(preparedAttachment(it)) }
            }

        val first = assertIs<SendMessageResult.Preparing>(
            service.sendMessage(
                roomId,
                Message(
                    "first send",
                    listOf(picked("first.bin"))
                ),
            ),
        )
        val second = assertIs<SendMessageResult.Preparing>(
            service.sendMessage(
                roomId,
                Message(
                    "second send",
                    listOf(picked("second.bin"))
                ),
            ),
        )

        assertEquals(2, service.outgoingSends.value.size, "each send owns its report")
        assertEquals(listOf("first.bin"), service.outgoingSends.value.getValue(first.sendId).files.map { it.fileName })
        assertEquals(
            listOf("second.bin"),
            service.outgoingSends.value.getValue(second.sendId).files.map { it.fileName },
            "the second send never overwrites the first send's report",
        )
        assertEquals(OutgoingSendState.Preparing, service.outgoingSends.value.getValue(first.sendId).state)
        assertIs<OutgoingSendState.Sent>(service.outgoingSends.value.getValue(second.sendId).state)

        firstGate.complete(Unit)
        advanceUntilIdle()

        val firstSent = assertIs<OutgoingSendState.Sent>(service.outgoingSends.value.getValue(first.sendId).state)
        val secondSent = assertIs<OutgoingSendState.Sent>(service.outgoingSends.value.getValue(second.sendId).state)
        assertTrue(firstSent.messageId != secondSent.messageId, "each send landed its own message")
        assertEquals(2, stored().size)
    }

    @Test
    fun sendMessage_perFileProgress_updatesOnlyThatFile() = messagingTest {
        val progressGate = CompletableDeferred<Unit>()
        files.prepareResult = { files, onProgress ->
                onProgress(0, 512, 1024)
                onProgress(1, 128, 4096)
                progressGate.await()
                files.mapIndexed { index, file ->
                    PrepareResult.Prepared(preparedAttachment(file, if (index == 0) 1024 else 4096))
                }
            }

        val preparing = assertIs<SendMessageResult.Preparing>(
            service.sendMessage(
                roomId,
                Message(
                    "progress",
                    listOf(
                        picked("a.bin"),
                        picked("b.bin"),
                    ),
                ),
            ),
        )

        val midHash = assertNotNull(service.outgoingSends.value[preparing.sendId])
        assertEquals(OutgoingSendState.Preparing, midHash.state)
        assertEquals(512L, midHash.files[0].hashedBytes, "file 0 reports its own bytes")
        assertEquals(1024L, midHash.files[0].totalBytes)
        assertEquals(128L, midHash.files[1].hashedBytes, "file 1 starts from its own count, not the send's")
        assertEquals(4096L, midHash.files[1].totalBytes)
        assertTrue(
            midHash.files[0].hashedBytes <= midHash.files[0].totalBytes &&
                    midHash.files[1].hashedBytes <= midHash.files[1].totalBytes,
            "per-file progress never exceeds a file's own total",
        )

        progressGate.complete(Unit)
        advanceUntilIdle()
        val landed = assertNotNull(service.outgoingSends.value[preparing.sendId])
        assertEquals(1024L, landed.files[0].hashedBytes)
        assertEquals(4096L, landed.files[1].hashedBytes)
    }

    @Test
    fun sendMessage_returnsBeforeHashEnds_messageAppearsOnceHashFinishes() = messagingTest {
        var releaseHash: (() -> Unit)? = null
        files.prepareResult = { files, _ ->
                // Simulate slow hashing: wait until the test releases it.
                kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                    releaseHash = {
                        cont.resume(files.map { PrepareResult.Prepared(preparedAttachment(it)) }) { _, _, _ -> }
                    }
                }
            }
        val before = stored().size

        val result = service.sendMessage(
            roomId,
            Message(
                "slow",
                pickedFiles = listOf(
                    picked("s.bin")
                )
            ),
        )
        val preparing = assertIs<SendMessageResult.Preparing>(result)
        // Returns before hashing ends: no message yet, the report says Preparing.
        assertEquals(before, stored().size)
        val pending = assertNotNull(service.outgoingSends.value[preparing.sendId])
        assertEquals(OutgoingSendState.Preparing, pending.state)

        releaseHash?.invoke()
        advanceUntilIdle()
        assertEquals(before + 1, stored().size, "message appears once hashing finishes")
        val landed = assertNotNull(service.outgoingSends.value[preparing.sendId])
        assertIs<OutgoingSendState.Sent>(landed.state)
    }

    @Test
    fun acknowledgeSend_whilePreparing_cancelsTheHash_andRemovesTheReport() = messagingTest {
        var cancelled = false
        files.prepareResult = { _, _ ->
                try {
                    kotlinx.coroutines.delay(10_000.milliseconds)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    cancelled = true
                    throw e
                }
                error("the hash must not finish after the report is acknowledged")
            }
        val before = stored().size

        val result = service.sendMessage(
            roomId,
            Message(
                "cancel",
                pickedFiles = listOf(
                    picked("c.bin")
                )
            ),
        )
        val preparing = assertIs<SendMessageResult.Preparing>(result)
        // Only acknowledgement removes a report: it is still there until then.
        assertEquals(
            OutgoingSendState.Preparing,
            assertNotNull(service.outgoingSends.value[preparing.sendId]).state,
        )
        service.acknowledgeSend(preparing.sendId)
        advanceUntilIdle()

        assertEquals(before, stored().size, "cancelled send never lands")
        assertTrue(cancelled, "acknowledging a preparing report cancels its job")
        assertNull(service.outgoingSends.value[preparing.sendId], "the report is removed")
        assertTrue(files.recorded.released.isEmpty(), "nothing to release: prepare never finished")
    }

    @Test
    fun acknowledgeSend_removesAFinishedReport_andKeepsTheMessage() = messagingTest {
        val result = service.sendMessage(
            roomId,
            Message(
                "done",
                pickedFiles = listOf(picked("d.bin")),
            ),
        )
        val preparing = assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        val report = assertNotNull(service.outgoingSends.value[preparing.sendId])
        val messageId = assertIs<OutgoingSendState.Sent>(report.state).messageId

        service.acknowledgeSend(preparing.sendId)

        assertNull(service.outgoingSends.value[preparing.sendId], "acknowledge removes the finished report")
        assertNotNull(service.getMessage(messageId), "the message itself stays")
        // Idempotent: acknowledging again is a no-op.
        service.acknowledgeSend(preparing.sendId)
        assertNull(service.outgoingSends.value[preparing.sendId])
    }

    @Test
    fun stop_clearsEveryReport_andCancelsAStillPreparingSend() = messagingTest {
        // One finished report.
        val finished = assertIs<SendMessageResult.Preparing>(
            service.sendMessage(
                roomId,
                Message(
                    "done",
                    listOf(picked("done.bin"))
                ),
            ),
        )
        advanceUntilIdle()
        assertIs<OutgoingSendState.Sent>(service.outgoingSends.value.getValue(finished.sendId).state)

        // One still preparing.
        var cancelled = false
        files.prepareResult = { _, _ ->
            try {
                kotlinx.coroutines.delay(10_000.milliseconds)
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelled = true
                throw e
            }
            error("the preparing send must not finish after stop")
        }
        val pending = assertIs<SendMessageResult.Preparing>(
            service.sendMessage(
                roomId,
                Message("pending", listOf(picked("p.bin"))),
            ),
        )
        assertEquals(2, service.outgoingSends.value.size, "both reports are present before the stop")
        assertEquals(OutgoingSendState.Preparing, service.outgoingSends.value.getValue(pending.sendId).state)

        service.stop()
        advanceUntilIdle()

        assertTrue(service.outgoingSends.value.isEmpty(), "stop clears every report")
        assertTrue(cancelled, "the still-preparing send's job is cancelled")
        assertEquals(1, stored().size, "only the finished send's message exists")
    }
}

private const val FRAME_TEXT = "ten bytes!"
