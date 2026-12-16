package com.iris.zeehodash

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 自绘仪表盘（800×480 逻辑坐标，按 width/800、height/480 缩放铺满画布）。
 * 纯 android.graphics.* 实现，零第三方依赖。
 */
class DashboardRenderer {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
    }
    private val maskPaint = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val ambientPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val rect = RectF()
    private val path = Path()

    private var edgeShader: LinearGradient? = null
    private var ambientShader: RadialGradient? = null
    private var ambientShaderFor: DashState.Ambient? = null

    fun draw(canvas: Canvas, width: Int, height: Int, state: DashState) {
        if (width <= 0 || height <= 0) return
        val sx = width / BASE_W
        val sy = height / BASE_H
        canvas.save()
        canvas.scale(sx, sy)
        canvas.clipRect(0f, 0f, BASE_W, BASE_H)

        // 纯黑底
        fill.style = Paint.Style.FILL
        fill.color = COL_BG
        canvas.drawRect(0f, 0f, BASE_W, BASE_H, fill)

        if (state.page == DashState.Page.SETTINGS) {
            drawSettings(canvas, state)
        } else {
            drawMain(canvas, state)
        }

        // 亮度蒙版
        val maskAlpha = ((100 - state.brightness) * 2.2).toInt().coerceIn(0, 255)
        if (maskAlpha > 0) {
            maskPaint.color = Color.argb(maskAlpha, 0, 0, 0)
            canvas.drawRect(0f, 0f, BASE_W, BASE_H, maskPaint)
        }
        canvas.restore()
    }

    // ------------------------------------------------------------------ 主界面

    private fun drawMain(canvas: Canvas, state: DashState) {
        drawAmbient(canvas, state)
        drawEdgeBars(canvas)
        drawTopBar(canvas, state)
        drawArcs(canvas, state)
        drawSpeed(canvas, state)
        drawLeftColumn(canvas, state)
        drawRightColumn(canvas, state)
        drawBottomBar(canvas, state)
    }

    /** 底部中央氛围光（画在内容下层） */
    private fun drawAmbient(canvas: Canvas, state: DashState) {
        if (state.ambient == DashState.Ambient.OFF) return
        if (ambientShader == null || ambientShaderFor != state.ambient) {
            val c = when (state.ambient) {
                DashState.Ambient.TRACK -> Color.argb(255, 255, 122, 26)
                DashState.Ambient.BLAZE_RED -> Color.argb(255, 255, 45, 45)
                DashState.Ambient.MINT_BLUE -> Color.argb(255, 24, 214, 232)
                DashState.Ambient.AURORA_GREEN -> Color.argb(255, 40, 224, 122)
                DashState.Ambient.OFF -> Color.argb(0, 0, 0, 0)
            }
            val r = Color.red(c)
            val g = Color.green(c)
            val b = Color.blue(c)
            ambientShader = RadialGradient(
                400f, 520f, 370f,
                intArrayOf(
                    Color.argb(112, r, g, b),
                    Color.argb(46, r, g, b),
                    Color.argb(0, r, g, b)
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            ambientShaderFor = state.ambient
        }
        ambientPaint.shader = ambientShader
        canvas.drawRect(0f, 0f, BASE_W, BASE_H, ambientPaint)
    }

    /** 左右贴边红色竖向渐变窄条 */
    private fun drawEdgeBars(canvas: Canvas) {
        if (edgeShader == null) {
            edgeShader = LinearGradient(
                0f, 0f, 0f, BASE_H,
                intArrayOf(
                    Color.argb(230, 255, 43, 43),
                    Color.argb(165, 255, 43, 43),
                    Color.argb(26, 255, 43, 43)
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        edgePaint.shader = edgeShader
        canvas.drawRect(0f, 0f, 9f, BASE_H, edgePaint)
        canvas.drawRect(BASE_W - 9f, 0f, BASE_W, BASE_H, edgePaint)
    }

    /** 顶栏：电量+续航 / 近光灯+TCS+ABS+READY+信号 / 温度+时间 */
    private fun drawTopBar(canvas: Canvas, state: DashState) {
        val centerY = 21.5f
        val pct = state.batteryPercent.coerceIn(0, 100)

        // 电池轮廓
        stroke.style = Paint.Style.STROKE
        stroke.strokeWidth = 2f
        stroke.strokeCap = Paint.Cap.BUTT
        stroke.color = COL_TEXT_SOFT
        rect.set(20f, 12f, 56f, 30f)
        canvas.drawRoundRect(rect, 3f, 3f, stroke)

        // 电池正极
        fill.style = Paint.Style.FILL
        fill.color = COL_TEXT_SOFT
        rect.set(56.6f, 17f, 60.5f, 25f)
        canvas.drawRoundRect(rect, 1.2f, 1.2f, fill)

        // 电量填充
        fill.color = if (pct <= 20) COL_RED else COL_GREEN
        val fw = 28f * pct / 100f
        if (fw > 0.4f) {
            rect.set(24f, 16f, 24f + fw, 26f)
            canvas.drawRoundRect(rect, 1.5f, 1.5f, fill)
        }

        // 百分比
        text.typeface = FONT_CONDENSED_BOLD
        text.textAlign = Paint.Align.LEFT
        text.textSize = 19f
        text.letterSpacing = 0f
        text.color = COL_TEXT
        val pctText = "$pct%"
        canvas.drawText(pctText, 67f, baselineFor(centerY, text), text)
        val pctW = text.measureText(pctText)

        // 续航
        text.textSize = 15f
        text.color = COL_TEXT_DIM
        canvas.drawText("${state.rangeKm} km", 67f + pctW + 10f, baselineFor(centerY, text), text)

        // 近光灯图标
        drawLowBeam(canvas, 300f, 21f)

        // TCS / ABS
        text.typeface = FONT_CONDENSED_BOLD
        text.textAlign = Paint.Align.CENTER
        text.textSize = 13f
        text.color = COL_TEXT_SOFT
        canvas.drawText("TCS", 342f, baselineFor(centerY, text), text)
        canvas.drawText("ABS", 378f, baselineFor(centerY, text), text)

        // READY
        text.textSize = 15f
        text.color = COL_GREEN
        canvas.drawText("READY", 430f, baselineFor(centerY, text), text)

        // 信号条
        val heights = floatArrayOf(5f, 8f, 11f, 14f, 17f)
        fill.color = COL_ICON
        for (i in heights.indices) {
            val bx = 464f + i * 7f
            rect.set(bx, 30f - heights[i], bx + 4f, 30f)
            canvas.drawRoundRect(rect, 1f, 1f, fill)
        }

        // 温度 + 时间
        text.typeface = FONT_CONDENSED_BOLD
        text.textAlign = Paint.Align.RIGHT
        text.textSize = 17f
        text.color = COL_TEXT_SOFT
        canvas.drawText("${state.ambientTempC}℃", 700f, baselineFor(centerY, text), text)
        text.textSize = 21f
        text.color = COL_TEXT
        canvas.drawText(state.timeText, 782f, baselineFor(centerY, text), text)

        // 分隔线
        fill.color = COL_LINE
        canvas.drawRect(0f, 44f, BASE_W, 45f, fill)
    }

    /** 近光灯图标（灯体在右 + 三道向左下倾斜光线） */
    private fun drawLowBeam(canvas: Canvas, cx: Float, cy: Float) {
        stroke.style = Paint.Style.STROKE
        stroke.strokeWidth = 1.9f
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.color = COL_TEXT
        path.reset()
        path.moveTo(cx + 8f, cy - 7f)
        path.lineTo(cx + 1.5f, cy - 7f)
        path.quadTo(cx - 5f, cy - 7f, cx - 5f, cy)
        path.quadTo(cx - 5f, cy + 7f, cx + 1.5f, cy + 7f)
        path.lineTo(cx + 8f, cy + 7f)
        path.close()
        canvas.drawPath(path, stroke)
        for (i in 0 until 3) {
            val y0 = cy - 2f + i * 4f
            canvas.drawLine(cx - 9f, y0, cx - 17f, y0 + 5f, stroke)
        }
    }

    /**
     * 左右对称弧形刻度。
     * 圆心 (400, 232)，半径 222，左右各±34°；0 在下方端点，50 在上方端点；
     * 左弧 146°→214°（顺时针），右弧 34°→-34°（逆时针）。
     */
    private fun drawArcs(canvas: Canvas, state: DashState) {
        val cx = ARC_CX
        val cy = ARC_CY
        val r = ARC_R
        val half = ARC_HALF_SPAN
        val leftStart = 180f - half
        val rightStart = half
        val sweep = half * 2f
        val speed = state.speedKmh.coerceIn(0f, ARC_MAX_SPEED)
        val frac = speed / ARC_MAX_SPEED

        // 底弧
        rect.set(cx - r, cy - r, cx + r, cy + r)
        arcPaint.strokeWidth = 2.5f
        arcPaint.color = COL_ARC_TRACK
        canvas.drawArc(rect, leftStart, sweep, false, arcPaint)
        canvas.drawArc(rect, rightStart, -sweep, false, arcPaint)

        // 当前速度进度弧
        if (frac > 0.004f) {
            arcPaint.strokeWidth = 4.5f
            arcPaint.color = COL_WHITE
            canvas.drawArc(rect, leftStart, sweep * frac, false, arcPaint)
            canvas.drawArc(rect, rightStart, -sweep * frac, false, arcPaint)
        }

        // 刻度与数字（每 5 一格刻度，每 10 一个数字；>=40 红色）
        for (v in 0..50 step 5) {
            val f = v / ARC_MAX_SPEED
            val isMajor = v % 10 == 0
            val color = if (v >= 40) COL_RED else COL_TICK
            val tickLen = if (isMajor) 9.5f else 5.5f
            val radL = Math.toRadians((leftStart + sweep * f).toDouble())
            val radR = Math.toRadians((rightStart - sweep * f).toDouble())
            val cosL = cos(radL).toFloat()
            val sinL = sin(radL).toFloat()
            val cosR = cos(radR).toFloat()
            val sinR = sin(radR).toFloat()

            arcPaint.strokeWidth = if (isMajor) 2.2f else 1.4f
            arcPaint.color = color
            val r0 = r + 2f
            val r1 = r + 2f + tickLen
            canvas.drawLine(cx + r0 * cosL, cy + r0 * sinL, cx + r1 * cosL, cy + r1 * sinL, arcPaint)
            canvas.drawLine(cx + r0 * cosR, cy + r0 * sinR, cx + r1 * cosR, cy + r1 * sinR, arcPaint)

            if (isMajor) {
                text.typeface = FONT_CONDENSED_BOLD
                text.textAlign = Paint.Align.CENTER
                text.textSize = 17f
                text.letterSpacing = 0f
                text.color = color
                val lx = cx + ARC_LABEL_R * cosL
                val ly = cy + ARC_LABEL_R * sinL
                canvas.drawText(v.toString(), lx, baselineFor(ly, text), text)
                val rx = cx + ARC_LABEL_R * cosR
                val ry = cy + ARC_LABEL_R * sinR
                canvas.drawText(v.toString(), rx, baselineFor(ry, text), text)
            }
        }

        // 当前速度短粗指示线
        arcPaint.strokeWidth = 5f
        arcPaint.color = if (speed >= 40f) COL_RED else COL_WHITE
        val radL = Math.toRadians((leftStart + sweep * frac).toDouble())
        val radR = Math.toRadians((rightStart - sweep * frac).toDouble())
        val cosL = cos(radL).toFloat()
        val sinL = sin(radL).toFloat()
        val cosR = cos(radR).toFloat()
        val sinR = sin(radR).toFloat()
        val ri = r - 8f
        val ro = r + 11f
        canvas.drawLine(cx + ri * cosL, cy + ri * sinL, cx + ro * cosL, cy + ro * sinL, arcPaint)
        canvas.drawLine(cx + ri * cosR, cy + ri * sinR, cx + ro * cosR, cy + ro * sinR, arcPaint)
    }

    /** 中央超大车速 + km/h */
    private fun drawSpeed(canvas: Canvas, state: DashState) {
        val shown = state.speedKmh.roundToInt().coerceIn(0, 199)
        val s = shown.toString()
        text.typeface = FONT_CONDENSED_BOLD
        text.textAlign = Paint.Align.CENTER
        text.letterSpacing = 0f
        text.textSize = if (s.length <= 2) 148f else 118f
        text.color = COL_WHITE
        canvas.drawText(s, 400f, baselineFor(186f, text), text)

        text.textSize = 21f
        text.color = COL_TEXT_DIM
        text.letterSpacing = 0.12f
        canvas.drawText("km/h", 400f, baselineFor(259f, text), text)
        text.letterSpacing = 0f
    }

    /** 左列：单次里程 / 骑行时长 */
    private fun drawLeftColumn(canvas: Canvas, state: DashState) {
        val x = 26f
        text.typeface = Typeface.DEFAULT
        text.textAlign = Paint.Align.LEFT
        text.textSize = 12.5f
        text.letterSpacing = 0.04f
        text.color = COL_TEXT_DIM
        canvas.drawText("单次里程", x, baselineFor(142f, text), text)
        canvas.drawText("骑行时长", x, baselineFor(224f, text), text)
        text.letterSpacing = 0f

        text.typeface = FONT_CONDENSED_BOLD
        text.textSize = 25f
        text.color = COL_TEXT
        canvas.drawText(String.format(Locale.US, "%.1f km", state.tripKm), x, baselineFor(171f, text), text)
        val h = state.rideMinutes / 60
        val m = state.rideMinutes % 60
        canvas.drawText("${h}h ${m}min", x, baselineFor(253f, text), text)
    }

    /** 右列：瞬时功率 + 档位圆形徽章 */
    private fun drawRightColumn(canvas: Canvas, state: DashState) {
        val rightX = 776f
        text.typeface = Typeface.DEFAULT
        text.textAlign = Paint.Align.RIGHT
        text.textSize = 12.5f
        text.letterSpacing = 0.04f
        text.color = COL_TEXT_DIM
        canvas.drawText("瞬时功率", rightX, baselineFor(142f, text), text)
        text.letterSpacing = 0f

        text.typeface = FONT_CONDENSED_BOLD
        text.textSize = 25f
        text.color = COL_TEXT
        canvas.drawText(formatPower(state), rightX, baselineFor(173f, text), text)

        // 档位徽章
        val gx = 726f
        val gy = 244f
        val gr = 31f
        stroke.style = Paint.Style.STROKE
        stroke.strokeWidth = 2.4f
        stroke.strokeCap = Paint.Cap.BUTT
        stroke.color = COL_TEXT_SOFT
        canvas.drawCircle(gx, gy, gr, stroke)
        fill.style = Paint.Style.FILL
        fill.color = Color.argb(24, 255, 255, 255)
        canvas.drawCircle(gx, gy, gr - 3f, fill)

        text.typeface = FONT_CONDENSED_BOLD
        text.textAlign = Paint.Align.CENTER
        text.textSize = 24f
        text.color = COL_WHITE
        canvas.drawText(state.gear, gx, baselineFor(gy - 6f, text), text)

        text.typeface = Typeface.DEFAULT
        text.textSize = 10.5f
        text.color = COL_TEXT_DIM
        canvas.drawText("档位", gx, baselineFor(gy + 16f, text), text)
    }

    private fun formatPower(state: DashState): String {
        val kw = state.powerKw
        val absKw = abs(kw)
        return when (state.powerUnit) {
            DashState.PowerUnit.AUTO ->
                if (absKw < 10f) String.format(Locale.US, "%.1f kW", kw)
                else String.format(Locale.US, "%.0f W", kw * 1000f)
            DashState.PowerUnit.WATT -> String.format(Locale.US, "%.0f W", kw * 1000f)
            DashState.PowerUnit.KILOWATT -> String.format(Locale.US, "%.1f kW", kw)
        }
    }

    /** 底栏：总里程 / 前胎压 / 导航·音乐·应用图标 / 后胎压 / 骑行模式 */
    private fun drawBottomBar(canvas: Canvas, state: DashState) {
        fill.style = Paint.Style.FILL
        fill.color = COL_LINE
        canvas.drawRect(0f, 384f, BASE_W, 385f, fill)
        fill.color = COL_LINE_DIM
        canvas.drawRect(24f, 452f, 776f, 453f, fill)

        drawBottomStat(canvas, 68f, "总里程", String.format(Locale.US, "%.1f km", state.totalKm))
        drawBottomStat(canvas, 196f, "前胎压", state.frontBar)
        drawBottomStat(canvas, 604f, "后胎压", state.rearBar)
        drawBottomStat(canvas, 732f, "骑行模式", state.modeLabel)

        drawNavIcon(canvas, 352f, 414f)
        drawMusicIcon(canvas, 400f, 414f)
        drawGridIcon(canvas, 448f, 414f)
    }

    private fun drawBottomStat(canvas: Canvas, cx: Float, label: String, value: String) {
        text.typeface = Typeface.DEFAULT
        text.textAlign = Paint.Align.CENTER
        text.textSize = 11.5f
        text.letterSpacing = 0f
        text.color = COL_TEXT_DIM
        canvas.drawText(label, cx, baselineFor(399f, text), text)

        text.typeface = FONT_CONDENSED_BOLD
        text.textSize = 20f
        text.color = COL_TEXT
        canvas.drawText(value, cx, baselineFor(425f, text), text)
    }

    private fun drawNavIcon(canvas: Canvas, cx: Float, cy: Float) {
        fill.style = Paint.Style.FILL
        fill.color = COL_ICON
        path.reset()
        path.moveTo(cx, cy - 9f)
        path.lineTo(cx + 8f, cy + 7f)
        path.lineTo(cx, cy + 3.5f)
        path.lineTo(cx - 8f, cy + 7f)
        path.close()
        canvas.drawPath(path, fill)
    }

    private fun drawMusicIcon(canvas: Canvas, cx: Float, cy: Float) {
        fill.style = Paint.Style.FILL
        fill.color = COL_ICON
        // 符头
        rect.set(cx - 7f, cy + 2f, cx + 1f, cy + 8.5f)
        canvas.drawOval(rect, fill)
        // 符干
        rect.set(cx - 1.2f, cy - 9f, cx + 1.4f, cy + 5.5f)
        canvas.drawRoundRect(rect, 1f, 1f, fill)
        // 符尾
        path.reset()
        path.moveTo(cx + 1.2f, cy - 9f)
        path.quadTo(cx + 7.5f, cy - 7f, cx + 7.5f, cy - 1.5f)
        path.quadTo(cx + 5f, cy - 5f, cx + 1.2f, cy - 4.5f)
        path.close()
        canvas.drawPath(path, fill)
    }

    private fun drawGridIcon(canvas: Canvas, cx: Float, cy: Float) {
        fill.style = Paint.Style.FILL
        fill.color = COL_ICON
        val s = 4.6f
        val gap = 2.6f
        val total = s * 3 + gap * 2
        val startX = cx - total / 2f
        val startY = cy - total / 2f
        for (r in 0..2) {
            for (c in 0..2) {
                val x = startX + c * (s + gap)
                val y = startY + r * (s + gap)
                rect.set(x, y, x + s, y + s)
                canvas.drawRoundRect(rect, 1.2f, 1.2f, fill)
            }
        }
    }

    // ------------------------------------------------------------------ 设置页

    private fun drawSettings(canvas: Canvas, state: DashState) {
        drawAmbient(canvas, state)
        drawEdgeBars(canvas)

        // 左列 5 个页签
        val tabs = arrayOf("设置", "车辆控制", "连接手机", "设备信息", "仪表设置")
        val activeTab = 4
        text.typeface = Typeface.DEFAULT_BOLD
        text.textAlign = Paint.Align.CENTER
        text.letterSpacing = 0f
        for (i in tabs.indices) {
            val cy = 80f + i * 75f
            val active = i == activeTab
            text.textSize = 21f
            text.color = if (active) COL_BLUE_BRIGHT else COL_TAB_DIM
            canvas.drawText(tabs[i], 96f, baselineFor(cy, text), text)
            if (active) {
                val tw = text.measureText(tabs[i])
                fill.style = Paint.Style.FILL
                fill.color = COL_BLUE_BRIGHT
                rect.set(96f - tw / 2f, cy + 17f, 96f + tw / 2f, cy + 20.5f)
                canvas.drawRoundRect(rect, 1.8f, 1.8f, fill)
            }
        }

        // 竖向分隔线
        fill.style = Paint.Style.FILL
        fill.color = COL_LINE
        canvas.drawRect(190f, 26f, 191f, 454f, fill)

        // 右侧 5 行设置
        val labels = arrayOf("亮度", "底部氛围背光", "功率显示单位", "氮气加速特效", "氮气进入延时")
        val options = arrayOf<Array<String>>(
            arrayOf("25%", "40%", "60%", "80%", "100%"),
            arrayOf("赛道模式", "炽焰红", "薄荷蓝", "极光绿", "关闭"),
            arrayOf("自动(<10kW)", "始终瓦特(W)", "始终千瓦(kW)"),
            arrayOf("开启", "关闭"),
            arrayOf("0.0秒", "0.5秒", "1.0秒", "1.5秒", "2.0秒")
        )
        val selected = intArrayOf(
            brightnessIndex(state.brightness),
            state.ambient.ordinal.coerceIn(0, 4),
            state.powerUnit.ordinal.coerceIn(0, 2),
            if (state.nitroEnabled) 0 else 1,
            nitroDelayIndex(state.nitroDelay)
        )
        val focusedRow = state.settingsRow.coerceIn(0, 4)
        val rowLeft = 218f
        val rowRight = 780f
        for (i in labels.indices) {
            val cy = 70f + i * 84f
            val top = cy - 32f
            val bottom = cy + 32f
            val focused = i == focusedRow

            fill.style = Paint.Style.FILL
            fill.color = if (focused) COL_ROW_BG_FOCUS else COL_ROW_BG
            rect.set(rowLeft, top, rowRight, bottom)
            canvas.drawRoundRect(rect, 12f, 12f, fill)

            if (focused) {
                stroke.style = Paint.Style.STROKE
                stroke.strokeWidth = 1.6f
                stroke.strokeCap = Paint.Cap.BUTT
                stroke.color = COL_BLUE_BRIGHT
                rect.set(rowLeft + 0.8f, top + 0.8f, rowRight - 0.8f, bottom - 0.8f)
                canvas.drawRoundRect(rect, 12f, 12f, stroke)

                fill.color = COL_BLUE_BRIGHT
                rect.set(rowLeft - 12f, top + 10f, rowLeft - 6f, bottom - 10f)
                canvas.drawRoundRect(rect, 3f, 3f, fill)
            }

            text.typeface = Typeface.DEFAULT_BOLD
            text.textAlign = Paint.Align.LEFT
            text.textSize = 18f
            text.letterSpacing = 0f
            text.color = if (focused) COL_WHITE else COL_TEXT_SOFT
            val labelX = rowLeft + 18f
            canvas.drawText(labels[i], labelX, baselineFor(cy, text), text)
            val labelW = text.measureText(labels[i])
            val capLeft = labelX + labelW + 18f
            val capRight = rowRight - 14f
            drawCapsules(canvas, options[i], selected[i], capLeft, capRight, cy, focused)
        }
    }

    /** 圆角胶囊选项：选中蓝底白字，未选深灰底 */
    private fun drawCapsules(
        canvas: Canvas,
        options: Array<String>,
        selected: Int,
        left: Float,
        right: Float,
        cy: Float,
        rowFocused: Boolean
    ) {
        val n = options.size
        if (n == 0) return
        val gap = 7f
        val avail = (right - left).coerceAtLeast(60f)
        var textSize = 14.5f
        var pad = 11f
        val widths = FloatArray(n)
        var sum = 0f
        while (true) {
            text.typeface = Typeface.DEFAULT_BOLD
            text.textSize = textSize
            text.letterSpacing = 0f
            sum = 0f
            for (i in 0 until n) {
                widths[i] = text.measureText(options[i]) + pad * 2f
                sum += widths[i]
            }
            if (sum + gap * (n - 1) <= avail || textSize <= 9f) break
            textSize -= 0.5f
            pad = (pad - 0.3f).coerceAtLeast(7f)
        }
        val total = sum + gap * (n - 1)
        val scale = if (total > avail) avail / total else 1f
        val radius = 13.5f
        val drawTextSize = textSize * minOf(1f, scale)
        var x = left
        for (i in 0 until n) {
            val w = widths[i] * scale
            val isSel = i == selected
            fill.style = Paint.Style.FILL
            fill.color = if (isSel) COL_BLUE_PILL else COL_CAPSULE_BG
            rect.set(x, cy - radius, x + w, cy + radius)
            canvas.drawRoundRect(rect, radius, radius, fill)

            if (!isSel && rowFocused) {
                stroke.style = Paint.Style.STROKE
                stroke.strokeWidth = 1f
                stroke.color = Color.argb(90, 160, 175, 195)
                rect.set(x + 0.5f, cy - radius + 0.5f, x + w - 0.5f, cy + radius - 0.5f)
                canvas.drawRoundRect(rect, radius, radius, stroke)
            }

            text.typeface = if (isSel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            text.textAlign = Paint.Align.CENTER
            text.textSize = drawTextSize
            text.color = if (isSel) COL_WHITE else COL_CAPSULE_TEXT
            canvas.drawText(options[i], x + w / 2f, baselineFor(cy, text), text)
            x += w + gap
        }
    }

    // ------------------------------------------------------------------ 工具

    private fun baselineFor(centerY: Float, paint: Paint): Float {
        val fm = paint.fontMetrics
        return centerY - (fm.ascent + fm.descent) / 2f
    }

    private fun brightnessIndex(v: Int): Int {
        var best = 0
        var diff = Int.MAX_VALUE
        for (i in BRIGHTNESS.indices) {
            val d = abs(BRIGHTNESS[i] - v)
            if (d < diff) {
                diff = d
                best = i
            }
        }
        return best
    }

    private fun nitroDelayIndex(v: Float): Int {
        var best = 0
        var diff = Float.MAX_VALUE
        for (i in NITRO_DELAYS.indices) {
            val d = abs(NITRO_DELAYS[i] - v)
            if (d < diff) {
                diff = d
                best = i
            }
        }
        return best
    }

    companion object {
        private const val BASE_W = 800f
        private const val BASE_H = 480f

        // 颜色常量（统一用 Color.argb 定义）
        private val COL_BG = Color.argb(255, 0, 0, 0)
        private val COL_WHITE = Color.argb(255, 255, 255, 255)
        private val COL_TEXT = Color.argb(255, 242, 244, 246)
        private val COL_TEXT_SOFT = Color.argb(255, 214, 218, 224)
        private val COL_TEXT_DIM = Color.argb(255, 140, 146, 154)
        private val COL_ICON = Color.argb(255, 228, 232, 236)
        private val COL_LINE = Color.argb(255, 43, 48, 54)
        private val COL_LINE_DIM = Color.argb(255, 31, 35, 40)
        private val COL_RED = Color.argb(255, 255, 59, 48)
        private val COL_GREEN = Color.argb(255, 52, 210, 123)
        private val COL_BLUE_BRIGHT = Color.argb(255, 76, 154, 255)
        private val COL_BLUE_PILL = Color.argb(255, 47, 125, 246)
        private val COL_CAPSULE_BG = Color.argb(255, 38, 43, 49)
        private val COL_CAPSULE_TEXT = Color.argb(255, 195, 200, 206)
        private val COL_ROW_BG = Color.argb(255, 16, 19, 23)
        private val COL_ROW_BG_FOCUS = Color.argb(255, 21, 26, 33)
        private val COL_ARC_TRACK = Color.argb(255, 58, 64, 72)
        private val COL_TICK = Color.argb(255, 222, 226, 230)
        private val COL_TAB_DIM = Color.argb(255, 138, 144, 153)

        private val FONT_CONDENSED_BOLD: Typeface =
            Typeface.create("sans-serif-condensed", Typeface.BOLD)

        private val BRIGHTNESS = intArrayOf(25, 40, 60, 80, 100)
        private val NITRO_DELAYS = floatArrayOf(0.0f, 0.5f, 1.0f, 1.5f, 2.0f)

        // 弧形刻度几何（800×480 逻辑坐标）
        private const val ARC_CX = 400f
        private const val ARC_CY = 232f
        private const val ARC_R = 222f
        private const val ARC_LABEL_R = 246f
        private const val ARC_HALF_SPAN = 34f
        private const val ARC_MAX_SPEED = 50f
    }
}
