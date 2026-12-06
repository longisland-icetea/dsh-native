package io.github.longislandicetea.dshnative

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The attachment rules, and the wire they produce.
 *
 * Two halves, and they are the two that were decided rather than observed: which
 * representation a picked file takes -- bytes inside the prompt, or a receipt
 * beside it -- and what a `user/message` carrying attachments decodes back into.
 * The payloads are captured from a live 0.2.1 Host (`uploadFileBinary`, then
 * `session/prompt` citing its receipt), because a message with a file block is a
 * shape this client had never seen before and a hand-written fixture would hide
 * exactly the mistake worth catching.
 */
class AttachmentTest {
    private fun draft(
        name: String = "photo.jpg",
        bytes: Long = 1024,
        mediaType: String? = "image/jpeg",
        state: AttachmentState = AttachmentState.Ready,
        error: String? = null,
    ) = DraftAttachment(
        id = "draft-1",
        sessionId = "session-1",
        name = name,
        bytes = bytes,
        mediaType = mediaType,
        path = "/tmp/$name",
        state = state,
        error = error,
    )

    private fun json(parts: List<PromptContent>): String =
        DshWire.json.encodeToString(ListSerializer(PromptContent.serializer()), parts)

    private fun event(payload: String): SessionEvent {
        val obj = DshWire.json.parseToJsonElement(payload) as JsonObject
        return SessionEvent(seq = 1, type = "user/message", time = 0, data = obj["data"]!!)
    }

    /** The dispatch decision itself: an image travels inline, a document by receipt. */
    @Test
    fun `a photo goes inside the prompt and a document goes by its receipt`() {
        val photo = PromptFile(AttachmentKind.Image, "beach.jpg", "image/jpeg", receiptId = "r-1", data = "aGVsbG8=")
        val document = PromptFile(AttachmentKind.File, "report.pdf", "application/pdf", receiptId = "r-2")
        val parts = Attachments.content("look at both", listOf(photo, document))

        assertEquals("attachments first, the words last", listOf("image", "file", "text"), parts.map { it.type })
        assertEquals("aGVsbG8=", parts[0].data)
        assertEquals("image/jpeg", parts[0].mediaType)
        assertEquals("r-2", parts[1].receiptId)
        assertEquals("look at both", parts[2].text)
        // Each representation carries its own fields and nothing else: the Host
        // checks a part against its tag's shape.
        assertNull(parts[0].receiptId)
        assertNull(parts[1].data)
    }

    @Test
    fun `a message that is only an attachment carries no text part`() {
        val parts = Attachments.content("   ", listOf(PromptFile(AttachmentKind.File, "a.txt", null, "r")))
        assertEquals(listOf("file"), parts.map { it.type })
        assertEquals(emptyList<PromptContent>(), Attachments.content("", emptyList()))
    }

    /**
     * The fallback that keeps a message honest: the image's own copy is gone, so
     * the receipt may still name the bytes on the Host. Sending it as a file is
     * worse for the model than an image part and far better than a message the
     * reader believes carries a photo and does not.
     */
    @Test
    fun `an image whose copy has gone still reaches the host as a file`() {
        val parts = Attachments.content(
            "",
            listOf(PromptFile(AttachmentKind.Image, "a.png", "image/png", receiptId = "r-1", data = null)),
        )
        assertEquals(listOf("file"), parts.map { it.type })
        assertEquals("r-1", parts[0].receiptId)
    }

    /**
     * The encoding, field for field.
     *
     * A part with a null spelling of a field it does not own would be refused by
     * the gateway's descriptor check before it ran -- the failure that broke
     * `workspaceFiles/readBytes` twice -- so the absence is part of the contract,
     * not a formatting detail.
     */
    @Test
    fun `a part carries only the fields its tag declares`() {
        assertEquals(
            """[{"type":"text","text":"hi"}]""",
            json(Attachments.content("hi", emptyList())),
        )
        assertEquals(
            """[{"type":"file","receiptId":"r-1"}]""",
            json(Attachments.content("", listOf(PromptFile(AttachmentKind.File, "a.txt", null, "r-1")))),
        )
        assertEquals(
            """[{"type":"image","mediaType":"image/png","data":"AA==","name":"a.png"}]""",
            json(
                Attachments.content(
                    "",
                    listOf(PromptFile(AttachmentKind.Image, "a.png", "image/png", "r-1", data = "AA==")),
                ),
            ),
        )
    }

