package com.sloplvi.vault

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/**
 * Thumbnails, with an in-memory cache only — nothing decrypted is written to disk, so the
 * on-disk vault stays fully encrypted. Everything is read through [Crypto].
 */
object Thumbs {
    private const val SIZE = 400
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val durations = HashMap<String, Long>()

    /** Drops decoded thumbnails from memory (called when the vault locks). */
    fun clearMemory() {
        cache.evictAll()
        synchronized(durations) { durations.clear() }
    }

    private fun key(item: MediaItem) = if (item.isPublic) "PUB/${item.name}@${item.modified}" else "${item.type.name}/${item.name}"
    fun cached(item: MediaItem): Bitmap? = cache.get(key(item))

    fun load(view: ImageView, item: MediaItem, onDuration: ((Long) -> Unit)? = null) {
        val k = key(item)
        view.tag = k
        val hit = cache.get(k)
        if (hit != null) {
            view.setImageBitmap(hit)
            synchronized(durations) { durations[k] }?.let { onDuration?.invoke(it) }
            return
        }
        view.setImageDrawable(null)
        val ctx = view.context.applicationContext
        pool.execute {
            if (view.tag != k) return@execute               // scrolled away before we got to it: skip the work
            // fast path: a small encrypted thumbnail saved on an earlier visit
            val stored = if (item.isPublic) null else readStored(ctx, item)   // public items: memory cache only
            val bmp: Bitmap?
            val dur: Long?
            if (stored != null) {
                bmp = stored.first; dur = stored.second
            } else {
                bmp = thumbnail(ctx, item)
                dur = if (item.type == MediaType.VIDEO) videoDuration(ctx, item) else null
                if (bmp != null && !item.isPublic) writeStored(ctx, item, bmp, dur)
            }
            if (bmp != null) cache.put(k, bmp)
            if (dur != null) synchronized(durations) { durations[k] = dur }
            main.post {
                if (view.tag == k) {
                    view.setImageBitmap(bmp)
                    if (dur != null) onDuration?.invoke(dur)
                }
            }
        }
    }

    // ---------- encrypted on-disk thumbnail cache ----------
    // Each thumbnail is a small JPEG/PNG (plus the video's duration), encrypted with the vault key,
    // under a hashed name. So the gallery opens fast again without any plaintext on disk.

    private fun storedFile(ctx: Context, item: MediaItem): File {
        val h = java.security.MessageDigest.getInstance("SHA-256").digest("${item.type.name}/${item.name}".toByteArray())
        val name = h.take(16).joinToString("") { "%02x".format(it) }
        return File(File(ctx.cacheDir, "t").apply { mkdirs() }, name)
    }

    private fun readStored(ctx: Context, item: MediaItem): Pair<Bitmap, Long?>? = runCatching {
        val f = storedFile(ctx, item)
        if (!f.exists()) return null
        val b = Crypto.decryptBytes(f)
        val dur = java.nio.ByteBuffer.wrap(b, 0, 8).long
        val bmp = BitmapFactory.decodeByteArray(b, 8, b.size - 8) ?: return null
        bmp to dur.takeIf { it >= 0 }
    }.getOrNull()

    private fun writeStored(ctx: Context, item: MediaItem, bmp: Bitmap, dur: Long?) = runCatching {
        val out = java.io.ByteArrayOutputStream()
        out.write(java.nio.ByteBuffer.allocate(8).putLong(dur ?: -1L).array())
        bmp.compress(if (bmp.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 85, out)
        val f = storedFile(ctx, item)
        val tmp = File(f.parentFile, f.name + ".tmp")
        Crypto.encryptBytes(tmp, out.toByteArray())
        tmp.renameTo(f)
    }

    private fun thumbnail(ctx: Context, item: MediaItem): Bitmap? = runCatching {
        item.pub?.let { p ->
            return runCatching { ctx.contentResolver.loadThumbnail(p.uri, android.util.Size(SIZE, SIZE), null) }.getOrNull()
                ?: if (item.type == MediaType.PHOTO) decodeLarge(ctx, item, SIZE) else retrieve(ctx, item) { r -> r.getFrameAtTime(-1)?.let { scaleDown(it, SIZE) } }
        }
        when (item.type) {
            MediaType.PHOTO -> photoThumb(Crypto.decryptBytes(item.file))
            MediaType.VIDEO -> videoFrame(item.file)
        }
    }.getOrNull()

    /** Decodes a decrypted image downscaled to about [SIZE] on its long side. */
    private fun photoThumb(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val opts = BitmapFactory.Options().apply {
            var s = 1
            while (bounds.outWidth / (s * 2) >= SIZE && bounds.outHeight / (s * 2) >= SIZE) s *= 2
            inSampleSize = s
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun videoFrame(file: File): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(Crypto.dataSource(file))
            r.getFrameAtTime(-1)?.let { scaleDown(it, SIZE) }
        } finally {
            r.release()
        }
    }

    private fun scaleDown(bmp: Bitmap, maxSide: Int): Bitmap {
        val scale = maxSide.toFloat() / maxOf(bmp.width, bmp.height)
        if (scale >= 1f) return bmp
        val out = Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
        if (out != bmp) bmp.recycle()
        return out
    }

    private fun videoDuration(ctx: Context, item: MediaItem): Long? =
        retrieve(ctx, item) { it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() }

    private fun <T> retrieve(ctx: Context, item: MediaItem, f: (MediaMetadataRetriever) -> T?): T? = runCatching {
        val r = MediaMetadataRetriever()
        try {
            val p = item.pub
            if (p != null) r.setDataSource(ctx, p.uri) else r.setDataSource(Crypto.dataSource(item.file))
            f(r)
        } finally {
            r.release()
        }
    }.getOrNull()

    fun forget(ctx: Context, item: MediaItem) {
        cache.remove(key(item))
        if (!item.isPublic) storedFile(ctx, item).delete()
    }

    fun decodeLarge(ctx: Context, item: MediaItem, maxSide: Int): Bitmap? = runCatching {
        val src = item.pub?.let { ImageDecoder.createSource(ctx.contentResolver, it.uri) }
            ?: ImageDecoder.createSource(ByteBuffer.wrap(Crypto.decryptBytes(item.file)))
        ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val scale = maxSide.toFloat() / maxOf(w, h)
            if (scale < 1f) decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }.getOrNull()

    fun formatDuration(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) String.format("%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
        else String.format("%d:%02d", s / 60, s % 60)
    }
}

/** Pinch, double-tap and pan zoom for the photo viewer. */
open class ZoomImageView(ctx: Context) : ImageView(ctx) {
    private val m = Matrix()
    private val values = FloatArray(9)
    private var baseScale = 1f
    private val maxZoom = 5f
    private var lastX = 0f
    var onTap: (() -> Unit)? = null

