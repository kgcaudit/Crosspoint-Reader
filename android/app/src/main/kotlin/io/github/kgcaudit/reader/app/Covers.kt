package io.github.kgcaudit.reader.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import io.github.kgcaudit.reader.data.library.LibraryBook
import io.github.kgcaudit.reader.document.BookId
import io.github.kgcaudit.reader.document.comic.ComicUnit
import io.github.kgcaudit.reader.document.comic.CoverCrop
import io.github.kgcaudit.reader.document.image.ImageSize
import io.github.kgcaudit.reader.ui.design.sampleKeeping
import io.github.kgcaudit.reader.ui.design.sampleWithinPixels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/** 책장에 보일 표지. [image] 가 null 이면 대신 표지. */
class Cover(val image: ImageBitmap?, val custom: Boolean, val hasOwn: Boolean)

/**
 * 책 표지 보관소. 표지는 한 번 만들어 앱 파일 영역에 줄여 둔다 — 책장을 열 때마다 EPUB 을 풀거나 PDF 첫 쪽을 그리면
 * 목록이 늦게 채워진다.
 *
 * - `auto/`: 책에서 꺼낸 표지(EPUB 의 표지 그림 · PDF 첫 쪽). 표지가 없다고 확인된 책은 `.none2` 표시([NONE_MARK])만 남겨 다시 찾지
 *   않는다. 파일을 못 읽은 때(저장소가 빠짐)는 표시를 남기지 않는다 — 다음에 다시 찾는다.
 * - `custom/`: 사람이 고른 그림. 원본을 가리키지 않고 **줄인 사본**을 둔다 — 사진 앱에서 원본을 지우거나 옮겨도 표지가
 *   남아야 하고, 사진 고르기로 받은 읽기 허락은 앱을 다시 켜면 풀린다.
 *
 * 고른 표지가 있으면 책의 표지보다 먼저다. 되돌리면 고른 것만 지운다.
 */
