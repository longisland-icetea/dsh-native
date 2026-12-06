package io.github.longislandicetea.dshnative

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID

/**
 * What the reader picked, from the picker to the Host and back into the bubble.
 *
 * Three shapes, because the same file is known three ways:
 *
 *  - [DraftAttachment] is what the composer holds: the app's own copy, the
 *    upload's progress, and the receipt once the Host has it.
 *  - [OutboxAttachment] is what an unsent message keeps, and it is deliberately
 *    plain data -- a prompt that outlives the process has to be rebuildable from
 *    it alone, which is why an image keeps the path of its copy as well as its
 *    receipt.
 *  - [MessageAttachment] is what a bubble draws, read back from the session log:
 *    the name and size the Host recorded, and the id an image can be fetched by.
 *
 * The rules that are not obvious live in [Attachments], apart from the transport
 * and the UI, so a test can pin them without a device.
 */

/** Which representation one attachment takes on the wire. */
enum class AttachmentKind {
    /** Base64 inside the prompt, which is what lets a model be shown it natively. */
    Image,

    /** A receipt from a preceding upload; the bytes never enter the JSON. */
    File,
}

/** Where one picked file is on its way to the Host. */
enum class AttachmentState { Uploading, Ready, Failed }

/** One file the reader picked, as the composer shows it. */
data class DraftAttachment(
    /** Local identity: the chip's key, and what a progress update addresses. */
    val id: String,
    val sessionId: String,
    /** The name the Host will store it under, already stripped of any path. */
    val name: String,
    val bytes: Long,
    val mediaType: String?,
    /** The app's own copy: what is uploaded, and what a retried image is encoded from. */
    val path: String,
    val state: AttachmentState = AttachmentState.Uploading,
    /** Bytes handed to the socket so far; the chip's percentage reads it. */
    val sent: Long = 0,
    val receiptId: String? = null,
    val error: String? = null,
) {
    /**
     * Whether the prompt cites this as an image part.
     *
     * Decided once, when the file is picked, and not at send time: an image the
     * Host would refuse (a type outside its four, or one past its byte cap) is
     * uploaded as a plain file instead, so the model still gets it by path rather
     * than the whole prompt being refused.
     */
    val inlineImage: Boolean get() = Attachments.inlineable(mediaType, bytes)

    /** What the chip says about the upload, or null once it is ready. */
    val note: String?
        get() = when (state) {
            AttachmentState.Uploading -> {
                val percent = if (bytes <= 0) 0 else (sent * 100 / bytes).toInt().coerceIn(0, 100)
                if (bytes <= 0) "uploading…" else "uploading $percent%"
            }
            AttachmentState.Failed -> error ?: "upload failed"
            AttachmentState.Ready -> null
        }

    /** This draft as the outbox keeps it, once the send has handed ownership over. */
    fun toOutbox(): OutboxAttachment = OutboxAttachment(
        kind = if (inlineImage) "image" else "file",
        name = name,
        bytes = bytes,
        mediaType = mediaType,
        receiptId = receiptId,
        path = path,
    )
}

/**
 * One attachment as an unsent message keeps it.
 *
 * Small on purpose: the entry is written to the view store on every send, so it
 * may not hold bytes -- an image keeps the path of the app's copy instead, and the
 * outbox reads it back when it rebuilds the prompt. The copy is deleted when the
 * entry leaves the outbox, which is the moment the Host has the bytes.
 */
@Serializable
data class OutboxAttachment(
    /** `image` when the bytes travel inline, `file` when the receipt names them. */
    val kind: String,
    val name: String,
    val bytes: Long = 0,
    val mediaType: String? = null,
    val receiptId: String? = null,
    /** The app's own copy, re-read to encode an image on a retry. */
    val path: String? = null,
) {
    val isImage: Boolean get() = kind == "image"

    /** This attachment as a bubble draws it, while the message is still unsent. */
    fun row(): MessageAttachment = MessageAttachment(name = name, mediaType = mediaType, bytes = bytes)
}

