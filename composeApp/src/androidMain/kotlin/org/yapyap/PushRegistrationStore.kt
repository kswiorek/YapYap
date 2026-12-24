package org.yapyap

/** Keeps [PushRegistration] across process starts; read once at a cold start, before a push can be delivered. */
interface PushRegistrationStore {
    /** The stored registration, or an empty one when there is none or it can't be read. */
    fun read(): PushRegistration

    /** Throws on an I/O failure. */
    fun write(registration: PushRegistration)
}