class CoverStore(
    private val dir: File,
    /**
     * 만화 단위(압축 · 그림 폴더)에서 표지를 꺼낸다. 규칙은 [extract] 와 같다. 책 꺼내기를 끝에 두어 뒤따르는 람다로 받는다.
     * 둘째 값은 작품의 넘기는 방향(오→왼이면 true) — 첫 그림이 펼침면이면 어느 반이 앞표지인지 이것으로 정한다.
     */
    private val extractComic: suspend (ComicUnit, Boolean) -> Bitmap? = { _, _ -> null },
    /**
     * 책 표지 파일 이름에 덧붙일 꼬리(0.52.x): 만화로 보는 책은 표지를 앞표지 반만 쓰므로 보기 · 방향마다 다른 파일이다. 꼬리를
     * 이름에 넣지 않으면 방향을 바꿔도 옛 반쪽이 남는다. 책으로 보는 책은 빈 꼬리(옛 파일 그대로).
     */
    private val bookFace: suspend (LibraryBook) -> String = { "" },
    /** 책에서 표지를 꺼낸다. 표지가 없으면 null, 파일을 못 읽으면 예외. */
    private val extract: suspend (LibraryBook) -> Bitmap?,
) {
    private val memory = LruCache<String, Cover>(MEMORY_COVERS)
    private val extracting = Mutex()
    private val _version = MutableStateFlow(0)

    /** 고른 표지가 바뀔 때마다 는다. 책장이 이것을 보고 표지를 다시 읽는다. */
    val version: StateFlow<Int> = _version.asStateFlow()

    /** 메모리에 있으면 기다리지 않고 준다(목록을 다시 그릴 때 깜빡이지 않게). */
    fun cached(book: LibraryBook): Cover? = memory.get(memoryKey(book))

    suspend fun cover(book: LibraryBook): Cover = withContext(Dispatchers.IO) {
        val key = memoryKey(book)
        memory.get(key)?.let { return@withContext it }
        // 한 번에 한 권씩 꺼낸다. PDF 엔진 · 큰 EPUB 을 여러 권 동시에 열면 메모리가 모자란다.
        extracting.withLock {
            memory.get(key)?.let { return@withLock it }
            val version = _version.value
            val custom = File(dir, "custom/${key(book.id)}.jpg").takeIf { it.isFile }?.let(::decodeFile)
            // 표지 이름표를 읽지 못해도(DB 깨짐) 기본 이름표로 — 표지를 그리다 앱이 닫히지 않게.
            val face = runCatching { bookFace(book) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault("")
            val own = ownCover(book.id.value + face, book.sizeBytes, book.displayName) { extract(book) }
            val cover = Cover(custom ?: own.image, custom = custom != null, hasOwn = own.image != null)
            // 꺼내는 사이에 표지를 고르거나 되돌렸으면 담지 않는다 — 고르기 전에 읽은 옛 표지가 메모리에 남아, 바꿨다는
            // 알림이 뜬 뒤에도 책장에 옛 표지가 보였다. 못 읽은 책도 담지 않는다 — 저장소가 돌아오면 다시 찾아야 한다.
            // 담은 뒤에 다시 본다: [changed] 가 판을 먼저 올리고 비우므로, 어느 순서로 겹쳐도 옛 표지가 남지 않는다.
            if (own.settled) {
                memory.put(key, cover)
                if (version != _version.value) memory.remove(key)
            }
            cover
        }
    }

    /**
     * 사람이 고른 작품 표지(0.47.0, 사용자 결정 ⑪)를 메모리에서. 아직 안 읽었으면 null, 읽었는데 없으면 [Cover.image] 가 null.
     * 작품 표지는 작품 이름 열쇠로 둔다 — 화 · 권 파일을 다시 받아도(크기가 바뀌어도) 고른 표지가 남는다.
     */
    fun cachedWork(workKey: String): Cover? = memory.get(workMemoryKey(workKey))

    suspend fun work(workKey: String): Cover = withContext(Dispatchers.IO) {
        memory.get(workMemoryKey(workKey))?.let { return@withContext it }
        val version = _version.value
        val custom = File(dir, "custom/${key(workId(workKey))}.jpg").takeIf { it.isFile }?.let(::decodeFile)
        val cover = Cover(custom, custom = custom != null, hasOwn = true)
        memory.put(workMemoryKey(workKey), cover)
        if (version != _version.value) memory.remove(workMemoryKey(workKey))
        cover
    }

    /**
     * 화면에서 고른 장면을 표지로 둔다(장면에서 고르기). 사진에서 고르기([setCustom])와 같은 자리에 줄여 둔다. 저장하지
     * 못하면 false 이고 아무것도 바꾸지 않는다.
     */
    suspend fun setCustom(id: BookId, bitmap: Bitmap): Boolean = withContext(Dispatchers.IO) {
        if (!writeJpeg(scaleToHeight(bitmap), File(dir, "custom/${key(id)}.jpg"))) return@withContext false
        changed()
        true
    }

    /**
     * 만화 단위의 표지(메모리에 있을 때만). 작품의 고른 표지는 [cachedWork] — 화 · 권의 표지는 그림이 곧 표지다.
     * [rightToLeft] 는 작품의 넘기는 방향 — 펼침면 표지는 방향마다 다른 반이다.
     */
    fun cachedComic(unit: ComicUnit, rightToLeft: Boolean = false): ImageBitmap? = memory.get(comicKey(unit, rightToLeft))?.image

    /** 만화 단위의 표지. 없거나 못 읽으면 null(대신 표지). 책 표지와 같은 줄에 서서 한 번에 하나씩 꺼낸다. */
    suspend fun comic(unit: ComicUnit, rightToLeft: Boolean = false): ImageBitmap? = withContext(Dispatchers.IO) {
        val key = comicKey(unit, rightToLeft)
        memory.get(key)?.let { return@withContext it.image }
        extracting.withLock {
            memory.get(key)?.let { return@withLock it.image }
            // 표지 항목을 열쇠에 넣는다 — 살피기 전(표지 모름)에 "없음" 으로 굳힌 표시가 살핀 뒤에도 남지 않게. "comic3" 은
            // 펼침면 표지를 앞표지 반만 쓰는(0.52.x) 표지다 — 앞의 열쇠("comic2", 긴 그림 자르기)면 저장해 둔 두 쪽짜리 띠가
            // 그대로 나왔다. 오→왼은 꼬리를 달아 따로 둔다: 방향을 바꾸면 다른 반이 앞표지라, 한 파일이면 옛 반이 남는다.
            val name = "comic3|${unit.id}|${unit.contents?.cover}" + if (rightToLeft) "|rtl" else ""
            val own = ownCover(name, unit.sizeBytes, unit.name) { extractComic(unit, rightToLeft) }
            if (own.settled) memory.put(key, Cover(own.image, custom = false, hasOwn = own.image != null))
            own.image
        }
    }

    /**
     * 사람이 고른 그림을 표지로 둔다. 그림으로 읽히지 않으면(그림이 아닌 파일 · 깨진 파일) · 저장하지 못하면(저장 공간
     * 부족) false 이고 아무것도 바꾸지 않는다 — 깨진 그림으로 멀쩡한 표지를 덮지 않는다.
     */
    suspend fun setCustom(id: BookId, input: () -> InputStream?): Boolean = withContext(Dispatchers.IO) {
        // runCatching 은 Error(메모리 부족)까지 받는다 — 고른 그림이 너무 커도 "쓸 수 없습니다" 로 끝난다.
        val bitmap = runCatching { input()?.use { decodeScaled(it.readBytes()) } }.getOrNull() ?: return@withContext false
        if (!writeJpeg(bitmap, File(dir, "custom/${key(id)}.jpg"))) return@withContext false
        changed()
        true
    }

    suspend fun clearCustom(id: BookId) = withContext(Dispatchers.IO) {
        File(dir, "custom/${key(id)}.jpg").delete()
        changed()
    }

    /**
     * 옮긴 파일(0.50.0)의 고른 표지를 새 자리로. 고른 표지는 파일 주소로 찾아서, 옮기지 않으면 진도는 따라왔는데 표지만
     * 원래 표지로 돌아갔다. 새 자리에 이미 고른 표지가 있으면 그것을 둔다. [moved] 는 (옛 id, 새 id).
     */
    fun moveCustom(moved: List<Pair<BookId, BookId>>) {
        var any = false
        for ((from, to) in moved) {
            val src = File(dir, "custom/${key(from)}.jpg")
            val dst = File(dir, "custom/${key(to)}.jpg")
            if (src.isFile && !dst.exists() && src.renameTo(dst)) any = true
        }
        if (any) changed()
    }

    /**
     * 책을 만화로 · 책으로 보기, 만화로 보는 책의 넘기는 방향을 바꿨다 — 그 책의 표지가 다른 반이 된다. 파일은 꼬리([bookFace])로
     * 이미 갈리니 메모리만 비우고 책장이 다시 읽게 한다. 비우지 않으면 앱을 다시 켤 때까지 옛 표지가 보였다.
     */
    fun facesChanged() = changed()

    private fun changed() {
        // 어느 책의 메모리 항목인지는 크기까지 붙은 열쇠라 여기서 모른다. 표지 고르기는 드물어 통째로 비운다.
        _version.value++
        memory.evictAll()
    }

    /** 책에서 꺼낸 표지. [settled] 가 false 면 책을 못 읽어 모르는 것이다 — 담아 두지 않고 다음에 다시 찾는다. */
    private class Own(val image: ImageBitmap?, val settled: Boolean)

    private suspend fun ownCover(id: String, sizeBytes: Long?, name: String, extract: suspend () -> Bitmap?): Own {
        // 파일 크기를 열쇠에 넣는다 — 같은 이름으로 개정판을 덮어쓰면 옛 판의 표지가 계속 보였다.
        val key = key(id, sizeBytes)
        val file = File(dir, "auto/$key.jpg")
        if (file.isFile) {
            // 읽히지 않는 표지 파일(쓰다 공간이 모자라 반쪽만 남은 것)은 지우고 다시 꺼낸다 — 두면 대신 표지에 영영 갇힌다.
            decodeFile(file)?.let { return Own(it, settled = true) }
            file.delete()
        }
        // 표지 없음 표시에 세대를 붙인다. 찾는 법이 넓어지면(0.62.4: 표시 없는 EPUB 은 첫 장의 첫 그림) 옛 표시를 믿지 않고 다시
        // 찾는다 — 그대로 두면 이미 글자 카드가 된 책은 고친 판에서도 영영 글자 카드였다.
        File(dir, "auto/$key.none").delete()
        val none = File(dir, "auto/$key.$NONE_MARK")
        if (none.exists()) return Own(null, settled = true)
        val bitmap = try {
            extract()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 오류(Error)까지 받는다: 큰 표지 그림이 메모리를 넘기거나(OutOfMemoryError) 엔진이 깨진 PDF 에서 무너져도,
            // 표지 하나 때문에 책장이 닫히면 안 된다 — 대신 표지를 보이면 된다.
            android.util.Log.w("OloCovers", "cover of $name unreadable", e)
            return Own(null, settled = false)
        }
        if (bitmap == null) {
            // 표시를 못 남겨도(저장 공간 부족) 표지가 없다는 것은 안다. 다음 실행에 한 번 더 찾을 뿐이다.
            runCatching { none.parentFile?.mkdirs(); none.createNewFile() }
            return Own(null, settled = true)
        }
        val scaled = scaleToHeight(bitmap)
        writeJpeg(scaled, file)
        return Own(scaled.asImageBitmap(), settled = true)
    }

    private fun decodeFile(file: File): ImageBitmap? = BitmapFactory.decodeFile(file.path)?.asImageBitmap()

    /** 줄인 표지를 쓴다. 저장 공간이 모자라 못 쓰면 false — 표지 하나 때문에 앱이 닫히면 안 된다. */
    private fun writeJpeg(bitmap: Bitmap, file: File): Boolean {
        val tmp = File(file.path + ".tmp")
        return try {
            file.parentFile?.mkdirs()
            // compress 는 쓰기에 실패해도(저장 공간 부족) 예외 없이 false 만 돌려준다 — 보지 않으면 빈 파일을 표지로 바꿔 끼우고
            // "표지를 바꿨습니다" 라고 했다.
            val written = tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
            if (!written) {
                tmp.delete()
                return false
            }
            // 다 쓴 뒤 바꿔 끼운다 — 쓰다 멈추면(앱이 닫힘) 반쪽 그림이 표지로 남는다.
            tmp.renameTo(file)
        } catch (e: java.io.IOException) {
            android.util.Log.w("OloCovers", "cannot write ${file.name}", e)
            tmp.delete()
            false
        }
    }

    companion object {
        /** 표지를 둘 높이(픽셀). 책장의 큰 표지(약 150dp)를 xxhdpi 에서 흐리지 않게 그리는 만큼. */
        const val COVER_HEIGHT = 480
        private const val JPEG_QUALITY = 85
        private const val MEMORY_COVERS = 64

        /** 고른 표지는 책마다 하나(파일을 바꿔도 사람이 고른 것은 남는다), 책의 표지는 파일 크기마다 하나. */
        private fun key(id: BookId): String = key(id.value, null)

        private fun key(id: String, sizeBytes: Long?): String =
            java.security.MessageDigest.getInstance("SHA-1")
                .digest((if (sizeBytes == null) id else "$id|$sizeBytes").toByteArray())
                .joinToString("") { "%02x".format(it) }.take(20)

        /** 표지 찾는 법을 넓히면 올린다. */
        private const val NONE_MARK = "none2"

        private fun memoryKey(book: LibraryBook) = "${book.id.value}|${book.sizeBytes}"

        /** 작품의 고른 표지를 책 표지와 같은 곳에 두는 이름. 책 id(파일 주소)와 겹치지 않게 앞에 붙인다. */
        fun workId(workKey: String): BookId = BookId("comic-work|$workKey")

        private fun workMemoryKey(workKey: String) = "work|$workKey"

        private fun comicKey(unit: ComicUnit, rightToLeft: Boolean) = "comic|${unit.id}|${unit.sizeBytes}|${unit.contents?.cover}|$rightToLeft"

        /**
         * 그림 바이트를 표지 크기로 읽는다. 먼저 크기만 재고 알맞게 솎아 읽는다 — 폰 사진(4000×3000)을 통째로 풀면
         * 48MB 라 메모리가 모자란다. 그림이 아니면 null.
         */
        fun decodeScaled(bytes: ByteArray): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val byHeight = sampleKeeping(bounds.outWidth, bounds.outHeight, 0, COVER_HEIGHT)
            // 가로로 아주 긴 그림(파노라마)은 높이만 보면 통째로 풀린다(20000×500 → 40MB) — 폭으로도 솎는다.
            val sample = sampleKeeping(bounds.outWidth, bounds.outHeight, MAX_COVER_WIDTH, 0, from = byHeight)
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return null
            return scaleToHeight(bitmap)
        }

        /**
         * 만화 표지를 읽는다(0.47.0, 사용자 결정 ⑩). 표지 칸보다 훨씬 긴 그림(웹툰 1화 첫 그림)은 위쪽 빈 바탕을 건너뛰고 첫
         * 칸부터 표지 비율로 잘라 쓴다 — 통째로 넣으면 칸 높이에 맞춰 줄어 가는 막대로 섰다. 보통 그림은 [decodeScaled].
         *
         * 긴 그림을 통째로 풀지 않는다(800×30000 = 96MB). 바탕을 찾을 때는 폭 [PROBE_WIDTH] 로 크게 솎아 풀고, 자른 부분만
         * 띠 풀기로 다시 푼다. [regions] 가 false 거나 띠 풀기가 안 되면 전체를 줄여 풀어 자른다.
         */
        fun decodeComicCover(bytes: ByteArray, regions: Boolean = true, rightToLeft: Boolean = false): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val size = ImageSize(bounds.outWidth, bounds.outHeight)
            // 펼침면(앞 · 뒤표지 한 장)은 앞표지만(0.52.x). 줄여 푼 그림(폭 [MAX_COVER_WIDTH] 이하)에서 같은 비율로 자른다 — 표지
            // 칸은 높이 [COVER_HEIGHT] 라 반쪽도 흐리지 않고, 띠 풀기가 없는 기기 · 시험에서도 같은 길이다.
            if (CoverCrop.front(size.width, size.height, rightToLeft) != 0 until size.width) return decodeScaled(bytes)?.let { front(it, rightToLeft) }
            if (!CoverCrop.isTall(size)) return decodeScaled(bytes)
            val byWidth = sampleKeeping(size.width, size.height, PROBE_WIDTH, 0)
            // 아주 긴 띠는 폭만 보고 솎으면 화소 수가 크다(360×25000 = 36MB) — 화소 수로도 묶는다.
            val probeSample = sampleWithinPixels(size.width, size.height, PROBE_PIXELS, from = byWidth)
            val probe = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = probeSample })
                ?: return null
            val scale = size.height.toFloat() / probe.height
            // 한 줄짜리 그릇 하나를 돌려 쓴다 — 바탕을 지나 첫 칸이 나오면 멈춘다.
            val line = IntArray(probe.width)
            val first = CoverCrop.firstContentRow(probe.height) { y -> line.also { probe.getPixels(it, 0, probe.width, 0, y, probe.width, 1) } }
            val window = CoverCrop.window(size, (first * scale).toInt())
            val sample = sampleKeeping(size.width, window.last - window.first + 1, 0, COVER_HEIGHT)
            val region = if (!regions) null else decodeRegion(bytes, android.graphics.Rect(0, window.first, size.width, window.last + 1), sample)
            if (region != null) return scaleToHeight(region)
            // 띠 풀기가 안 되는 그림: 솎아 푼 것에서 자른다. 폭이 좁아 조금 흐리지만 표지 칸은 작다.
            val y0 = (window.first / scale).toInt().coerceIn(0, probe.height - 1)
            val y1 = ((window.last + 1) / scale).toInt().coerceIn(y0 + 1, probe.height)
            return Bitmap.createBitmap(probe, 0, y0, probe.width, y1 - y0)
        }

        /**
         * 펼침면 그림에서 앞표지만 잘라 낸다([CoverCrop.front]). 펼침면이 아니면 그대로. 책(만화로 보는 PDF · 그림책)의 표지도
         * 이것을 거친다 — 만화와 같은 서재에 서는데 한쪽만 두 쪽짜리 띠면 같은 스캔본이 어디서 열었느냐로 달라 보인다.
         */
        fun front(bitmap: Bitmap, rightToLeft: Boolean): Bitmap {
            val cols = CoverCrop.front(bitmap.width, bitmap.height, rightToLeft)
            if (cols.isEmpty() || (cols.first == 0 && cols.last == bitmap.width - 1)) return bitmap
            return Bitmap.createBitmap(bitmap, cols.first, 0, cols.last - cols.first + 1, bitmap.height)
        }

        /** 긴 그림에서 바탕을 찾을 때 솎아 푸는 폭. 칸 테두리(2~3px)가 솎아도 남을 만큼. */
        private const val PROBE_WIDTH = 200

        /** 바탕을 찾을 때 솎아 푼 그림의 최대 화소 수(4MB). */
        private const val PROBE_PIXELS = 1_000_000L

        private fun scaleToHeight(bitmap: Bitmap): Bitmap {
            // 높이 [COVER_HEIGHT], 폭은 [MAX_COVER_WIDTH] 를 넘지 않게. 표지 칸은 세로로 길어 그보다 넓으면 어차피 줄여 그린다.
            val scale = minOf(COVER_HEIGHT.toFloat() / bitmap.height, MAX_COVER_WIDTH.toFloat() / bitmap.width, 1f)
            if (scale >= 1f) return bitmap
            val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
            val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
            return Bitmap.createScaledBitmap(bitmap, width, height, true)
        }

        /** 표지를 둘 최대 폭. 표지 칸 비율(1:1.45)보다 두 배쯤 넓은 그림까지 흐리지 않게. */
        private const val MAX_COVER_WIDTH = COVER_HEIGHT * 2
    }
}