/** One file or image a message carries, as its bubble draws it. */
data class MessageAttachment(
    val name: String,
    val mediaType: String? = null,
    val bytes: Long? = null,
    /** Present on an image: the id `session/attachment` reads the pixels back by. */
    val attachmentId: String? = null,
) {
    val isImage: Boolean get() = mediaType != null
    val sizeText: String? get() = bytes?.let(Attachments::sizeText)
}

/** One attachment as the prompt will carry it: the representation is already decided. */
data class PromptFile(
    val kind: AttachmentKind,
    val name: String,
    val mediaType: String?,
    val receiptId: String?,
    /** Base64 of the image bytes, when these are an image this client could read. */
    val data: String? = null,
)

/**
 * The attachment rules, with no transport and no Android in them.
 *
 * Every one of these decided a bug at some point in this feature's design: whether
 * a file travels as bytes or as a receipt, what a name may contain, and what the
 * composer says when a file is not ready yet. Put here so each is one function
 * with a test, not an inline condition on the screen.
 */
object Attachments {
    /**
     * The largest file this client will hand the Host.
     *
     * The Host streams an upload straight to disk and imposes no cap of its own,
     * so a limit is this client's courtesy rather than its protocol: a phone
     * picking a video by accident should hear why, not spend a GB of Wi-Fi. Well
     * above what a document or a photo needs, well below what would hurt.
     */
    const val MAX_BYTES: Long = 100L * 1024 * 1024

    /** The Host's own cap on one image, from its attachment provider defaults. */
    const val MAX_IMAGE_BYTES: Long = 20L * 1024 * 1024

    private const val MAX_NAME_CHARS = 120

    /**
     * The raster types the Host verifies and normalizes.
     *
     * Anything else -- a HEIC straight off a phone's camera, an SVG, a PDF -- is
     * uploaded as a file instead. Guessing wrong here costs the whole prompt: the
     * Host refuses an image whose declared type does not match its bytes.
     */
    private val IMAGE_TYPES: Set<String> = setOf("image/png", "image/jpeg", "image/webp", "image/gif")

    /** Whether these bytes may travel inside the prompt as an image part. */
    fun inlineable(mediaType: String?, bytes: Long): Boolean =
        mediaType?.lowercase() in IMAGE_TYPES && bytes in 1..MAX_IMAGE_BYTES

    /**
     * The leaf name the Host will store, from whatever the picker reported.
     *
     * A picker can report a full path, a name with control characters, or nothing
     * at all. The Host sanitizes the name itself, but doing it here means the chip
     * shows the name the file will actually be stored under instead of a path the
     * reader has to translate.
     */
    fun safeName(raw: String?): String {
        val leaf = raw?.substringAfterLast('/')?.substringAfterLast('\\')?.trim().orEmpty()
        val cleaned = leaf
            .map { if (it.isISOControl() || it == '/' || it == '\\') '_' else it }
            .joinToString("")
            .trim()
            .take(MAX_NAME_CHARS)
        // A cut can land inside a surrogate pair, which is not a string any
        // encoder will accept; dropping the lone half keeps the name encodable.
        val whole = if (cleaned.isNotEmpty() && cleaned.last().isHighSurrogate()) cleaned.dropLast(1) else cleaned
        return whole.ifBlank { "file" }
    }