    @Test
    fun `only the four raster types the host verifies travel as images`() {
        assertTrue(Attachments.inlineable("image/png", 1024))
        assertTrue("the picker's case is not the Host's problem", Attachments.inlineable("IMAGE/JPEG", 1024))
        assertFalse("a HEIC is not one the Host decodes", Attachments.inlineable("image/heic", 1024))
        assertFalse(Attachments.inlineable("application/pdf", 1024))
        assertFalse("past the Host's image cap", Attachments.inlineable("image/png", Attachments.MAX_IMAGE_BYTES + 1))
        assertFalse("an empty file is not an image", Attachments.inlineable("image/png", 0))
        assertFalse(Attachments.inlineable(null, 1024))
        assertTrue(Attachments.inlineable("image/webp", 10))
    }

    @Test
    fun `a name loses its path and its control characters`() {
        assertEquals("report.pdf", Attachments.safeName("/storage/emulated/0/Download/report.pdf"))
        assertEquals("notes.txt", Attachments.safeName("C:\\Users\\me\\notes.txt"))
        assertEquals("a_b", Attachments.safeName("a\tb"))
        assertEquals("file", Attachments.safeName(null))
        assertEquals("file", Attachments.safeName("   "))
        assertEquals("file", Attachments.safeName("/"))
    }

    /**
     * A cut name has to stay a string an encoder can write: taking 120 *chars* of
     * an emoji name can land between a surrogate pair, which is not valid UTF-16
     * and which the JSON encoder refuses.
     */
    @Test
    fun `a long name is cut where an encoder can still write it`() {
        assertEquals(120, Attachments.safeName("x".repeat(200)).length)
        val emoji = Attachments.safeName("😀".repeat(80))
        assertEquals("pairs, not halves", 0, emoji.length % 2)
        assertFalse("no lone high surrogate at the end", emoji.last().isHighSurrogate())
    }

    @Test
    fun `sizes read the way a person says them`() {
        assertEquals("0 B", Attachments.sizeText(0))
        assertEquals("1023 B", Attachments.sizeText(1023))
        assertEquals("1.0 kB", Attachments.sizeText(1024))
        assertEquals("1.4 kB", Attachments.sizeText(1434))
        assertEquals("2.0 MB", Attachments.sizeText(2L * 1024 * 1024))
        assertEquals("1.0 GB", Attachments.sizeText(1024L * 1024 * 1024))
    }

    /** A file that is not ready must keep the message from being sent, not be dropped from it. */
    @Test
    fun `an unfinished upload keeps the message from being sent`() {
        assertEquals("photo.jpg is still uploading", Attachments.unsendable(listOf(draft(state = AttachmentState.Uploading))))
        val refused = Attachments.unsendable(listOf(draft(name = "a.png", state = AttachmentState.Failed)))
        assertTrue("it says which file and that it failed: $refused", refused!!.contains("a.png") && refused.contains("did not upload"))
        assertNull(Attachments.unsendable(listOf(draft(), draft(name = "b.pdf", mediaType = "application/pdf"))))
        assertNull("no attachments is not a problem", Attachments.unsendable(emptyList()))
    }

    /** A staged file turns the Stop button into Send, because a photo alone is a message. */
    @Test
    fun `a staged file turns stop into send`() {
        assertEquals(ComposerAction.Stop, composerAction(running = true, input = ""))
        assertEquals(ComposerAction.Send, composerAction(running = true, input = "", attachments = 1))
        assertEquals(ComposerAction.Idle, composerAction(running = false, input = ""))
    }

    /**
     * Deleting a staged copy is a file operation, not a directory one.
     *
     * The first version also deleted the file's parent, on the theory that a copied
     * file lives in a directory of its own. It does not always: the live harness
     * hands `attach` a file it created, and that deletion took the harness's own
     * scratch directory with it -- which is how this was found.
     */
    @Test
    fun `dropping a copy deletes the file and leaves its directory alone`() {
        val directory = java.nio.file.Files.createTempDirectory("dsh-drop").toFile()
        val file = java.io.File(directory, "a.txt").apply { writeText("x") }
        PickedFiles.drop(file.absolutePath)
        assertFalse(file.exists())
        assertTrue("the directory belongs to whoever made it", directory.exists())
        PickedFiles.drop(file.absolutePath)
        PickedFiles.drop(null)
        PickedFiles.drop("")
        assertTrue(directory.delete())
    }

