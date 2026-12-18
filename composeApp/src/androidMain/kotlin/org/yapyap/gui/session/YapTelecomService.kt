package org.yapyap.gui.session

import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.PhoneAccountHandle

/** Telecom's binding to [AndroidTelecom] for self-managed incoming and outgoing calls. */
class YapTelecomService : ConnectionService() {
    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ): Connection {
        AndroidTelecom.init(applicationContext)
        return AndroidTelecom.createIncomingConnection(request)
    }

    override fun onCreateOutgoingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ): Connection {
        AndroidTelecom.init(applicationContext)
        return AndroidTelecom.createOutgoingConnection(request)
    }

    override fun onCreateIncomingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ) {
        AndroidTelecom.incomingFailed()
    }

    override fun onCreateOutgoingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ) {
        AndroidTelecom.outgoingFailed()
    }
}
