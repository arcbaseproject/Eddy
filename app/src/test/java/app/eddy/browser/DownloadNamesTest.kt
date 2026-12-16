package app.eddy.browser

import app.eddy.browser.downloads.DownloadNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadNamesTest {
    @Test fun flagsInstallersAndScripts() {
        listOf("app.apk", "Setup.EXE", "run.sh", "tool.msi", "payload.Jar", "thing.bat").forEach {
            assertTrue(it, DownloadNames.isExecutable(it))
        }
    }

    @Test fun leavesOrdinaryFilesAlone() {
        listOf("report.pdf", "photo.jpeg", "archive.zip", "notes.txt", "noextension", "trailing.").forEach {
            assertFalse(it, DownloadNames.isExecutable(it))
        }
    }

    @Test fun looksAtTheLastExtensionOnly() {
        assertTrue(DownloadNames.isExecutable("invoice.pdf.apk"))
        assertFalse(DownloadNames.isExecutable("apk.pdf"))
    }

    @Test fun plainFilenameIsTakenAsWritten() {
        assertEquals("50% off.pdf", DownloadNames.forResponse("attachment; filename=\"50% off.pdf\"", ""))
        assertEquals("a+b.txt", DownloadNames.forResponse("attachment; filename=\"a+b.txt\"", ""))
    }

    @Test fun percentEncodedPlainFilenameIsDecoded() {
        val encoded = "%D0%9E%D1%82%D1%87%D1%91%D1%82%202026.pdf"
        assertEquals("Отчёт 2026.pdf", DownloadNames.forResponse("attachment; filename=\"$encoded\"", ""))
        assertEquals("Отчёт 2026.pdf", DownloadNames.forResponse("attachment; filename=$encoded", ""))
        // Windows-1251 bytes are not UTF-8, so the name is left alone instead of turning into replacement characters.
        assertEquals("%CE%F2.pdf", DownloadNames.forResponse("attachment; filename=%CE%F2.pdf", ""))
    }

    @Test fun onlyInlineWebPdfsOpenInTheReader() {
        val url = "https://example.org/a"
        assertTrue(DownloadNames.opensInReader(url, "", "application/pdf"))
        assertTrue(DownloadNames.opensInReader(url, "inline; filename=\"attachment.pdf\"", "Application/PDF; charset=binary"))
        assertFalse(DownloadNames.opensInReader(url, "Attachment; filename=a.pdf", "application/pdf"))
        assertFalse(DownloadNames.opensInReader(url, "", "application/octet-stream"))
        assertFalse(DownloadNames.opensInReader("blob:https://example.org/1", "", "application/pdf"))
    }

    @Test fun pdfNameHasOneExtensionAndFits() {
        assertEquals("a.pdf", DownloadNames.forPdf("a.PDF"))
        assertEquals("setup.apk.pdf", DownloadNames.forPdf("setup.apk"))
        assertEquals("document.pdf", DownloadNames.forPdf(" "))
        assertEquals(84, DownloadNames.forPdf("x".repeat(300)).length)
    }

    @Test fun extendedFilenameIsDecoded() {
        assertEquals("€ rates.pdf", DownloadNames.forResponse("attachment; filename*=UTF-8''%E2%82%AC%20rates.pdf", ""))
    }

    @Test fun phpEndpointUsesExtendedNameEvenAfterPlainFallback() {
        val header = "attachment; filename = download.php; filename* = UTF-8'en'report%20final.pdf"
        assertEquals("report final.pdf", DownloadNames.forDownload("https://example.org/get.php", header, "application/octet-stream"))
        assertEquals("a;b.pdf", DownloadNames.forResponse("attachment; filename=\"a;b.pdf\"", ""))
    }

    @Test fun dispositionNameSurvivesGenericType() {
        // tikcdn.io (ssstik.io) serves its .mp4 files as application/octet-stream.
        assertEquals(
            "ssstik.io_@tiktok_1790735776421.mp4",
            DownloadNames.forDownload("https://tikcdn.io/ssstik/7106594312292453675", "attachment; filename=ssstik.io_@tiktok_1790735776421.mp4", "application/octet-stream"),
        )
    }
}
