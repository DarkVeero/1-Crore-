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
 *    can be held. Round 16 Area A P2-4: that empty read
 *    is indistinguishable from a brand-new file, and an
 *    unreadable existing file is indistinguishable from
 *    no file — both used to report "previous kept" on
 *    failure, which was false exactly when the picker
 *    had already truncated the previous backup. They
 *    now report FailedPreviousUnknown.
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

        /** Why the previous content could not be held. */
        enum class PreviousUnknownReason {
            /** Existing file could not be opened/read. */
            UNREADABLE,

            /**
             * Read back empty: a new file, or an existing
             * backup the picker already truncated.
             */
            EMPTY_OR_TRUNCATED
        }

        /**
         * Write/verify failed and whether a previous
         * backup survived is UNKNOWN (see
         * [PreviousUnknownReason]) — never claim it was
         * kept. The caller must warn accordingly.
         */
        data class FailedPreviousUnknown(
            val cause: Exception,
            val reason: PreviousUnknownReason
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
        // Round 16 Area A P2-4: unreadable / empty-or-
        // truncated are UNKNOWN, not "nothing to lose".
        var previousUnknown: Outcome.PreviousUnknownReason? =
            null
        try {
            val input = openInput()
            if (input == null) {
                previousUnknown =
                    Outcome.PreviousUnknownReason.UNREADABLE
            } else {
                val existing = input.use { stream ->
                    readBounded(
                        stream, BackupCodec.MAX_BACKUP_BYTES
                    )
                }
                when {
                    existing.isEmpty() -> previousUnknown =
                        Outcome.PreviousUnknownReason
                            .EMPTY_OR_TRUNCATED
                    existing.size >
                        BackupCodec.MAX_BACKUP_BYTES ->
                        previousExistedUnheld = true
                    else -> previous = existing
                }
            }
        } catch (_: Exception) {
            // Unreadable existing file: proceed, but a
            // failure below cannot promise a restore — nor
            // that it was lost; it was never read.
            previousUnknown =
                Outcome.PreviousUnknownReason.UNREADABLE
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
            val unknown = previousUnknown
            return when {
                previousExistedUnheld ->
                    Outcome.FailedPreviousLost(failure)
                unknown != null ->
                    Outcome.FailedPreviousUnknown(
                        failure, unknown
                    )
                else ->
                    // Unreachable today (every no-held path
                    // sets unheld/unknown); kept honest.
                    Outcome.FailedPreviousUnknown(
                        failure,
                        Outcome.PreviousUnknownReason
                            .EMPTY_OR_TRUNCATED
                    )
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
    internal fun readBounded(
        input: InputStream,
        maxBytes: Int
    ): ByteArray {
        val buffer = ByteArray(64 * 1024)
        val out = java.io.ByteArrayOutputStream()
        var remaining = maxBytes + 1
        // Round 35 Area A F3: a stream returning 0
        // for a non-empty buffer looped here forever
        // (BackupCodec already guards this). Bounded
        // retries, then fail like BackupCodec — the
        // insurance read reports UNREADABLE and the
        // verify read fails the write honestly.
        var zeroReads = 0
        while (remaining > 0) {
            val read = input.read(
                buffer, 0, minOf(buffer.size, remaining)
            )
            if (read < 0) break
            if (read == 0) {
                if (++zeroReads >
                    BackupCodec.MAX_ZERO_READS
                ) {
                    throw IllegalStateException(
                        "Could not read the selected file."
                    )
                }
                continue
            }
            zeroReads = 0
            out.write(buffer, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }
}
