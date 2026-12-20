package org.yapyap.orchestrator.push

// A push gateway change asked for without a GUI (docs/mobile/push-notifications.md, P5).

/** What the import file asks for: one of the three gateway changes `PushService` offers. */
internal sealed interface PushGatewayImport {
    /** Run an FCM gateway; [serviceAccountJson] is the key file's contents, so [toString] leaves it out. */
    class Fcm(
        val projectId: String,
        val applicationId: String,
        val apiKey: String,
        val gcmSenderId: String,
        val serviceAccountJson: String,
    ) : PushGatewayImport {
        override fun toString(): String = "Fcm(projectId=$projectId)"
    }

    data object VapidOnly : PushGatewayImport

    data object Off : PushGatewayImport
}

/** The import file as it was read. */
internal sealed interface PushGatewayImportRead {
    /** There is no import file. */
    data object None : PushGatewayImportRead

    /** The file can't be applied; [problem] names what is wrong, never a value from the file. */
    data class Invalid(val problem: String) : PushGatewayImportRead

    data class Ready(val import: PushGatewayImport) : PushGatewayImportRead
}
