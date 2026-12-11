package app.glass.protocol

import java.io.IOException

/**
 * Thrown when a binary Glass frame or packet is malformed, truncated, or exceeds protocol bounds.
 */
class ProtocolException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)
