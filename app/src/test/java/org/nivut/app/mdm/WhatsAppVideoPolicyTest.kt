package org.nivut.app.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The selective WhatsApp video/GIF block must delete ONLY videos and GIFs and preserve everything
 * else WhatsApp stores — audio and voice notes, documents (PDF), and images including `.webp`
 * stickers. [WhatsAppMediaCleaner] deletes a file iff [WhatsAppVideoPolicy.isVideoOrGifFileName]
 * returns true, so that predicate is the whole preservation contract and is pinned here.
 */
class WhatsAppVideoPolicyTest {

    @Test
    fun `deletes every targeted video and gif extension, case-insensitively`() {
        val deleted = listOf(
            "VID-20240101.mp4",
            "clip.MP4",
            "old.3gp",
            "movie.mkv",
            "recording.mov",
            "legacy.avi",
            "web.webm",
            "funny.gif",
            "many.dots.in.name.mp4"
        )
        for (name in deleted) {
            assertTrue("should delete $name", WhatsAppVideoPolicy.isVideoOrGifFileName(name))
        }
    }

    @Test
    fun `preserves audio, voice notes, documents and images including webp stickers`() {
        val kept = listOf(
            // audio / voice notes
            "PTT-20240101.opus",
            "song.mp3",
            "clip.m4a",
            "sound.aac",
            "voice.ogg",
            "rec.wav",
            // documents
            "invoice.pdf",
            "report.doc",
            "report.docx",
            "sheet.xlsx",
            // images and stickers
            "photo.jpg",
            "image.jpeg",
            "pic.png",
            "sticker.webp",
            // edge cases: no extension, trailing dot, hidden-style
            "README",
            "file.",
            "archive.zip"
        )
        for (name in kept) {
            assertFalse("should preserve $name", WhatsAppVideoPolicy.isVideoOrGifFileName(name))
        }
    }

    @Test
    fun `extension set is exactly the video and gif types and excludes lookalikes`() {
        assertEquals(
            setOf("mp4", "3gp", "mkv", "mov", "avi", "webm", "gif"),
            WhatsAppVideoPolicy.VIDEO_GIF_EXTENSIONS
        )
        // webp (sticker/image) and webm (video) differ by one letter: only webm is targeted.
        assertTrue("webm" in WhatsAppVideoPolicy.VIDEO_GIF_EXTENSIONS)
        assertFalse("webp" in WhatsAppVideoPolicy.VIDEO_GIF_EXTENSIONS)
        for (safe in listOf("opus", "mp3", "m4a", "pdf", "jpg", "png", "webp", "ogg")) {
            assertFalse(safe in WhatsAppVideoPolicy.VIDEO_GIF_EXTENSIONS)
        }
    }

    @Test
    fun `dns layer blocks only the gif sources`() {
        assertEquals(listOf("tenor.com", "giphy.com"), WhatsAppVideoPolicy.BLOCK_DOMAINS)
    }
}
