package io.github.kgcaudit.reader.document.epub

import io.github.kgcaudit.reader.document.BookFormat
import io.github.kgcaudit.reader.document.BookId
import io.github.kgcaudit.reader.document.Locator
import io.github.kgcaudit.reader.document.SeekableSource
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** EPUB 를 인메모리로 조립해 열기까지 통째로 검증한다. 기기도 파일도 필요 없다. */
class EpubDocumentTest {

    // ── EPUB 조립 도우미 ────────────────────────────────────────────

    private fun epub(vararg entries: Pair<String, String>): ByteArray =
        epubBytes(*entries.map { (name, body) -> name to body.toByteArray() }.toTypedArray())

    /** 항목을 바이트 그대로 담는다 — UTF-8 이 아닌 본문을 넣을 때. */
    private fun epubBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            // mimetype 은 규격상 첫 엔트리이고 무압축이어야 한다.
            val mime = "application/epub+zip".toByteArray()
            zip.putNextEntry(
                ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED
                    size = mime.size.toLong()
                    compressedSize = mime.size.toLong()
                    crc = CRC32().apply { update(mime) }.value
                },
            )
            zip.write(mime)
            zip.closeEntry()

            entries.forEach { (name, body) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(body)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun container(opfPath: String = "OEBPS/content.opf") =
        "META-INF/container.xml" to
            """<container><rootfiles><rootfile full-path="$opfPath"/></rootfiles></container>"""

    private fun open(bytes: ByteArray, name: String = "book.epub") =
        EpubDocument.open(BookId("t"), name, SeekableSource.of(bytes))

    private val epub3Opf = """
        <?xml version="1.0" encoding="UTF-8"?>
        <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
          <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
            <dc:title>어린 왕자</dc:title>
            <dc:creator>생텍쥐페리</dc:creator>
            <dc:language>ko</dc:language>
          </metadata>
          <manifest>
            <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
            <item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
            <item id="c2" href="text/ch2.xhtml" media-type="application/xhtml+xml"/>
          </manifest>
          <spine><itemref idref="c1"/><itemref idref="c2"/></spine>
        </package>
    """.trimIndent()

    private val nav = """
        <html><body><nav epub:type="toc"><ol>
          <li><a href="text/ch1.xhtml">제1장</a>
            <ol><li><a href="text/ch1.xhtml#s2">1.2 절</a></li></ol>
          </li>
          <li><a href="text/ch2.xhtml">제2장</a></li>
        </ol></nav></body></html>
    """.trimIndent()

    private fun epub3(): ByteArray = epub(
        container(),
        "OEBPS/content.opf" to epub3Opf,
        "OEBPS/nav.xhtml" to nav,
        "OEBPS/text/ch1.xhtml" to "<html><body><p>제1장 본문</p></body></html>",
        "OEBPS/text/ch2.xhtml" to "<html><body><p>제2장 본문</p></body></html>",
    )

    // ── 기본 경로 ───────────────────────────────────────────────────

    @Test
    fun `metadata comes from the opf`() {
        open(epub3()).use { doc ->
            assertEquals("어린 왕자", doc.meta.title)
            assertEquals("생텍쥐페리", doc.meta.author)
            assertEquals("ko", doc.meta.language)
            assertEquals(BookFormat.EPUB, doc.meta.format)
        }
    }

    @Test
    fun `spine follows reading order and carries entry sizes`() = runTest {
        open(epub3()).use { doc ->
            val spine = doc.spine()
            assertEquals(listOf(0, 1), spine.map { it.index })
            assertEquals(
                listOf("OEBPS/text/ch1.xhtml", "OEBPS/text/ch2.xhtml"),
                spine.map { it.href },
            )
            assertTrue(spine.all { it.sizeBytes > 0 }, "크기가 채워지지 않았다: $spine")
        }
    }

    @Test
    fun `chapter content is decoded as utf8`() = runTest {
        open(epub3()).use { doc ->
            assertTrue(doc.openChapter(0).use { it.readText() }.contains("제1장 본문"))
            assertTrue(doc.openChapter(1).use { it.readText() }.contains("제2장 본문"))
        }
    }

    @Test
    fun `the epub3 nav supplies the outline with depth and anchors`() = runTest {
        open(epub3()).use { doc ->
            val toc = doc.outline()
            assertEquals(listOf("제1장", "1.2 절", "제2장"), toc.map { it.label })
            assertEquals(listOf(0, 1, 0), toc.map { it.depth })
            assertEquals(
                listOf(Locator.Reflow(0, 0), Locator.Reflow(0, 0), Locator.Reflow(1, 0)),
                toc.map { it.locator },
            )
            // 앵커는 조판 단계가 글자 오프셋으로 좁힐 때까지 보존된다.
            assertEquals(listOf(null, "s2", null), toc.map { it.anchor })
        }
    }

    @Test
    fun `resources such as images can be opened by resolved path`() = runTest {
        val bytes = epub(
            container(),
            "OEBPS/content.opf" to epub3Opf,
            "OEBPS/nav.xhtml" to nav,
            "OEBPS/text/ch1.xhtml" to "<p/>",
            "OEBPS/text/ch2.xhtml" to "<p/>",
            "OEBPS/images/a.png" to "PNGDATA",
        )
        open(bytes).use { doc ->
            assertEquals("PNGDATA", doc.openResource("OEBPS/images/a.png")!!.use { String(it.readBytes()) })
            assertNull(doc.openResource("OEBPS/images/missing.png"))
        }
    }

    // ── EPUB 2 경로 ─────────────────────────────────────────────────

    @Test
    fun `an epub2 book reads its outline from the ncx`() = runTest {
        val bytes = epub(
            container("OEBPS/content.opf"),
            "OEBPS/content.opf" to """
                <package version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>구간</dc:title></metadata>
                  <manifest>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    <item id="c1" href="ch1.html" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine toc="ncx"><itemref idref="c1"/></spine>
                </package>
            """.trimIndent(),
            "OEBPS/toc.ncx" to """
                <ncx><navMap><navPoint><navLabel><text>첫 장</text></navLabel>
                <content src="ch1.html"/></navPoint></navMap></ncx>
            """.trimIndent(),
            "OEBPS/ch1.html" to "<p>본문</p>",
        )
        open(bytes).use { doc ->
            assertEquals("구간", doc.meta.title)
            assertEquals(listOf("첫 장"), doc.outline().map { it.label })
            assertEquals(Locator.Reflow(0, 0), doc.outline().single().locator)
        }
    }

    @Test
    fun `an empty nav falls back to the ncx`() = runTest {
        // nav 를 선언했지만 내용이 빈 책이 있다. 목차를 통째로 잃는 것보다 낫다.
        val bytes = epub(
            container(),
            "OEBPS/content.opf" to """
                <package version="3.0">
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine><itemref idref="c1"/></spine>
                </package>
            """.trimIndent(),
            "OEBPS/nav.xhtml" to "<html><body><nav epub:type=\"toc\"><ol/></nav></body></html>",
            "OEBPS/toc.ncx" to """<ncx><navMap><navPoint><navLabel><text>NCX 항목</text></navLabel>
                                  <content src="ch1.xhtml"/></navPoint></navMap></ncx>""",
            "OEBPS/ch1.xhtml" to "<p/>",
        )
        open(bytes).use { doc ->
            assertEquals(listOf("NCX 항목"), doc.outline().map { it.label })
        }
    }

    // ── 깨진 책 견고성 ──────────────────────────────────────────────

    @Test
    fun `a missing container falls back to a conventional opf location`() = runTest {
        // container.xml 은 필수인데도 없는 책이 있다.
        val bytes = epub(
            "OEBPS/content.opf" to epub3Opf,
            "OEBPS/nav.xhtml" to nav,
            "OEBPS/text/ch1.xhtml" to "<p>본문</p>",
            "OEBPS/text/ch2.xhtml" to "<p>본문</p>",
        )
        open(bytes).use { doc ->
            assertEquals("어린 왕자", doc.meta.title)
            assertEquals(2, doc.spine().size)
        }
    }

    @Test
    fun `an opf in an unexpected place is still found`() = runTest {
        val bytes = epub(
            "weird/place/book.opf" to """
                <package version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>기묘한 배치</dc:title></metadata>
                  <manifest><item id="c1" href="a.xhtml" media-type="application/xhtml+xml"/></manifest>
                  <spine><itemref idref="c1"/></spine>
                </package>
            """.trimIndent(),
            "weird/place/a.xhtml" to "<p>본문</p>",
        )
        open(bytes).use { doc ->
            assertEquals("기묘한 배치", doc.meta.title)
            assertEquals(listOf("weird/place/a.xhtml"), doc.spine().map { it.href })
        }
    }

    @Test
    fun `a spine item absent from the archive is skipped`() = runTest {
        // 선언은 있는데 파일이 없는 책이 있다. 여기서 실패하면 나머지가 멀쩡한 책을 잃는다.
        val bytes = epub(
            container(),
            "OEBPS/content.opf" to epub3Opf,
            "OEBPS/nav.xhtml" to nav,
            "OEBPS/text/ch1.xhtml" to "<p>본문</p>",
            // ch2.xhtml 을 일부러 넣지 않는다
        )
        open(bytes).use { doc ->
            assertEquals(listOf("OEBPS/text/ch1.xhtml"), doc.spine().map { it.href })
            // 사라진 챕터를 가리키던 목차 항목도 빠진다(눌러도 아무 일 없는 항목 방지).
            assertEquals(listOf("제1장", "1.2 절"), doc.outline().map { it.label })
        }
    }

    @Test
    fun `a book with no title falls back to the file name`() {
        // 제목이 빈 책이 실제로 있다. 목록에 빈 줄이 생기면 고를 수가 없다.
        val bytes = epub(
            container(),
            "OEBPS/content.opf" to """
                <package version="3.0"><metadata/>
                  <manifest><item id="c1" href="a.xhtml" media-type="application/xhtml+xml"/></manifest>
                  <spine><itemref idref="c1"/></spine></package>
            """.trimIndent(),
            "OEBPS/a.xhtml" to "<p/>",
        )
        open(bytes, name = "제목 없는 책.epub").use { doc ->
            assertEquals("제목 없는 책", doc.meta.title)
            assertNull(doc.meta.author)
        }
    }

    @Test
    fun `a chapter with a utf8 bom does not leak an invisible character`() = runTest {
        val bom = "﻿"
        val bytes = epub(
            container(),
            "OEBPS/content.opf" to """
                <package version="3.0"><metadata/>
                  <manifest><item id="c1" href="a.xhtml" media-type="application/xhtml+xml"/></manifest>
                  <spine><itemref idref="c1"/></spine></package>
            """.trimIndent(),
            "OEBPS/a.xhtml" to "$bom<html><body><p>본문</p></body></html>",
        )
        open(bytes).use { doc ->
            assertEquals('<', doc.openChapter(0).use { it.readText() }.first())
        }
    }

    @Test
    fun `a korean epub saved as euc-kr is read by the encoding its xml declaration names`() = runTest {
        // 규격을 어긴 옛 한국 EPUB: 선언은 euc-kr 로 바르게 적혀 있다. UTF-8 로만 읽어 제목 · 본문이 통째로 깨졌다.
        val euckr = charset("EUC-KR")
        val bytes = epubBytes(
            container().let { it.first to it.second.toByteArray() },
            "OEBPS/content.opf" to """
                <?xml version="1.0" encoding="euc-kr"?>
                <package version="2.0" xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata><dc:title>어린 왕자</dc:title></metadata>
                  <manifest><item id="c1" href="a.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c2" href="b.xhtml" media-type="application/xhtml+xml"/><item id="c3" href="c.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c4" href="d.xhtml" media-type="application/xhtml+xml"/></manifest>
                  <spine><itemref idref="c1"/><itemref idref="c2"/><itemref idref="c3"/><itemref idref="c4"/></spine></package>
            """.trimIndent().toByteArray(euckr),
            "OEBPS/a.xhtml" to "<?xml version='1.0' encoding='EUC-KR' ?><html><body><p>사막에서 만난 여우</p></body></html>".toByteArray(euckr),
            // 선언은 euc-kr 인데 실제로는 UTF-8 로 다시 저장된 장 — 바이트가 말하는 쪽을 믿어야 지금까지처럼 읽힌다.
            "OEBPS/b.xhtml" to "<?xml version=\"1.0\" encoding=\"euc-kr\"?><html><body><p>장미</p></body></html>".toByteArray(),
            // 모르는 인코딩 이름은 UTF-8 로.
            "OEBPS/c.xhtml" to "<?xml version=\"1.0\" encoding=\"x-no-such-charset\"?><p>바오밥</p>".toByteArray(),
            // 같은 경우인데 앞에 4KB 넘는 ASCII(긴 <style>)가 있다 — 4KB 만 보던 때는 한글 바이트를 못 보고 선언대로 CP949 로 읽었다.
            "OEBPS/d.xhtml" to ("<?xml version=\"1.0\" encoding=\"euc-kr\"?><html><head><style>" + "p { margin: 0 }\n".repeat(400) +
                "</style></head><body><p>여우의 비밀</p></body></html>").toByteArray(),
        )
        open(bytes).use { doc ->
            assertEquals("어린 왕자", doc.meta.title)
            assertTrue(doc.openChapter(0).use { it.readText() }.contains("사막에서 만난 여우"))
            assertTrue(doc.openChapter(1).use { it.readText() }.contains("장미"))
            assertTrue(doc.openChapter(2).use { it.readText() }.contains("바오밥"))
            assertTrue(doc.openChapter(3).use { it.readText() }.contains("여우의 비밀"), "앞이 긴 장을 선언대로 CP949 로 읽었다")
        }
    }

    @Test
    fun `asking for a chapter outside the spine fails loudly`() = runTest {
        open(epub3()).use { doc ->
            assertFailsWith<IOException> { doc.openChapter(99) }
        }
    }

    @Test
    fun `a non epub archive fails to open`() {
        val notAnEpub = epub("readme.txt" to "그냥 zip 이다")
        assertFailsWith<IOException> { open(notAnEpub) }
        assertFailsWith<IOException> { open("zip 도 아니다".toByteArray()) }
    }

    @Test
    fun `the cover image is exposed when declared`() {
        val bytes = epub(
            container(),
            "OEBPS/content.opf" to """
                <package version="3.0"><metadata/>
                  <manifest>
                    <item id="cov" href="cover.jpg" media-type="image/jpeg" properties="cover-image"/>
                    <item id="c1" href="a.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine><itemref idref="c1"/></spine></package>
            """.trimIndent(),
            "OEBPS/cover.jpg" to "JPEGDATA",
            "OEBPS/a.xhtml" to "<p/>",
        )
        open(bytes).use { doc ->
            assertNotNull(doc.openCoverImage())
            assertEquals("JPEGDATA", doc.openCoverImage()!!.use { String(it.readBytes()) })
        }
    }

    /** Sigil 0.8.7 이 만든 「또다시 같은 꿈을 꾸었어」 꼴: 표지 표시가 하나도 없고 첫 장이 숨긴 제목 + 앞 · 뒤표지 그림. */
    private fun unmarked(firstChapter: String, extraManifest: String = "", meta: String = "") = epub(
        container(),
        "OEBPS/content.opf" to """
            <package version="2.0"><metadata>$meta</metadata>
              <manifest>
                <item id="cover.xhtml" href="Text/cover.xhtml" media-type="application/xhtml+xml"/>
                <item id="ch1" href="Text/ch1.xhtml" media-type="application/xhtml+xml"/>
                <item id="cover_front.jpg" href="Images/cover_front.jpg" media-type="image/jpeg"/>
                <item id="cover_rear.jpg" href="Images/cover_rear.jpg" media-type="image/jpeg"/>
                $extraManifest
              </manifest>
              <spine><itemref idref="cover.xhtml"/><itemref idref="ch1"/></spine><guide/></package>
        """.trimIndent(),
        "OEBPS/Text/cover.xhtml" to firstChapter,
        "OEBPS/Text/ch1.xhtml" to """<html><body><p>본문</p><img src="../Images/inside.jpg"/></body></html>""",
        "OEBPS/Images/cover_front.jpg" to "FRONT",
        "OEBPS/Images/cover_rear.jpg" to "REAR",
        "OEBPS/Images/inside.jpg" to "INSIDE",
        "OEBPS/Images/marked.jpg" to "MARKED",
    )

    private fun EpubDocument.coverText(): String? = openCoverImage()?.use { String(it.readBytes()) }

    @Test
    fun `a book without any cover mark uses the first picture of its first chapter`() {
        // 0.62.3 까지 서재에서 글자 카드였다(iOS 실기기 보고). 숨긴 제목 · 뒤표지가 함께 있어도 앞표지(첫 그림)를 고른다.
        val bytes = unmarked(
            """<html><body><h1 class="none">처음으로</h1><div class="center"><img src="../Images/cover_front.jpg"/></div>
               <div><img src="../Images/cover_rear.jpg"/></div></body></html>""",
        )
        open(bytes).use { assertEquals("FRONT", it.coverText()) }
        // SVG 로 감싼 표지(<image xlink:href>)도 같다.
        val svg = unmarked(
            """<html><body><svg xmlns:xlink="http://www.w3.org/1999/xlink"><image xlink:href="../Images/cover_front.jpg"/></svg></body></html>""",
        )
        open(svg).use { assertEquals("FRONT", it.coverText()) }
        // 첫 그림의 링크가 깨졌으면 다음 그림으로 — 없는 파일을 표지로 집지 않는다.
        val broken = unmarked("""<html><body><img src="../Images/missing.jpg"/><img src="../Images/cover_rear.jpg"/></body></html>""")
        open(broken).use { assertEquals("REAR", it.coverText()) }
    }

    @Test
    fun `a first chapter without pictures leaves the book without a cover`() {
        // 뒤 장의 그림(본문 삽화)을 표지로 끌어오지 않는다 — 이름 표지가 낫다.
        open(unmarked("""<html><body><h1>1장</h1><p>글만 있다.</p></body></html>""")).use { assertNull(it.coverText()) }
    }

    @Test
    fun `a marked cover still wins over the first picture`() {
        val meta = unmarked(
            """<html><body><img src="../Images/cover_front.jpg"/></body></html>""",
            extraManifest = """<item id="mk" href="Images/marked.jpg" media-type="image/jpeg"/>""",
            meta = """<meta name="cover" content="mk"/>""",
        )
        open(meta).use { assertEquals("MARKED", it.coverText()) }
    }
}
