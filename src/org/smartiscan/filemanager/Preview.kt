package org.smartiscan.filemanager

import android.app.Activity
import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.os.*
import android.view.*
import android.widget.*
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import kotlin.math.*
import org.smartiscan.ui.PageBackground
import org.smartiscan.ui.widget.TitleBar

internal fun thumbnail(file: File, side: Int): Bitmap? {
    if (file.length() > 128L.shl(20)) return null
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, opts)
    val max = max(opts.outHeight, opts.outWidth)
    if (max !in 1..65536) return null
    opts.inJustDecodeBounds = false
    while (max / opts.inSampleSize.coerceAtLeast(1) > side) opts.inSampleSize =
        opts.inSampleSize.coerceAtLeast(1) * 2
    return BitmapFactory.decodeFile(file.path, opts)
}

internal class Preview(
    private val ctx: Activity,
    private val container: LinearLayout,
    private val file: File,
    private val back: () -> Unit,
) {
    private val work = Executors.newSingleThreadExecutor()
    private var page = 0
    private var pages = 1
    private var token = 0
    private var media: VideoView? = null
    private var pdf: PdfRenderer? = null
    private var closed = false
    private var textOffset = 0L
    private val offsets = ArrayDeque<Long>()

    fun close() {
        closed = true
        token++
        media?.stopPlayback()
        work.execute { pdf?.close() }
        work.shutdown()
    }

    private fun <T> read(job: () -> T, display: (T) -> Unit) {
        val generation = ++token
        work.execute {
            val value = runCatching(job)
            ctx.runOnUiThread {
                if (!closed && token == generation)
                    value.onSuccess(display).onFailure {
                        ctx.tip("文件无法预览")
                        back()
                    }
            }
        }
    }

    fun retile() {
        container.background = PageBackground.create(ctx)
        container.setPadding(0, 0, 0, 0)
    }

    fun show() =
        with(ctx) {
            container.removeAllViews()
            retile()
            val doc = file.ext == "pdf"
            val bar =
                TitleBar(ctx).apply {
                    setTitle(if (doc) file.nameWithoutExtension else file.name)
                    if (doc) {
                        setBarHeight(p(128))
                        addLeftView(
                            label("返回", 40f, DARK, Gravity.CENTER).apply {
                                minWidth = p(180)
                                setOnClickListener { back() }
                            }
                        )
                    } else addLeftIcon("widget.titlebar.back").setOnClickListener { back() }
                }
            container.cell(bar, FILL, if (doc) 128 else 120)
            val box = FrameLayout(ctx)
            container.cell(box, FILL, 0, 1f)
            when {
                doc || file.kind() == 2 -> {
                    box.setBackgroundColor(if (doc) 0xffededed.toInt() else Color.BLACK)
                    val image = ImageView(ctx)
                    box.addView(image, FrameLayout.LayoutParams(FILL, FILL))
                    val counter =
                        label("", 38f, Color.WHITE, Gravity.CENTER).apply {
                            background = shape(0x99000000.toInt(), 15)
                        }
                    if (doc)
                        box.addView(
                            counter,
                            FrameLayout.LayoutParams(p(185), p(105), Gravity.BOTTOM or Gravity.LEFT)
                                .apply {
                                    leftMargin = p(50)
                                    bottomMargin = p(40)
                                },
                        )
                    fun displayPage(index: Int) {
                        if (index !in 0 until pages) return
                        read({
                            if (!doc) requireNotNull(thumbnail(file, 4096))
                            else {
                                check(file.length() <= 256L.shl(20))
                                val renderer =
                                    pdf
                                        ?: PdfRenderer(
                                                ParcelFileDescriptor.open(
                                                    file,
                                                    ParcelFileDescriptor.MODE_READ_ONLY,
                                                )
                                            )
                                            .also { pdf = it }
                                check(renderer.pageCount in 1..10000)
                                renderer.openPage(index).use { pg ->
                                    check(pg.width > 0 && pg.height > 0)
                                    val scale = 3200f / max(pg.width, pg.height)
                                    Bitmap.createBitmap(
                                            max(1, (pg.width * scale).toInt()),
                                            max(1, (pg.height * scale).toInt()),
                                            Bitmap.Config.ARGB_8888,
                                        )
                                        .apply {
                                            eraseColor(Color.WHITE)
                                            pg.render(
                                                this,
                                                null,
                                                null,
                                                PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY,
                                            )
                                        }
                                }
                            }
                        }) { bitmap ->
                            pages = pdf?.pageCount ?: 1
                            page = index
                            counter.text = "" + (page + 1) + " / " + pages
                            image.scaleX = 1f
                            image.scaleY = 1f
                            image.translationX = 0f
                            image.translationY = 0f
                            image.setImageBitmap(bitmap)
                        }
                    }
                    val pinch =
                        ScaleGestureDetector(
                            ctx,
                            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                                override fun onScale(detector: ScaleGestureDetector): Boolean {
                                    image.scaleX =
                                        (image.scaleX * detector.scaleFactor).coerceIn(1f, 5f)
                                    image.scaleY = image.scaleX
                                    if (image.scaleX == 1f) {
                                        image.translationX = 0f
                                        image.translationY = 0f
                                    }
                                    return true
                                }
                            },
                        )
                    var startX = 0f
                    var startY = 0f
                    var paging = false
                    var velocity = 0f
                    val drag =
                        GestureDetector(
                            ctx,
                            object : GestureDetector.SimpleOnGestureListener() {
                                override fun onDown(e: MotionEvent) = true

                                override fun onDoubleTap(e: MotionEvent): Boolean {
                                    image.scaleX = if (image.scaleX > 1f) 1f else 2f
                                    image.scaleY = image.scaleX
                                    image.translationX = 0f
                                    image.translationY = 0f
                                    return true
                                }

                                override fun onScroll(
                                    e1: MotionEvent?,
                                    e2: MotionEvent,
                                    dx: Float,
                                    dy: Float,
                                ): Boolean {
                                    val x = image.width * (image.scaleX - 1) / 2
                                    val y = image.height * (image.scaleY - 1) / 2
                                    image.translationX = (image.translationX - dx).coerceIn(-x, x)
                                    image.translationY = (image.translationY - dy).coerceIn(-y, y)
                                    return true
                                }

                                override fun onFling(
                                    e1: MotionEvent?,
                                    e2: MotionEvent,
                                    vx: Float,
                                    vy: Float,
                                ): Boolean {
                                    if (abs(vx) > abs(vy)) velocity = vx
                                    return true
                                }
                            },
                        )
                    box.setOnTouchListener { _, event ->
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                startX = event.x
                                startY = event.y
                                paging = doc && image.scaleX == 1f
                                velocity = 0f
                            }
                            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> paging = false
                        }
                        pinch.onTouchEvent(event)
                        if (!pinch.isInProgress) drag.onTouchEvent(event)
                        if (event.actionMasked == MotionEvent.ACTION_UP && paging && image.scaleX == 1f) {
                            val delta = pageDelta(
                                event.x - startX, event.y - startY, velocity, box.width,
                                org.smartiscan.ui.Design.scale(ctx),
                            )
                            if (delta != 0) displayPage(page + delta)
                        }
                        true
                    }
                    counter.setOnClickListener { displayPage((page + 1) % pages) }
                    displayPage(0)
                }
                file.kind() in 3..4 -> {
                    box.setBackgroundColor(Color.BLACK)
                    val player = VideoView(ctx)
                    media = player
                    box.addView(player, FrameLayout.LayoutParams(FILL, FILL, Gravity.CENTER))
                    player.setMediaController(MediaController(ctx).apply { setAnchorView(player) })
                    player.setOnErrorListener { _, _, _ ->
                        tip("不支持此媒体格式")
                        back()
                        true
                    }
                    player.setVideoPath(file.path)
                    player.start()
                }
                else -> {
                    val scroll = ScrollView(ctx)
                    val text =
                        label("", 40f).apply {
                            setSingleLine(false)
                            ellipsize = null
                            setTextIsSelectable(true)
                            setPadding(p(38), p(36), p(38), p(36))
                        }
                    scroll.addView(text)
                    box.addView(scroll)
                    val footer = line()
                    container.cell(footer, FILL, 112)
                    val prev = label("上一段", 38f, DARK, Gravity.CENTER)
                    val next = label("下一段", 38f, DARK, Gravity.CENTER)
                    footer.cell(prev, 0, FILL, 1f)
                    footer.cell(next, 0, FILL, 1f)
                    fun segment() {
                        val start = textOffset
                        read({
                            RandomAccessFile(file, "r").use { input ->
                                input.seek(start)
                                val buf = ByteArray(min(32772L, input.length() - start).toInt())
                                input.readFully(buf)
                                var end = min(buf.size, 32768)
                                while (
                                    end > 0 && end < buf.size && (buf[end].toInt() and 192) == 128
                                ) end--
                                check(end > 0 || buf.isEmpty())
                                Pair(
                                    String(buf, 0, end, Charsets.UTF_8),
                                    if (end == buf.size) null else start + end,
                                )
                            }
                        }) { (s, following) ->
                            text.text = s
                            scroll.scrollTo(0, 0)
                            footer.visibility =
                                if (start == 0L && following == null) View.GONE else View.VISIBLE
                            prev.isEnabled = offsets.isNotEmpty()
                            next.isEnabled = following != null
                            prev.setOnClickListener {
                                if (offsets.isNotEmpty()) {
                                    textOffset = offsets.removeLast()
                                    segment()
                                }
                            }
                            next.setOnClickListener {
                                if (following != null) {
                                    if (offsets.size >= 4096) offsets.removeFirst()
                                    offsets.add(start)
                                    textOffset = following
                                    segment()
                                }
                            }
                        }
                    }
                    segment()
                }
            }
        }
}
