package io.github.ysogabe.hogo.panel

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import java.util.TimeZone

/**
 * ホーム（お世話 3 列 / 警告中は薬カード＋小さなお世話）、確認、取消トースト、モック用シナリオ選択の描画。
 * 承認済み HTML の 960×480 を基準座標とし、View の大きさに合わせて縦横比を保って縮尺する（dp は使わない）。
 * タッチは [PanelRoot] が受けて [PanelController] へ渡すので、この View は描くだけ。
 */
@SuppressLint("ViewConstructor") // コードからだけ生成する（XML では使わない）
class PanelView(
    context: Context,
    private val model: PanelModel,
    private val controller: PanelController,
) : View(context) {
    private var palette = ContrastPalette(0f)
    fun setContrast(factor: Float) {
        if (palette.factor == factor) return
        palette = ContrastPalette(factor)
        invalidate()
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rect = RectF()

    private var lastPostedNoticeToken = 0L
    private var sanitizedUserText = ""
    private var sanitizedReplyText = ""
    var onNoticeDrawn: ((Long) -> Unit)? = null
    var voiceState = VoiceOverlayState()
        set(value) {
            field = value
            if (!value.active) {
                lastPostedNoticeToken = 0L
                sanitizedUserText = ""
                sanitizedReplyText = ""
            } else {
                sanitizedUserText = VoiceTextSanitizer.sanitize(value.userText, VoiceTextSanitizer.MAX_USER_CHARS)
                val fullReply = VoiceTextSanitizer.sanitize(value.replyText, VoiceTextSanitizer.MAX_REPLY_CHARS)
                // 30fps パルス中でも毎フレーム 2000 字を測らないよう、描画対象は末尾の新しい部分を優先する。
                sanitizedReplyText = if (fullReply.length > 120) "…" + fullReply.takeLast(119) else fullReply
            }
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.elapsedRealtime()
        val stage = Stage.fit(width.toFloat(), height.toFloat())
        if (stage.scale <= 0f) return
        val reminder = model.hasReminder()
        canvas.drawColor(if (reminder) BG_ATTENTION else BG)
        canvas.save()
        canvas.translate(stage.offsetX, stage.offsetY)
        canvas.scale(stage.scale, stage.scale)
        canvas.clipRect(0f, 0f, ClockMath.BASE_WIDTH, ClockMath.BASE_HEIGHT)
        drawHeader(canvas)
        if (reminder) drawMeds(canvas, now)
        drawCares(canvas, reminder, now)
        when {
            model.menuOpen -> drawMenu(canvas)
            model.confirmation != null -> drawDialog(canvas, now)
            else -> model.activeToast(now)?.let { drawToast(canvas, it) }
        }
        if (voiceState.active) drawVoiceOverlay(canvas, voiceState)
        canvas.restore()
    }

    // ---- ヘッダー ----

    private fun drawHeader(c: Canvas) {
        drawIcon(c, Icon.CAT, Box(26f, 24f, 28f, 28f), HEADER_ICON, 1.8f)
        drawText(c, "こむぎ", 66f, 38f, 25f, HEADER_NAME, bold = true)
        val timeRight = PanelLayout.headerTimeRight(controller.settingsVisible, controller.micVisible)
        val statusRight = PanelLayout.statusRight(controller.settingsVisible, controller.micVisible)
        drawText(c, localTimeText(), timeRight, 38f, 26f, HEADER_TIME, Paint.Align.RIGHT, maxWidth = timeRight - statusRight - 8f)
        // API モードの状態（時計には出さない）。時刻の左に、名前との間へ収まるよう末尾を「…」で切る。
        model.statusText()?.let {
            drawText(c, it, statusRight, 38f, 22f, STATUS_TEXT, Paint.Align.RIGHT, maxWidth = statusRight - STATUS_LEFT, ellipsize = true)
        }
        if (controller.settingsVisible) drawVoiceHeaderButton(c, PanelLayout.settingsButton, Hit.SettingsButton)
        if (controller.micVisible) drawVoiceHeaderButton(c, PanelLayout.micButton, Hit.MicButton)
        val button = PanelLayout.clockButton
        if (controller.pressed == Hit.ClockButton) {
            fill.color = PRESS
            c.drawCircle(button.centerX, button.centerY, button.width / 2f, fill)
        }
        drawIcon(c, Icon.CLOCK, Box(button.centerX - 13.5f, button.centerY - 13.5f, 27f, 27f), HEADER_BUTTON, 1.7f)
    }

    private fun drawVoiceOverlay(c: Canvas, state: VoiceOverlayState) {
        val box = PanelLayout.voiceBar
        val error = state.phase == VoicePhase.ERROR
        fun color(role: PanelColor) = palette.color(role)
        roundBox(c, box, 20f,
            color(if (error) PanelColor.VOICE_ERR_FILL else PanelColor.VOICE_FILL),
            color(if (error) PanelColor.VOICE_ERR_BORDER else PanelColor.VOICE_BORDER))
        val chip = Box(44f, 318f, 136f, 32f)
        roundBox(c, chip, 10f, color(PanelColor.VOICE_CHIP_FILL), null)
        drawText(c, MuseText.phaseLabel(state.phase), chip.centerX, chip.centerY, 18f,
            color(PanelColor.VOICE_CHIP_TEXT), Paint.Align.CENTER)
        val cloud = Box(192f, 318f, 348f, 32f)
        roundBox(c, cloud, 10f, color(PanelColor.VOICE_CLOUD_FILL), color(PanelColor.VOICE_CLOUD_BORDER))
        drawText(c, MuseText.CLOUD_NOTICE, cloud.centerX, cloud.centerY, 18f,
            color(PanelColor.VOICE_CLOUD_TEXT), Paint.Align.CENTER)
        if (error) {
            drawText(c, MuseText.errorLabel(state.errorText), 44f, 390f, 24f,
                color(PanelColor.VOICE_TEXT), maxWidth = 744f, ellipsize = true)
        } else {
            drawText(c, sanitizedUserText, 44f, 378f, 22f, color(PanelColor.VOICE_SUB), maxWidth = 744f, ellipsize = true)
            drawText(c, sanitizedReplyText, 44f, 420f, 24f, color(PanelColor.VOICE_TEXT), maxWidth = 744f, ellipsize = true)
        }
        val end = PanelLayout.voiceEndButton
        roundBox(c, end, 14f, color(PanelColor.VOICE_CHIP_FILL), color(PanelColor.VOICE_BORDER))
        if (controller.pressed == Hit.VoiceEndButton) pressOverlay(c, end, 14f)
        drawText(c, MuseText.END, end.centerX, end.centerY, 24f, color(PanelColor.VOICE_CHIP_TEXT), Paint.Align.CENTER)

        val token = state.noticeToken
        if (state.phase == VoicePhase.NOTICE_WAIT && token != 0L && token != lastPostedNoticeToken) {
            lastPostedNoticeToken = token
            post {
                if (voiceState.phase == VoicePhase.NOTICE_WAIT && voiceState.noticeToken == token) {
                    onNoticeDrawn?.invoke(token)
                }
            }
        }
    }

    private fun drawVoiceHeaderButton(c: Canvas, box: Box, hit: Hit) {
        if (controller.pressed == hit) pressOverlay(c, box, 30f)
        val x = box.centerX
        val y = box.centerY
        stroke.color = HEADER_BUTTON
        stroke.strokeWidth = 2f
        if (hit == Hit.MicButton) {
            c.drawRoundRect(x - 5f, y - 14f, x + 5f, y + 4f, 5f, 5f, stroke)
            c.drawArc(x - 10f, y - 7f, x + 10f, y + 9f, 0f, 180f, false, stroke)
            c.drawLine(x, y + 9f, x, y + 14f, stroke)
            c.drawLine(x - 5f, y + 14f, x + 5f, y + 14f, stroke)
        } else {
            c.drawCircle(x, y, 4f, stroke)
            path.reset()
            for (step in 0 until 32) {
                val angle = step * Math.PI / 16
                val radius = if (step % 4 in 1..2) 14f else 11f
                val px = x + radius * kotlin.math.cos(angle).toFloat()
                val py = y + radius * kotlin.math.sin(angle).toFloat()
                if (step == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            path.close()
            c.drawPath(path, stroke)
        }
    }

    private fun localTimeText(): String {
        val wall = System.currentTimeMillis()
        val d = ClockMath.digitsOf(wall + TimeZone.getDefault().getOffset(wall))
        return "${d[0]}${d[1]}:${d[2]}${d[3]}"
    }

    // ---- 薬カード ----

    private fun drawMeds(c: Canvas, now: Long) {
        val dim = if (controller.pulsing) PulseMath.dim(now) else 0f
        val warnings = model.shownWarnings()
        val more = model.moreText()
        val boxes = PanelLayout.medBoxes(warnings.size, more != null)
        warnings.forEachIndexed { i, w ->
            val box = boxes[i]
            val s = palette.med(w.phase)
            val t = if (PulseMath.animates(w.phase)) dim else 0f
            roundBox(
                c, box, 20f,
                PulseMath.lerpColor(s.fill, BG_ATTENTION, PulseMath.FILL_DIM * t),
                PulseMath.lerpColor(s.border, BG_ATTENTION, PulseMath.BORDER_DIM * t),
            )
            val iconBox = Box(box.left + 24f, box.centerY - 32f, 64f, 64f)
            roundBox(c, iconBox, 20f, s.iconFill, null)
            val glyph = medGlyph(w.occurrence.icon)
            drawIcon(c, glyph, Box(iconBox.centerX - 16.5f, iconBox.centerY - 16.5f, 33f, 33f), s.icon, 2.5f)
            val textX = box.left + 108f
            val maxW = box.width - 108f - 36f - 20f - 24f
            drawText(c, w.occurrence.name, textX, box.centerY - 19f, 38f, s.text, bold = true, maxWidth = maxW, ellipsize = true)
            drawText(c, stateLabel(w.phase), textX, box.centerY + 27f, 24f, s.state, maxWidth = maxW)
            fill.color = s.state
            c.drawCircle(box.right - 24f - 18f, box.centerY, 9f, fill)
            if (controller.pressed == Hit.Med(w.occurrence.key)) pressOverlay(c, box, 20f)
        }
        if (more != null) {
            val band = PanelLayout.moreBox
            drawText(c, more, band.left + 8f, band.centerY, 22f, CARE_SUB, maxWidth = band.width - 16f)
        }
    }

    private fun stateLabel(p: Phase): String = when (p) {
        Phase.SOON -> "そろそろ"
        Phase.TODAY -> "今日"
        Phase.LATE -> "未確認"
        else -> ""
    }

    // ---- お世話 ----

    private fun drawCares(c: Canvas, reminder: Boolean, now: Long) {
        val boxes = PanelLayout.careBoxes(model.careCount, reminder)
        boxes.forEachIndexed { i, box ->
            roundBox(c, box, 18f, CARE_FILL, CARE_BORDER)
            val name = model.careName(i)
            val elapsed = model.careElapsedText(i, now)
            if (reminder) {
                val x = box.left + 22f
                val maxW = box.width - 44f - 40f
                drawText(c, name, x, box.centerY - 15f, 27f, CARE_TEXT, maxWidth = maxW)
                drawText(c, elapsed, x, box.centerY + 19f, 20f, CARE_SUB, maxWidth = maxW)
                drawPlus(c, box.right - 22f - 15f, box.centerY, 26f)
            } else {
                val maxW = box.width - 40f
                drawText(c, name, box.centerX, box.centerY - 31f, 34f, CARE_TEXT, Paint.Align.CENTER, maxWidth = maxW)
                drawText(c, elapsed, box.centerX, box.centerY + 27f, 42f, CARE_SUB, Paint.Align.CENTER, maxWidth = maxW)
                drawPlus(c, box.right - 26f - 16f, box.bottom - 22f - 20f, 28f)
            }
            if (controller.pressed == Hit.Care(i)) pressOverlay(c, box, 18f)
        }
    }

    private fun drawPlus(c: Canvas, cx: Float, cy: Float, size: Float) {
        stroke.color = CARE_PLUS
        stroke.strokeWidth = 3.5f
        stroke.strokeCap = Paint.Cap.ROUND
        c.drawLine(cx - size / 2f, cy, cx + size / 2f, cy, stroke)
        c.drawLine(cx, cy - size / 2f, cx, cy + size / 2f, stroke)
    }

    // ---- 確認 ----

    private fun drawDialog(c: Canvas, now: Long) {
        scrim(c)
        val icon = model.confirmIcon()
        val d = PanelLayout.dialog(icon != null)
        roundBox(c, d.panel, 24f, DIALOG_FILL, DIALOG_BORDER)
        d.symbolBox?.let { box ->
            drawIcon(c, medGlyph(icon), box, DIALOG_SYMBOL, 2.5f)
        }
        drawText(
            c, model.confirmTitle().orEmpty(), d.panel.centerX, d.titleCenterY, 38f, DIALOG_TITLE,
            Paint.Align.CENTER, bold = true, maxWidth = d.panel.width - 64f,
        )
        val enabled = model.confirmEnabled(now)
        button(c, d.back, "戻る", primary = false, enabled = true, hit = Hit.DialogBack)
        button(c, d.done, "やった", primary = true, enabled = enabled, hit = Hit.DialogDone)
        if (controller.focusVisible) {
            val target = if (model.confirmFocus == ConfirmFocus.BACK) d.back else d.done
            stroke.color = FOCUS
            stroke.strokeWidth = 3f
            rect.set(target.left - 4f, target.top - 4f, target.right + 4f, target.bottom + 4f)
            c.drawRoundRect(rect, 18f, 18f, stroke)
        }
    }

    private fun button(c: Canvas, box: Box, label: String, primary: Boolean, enabled: Boolean, hit: Hit, selected: Boolean = false) {
        val fillColor = if (primary) PRIMARY_FILL else if (selected) SELECTED_FILL else BUTTON_FILL
        val borderColor = if (primary) PRIMARY_FILL else if (selected) SELECTED_FILL else BUTTON_BORDER
        val textColor = if (primary) PRIMARY_TEXT else if (selected) SELECTED_TEXT else BUTTON_TEXT
        val alpha = if (enabled) 255 else 122
        roundBox(c, box, 14f, withAlpha(fillColor, alpha), withAlpha(borderColor, alpha))
        drawText(c, label, box.centerX, box.centerY, 25f, withAlpha(textColor, alpha), Paint.Align.CENTER, bold = primary, maxWidth = box.width - 16f)
        if (enabled && controller.pressed == hit) pressOverlay(c, box, 14f)
    }

    // ---- トースト ----

    private fun drawToast(c: Canvas, toast: Toast) {
        val box = PanelLayout.toast
        roundBox(c, box, 14f, TOAST_FILL, null)
        val maxW = box.width - 36f - PanelLayout.toastUndoVisual.width - 25f
        drawText(c, toast.text, box.left + 18f, box.centerY, 20f, TOAST_TEXT, maxWidth = maxW)
        if (toast.undo != null) {
            val undo = PanelLayout.toastUndoVisual
            if (controller.pressed == Hit.ToastUndo) pressOverlay(c, undo, 10f)
            drawText(c, "取消", undo.centerX, undo.centerY, 20f, TOAST_UNDO, Paint.Align.CENTER, underline = true)
        }
    }

    // ---- モック用シナリオ選択 ----

    private fun drawMenu(c: Canvas) {
        scrim(c)
        val m = PanelLayout.menu
        roundBox(c, m.panel, 24f, DIALOG_FILL, DIALOG_BORDER)
        drawText(c, "モック：シナリオ選択", m.panel.centerX, m.titleCenterY, 32f, DIALOG_TITLE, Paint.Align.CENTER, bold = true)
        drawText(
            c, "架空データ・この端末のメモリ内だけ・再起動で初期化", m.panel.centerX, m.captionCenterY, 20f, MENU_CAPTION,
            Paint.Align.CENTER, maxWidth = m.panel.width - 64f,
        )
        MenuAction.all.forEachIndexed { i, action ->
            val label = when (action) {
                is MenuAction.Pick -> action.scenario.label
                MenuAction.Reset -> "リセット"
                MenuAction.Close -> "閉じる"
            }
            val selected = action is MenuAction.Pick && action.scenario == model.scenario
            button(c, m.items[i], label, primary = false, enabled = true, hit = Hit.MenuItem(action), selected = selected)
        }
    }

    // ---- 部品 ----

    private fun scrim(c: Canvas) {
        fill.color = SCRIM
        c.drawRect(0f, 0f, ClockMath.BASE_WIDTH, ClockMath.BASE_HEIGHT, fill)
    }

    private fun roundBox(c: Canvas, box: Box, radius: Float, fillColor: Int, borderColor: Int?) {
        rect.set(box.left, box.top, box.right, box.bottom)
        fill.color = fillColor
        c.drawRoundRect(rect, radius, radius, fill)
        if (borderColor != null) {
            stroke.color = borderColor
            stroke.strokeWidth = 1f
            rect.inset(0.5f, 0.5f)
            c.drawRoundRect(rect, radius, radius, stroke)
        }
    }

    private fun pressOverlay(c: Canvas, box: Box, radius: Float) {
        rect.set(box.left, box.top, box.right, box.bottom)
        fill.color = PRESS
        c.drawRoundRect(rect, radius, radius, fill)
    }

    private fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha shl 24)

    /** [cy] を行の縦中心として描く。[maxWidth] を超える文字は縮めて枠内に収める。 */
    private fun drawText(
        c: Canvas,
        s: String,
        x: Float,
        cy: Float,
        size: Float,
        color: Int,
        align: Paint.Align = Paint.Align.LEFT,
        bold: Boolean = false,
        maxWidth: Float = Float.MAX_VALUE,
        underline: Boolean = false,
        /** true なら、幅に収まらない分は文字を縮めず末尾を「…」で切る（薬名）。 */
        ellipsize: Boolean = false,
    ) {
        text.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        text.textSize = size
        text.color = color
        text.textAlign = align
        text.isUnderlineText = underline
        var label = s
        if (ellipsize) {
            label = TextEllipsis.fit(s, maxWidth) { text.measureText(it) }
        } else {
            val w = text.measureText(s)
            if (w > maxWidth && w > 0f) text.textSize = size * maxWidth / w
        }
        val m = text.fontMetrics
        c.drawText(label, x, cy - (m.ascent + m.descent) / 2f, text)
    }

    private enum class Icon { CAT, CLOCK, PILL, DROP, TRASH }

    private fun medGlyph(icon: MedIcon?): Icon = when (icon) {
        MedIcon.DROP -> Icon.DROP
        MedIcon.TRASH -> Icon.TRASH
        else -> Icon.PILL
    }

    /** 承認済み HTML のアイコンを、[box] へ収まる線画として描く。 */
    private fun drawIcon(c: Canvas, icon: Icon, box: Box, color: Int, strokeWidth: Float) {
        stroke.color = color
        stroke.strokeWidth = strokeWidth
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.strokeJoin = Paint.Join.ROUND
        val grid = if (icon == Icon.PILL || icon == Icon.DROP || icon == Icon.TRASH) 48f else 32f
        c.save()
        c.translate(box.left, box.top)
        c.scale(box.width / grid, box.height / grid)
        when (icon) {
            Icon.CAT -> {
                path.reset()
                path.moveTo(5f, 14f)
                path.lineTo(4f, 4f)
                path.lineTo(13f, 10f)
                path.lineTo(19f, 10f)
                path.lineTo(28f, 4f)
                path.lineTo(27f, 14f)
                path.cubicTo(30f, 27f, 2f, 27f, 5f, 14f)
                path.close()
                c.drawPath(path, stroke)
                c.drawPoint(11f, 17f, stroke)
                c.drawPoint(21f, 17f, stroke)
                c.drawLine(14f, 22f, 18f, 22f, stroke)
            }
            Icon.CLOCK -> {
                c.drawCircle(16f, 16f, 11f, stroke)
                path.reset()
                path.moveTo(16f, 9f)
                path.lineTo(16f, 17f)
                path.lineTo(21f, 20f)
                c.drawPath(path, stroke)
            }
            Icon.PILL -> {
                c.save()
                c.rotate(-45f, 24f, 24f)
                rect.set(6f, 15f, 42f, 33f)
                c.drawRoundRect(rect, 9f, 9f, stroke)
                c.drawLine(24f, 15f, 24f, 33f, stroke)
                c.restore()
            }
            Icon.DROP -> {
                path.reset()
                path.moveTo(24f, 5f)
                path.cubicTo(24f, 5f, 10f, 22f, 10f, 30f)
                rect.set(10f, 16f, 38f, 44f)
                path.arcTo(rect, 180f, -180f)
                path.cubicTo(38f, 22f, 24f, 5f, 24f, 5f)
                path.close()
                c.drawPath(path, stroke)
                rect.set(17f, 22f, 31f, 36f)
                c.drawArc(rect, 90f, 90f, false, stroke)
            }
            Icon.TRASH -> {
                // ふた（持ち手つき）と、先すぼまりの本体、縦の線 2 本
                c.drawLine(8f, 12f, 40f, 12f, stroke)
                path.reset()
                path.moveTo(18f, 12f)
                path.lineTo(18f, 7f)
                path.lineTo(30f, 7f)
                path.lineTo(30f, 12f)
                c.drawPath(path, stroke)
                path.reset()
                path.moveTo(12f, 12f)
                path.lineTo(14f, 41f)
                path.lineTo(34f, 41f)
                path.lineTo(36f, 12f)
                c.drawPath(path, stroke)
                c.drawLine(20f, 20f, 20f, 33f, stroke)
                c.drawLine(28f, 20f, 28f, 33f, stroke)
            }
        }
        c.restore()
    }

    private val BG get() = palette.color(PanelColor.BG)
    private val BG_ATTENTION get() = palette.color(PanelColor.BG_ATTENTION)
    private val HEADER_ICON get() = palette.color(PanelColor.HEADER_ICON)
    private val HEADER_NAME get() = palette.color(PanelColor.HEADER_NAME)
    private val HEADER_TIME get() = palette.color(PanelColor.HEADER_TIME)
    private val HEADER_BUTTON get() = palette.color(PanelColor.HEADER_BUTTON)
    private val STATUS_TEXT get() = palette.color(PanelColor.STATUS_TEXT)
    private val CARE_FILL get() = palette.color(PanelColor.CARE_FILL)
    private val CARE_BORDER get() = palette.color(PanelColor.CARE_BORDER)
    private val CARE_TEXT get() = palette.color(PanelColor.CARE_TEXT)
    private val CARE_SUB get() = palette.color(PanelColor.CARE_SUB)
    private val CARE_PLUS get() = palette.color(PanelColor.CARE_PLUS)
    private val SCRIM get() = palette.color(PanelColor.SCRIM)
    private val DIALOG_FILL get() = palette.color(PanelColor.DIALOG_FILL)
    private val DIALOG_BORDER get() = palette.color(PanelColor.DIALOG_BORDER)
    private val DIALOG_SYMBOL get() = palette.color(PanelColor.DIALOG_SYMBOL)
    private val DIALOG_TITLE get() = palette.color(PanelColor.DIALOG_TITLE)
    private val BUTTON_FILL get() = palette.color(PanelColor.BUTTON_FILL)
    private val BUTTON_BORDER get() = palette.color(PanelColor.BUTTON_BORDER)
    private val BUTTON_TEXT get() = palette.color(PanelColor.BUTTON_TEXT)
    private val PRIMARY_FILL get() = palette.color(PanelColor.PRIMARY_FILL)
    private val PRIMARY_TEXT get() = palette.color(PanelColor.PRIMARY_TEXT)
    private val SELECTED_FILL get() = palette.color(PanelColor.SELECTED_FILL)
    private val SELECTED_TEXT get() = palette.color(PanelColor.SELECTED_TEXT)
    private val MENU_CAPTION get() = palette.color(PanelColor.MENU_CAPTION)
    private val TOAST_FILL get() = palette.color(PanelColor.TOAST_FILL)
    private val TOAST_TEXT get() = palette.color(PanelColor.TOAST_TEXT)
    private val TOAST_UNDO get() = palette.color(PanelColor.TOAST_UNDO)
    private val FOCUS get() = palette.color(PanelColor.FOCUS)
    private val PRESS get() = palette.color(PanelColor.PRESS)

    private companion object {
        const val STATUS_LEFT = 190f
    }
}
