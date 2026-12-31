package ru.charikov.ytmcar.ui

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.SparseArray
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import ru.charikov.ytmcar.R
import ru.charikov.ytmcar.skin.CarSkin
import ru.charikov.ytmcar.skin.SkinRepository
import kotlin.math.min

/** Local, interactive theme selection. Applies the actual skin and reads back the saved preference. */
class WizardSkinPicker(
    activity: Activity,
    private val readSkinIndex: () -> Int,
    private val writeSkinIndex: (Int) -> Unit,
    private val onValidityChanged: (Boolean) -> Unit
) : LinearLayout(activity) {
    private val skins = SkinRepository.skins
    private var selectedIndex = readIndex()
    private val largePreview = WizardPlayerPreview(activity, SkinRepository.byIndex(selectedIndex), large = true)
    private val titleView = TextView(activity)
    private val statusView = TextView(activity)
    private val previous = Button(activity)
    private val next = Button(activity)
    private val carousel = HorizontalScrollView(activity)
    private val thumbnailRow = LinearLayout(activity)
    private data class Tile(val root: LinearLayout, val name: TextView)
    private val tiles = mutableListOf<Tile>()

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        addView(TextView(activity).apply {
            text = "Пример экрана плеера на магнитоле"
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(4))
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(largePreview, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        titleView.apply {
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(4))
        }
        addView(titleView, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        statusView.apply {
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(5))
        }
        addView(statusView, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val navigation = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
        }
        previous.apply {
            text = "‹ Предыдущая"
            isAllCaps = false
            minHeight = dp(48)
            setOnClickListener { choose((selectedIndex - 1).coerceIn(0, skins.lastIndex)) }
        }
        next.apply {
            text = "Следующая ›"
            isAllCaps = false
            minHeight = dp(48)
            setOnClickListener { choose((selectedIndex + 1).coerceIn(0, skins.lastIndex)) }
        }
        navigation.addView(previous, LayoutParams(0, WRAP_CONTENT, 1f))
        navigation.addView(next, LayoutParams(0, WRAP_CONTENT, 1f))
        // On short GU screens, the carousel should appear immediately after the selected
        // preview. Navigation remains available below it via the wizard's vertical scroll.
        val compactHeight = resources.configuration.screenHeightDp in 1..480
        if (!compactHeight) addView(navigation, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        thumbnailRow.orientation = HORIZONTAL
        thumbnailRow.gravity = Gravity.CENTER_VERTICAL
        thumbnailRow.setPadding(dp(3), dp(4), dp(3), dp(4))
        for ((index, skin) in skins.withIndex()) {
            val tile = LinearLayout(activity).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(6), dp(5), dp(6), dp(5))
                isFocusable = true
                isClickable = true
                setOnClickListener { choose(index) }
                setOnFocusChangeListener { _, _ -> styleTile(index) }
            }
            val thumbnail = WizardPlayerPreview(activity, skin, large = false).apply {
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            tile.addView(thumbnail, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            val previewSkin = WizardPreviewArtwork.resolveSkin(skin)
            val label = TextView(activity).apply {
                textSize = 12f
                gravity = Gravity.CENTER
                maxLines = 2
                minLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(previewSkin.text)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                setPadding(0, dp(4), 0, 0)
            }
            tile.addView(label, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            tiles.add(Tile(tile, label))
            thumbnailRow.addView(tile, LayoutParams(dp(155), WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
        }
        carousel.apply {
            isHorizontalScrollBarEnabled = true
            isFillViewport = false
            addView(thumbnailRow, ViewGroup.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        addView(carousel, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        if (compactHeight) addView(navigation, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(TextView(activity).apply {
            text = "Листайте карточки или нажимайте стрелки. Нажатие на карточку сразу меняет оформление. Dynamic Cover подстраивается под обложку."
            textSize = 12f
            setPadding(0, dp(3), 0, dp(4))
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        refresh(expected = null)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
    private fun readIndex(): Int = runCatching(readSkinIndex).getOrDefault(-1)
    private fun choose(index: Int) {
        if (index !in skins.indices) return
        val wrote = runCatching { writeSkinIndex(index) }.isSuccess
        refresh(expected = index, writeSucceeded = wrote)
    }

    private fun refresh(expected: Int?, writeSucceeded: Boolean = true) {
        selectedIndex = readIndex()
        val valid = selectedIndex in skins.indices
        val saved = valid && (expected == null || expected == selectedIndex) && writeSucceeded
        val skin = SkinRepository.byIndex(selectedIndex)
        largePreview.showSkin(skin)
        titleView.text = if (valid) (selectedIndex + 1).toString() + " / " + skins.size + "   ·   " + skin.name + "\n" + skin.desc
            else "Выберите оформление"
        statusView.text = if (saved) "✓ Выбрано и сохранено: " + skin.name
            else "Не удалось сохранить оформление. Выберите его ещё раз."
        previous.isEnabled = selectedIndex > 0
        next.isEnabled = selectedIndex < skins.lastIndex
        for (i in tiles.indices) styleTile(i)
        onValidityChanged(saved)
        if (valid) carousel.post {
            val target = tiles[selectedIndex.takeIf { it in tiles.indices } ?: 0].root
            val maxScroll = (thumbnailRow.width - carousel.width).coerceAtLeast(0)
            val center = (target.left + target.width / 2 - carousel.width / 2).coerceIn(0, maxScroll)
            carousel.smoothScrollTo(center, 0)
        }
    }

    private fun styleTile(index: Int) {
        if (index !in tiles.indices) return
        val skin = WizardPreviewArtwork.resolveSkin(skins[index])
        val tile = tiles[index]
        val active = selectedIndex == index
        tile.root.isSelected = active
        tile.root.contentDescription = skin.name + ", " + skin.desc + (if (active) ", выбрано" else "")
        tile.root.background = GradientDrawable().apply {
            setColor(skin.surface)
            cornerRadius = dp(12).toFloat()
            setStroke(dp(if (active || tile.root.hasFocus()) 3 else 1),
                if (active || tile.root.hasFocus()) skin.accent else skin.border)
        }
        tile.name.text = if (active) "✓ " + skin.name else skin.name
        tile.name.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
    }
}

/**
 * Screenshot-style local rendition of the app's landscape player:
 * same 43/57 split, actual theme palette, shared icon resources, transport,
 * queue cards, mode switcher and bottom nav. Sample graphics/data only, no media request.
 */
private class WizardPlayerPreview(context: Context, initialSkin: CarSkin, private val large: Boolean) : View(context) {
    private var skin = WizardPreviewArtwork.resolveSkin(initialSkin)
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()
    private val path = Path()
    private val icons = SparseArray<Drawable>()
    private val regular = Typeface.create("sans-serif", Typeface.NORMAL)
    private val bold = Typeface.create("sans-serif", Typeface.BOLD)
    private val navLabels = arrayOf("Музыка", "Видео", "Поиск", "Медиатека", "Очередь", "Настройки")
    private val navIcons = intArrayOf(R.drawable.ic_ios_music, R.drawable.ic_ios_video, R.drawable.ic_ios_search,
        R.drawable.ic_ios_library, R.drawable.ic_ios_queue, R.drawable.ic_ios_settings)
    private val playbackIcons = intArrayOf(R.drawable.ic_ios_like, R.drawable.ic_ios_shuffle, R.drawable.ic_ios_prev,
        R.drawable.ic_ios_play, R.drawable.ic_ios_next, R.drawable.ic_ios_repeat, R.drawable.ic_ios_dislike)
    private val playbackSizes = floatArrayOf(40f, 40f, 46f, 58f, 46f, 40f, 40f)

    init { contentDescription = "Предпросмотр темы " + skin.name }

    fun showSkin(newSkin: CarSkin) {
        skin = WizardPreviewArtwork.resolveSkin(newSkin)
        contentDescription = "Предпросмотр темы " + skin.name
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val density = resources.displayMetrics.density
        val defaultWidth = ((if (large) 420 else 140) * density).toInt()
        val w = resolveSize(defaultWidth, widthMeasureSpec)
        val screenHeightDp = resources.configuration.screenHeightDp
        val capDp = if (!large) 100 else if (screenHeightDp in 1..480) 150 else 235
        val h = resolveSize(min((w * 450f / 800f).toInt(), (capDp * density).toInt()), heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val scale = min(width / 800f, height / 450f)
        canvas.save()
        canvas.translate((width - 800f * scale) / 2f, (height - 450f * scale) / 2f)
        canvas.scale(scale, scale)
        path.reset()
        box.set(1f, 1f, 799f, 449f)
        path.addRoundRect(box, 13f, 13f, Path.Direction.CW)
        canvas.clipPath(path)
        paintFill(skin.bg)
        canvas.drawRect(0f, 0f, 800f, 450f, p)
        drawCover(canvas)
        drawPlayer(canvas)
        drawNavigation(canvas)
        paintStroke(skin.border, 3f)
        box.set(2f, 2f, 798f, 448f)
        canvas.drawRoundRect(box, 13f, 13f, p)
        p.style = Paint.Style.FILL
        canvas.restore()
    }

    private fun drawCover(canvas: Canvas) {
        val left = 23f; val top = 42f; val side = 302f
        canvas.save()
        path.reset()
        box.set(left, top, left + side, top + side)
        path.addRoundRect(box, skin.radiusDp, skin.radiusDp, Path.Direction.CW)
        canvas.clipPath(path)
        paintFill(Color.WHITE)
        p.isFilterBitmap = true
        // Render the exact same immutable local sample used by Dynamic Cover palette extraction.
        canvas.drawBitmap(WizardPreviewArtwork.bitmap, null, box, p)
        canvas.restore()
        paintStroke(skin.border, 2f)
        box.set(left, top, left + side, top + side)
        canvas.drawRoundRect(box, skin.radiusDp, skin.radiusDp, p)
        p.style = Paint.Style.FILL
    }

    private fun drawPlayer(canvas: Canvas) {
        val start = 356f
        val end = 784f
        text(canvas, "Дорога к горизонту", start, 72f, 24f, skin.text, true)
        text(canvas, "Демонстрационный трек  ·  Альбом", start, 97f, 14f, skin.textMuted)
        val x1 = start + 44f; val x2 = end - 30f
        rounded(canvas, x1, 131f, x2, 136f, 3f, skin.surface2)
        val progress = x1 + (x2 - x1) * .37f
        rounded(canvas, x1, 131f, progress, 136f, 3f, skin.accent)
        paintFill(skin.accent)
        canvas.drawCircle(progress, 133.5f, 7f, p)
        text(canvas, "1:24", x1, 156f, 11.5f, skin.textMuted)
        text(canvas, "3:48", x2, 156f, 11.5f, skin.textMuted, align = Paint.Align.RIGHT)
        val gap = 9f
        val total = playbackSizes.sum() + gap * (playbackSizes.size - 1)
        var x = (start + end - total) / 2f
        for (i in playbackIcons.indices) {
            val d = playbackSizes[i]
            val primary = i == 3
            val active = i == 5
            val fill = if (primary) skin.accent else if (active) mix(skin.surface2, skin.accent, .22f) else skin.surface2
            rounded(canvas, x, 207f - d / 2, x + d, 207f + d / 2, d / 2, fill,
                if (primary || active) skin.accent else skin.border)
            icon(canvas, playbackIcons[i], x + d / 2, 207f, d * .46f,
                if (primary) Color.WHITE else if (active) skin.accent else skin.text)
            x += d + gap
        }
        text(canvas, "Далее в очереди", start, 272f, 13f, skin.textMuted, true)
        rounded(canvas, 469f, 253f, 495f, 280f, 10f, skin.surface2, skin.border)
        icon(canvas, R.drawable.ic_ios_equalizer, 482f, 266.5f, 15f, skin.text)
        rounded(canvas, 501f, 253f, 695f, 280f, 12f, skin.surface2, skin.border)
        rounded(canvas, 503f, 255f, 572f, 278f, 10f, skin.accent)
        text(canvas, "Мои треки", 537.5f, 270f, 10f, Color.WHITE, true, Paint.Align.CENTER)
        text(canvas, "Волна", 601f, 270f, 10f, skin.textMuted, true, Paint.Align.CENTER)
        text(canvas, "Новинки", 663f, 270f, 10f, skin.textMuted, true, Paint.Align.CENTER)
        rounded(canvas, 701f, 253f, end, 280f, 12f, skin.surface2, skin.border)
        icon(canvas, R.drawable.ic_ios_queue, 713f, 266.5f, 14f, skin.text)
        text(canvas, "Очередь", 728f, 270f, 10.5f, skin.text, true)
        queueCard(canvas, start, 292f, start + 168f, 349f, "Утренний маршрут", "Демо", true)
        queueCard(canvas, start + 176f, 292f, start + 344f, 349f, "Ночной город", "Демо", false)
        canvas.save()
        canvas.clipRect(start + 352f, 290f, end, 351f)
        queueCard(canvas, start + 352f, 292f, start + 520f, 349f, "В пути", "Демо", false)
        canvas.restore()
        text(canvas, "↓ 0 Кбит/с", end, 373f, 10f, skin.textMuted, align = Paint.Align.RIGHT)
    }

    private fun queueCard(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, name: String, artist: String, active: Boolean) {
        rounded(canvas, l, t, r, b, skin.radiusDp, if (active) skin.surface2 else skin.surface,
            if (active) skin.accent else skin.border)
        text(canvas, name, l + 10f, t + 22f, 12.5f, skin.text, true)
        text(canvas, artist, l + 10f, t + 39f, 11f, skin.textMuted)
    }

    private fun drawNavigation(canvas: Canvas) {
        paintFill(skin.surface)
        canvas.drawRect(0f, 390f, 800f, 450f, p)
        for (i in navIcons.indices) {
            val x = (i + .5f) * 800f / navIcons.size
            val color = if (i == 0) skin.accent else skin.textMuted
            icon(canvas, navIcons[i], x, 410f, 23f, color)
            text(canvas, navLabels[i], x, 435f, 11f, color, i == 0, Paint.Align.CENTER)
        }
    }

    private fun paintFill(color: Int) { p.shader = null; p.style = Paint.Style.FILL; p.color = color }
    private fun paintStroke(color: Int, stroke: Float) {
        p.shader = null; p.style = Paint.Style.STROKE; p.strokeWidth = stroke; p.color = color
    }
    private fun rounded(c: Canvas, l: Float, t: Float, r: Float, b: Float, radius: Float, fill: Int,
                        stroke: Int? = null) {
        box.set(l, t, r, b); paintFill(fill)
        c.drawRoundRect(box, radius, radius, p)
        if (stroke != null) {
            paintStroke(stroke, 1.2f); c.drawRoundRect(box, radius, radius, p); p.style = Paint.Style.FILL
        }
    }
    private fun text(c: Canvas, value: String, x: Float, base: Float, size: Float, color: Int,
                     heavy: Boolean = false, align: Paint.Align = Paint.Align.LEFT) {
        paintFill(color); p.typeface = if (heavy) bold else regular; p.textSize = size; p.textAlign = align
        c.drawText(value, x, base, p); p.textAlign = Paint.Align.LEFT
    }
    private fun icon(c: Canvas, id: Int, x: Float, y: Float, size: Float, color: Int) {
        val drawable = icons[id] ?: ContextCompat.getDrawable(context, id)?.mutate()?.also { icons.put(id, it) } ?: return
        drawable.setTint(color)
        drawable.setBounds((x - size / 2).toInt(), (y - size / 2).toInt(),
            (x + size / 2).toInt(), (y + size / 2).toInt())
        drawable.draw(c)
    }
    private fun mix(a: Int, b: Int, ratio: Float): Int = Color.rgb(
        (Color.red(a) * (1 - ratio) + Color.red(b) * ratio).toInt(),
        (Color.green(a) * (1 - ratio) + Color.green(b) * ratio).toInt(),
        (Color.blue(a) * (1 - ratio) + Color.blue(b) * ratio).toInt()
    )
}


/** Deterministic original sample artwork; bitmap and dynamic palette are generated only once. */
private object WizardPreviewArtwork {
    val bitmap: Bitmap by lazy {
        val b = Bitmap.createBitmap(302, 302, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(b)
        canvas.translate(-23f, -42f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(35f, 50f, 350f, 350f, Color.rgb(22, 44, 62),
                Color.rgb(99, 97, 125), Shader.TileMode.CLAMP)
        }
        canvas.drawRect(23f, 42f, 325f, 344f, paint)
        paint.shader = null
        paint.color = Color.rgb(238, 178, 130)
        canvas.drawCircle(236f, 119f, 43f, paint)
        val hills = Path()
        paint.color = Color.rgb(39, 66, 86)
        hills.moveTo(23f, 246f); hills.lineTo(95f, 175f); hills.lineTo(151f, 232f)
        hills.lineTo(231f, 160f); hills.lineTo(325f, 226f); hills.lineTo(325f, 344f)
        hills.lineTo(23f, 344f); hills.close()
        canvas.drawPath(hills, paint)
        paint.color = Color.rgb(22, 39, 54)
        hills.reset()
        hills.moveTo(23f, 281f); hills.lineTo(118f, 221f); hills.lineTo(209f, 288f)
        hills.lineTo(282f, 219f); hills.lineTo(325f, 253f); hills.lineTo(325f, 344f)
        hills.lineTo(23f, 344f); hills.close()
        canvas.drawPath(hills, paint)
        b
    }

    private val dynamicSkin: CarSkin by lazy {
        // Reuse the production palette algorithm on our own artwork only.
        SkinRepository.dynamicFromBitmap(SkinRepository.skins.first { it.id == "dynamic" }, bitmap)
    }

    fun resolveSkin(base: CarSkin): CarSkin = if (base.id == "dynamic") dynamicSkin else base
}