    /** A byte count a person can read: `812 B`, `1.4 MB`, and so on. */
    fun sizeText(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024L * 1024 -> String.format(Locale.ROOT, "%.1f kB", bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
        else -> String.format(Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
    }

    /**
     * Why these drafts cannot be sent yet, or null when they can.
     *
     * A failed or unfinished upload is not something the send may silently skip:
     * a message the reader attached a file to that arrives without the file is
     * worse than one that does not arrive, because nothing on screen says it is
     * missing. Both the send button and the send itself consult this.
     */
    fun unsendable(drafts: List<DraftAttachment>): String? = drafts.firstOrNull { it.state != AttachmentState.Ready }
        ?.let { draft ->
            when (draft.state) {
                AttachmentState.Uploading -> "${draft.name} is still uploading"
                AttachmentState.Failed -> "${draft.name} did not upload — remove it or try again"
                AttachmentState.Ready -> null
            }
        }

    /**
     * The content parts one prompt is made of.
     *
     * Attachments first, text last -- the order the web client sends, and the one
     * that reads correctly to a model: the thing the words are about is already in
     * front of it. A file is named by the receipt of an upload that already
     * happened, so no bytes enter the JSON; an image travels inline as base64,
     * which is the only spelling the Host accepts for one it is to normalize.
     *
     * A part whose representation is not available (an image whose copy has gone)
     * falls back to its receipt rather than disappearing, and [unsendable] is what
     * keeps a half-uploaded file from reaching this at all.
     */
    fun content(text: String, files: List<PromptFile>): List<PromptContent> {
        val parts = files.mapNotNull { file ->
            when {
                file.kind == AttachmentKind.Image && !file.data.isNullOrBlank() ->
                    PromptContent(
                        type = "image",
                        mediaType = file.mediaType ?: "image/png",
                        data = file.data,
                        name = file.name,
                    )
                !file.receiptId.isNullOrBlank() -> PromptContent(type = "file", receiptId = file.receiptId)
                else -> null
            }
        }
        return parts + if (text.isNotBlank()) listOf(PromptContent(type = "text", text = text)) else emptyList()
    }
}

/** One document the picker handed over, copied into storage this app owns. */
data class StagedFile(val path: String, val name: String, val mediaType: String?, val bytes: Long)

/**
 * The Android half: resolving a picked document and copying it somewhere this app
 * can read it from for as long as the send takes.
 *
 * A content URI is a promise about *now*: the document may be renamed, its
 * provider may restart, and a permission granted to this process does not outlive
 * it. The upload streams from a copy instead, which is also what lets an image be
 * re-encoded for a retry.
 */
object PickedFiles {
    /** Where staged copies live, under the cache the system is free to reclaim. */
    private const val DIRECTORY = "uploads"

    /** Resolve one picked document and copy it under the app's cache. */
    fun stage(context: Context, uri: Uri): Result<StagedFile> = runCatching {
        val resolver = context.contentResolver
        var name: String? = null
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (column >= 0 && !cursor.isNull(column)) name = cursor.getString(column)
            }
        }
        val safe = Attachments.safeName(name ?: uri.lastPathSegment)
        val mediaType = resolver.getType(uri)?.takeIf { it.isNotBlank() }
        val directory = File(context.cacheDir, DIRECTORY).apply { mkdirs() }
        // One flat file per pick, not a directory each: a staged copy is deleted by
        // path from three places (the composer's remove, the outbox's cleanup after
        // delivery, and the outbox's cleanup after a refusal), and a per-file
        // directory made "delete the copy" mean "delete someone else's directory"
        // in the one case that ever passed a path this app did not stage.
        val target = File(directory, "${UUID.randomUUID()}-$safe")
        try {
            val copied = resolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output, DEFAULT_BUFFER_SIZE) }
            } ?: throw IOException("the picker opened no stream")
            StagedFile(path = target.absolutePath, name = safe, mediaType = mediaType, bytes = copied)
        } catch (error: Throwable) {
            // A half-written copy is worse than none: it would upload as a truncated
            // file that nothing on screen could distinguish from the real one.
            target.delete()
            throw error
        }
    }

    /**
     * Delete one staged copy.
     *
     * Safe to call twice, and safe on a path this app did not stage: the delete is
     * a boolean, not an exception, and nothing else is touched -- the file's
     * directory belongs to whoever put it there.
     */
    fun drop(path: String?) {
        val file = path?.takeIf { it.isNotBlank() }?.let(::File) ?: return
        runCatching { file.delete() }
    }
}