    /** The outbox entry is plain data, so the attachments have to survive the process with it. */
    @Test
    fun `an unsent message keeps its attachments across a restart`() {
        val entry = OutboxEntry(
            rpcId = "r-1",
            sessionId = "s-1",
            text = "",
            mode = "steer",
            attachments = listOf(
                OutboxAttachment(kind = "file", name = "a.pdf", bytes = 12, receiptId = "receipt-1"),
                OutboxAttachment(
                    kind = "image",
                    name = "b.png",
                    bytes = 34,
                    mediaType = "image/png",
                    receiptId = "receipt-2",
                    path = "/data/cache/uploads/x/b.png",
                ),
            ),
        )
        assertEquals(listOf(entry), OutboxCodec.decode(OutboxCodec.encode(listOf(entry))))
    }

    @Test
    fun `an unsent message says what it carries`() {
        val row = OutboxAttachment(kind = "file", name = "a.pdf", bytes = 2048, receiptId = "r").row()
        assertEquals("a.pdf", row.name)
        assertEquals("2.0 kB", row.sizeText)
        assertFalse(row.isImage)
    }

    /**
     * Captured from a Host: a prompt whose content was a text part and a file
     * receipt comes back with the durable reference on the same message.
     */
    @Test
    fun `the words and the file are one message`() {
        val item = toItem(
            event(
                """{"type":"user/message","seq":9,"time":1796541709475,"data":{
                   "content":[
                     {"type":"text","text":"Do not run any tools. Reply with the single word OK."},
                     {"type":"file","attachment":{"attachmentId":"sha256:f079d69ecc5ee7f5420172bd2aaec568bbce9ac4796d834453e5e18bcfa6a6bb","name":"probe-notes.md","bytes":24}}],
                   "source":{"kind":"user","rpcId":"6322c69c-a4e3-44b9-a287-f48b891766ff"},
                   "role":"user","id":"33fcce4d-7408-4751-b22b-ae78d55592ca"}}""",
            ),
        )
        val user = item as TranscriptItem.User
        assertEquals("Do not run any tools. Reply with the single word OK.", user.text)
        assertEquals(1, user.attachments.size)
        assertEquals("probe-notes.md", user.attachments.single().name)
        assertEquals("24 B", user.attachments.single().sizeText)
        assertFalse(user.attachments.single().isImage)
    }

    /**
     * A message that was only a file is still a row: before this it decoded to no
     * text and was dropped, so the reader's attachment vanished from the transcript
     * while the agent could see it perfectly well.
     */
    @Test
    fun `a message that is only a file is a row with a chip`() {
        val item = toItem(
            event(
                """{"type":"user/message","seq":10,"time":1,"data":{
                   "content":[{"type":"file","attachment":{"attachmentId":"sha256:aa","name":"data.csv","bytes":4096}}],
                   "source":{"kind":"user","rpcId":"r-2"},"role":"user","id":"m-1"}}""",
            ),
        )
        val user = item as TranscriptItem.User
        assertEquals("", user.text)
        assertEquals("data.csv", user.attachments.single().name)
        assertEquals("4.0 kB", user.attachments.single().sizeText)
    }

    /** An image keeps the id `session/attachment` reads it back by, and its type. */
    @Test
    fun `an image keeps its type and the id it can be read back by`() {
        val item = toItem(
            event(
                """{"type":"user/message","seq":26,"time":1,"data":{
                   "content":[{"type":"image","attachment":{"attachmentId":"sha256:8581e78087dce3ca1c5c43155ba55e2e675a909507a73e326bb26089451bbe51","mediaType":"image/png","width":8,"height":8,"bytes":89,"name":"probe.png"}}],
                   "source":{"kind":"user","rpcId":"r-3"},"role":"user","id":"m-2"}}""",
            ),
        )
        val attachment = (item as TranscriptItem.User).attachments.single()
        assertTrue(attachment.isImage)
        assertEquals("image/png", attachment.mediaType)
        assertEquals("sha256:8581e78087dce3ca1c5c43155ba55e2e675a909507a73e326bb26089451bbe51", attachment.attachmentId)
        assertEquals("89 B", attachment.sizeText)
    }

    /** A machine's message is a notice card, whatever it carries. */
    @Test
    fun `an attachment on a plugin message is not a person's bubble`() {
        val item = toItem(
            event(
                """{"type":"user/message","seq":11,"time":1,"data":{
                   "content":[{"type":"file","attachment":{"attachmentId":"sha256:bb","name":"artifacts.zip","bytes":10}}],
                   "source":{"kind":"plugin","plugin":"tool-jobs"},"role":"user","id":"m-3"}}""",
            ),
        )
        assertTrue("it stayed machinery: ${item?.let { it::class.simpleName }}", item is TranscriptItem.Notice)
    }
}