    private val scaleDetector = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val cur = currentZoom()
            var f = d.scaleFactor
            if (cur * f > maxZoom) f = maxZoom / cur
            if (cur * f < 0.8f) f = 0.8f / cur
            m.postScale(f, f, d.focusX, d.focusY)
            clamp()
            imageMatrix = m
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) {
            if (currentZoom() < 1f) animateTo(1f, width / 2f, height / 2f)
        }
    })

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap?.invoke(); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            animateTo(if (currentZoom() > 1.05f) 1f else 2.5f, e.x, e.y); return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (currentZoom() <= 1.01f) return false
            m.postTranslate(-dx, -dy); clamp(); imageMatrix = m; return true
        }
    })

    init { scaleType = ScaleType.MATRIX }

    fun currentZoom(): Float { m.getValues(values); return values[Matrix.MSCALE_X] / baseScale }

    override fun setImageBitmap(bm: Bitmap?) { super.setImageBitmap(bm); fit() }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { super.onSizeChanged(w, h, oldw, oldh); fit() }

    fun fit() {
        val d = drawable ?: return
        if (width == 0 || height == 0) return
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        baseScale = minOf(width / dw, height / dh)
        m.reset()
        m.postScale(baseScale, baseScale)
        m.postTranslate((width - baseScale * dw) / 2f, (height - baseScale * dh) / 2f)
        imageMatrix = m
    }

    private fun bounds(): RectF? {
        val d = drawable ?: return null
        return RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat()).also { m.mapRect(it) }
    }

    private fun clamp() {
        val r = bounds() ?: return
        val dx = when {
            r.width() <= width -> (width - r.width()) / 2f - r.left
            r.left > 0 -> -r.left
            r.right < width -> width - r.right
            else -> 0f
        }
        val dy = when {
            r.height() <= height -> (height - r.height()) / 2f - r.top
            r.top > 0 -> -r.top
            r.bottom < height -> height - r.bottom
            else -> 0f
        }
        m.postTranslate(dx, dy)
    }

    private fun animateTo(target: Float, fx: Float, fy: Float) {
        val start = currentZoom()
        var last = start
        ValueAnimator.ofFloat(start, target).apply {
            duration = 220
            addUpdateListener {
                val z = it.animatedValue as Float
                m.postScale(z / last, z / last, fx, fy)
                last = z
                clamp()
                imageMatrix = m
            }
            start()
        }
    }

    override fun canScrollHorizontally(direction: Int): Boolean {
        if (currentZoom() <= 1.01f) return false
        val r = bounds() ?: return false
        return if (direction > 0) r.right > width + 1 else r.left < -1f
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestures.onTouchEvent(event)
        val zoomed = currentZoom() > 1.01f || event.pointerCount > 1
        parent?.requestDisallowInterceptTouchEvent(zoomed && !atEdgeFor(event))
        return true
    }

    private fun atEdgeFor(e: MotionEvent): Boolean {
        if (e.pointerCount > 1) return false
        val r = bounds() ?: return true
        val movingRight = e.x > lastX
        lastX = e.x
        if (e.actionMasked == MotionEvent.ACTION_DOWN) return false
        return if (movingRight) r.left >= -1f else r.right <= width + 1
    }
}
