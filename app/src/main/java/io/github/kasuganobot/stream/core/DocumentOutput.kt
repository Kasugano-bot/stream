package io.github.kasuganobot.stream.core

import java.io.FileNotFoundException
import java.io.OutputStream

/** Some SAF providers throw instead of returning null for the truncate mode. */
internal inline fun openDocumentOutput(open: (String) -> OutputStream?): OutputStream? {
    val truncated = try {
        open("wt")
    } catch (_: FileNotFoundException) {
        null
    }
    return truncated ?: open("w")
}
