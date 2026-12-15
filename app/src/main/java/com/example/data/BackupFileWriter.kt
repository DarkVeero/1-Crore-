package com.example.data

import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * Round 15 Area A P3-9: verified backup-file write.
 *
 * SAF CreateDocument hands back ONE uri — there is no
 * parent-directory grant, so a temp-file + rename over
 * the target is impossible through this contract (that
 * needs OpenDocumentTree). Picking an existing backup
 * therefore truncates it, and a partial/failed write
 * destroyed the previous backup while the notice only
 * said "export failed".
 *
 * Strategy within the contract:
 * 1. Read the existing content first (bounded) and hold
 *    it as insurance — some providers truncate on pick,
 *    in which case it already reads empty and nothing
 *    can be held; the result says so.
 * 2. Write the new bytes, flush, fsync when the stream
 *    supports it.
 * 3. Read back and compare byte-for-byte.
 * 4. On any write/verify failure, rewrite the held
 *    previous bytes and verify them; the outcome tells
 *    the caller whether the previous backup survived.
 */
internal object BackupFileWriter {

    sealed interface Outcome {
        /** New backup written and verified. */
        data object Written : Outcome

        /** Write/verify failed; previous content restored. */
        data class FailedPreviousRestored(
            val cause: Exception
        ) : Outcome

        /**
         * Write/verify failed and the previous content
         * could not be restored (none could be held, or
         * the rollback itself failed). The caller must
         * warn that the chosen file may be damaged.
         */
        data class FailedPreviousLost(
            val cause: Exception
        ) : Outcome
    }

    fun writeVerified(
        bytes: ByteArray,
        openInput: () -> InputStream?,
        openOutput: () -> OutputStream?
    ): Outcome {
        // Insurance copy of the previous backup, if any
        // and if it fits the restore cap. A larger or
        // unreadable previous file cannot be held.
        var previous: ByteArray? = null
        var previousExistedUnheld = false
        try {
            val existing = openInput()?.use { input ->
                readBounded(input, BackupCodec.MAX_BACKUP_BYTES)
            }
            when {
                existing == null -> Unit
                existing.isEmpty() -> Unit
                existing.size > BackupCodec.MAX_BACKUP_BYTES ->
                    previousExistedUnheld = true
                else -> previous = existing
            }
        } catch (_: Exception) {
            // Unreadable existing file: proceed, but a
            // failure below cannot promise a restore.
            previousExistedUnheld = true
        }

        val failure: Exception? = try {
            writeAndVerify(bytes, openInput, openOutput)
            null
        } catch (e: Exception) {
            e
        }
        if (failure == null) return Outcome.Written

        val held = previous
        if (held == null) {
            return if (previousExistedUnheld) {
                Outcome.FailedPreviousLost(failure)
            } else {
                // No previous content to lose (new/empty
                // file) — nothing was destroyed.
                Outcome.FailedPreviousRestored(failure)
            }
        }
        return try {
            writeAndVerify(held, openInput, openOutput)
            Outcome.FailedPreviousRestored(failure)
        } catch (_: Exception) {
            Outcome.FailedPreviousLost(failure)
        }
    }

    private fun writeAndVerify(
        bytes: ByteArray,
        openInput: () -> InputStream?,
        openOutput: () -> OutputStream?
    ) {
        val out = openOutput()
            ?: throw IllegalStateException(
                "Could not open the selected file."
            )
        out.use { stream ->
            stream.write(bytes)
            stream.flush()
            if (stream is FileOutputStream) {
                runCatching { stream.fd.sync() }
            }
        }
        val readBack = openInput()?.use { input ->
            readBounded(input, bytes.size)
        } ?: throw IllegalStateException(
            "Could not verify the written backup."
        )
        if (!readBack.contentEquals(bytes)) {
            throw IllegalStateException(
                "Backup verification failed — the file " +
                    "did not contain the exported data."
            )
        }
    }

    /** Reads up to [maxBytes] + 1 so over-cap is visible. */
    private fun readBounded(
        input: InputStream,
        maxBytes: Int
    ): ByteArray {
        val buffer = ByteArray(64 * 1024)
        val out = java.io.ByteArrayOutputStream()
        var remaining = maxBytes + 1
        while (remaining > 0) {
            val read = input.read(
                buffer, 0, minOf(buffer.size, remaining)
            )
            if (read < 0) break
            out.write(buffer, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }
}
