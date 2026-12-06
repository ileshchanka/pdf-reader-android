package com.example.pdfreader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import kotlin.math.roundToInt

/**
 * Миниатюры первых страниц для главного экрана. Кэш в памяти и на диске (cacheDir/thumbs),
 * чтобы при каждом запуске не открывать заново все недавние PDF.
 */
class Thumbnails(context: Context) {
    private val appContext = context.applicationContext
    private val dir = File(appContext.cacheDir, "thumbs")

    private val memory = object : LruCache<String, Bitmap>(cacheSizeBytes()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /** Одновременно открываем не больше двух PDF. */
    private val renderPermits = Semaphore(2)

    /** Миниатюра из памяти без ожидания (или null). */
    fun peek(uri: Uri): Bitmap? = memory.get(uri.toString())

    /** Миниатюра из памяти, с диска или свежеотрисованная; null, если файл не открывается. */
    suspend fun load(uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
        peek(uri)?.let { return@withContext it }
        val file = fileFor(uri)
        val bitmap = BitmapFactory.decodeFile(file.path)
            ?: renderPermits.withPermit { renderFirstPage(uri) }?.also { save(file, it) }
        bitmap?.also { memory.put(uri.toString(), it) }
    }

    /** Сохраняет миниатюру, отрисованную ридером при открытии файла (файл мог измениться). */
    suspend fun put(uri: Uri, bitmap: Bitmap) = withContext(Dispatchers.IO) {
        memory.put(uri.toString(), bitmap)
        save(fileFor(uri), bitmap)
    }

    /** Удаляет миниатюры файлов, которых больше нет в списке недавних. */
    suspend fun retain(uris: Collection<Uri>) = withContext(Dispatchers.IO) {
        val keys = uris.mapTo(HashSet()) { it.toString() }
        memory.snapshot().keys.filterNot { it in keys }.forEach { memory.remove(it) }
        val names = uris.mapTo(HashSet()) { fileFor(it).name }
        // .tmp не трогаем: его может прямо сейчас записывать load().
        dir.listFiles { f -> f.name.endsWith(".jpg") && f.name !in names }?.forEach { it.delete() }
    }

    private fun renderFirstPage(uri: Uri): Bitmap? = try {
        val pfd = appContext.contentResolver.openFileDescriptor(uri, "r")
        if (pfd == null) {
            null
        } else {
            val renderer = try {
                PdfRenderer(pfd)
            } catch (e: Throwable) {
                pfd.close()
                throw e
            }
            try {
                if (renderer.pageCount == 0) null
                else renderer.openPage(0).let { page ->
                    try {
                        renderThumbnail(page)
                    } finally {
                        page.close()
                    }
                }
            } finally {
                renderer.close() // закрывает и файловый дескриптор
            }
        }
    } catch (e: Exception) {
        null // файл удалён, нет доступа, пароль или битый PDF — покажем заглушку
    }

    private fun save(file: File, bitmap: Bitmap) {
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, file.name + ".tmp")
            tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            if (!tmp.renameTo(file)) tmp.delete()
        }
    }

    private fun fileFor(uri: Uri): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(uri.toString().toByteArray())
        val hex = digest.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        return File(dir, "$hex.jpg")
    }

    private companion object {
        fun cacheSizeBytes(): Int =
            (Runtime.getRuntime().maxMemory() / 16).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}

/** Ширина миниатюры в пикселях. */
private const val THUMB_WIDTH = 360

/** Рисует миниатюру страницы шириной [THUMB_WIDTH] (высота не больше двух ширин). */
fun renderThumbnail(page: PdfRenderer.Page): Bitmap {
    val pageWidth = page.width.coerceAtLeast(1).toFloat()
    val pageHeight = page.height.coerceAtLeast(1).toFloat()
    val scale = minOf(THUMB_WIDTH / pageWidth, THUMB_WIDTH * 2 / pageHeight)
    val bitmap = Bitmap.createBitmap(
        (pageWidth * scale).roundToInt().coerceAtLeast(1),
        (pageHeight * scale).roundToInt().coerceAtLeast(1),
        Bitmap.Config.ARGB_8888,
    )
    bitmap.eraseColor(Color.WHITE)
    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
    return bitmap
}
