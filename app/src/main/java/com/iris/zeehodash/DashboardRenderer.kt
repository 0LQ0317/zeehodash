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
import kotlin.math.sin

/**
 * 小米 SU7 风格仪表（800×480 基准画布，按宽高缩放）。
 * 纯 android.graphics.* 实现，零第三方依赖。
 *
 * 设计语言：纯黑底、极细字重、超大车速、橙色强调；左侧车速与档位，
 * 中央车辆 SR 可视化（贯穿式尾灯），右侧能量/电量/行程信息。
 */
class DashboardRenderer {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val maskPaint = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val subtlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val rect = RectF()
    private val path = Path()

    // 字体缓存
    private val typeLight = Typeface.create("sans-serif-light", Typeface.NORMAL)
    private val typeThin = Typeface.create("sans-serif-thin", Typeface.NORMAL)
    private val typeMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val typeBold = Typeface.create("sans-serif", Typeface.BOLD)

    private var bgShader: RadialGradient? = null
    private var lastW = 0
    private var lastH = 0

    fun draw(canvas: Canvas, width: Int, height: Int, state: DashState) {
        if (width <= 0 || height <= 0) return
        currentCanvas = canvas
        val sx = width / BASE_W
        val sy = height / BASE_H
        canvas.save()
        canvas.scale(sx, sy)
        canvas.clipRect(0f, 0f, BASE_W, BASE_H)

        drawBackground(canvas)

        if (state.page == DashState.Page.SETTINGS) {
            drawSettings(canvas, state)
        } else {
            drawMain(canvas, state)
        }

        val maskAlpha = ((100 - state.brightness) * 2.2).toInt().coerceIn(0, 255)
        if (maskAlpha > 0) {
            maskPaint.color = Color.argb(maskAlpha, 0, 0, 0)
            canvas.drawRect(0f, 0f, BASE_W, BASE_H, maskPaint)
        }
        canvas.restore()
        currentCanvas = null
    }

    // ------------------------------------------------------------------ 背景

    private fun drawBackground(canvas: Canvas) {
        fill.color = COL_BG
        canvas.drawRect(0f, 0f, BASE_W, BASE_H, fill)
        if (bgShader == null) {
            bgShader = RadialGradient(
                400f, -80f, 520f,
                intArrayOf(Color.argb(44, 52, 66, 92), Color.argb(14, 26, 34, 48), Color.TRANSPARENT),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
            )
        }
        bgPaint.shader = bgShader
        canvas.drawRect(0f, 0f, BASE_W, BASE_H, bgPaint)
        bgPaint.shader = null
    }

    // ------------------------------------------------------------------ 主界面

    private fun drawMain(canvas: Canvas, state: DashState) {
        val accent = accentColor(state)
        drawTopBar(canvas, state, accent)
        drawLeftCluster(canvas, state, accent)
        drawCenterCar(canvas, state, accent)
        drawRightPanel(canvas, state, accent)
        drawBottomBar(canvas, state)
    }

    private fun drawTopBar(canvas: Canvas, state: DashState, accent: Int) {
        // 时间
        drawText(state.timeText, 36f, 32f, 22f, COL_WHITE, typeMedium, Paint.Align.LEFT)
        val timeW = measure(state.timeText, 22f, typeMedium)
        drawText("${state.ambientTempC}°C", 36f + timeW + 14f, 31f, 13f, COL_TEXT_DIM, null, Paint.Align.LEFT)

        // 中间状态：近光 / TCS / ABS / READY
        val cy = 24f
        drawLowBeamIcon(canvas, 330f, cy, COL_TEXT_DIM)
        drawTag(canvas, "TCS", 356f, cy, COL_TEXT_DIM)
        drawTag(canvas, "ABS", 392f, cy, COL_TEXT_DIM)
        fill.color = COL_GREEN
        canvas.drawCircle(438f, cy, 3.2f, fill)
        drawText("READY", 448f, cy + 4.5f, 12f, COL_GREEN, typeMedium, Paint.Align.LEFT)

        // 右侧：信号、电量、续航
        drawSignalBars(canvas, 700f, cy, 4, COL_TEXT_DIM)
        val batteryText = "${state.batteryPercent}%"
        drawText(batteryText, 772f, 32f, 17f, COL_WHITE, typeMedium, Paint.Align.RIGHT)
        val batW = measure(batteryText, 17f, typeMedium)
        drawBatteryIcon(canvas, 772f - batW - 34f, 16f, 26f, 13f, state.batteryPercent / 100f, COL_WHITE)
        drawText("${state.rangeKm} km", 772f - batW - 46f, 31f, 13f, COL_TEXT_DIM, null, Paint.Align.RIGHT)

        subtlePaint.color = COL_LINE
        subtlePaint.strokeWidth = 1f
        canvas.drawLine(28f, 46f, 772f, 46f, subtlePaint)
    }

    private fun drawLeftCluster(canvas: Canvas, state: DashState, accent: Int) {
        // 档位 P R N D
        val gearText = state.gear.uppercase(Locale.US)
        val letters = listOf("P", "R", "N", "D")
        var gx = 40f
        for (letter in letters) {
            val active = gearText.contains(letter)
            if (active) {
                drawText(letter, gx, 84f, 21f, accent, typeBold, Paint.Align.LEFT)
                fill.color = accent
                rect.set(gx - 2f, 90f, gx + 13f, 92.5f)
                canvas.drawRoundRect(rect, 1.25f, 1.25f, fill)
            } else {
                drawText(letter, gx, 84f, 18f, COL_TEXT_FAINT, typeMedium, Paint.Align.LEFT)
            }
            gx += 30f
        }
        // 驾驶模式
        fill.color = accent
        canvas.drawCircle(44f, 110f, 2.6f, fill)
        drawText(state.modeLabel, 54f, 114.5f, 13f, COL_TEXT_SOFT, null, Paint.Align.LEFT)

        // 超大车速
        val speedInt = state.speedKmh.coerceAtLeast(0f).roundToIntSafe()
        val speedText = speedInt.toString()
        val speedSize = when {
            speedText.length >= 3 -> 132f
            else -> 168f
        }
        // 速度数字底部基线
        val baseline = 330f
        drawText(speedText, 32f, baseline, speedSize, COL_WHITE, typeLight, Paint.Align.LEFT)
        val sw = measure(speedText, speedSize, typeLight)
        drawText("km/h", 36f + sw + 12f, baseline - 6f, 19f, COL_TEXT_DIM, null, Paint.Align.LEFT)

        // 速度下方：单次里程与时长
        subtlePaint.color = COL_LINE
        subtlePaint.strokeWidth = 1f
        canvas.drawLine(36f, 352f, 290f, 352f, subtlePaint)
        drawText("单次里程", 36f, 376f, 11f, COL_TEXT_FAINT, null, Paint.Align.LEFT)
        drawText(String.format(Locale.US, "%.1f km", state.tripKm), 36f, 398f, 17f, COL_TEXT_SOFT, typeMedium, Paint.Align.LEFT)
        drawText("骑行时长", 168f, 376f, 11f, COL_TEXT_FAINT, null, Paint.Align.LEFT)
        drawText(formatDuration(state.rideMinutes), 168f, 398f, 17f, COL_TEXT_SOFT, typeMedium, Paint.Align.LEFT)
    }

    /** 中央车辆 SR 可视化：透视车道 + 贯穿式尾灯车辆 */
    private fun drawCenterCar(canvas: Canvas, state: DashState, accent: Int) {
        val cx = 438f
        val horizon = 150f
        val bottom = 438f

        // 车道地面渐变（极淡）
        val roadPath = Path().apply {
            moveTo(312f, bottom)
            lineTo(cx - 24f, horizon)
            lineTo(cx + 24f, horizon)
            lineTo(564f, bottom)
            close()
        }
        val roadShader = LinearGradient(
            0f, horizon, 0f, bottom,
            intArrayOf(Color.argb(0, 255, 255, 255), Color.argb(12, 255, 255, 255), Color.argb(26, 255, 255, 255)),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        fill.shader = roadShader
        canvas.drawPath(roadPath, fill)
        fill.shader = null

        // 车道边线
        subtlePaint.strokeWidth = 1.6f
        subtlePaint.color = Color.argb(70, 220, 226, 236)
        path.reset()
        path.moveTo(314f, bottom)
        path.cubicTo(356f, 360f, 402f, 230f, cx - 22f, horizon)
        canvas.drawPath(path, subtlePaint)
        path.reset()
        path.moveTo(562f, bottom)
        path.cubicTo(520f, 360f, 474f, 230f, cx + 22f, horizon)
        canvas.drawPath(path, subtlePaint)

        // 车道中央流动虚线
        val speedFactor = (state.speedKmh / 40f).coerceIn(0f, 1.8f)
        val now = System.currentTimeMillis() / 1000f
        val phase = (now * (0.35f + speedFactor * 1.1f)) % 1f
        val dashCount = 5
        for (i in 0 until dashCount) {
            val f = ((i + phase) / dashCount) * 1f
            val t = f * f // 透视：近处间隔大
            val y = horizon + (bottom - horizon) * t
            if (y < horizon + 14f) continue
            val halfWidth = 4f + t * 16f
            val len = 6f + t * 26f
            subtlePaint.color = Color.argb((25 + t * 110).toInt(), 255, 255, 255)
            subtlePaint.strokeWidth = 1.2f + t * 1.8f
            canvas.drawLine(cx, y, cx, y + len, subtlePaint)
        }

        // 顶部小字
        drawText("智能驾驶辅助", cx, 108f, 11f, COL_TEXT_FAINT, null, Paint.Align.CENTER)
        drawText("VISUALIZATION", cx, 124f, 8.5f, Color.argb(90, 150, 156, 166), null, Paint.Align.CENTER)

        // 车辆投影
        glowPaint.shader = RadialGradient(
            cx, 356f, 150f,
            intArrayOf(Color.argb(120, 0, 0, 0), Color.argb(60, 0, 0, 0), Color.TRANSPARENT),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        rect.set(cx - 150f, 316f, cx + 150f, 396f)
        canvas.save()
        canvas.scale(1f, 0.28f, cx, 356f)
        canvas.drawOval(rect, glowPaint)
        canvas.restore()
        glowPaint.shader = null

        drawCarRear(canvas, cx, 352f, accent)
    }

    /** 车尾：低趴宽体 + 贯穿式光环尾灯 */
    private fun drawCarRear(canvas: Canvas, cx: Float, baseY: Float, accent: Int) {
        val w = 186f
        val left = cx - w / 2f
        val right = cx + w / 2f
        val top = baseY - 92f

        // 车体轮廓
        val body = Path().apply {
            moveTo(left + 6f, baseY)
            lineTo(left, baseY - 30f)
            cubicTo(left - 2f, baseY - 48f, left + 22f, baseY - 58f, left + 44f, baseY - 60f)
            cubicTo(left + 62f, baseY - 88f, left + 86f, top, cx, top)
            cubicTo(right - 86f, top, right - 62f, baseY - 88f, right - 44f, baseY - 60f)
            cubicTo(right - 22f, baseY - 58f, right + 2f, baseY - 48f, right, baseY - 30f)
            lineTo(right - 6f, baseY)
            close()
        }
        val bodyShader = LinearGradient(
            0f, top, 0f, baseY,
            intArrayOf(Color.rgb(38, 43, 52), Color.rgb(22, 25, 31), Color.rgb(12, 14, 18)),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        fill.shader = bodyShader
        canvas.drawPath(body, fill)
        fill.shader = null

        // 车身高光边
        subtlePaint.strokeWidth = 1.3f
        subtlePaint.color = Color.argb(70, 220, 226, 236)
        canvas.drawPath(body, subtlePaint)

        // 后挡风玻璃
        val glass = Path().apply {
            moveTo(cx - 50f, baseY - 62f)
            cubicTo(cx - 40f, baseY - 84f, cx - 22f, baseY - 90f, cx, baseY - 90f)
            cubicTo(cx + 22f, baseY - 90f, cx + 40f, baseY - 84f, cx + 50f, baseY - 62f)
            cubicTo(cx + 28f, baseY - 56f, cx - 28f, baseY - 56f, cx - 50f, baseY - 62f)
            close()
        }
        val glassShader = LinearGradient(
            0f, baseY - 92f, 0f, baseY - 56f,
            intArrayOf(Color.rgb(30, 38, 50), Color.rgb(10, 13, 18)),
            floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
        )
        fill.shader = glassShader
        canvas.drawPath(glass, fill)
        fill.shader = null
        subtlePaint.strokeWidth = 1f
        subtlePaint.color = Color.argb(42, 200, 210, 225)
        canvas.drawPath(glass, subtlePaint)

        // 肩线
        subtlePaint.strokeWidth = 1.2f
        subtlePaint.color = Color.argb(42, 255, 255, 255)
        canvas.drawLine(left + 16f, baseY - 38f, cx - 36f, baseY - 42f, subtlePaint)
        canvas.drawLine(cx + 36f, baseY - 42f, right - 16f, baseY - 38f, subtlePaint)

        // 贯穿式尾灯（带光晕）
        val lightY = baseY - 30f
        val lightLeft = left + 10f
        val lightRight = right - 10f
        // 光晕
        stroke.color = Color.argb(70, 255, 76, 48)
        stroke.strokeWidth = 12f
        stroke.maskFilter = null
        canvas.drawLine(lightLeft + 4f, lightY, lightRight - 4f, lightY, stroke)
        // 灯带主体
        val tailShader = LinearGradient(
            lightLeft, 0f, lightRight, 0f,
            intArrayOf(Color.rgb(255, 92, 54), Color.rgb(255, 60, 40), Color.rgb(255, 92, 54)),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
        stroke.shader = tailShader
        stroke.strokeWidth = 3.4f
        stroke.color = Color.WHITE
        canvas.drawLine(lightLeft, lightY, lightRight, lightY, stroke)
        stroke.shader = null
        // 两端竖折
        stroke.strokeWidth = 3f
        stroke.color = Color.rgb(255, 72, 44)
        canvas.drawLine(lightLeft, lightY, lightLeft - 1f, lightY + 7f, stroke)
        canvas.drawLine(lightRight, lightY, lightRight + 1f, lightY + 7f, stroke)

        // 牌照区域
        fill.color = Color.rgb(16, 18, 22)
        rect.set(cx - 22f, baseY - 22f, cx + 22f, baseY - 10f)
        canvas.drawRoundRect(rect, 3f, 3f, fill)
        drawText("SU7", cx, baseY - 14f, 8f, Color.argb(150, 190, 198, 210), typeMedium, Paint.Align.CENTER)

        // 底部扩散器
        subtlePaint.strokeWidth = 1.2f
        subtlePaint.color = Color.argb(60, 190, 198, 210)
        canvas.drawLine(left + 18f, baseY - 3f, right - 18f, baseY - 3f, subtlePaint)

        // 车轮（只露下沿）
        fill.color = Color.rgb(8, 9, 11)
        rect.set(left - 2f, baseY - 20f, left + 16f, baseY + 4f)
        canvas.drawRoundRect(rect, 5f, 5f, fill)
        rect.set(right - 16f, baseY - 20f, right + 2f, baseY + 4f)
        canvas.drawRoundRect(rect, 5f, 5f, fill)
    }

    private fun drawRightPanel(canvas: Canvas, state: DashState, accent: Int) {
        val x = 582f
        val right = 772f

        // 瞬时功率
        drawText("瞬时功率", x, 78f, 11f, COL_TEXT_FAINT, null, Paint.Align.LEFT)
        val power = state.powerKw
        val (powerValue, powerUnit) = formatPower(power, state.powerUnit)
        drawText(powerValue, x, 124f, 42f, COL_WHITE, typeLight, Paint.Align.LEFT)
        val pvW = measure(powerValue, 42f, typeLight)
        drawText(powerUnit, x + pvW + 8f, 122f, 14f, COL_TEXT_DIM, null, Paint.Align.LEFT)

        // 功率条
        val barY = 146f
        val barH = 6f
        fill.color = COL_TRACK
        rect.set(x, barY, right, barY + barH)
        canvas.drawRoundRect(rect, barH / 2f, barH / 2f, fill)
        val ratio = (abs(power) / 5f).coerceIn(0f, 1f)
        if (ratio > 0.004f) {
            val fillW = maxOf(barH, (right - x) * ratio)
            val shader = LinearGradient(
                x, 0f, x + fillW, 0f,
                intArrayOf(accent, blend(accent, Color.WHITE, 0.35f)),
                null, Shader.TileMode.CLAMP
            )
            fill.shader = shader
            rect.set(x, barY, x + fillW, barY + barH)
            canvas.drawRoundRect(rect, barH / 2f, barH / 2f, fill)
            fill.shader = null
            // 指示点
            fill.color = Color.WHITE
            canvas.drawCircle(x + fillW, barY + barH / 2f, 4.2f, fill)
        }
        drawText("0", x, barY + 22f, 9.5f, COL_TEXT_FAINT, null, Paint.Align.LEFT)
        drawText("5 kW", right, barY + 22f, 9.5f, COL_TEXT_FAINT, null, Paint.Align.RIGHT)

        // 能流曲线（装饰性实时曲线）
        val chartTop = 190f
        val chartBottom = 240f
        drawText("能量流", x, chartTop - 6f, 10.5f, COL_TEXT_FAINT, null, Paint.Align.LEFT)
        val now = System.currentTimeMillis() / 1000f
        val wavePath = Path()
        val waveFill = Path()
        val steps = 40
        for (i in 0..steps) {
            val f = i / steps.toFloat()
            val px = x + (right - x) * f
            val amp = 0.25f + (state.speedKmh / 40f).coerceIn(0f, 1f) * 0.55f
            val v = 0.5f + 0.36f * amp * sin(f * 9f + now * 1.4f) + 0.12f * sin(f * 21f - now * 0.8f)
            val py = chartBottom - (chartBottom - chartTop) * v.coerceIn(0.05f, 0.95f)
            if (i == 0) {
                wavePath.moveTo(px, py)
                waveFill.moveTo(px, chartBottom)
                waveFill.lineTo(px, py)
            } else {
                wavePath.lineTo(px, py)
                waveFill.lineTo(px, py)
            }
        }
        waveFill.lineTo(right, chartBottom)
        waveFill.close()
        val areaShader = LinearGradient(
            0f, chartTop, 0f, chartBottom,
            intArrayOf(withAlpha(accent, 70), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP
        )
        fill.shader = areaShader
        canvas.drawPath(waveFill, fill)
        fill.shader = null
        subtlePaint.color = withAlpha(accent, 220)
        subtlePaint.strokeWidth = 1.7f
        canvas.drawPath(wavePath, subtlePaint)

        // 电量
        subtlePaint.color = COL_LINE
        subtlePaint.strokeWidth = 1f
        canvas.drawLine(x, 268f, right, 268f, subtlePaint)

        drawText("电量", x, 288f, 11f, COL_TEXT_FAINT, null, Paint.Align.LEFT)
        drawText("${state.batteryPercent}%", x, 330f, 40f, COL_WHITE, typeLight, Paint.Align.LEFT)
        drawText("续航 ${state.rangeKm} km", right, 326f, 16f, COL_TEXT_SOFT, typeMedium, Paint.Align.RIGHT)

        val batY = 344f
        val batH = 5f
        fill.color = COL_TRACK
        rect.set(x, batY, right, batY + batH)
        canvas.drawRoundRect(rect, batH / 2f, batH / 2f, fill)
        val batRatio = (state.batteryPercent / 100f).coerceIn(0f, 1f)
        if (batRatio > 0.004f) {
            val batW = maxOf(batH, (right - x) * batRatio)
            val batShader = LinearGradient(
                x, 0f, x + batW, 0f,
                intArrayOf(Color.rgb(255, 132, 40), accent),
                null, Shader.TileMode.CLAMP
            )
            fill.shader = batShader
            rect.set(x, batY, x + batW, batY + batH)
            canvas.drawRoundRect(rect, batH / 2f, batH / 2f, fill)
            fill.shader = null
        }

        // 行程摘要
        subtlePaint.color = COL_LINE
        subtlePaint.strokeWidth = 1f
        canvas.drawLine(x, 366f, right, 366f, subtlePaint)
        drawText("骑行时长", x, 386f, 10.5f, COL_TEXT_FAINT, null, Paint.Align.LEFT)
        drawText(formatDuration(state.rideMinutes), x, 404f, 15f, COL_TEXT_SOFT, typeMedium, Paint.Align.LEFT)
        drawText("骑行模式", right, 386f, 10.5f, COL_TEXT_FAINT, null, Paint.Align.RIGHT)
        drawText(state.modeLabel, right, 404f, 15f, COL_TEXT_SOFT, typeMedium, Paint.Align.RIGHT)
    }

    private fun drawBottomBar(canvas: Canvas, state: DashState) {
        subtlePaint.color = COL_LINE
        subtlePaint.strokeWidth = 1f
        canvas.drawLine(28f, 438f, 772f, 438f, subtlePaint)
        val y = 458f
        drawText("ODO ${String.format(Locale.US, "%.1f", state.totalKm)} km", 36f, y, 11f, COL_TEXT_FAINT, null, Paint.Align.LEFT)
        drawText("前胎 ${state.frontBar} bar", 260f, y, 11f, COL_TEXT_FAINT, null, Paint.Align.LEFT)
        drawText("后胎 ${state.rearBar} bar", 388f, y, 11f, COL_TEXT_FAINT, null, Paint.Align.LEFT)
        drawText("ZEEHO OS", 772f, y, 11f, COL_TEXT_FAINT, null, Paint.Align.RIGHT)
    }

    // ------------------------------------------------------------------ 设置页

    private fun drawSettings(canvas: Canvas, state: DashState) {
        // 标题
        drawText("设置", 36f, 62f, 26f, COL_WHITE, typeMedium, Paint.Align.LEFT)
        drawText("仪表偏好", 92f, 60f, 12f, COL_TEXT_FAINT, null, Paint.Align.LEFT)

        // 左侧页签
        val tabs = arrayOf("车辆控制", "连接手机", "设备信息", "仪表设置")
        var ty = 140f
        for ((i, tab) in tabs.withIndex()) {
            val active = i == tabs.lastIndex
            if (active) {
                fill.color = accentColor(state)
                rect.set(30f, ty - 15f, 33.5f, ty + 8f)
                canvas.drawRoundRect(rect, 1.75f, 1.75f, fill)
                drawText(tab, 46f, ty, 16f, COL_WHITE, typeMedium, Paint.Align.LEFT)
            } else {
                drawText(tab, 46f, ty, 15f, COL_TEXT_DIM, null, Paint.Align.LEFT)
            }
            ty += 64f
        }
        subtlePaint.color = COL_LINE
        subtlePaint.strokeWidth = 1f
        canvas.drawLine(196f, 92f, 196f, 430f, subtlePaint)

        // 右侧 5 行
        val rows = arrayOf(
            "亮度",
            "氛围灯",
            "功率单位",
            "氮气特效",
            "氮气延时"
        )
        val accent = accentColor(state)
        val rowLeft = 226f
        val rowRight = 772f
        val rowHeight = 62f
        val rowGap = 8f
        val startY = 96f

        for (row in rows.indices) {
            val top = startY + row * (rowHeight + rowGap)
            val focused = row == state.settingsRow.coerceIn(0, rows.lastIndex)
            rect.set(rowLeft, top, rowRight, top + rowHeight)
            fill.color = if (focused) COL_CARD_FOCUS else COL_CARD
            canvas.drawRoundRect(rect, 14f, 14f, fill)
            if (focused) {
                subtlePaint.color = withAlpha(accent, 200)
                subtlePaint.strokeWidth = 1.4f
                canvas.drawRoundRect(rect, 14f, 14f, subtlePaint)
            }
            val cy = top + rowHeight / 2f
            drawText(rows[row], rowLeft + 20f, cy + 5f, 14.5f, if (focused) COL_WHITE else COL_TEXT_SOFT, typeMedium, Paint.Align.LEFT)

            val options: List<String>
            val selected: Int
            when (row) {
                0 -> {
                    options = listOf("25%", "40%", "60%", "80%", "100%")
                    selected = brightnessIndex(state.brightness)
                }
                1 -> {
                    options = listOf("赛道", "炽焰红", "薄荷蓝", "极光绿", "关闭")
                    selected = state.ambient.ordinal
                }
                2 -> {
                    options = listOf("自动", "瓦特", "千瓦")
                    selected = state.powerUnit.ordinal
                }
                3 -> {
                    options = listOf("开启", "关闭")
                    selected = if (state.nitroEnabled) 0 else 1
                }
                else -> {
                    options = listOf("0.0s", "0.5s", "1.0s", "1.5s", "2.0s")
                    selected = nitroDelayIndex(state.nitroDelay)
                }
            }
            drawPills(canvas, options, selected, rowLeft + 128f, cy, rowRight - 14f, accent)
        }
    }

    private fun drawPills(
        canvas: Canvas,
        options: List<String>,
        selected: Int,
        startX: Float,
        centerY: Float,
        maxRight: Float,
        accent: Int
    ) {
        val gap = 6f
        val pillH = 28f
        var textSize = 11.5f
        var pad = 10f
        // 计算宽度，必要时压缩
        fun widths(ts: Float, pd: Float): FloatArray {
            val arr = FloatArray(options.size)
            for (i in options.indices) {
                arr[i] = measure(options[i], ts, typeMedium) + pd * 2f
            }
            return arr
        }
        var ws = widths(textSize, pad)
        var total = ws.sum() + gap * (options.size - 1)
        val avail = maxRight - startX
        while (total > avail && pad > 5f) {
            pad -= 1f
            ws = widths(textSize, pad)
            total = ws.sum() + gap * (options.size - 1)
        }
        while (total > avail && textSize > 8.5f) {
            textSize -= 0.5f
            ws = widths(textSize, pad)
            total = ws.sum() + gap * (options.size - 1)
        }
        val scale = if (total > avail && total > 0f) avail / total else 1f
        var x = startX
        for (i in options.indices) {
            val w = ws[i] * scale
            val isSel = i == selected
            rect.set(x, centerY - pillH / 2f, x + w, centerY + pillH / 2f)
            if (isSel) {
                fill.color = accent
                canvas.drawRoundRect(rect, pillH / 2f, pillH / 2f, fill)
            } else {
                fill.color = COL_PILL
                canvas.drawRoundRect(rect, pillH / 2f, pillH / 2f, fill)
            }
            textPaint.textSize = textSize * scale
            textPaint.typeface = if (isSel) typeMedium else null
            textPaint.color = if (isSel) COL_WHITE else COL_TEXT_DIM
            textPaint.textAlign = Paint.Align.CENTER
            val fm = textPaint.fontMetrics
            val baseline = centerY - (fm.ascent + fm.descent) / 2f
            canvas.drawText(options[i], x + w / 2f, baseline, textPaint)
            x += w + gap
        }
    }

    // ------------------------------------------------------------------ 绘制辅助

    private fun drawText(
        value: String,
        x: Float,
        y: Float,
        size: Float,
        color: Int,
        typeface: Typeface?,
        align: Paint.Align,
        spacing: Float = 0f
    ) {
        textPaint.textSize = size
        textPaint.color = color
        textPaint.textAlign = align
        textPaint.typeface = typeface ?: Typeface.create("sans-serif", Typeface.NORMAL)
        textPaint.letterSpacing = spacing
        canvasDrawText(value, x, y)
        textPaint.letterSpacing = 0f
    }

    // 为了在 drawText 之外保持 canvas 引用，改成成员 canvas 中转
    private var currentCanvas: Canvas? = null

    private fun canvasDrawText(value: String, x: Float, y: Float) {
        currentCanvas?.drawText(value, x, y, textPaint)
    }

    private fun measure(value: String, size: Float, typeface: Typeface?): Float {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.textSize = size
        p.typeface = typeface ?: Typeface.create("sans-serif", Typeface.NORMAL)
        return p.measureText(value)
    }

    private fun drawTag(canvas: Canvas, tag: String, x: Float, cy: Float, color: Int) {
        drawText(tag, x, cy + 4.5f, 11f, color, typeMedium, Paint.Align.LEFT)
    }

    private fun drawLowBeamIcon(canvas: Canvas, cx: Float, cy: Float, color: Int) {
        subtlePaint.color = color
        subtlePaint.strokeWidth = 1.6f
        path.reset()
        path.moveTo(cx - 7f, cy - 2f)
        path.lineTo(cx + 4f, cy - 6f)
        path.lineTo(cx + 4f, cy + 4f)
        path.lineTo(cx - 7f, cy + 2f)
        path.close()
        canvas.drawPath(path, subtlePaint)
        for (i in 0..2) {
            val y = cy - 4f + i * 4f
            canvas.drawLine(cx + 7f, y, cx + 12f, y + 1f, subtlePaint)
        }
    }

    private fun drawSignalBars(canvas: Canvas, rightX: Float, cy: Float, count: Int, color: Int) {
        fill.color = color
        for (i in 0 until count) {
            val h = 4f + i * 3f
            val x = rightX - (count - 1 - i) * 5f
            rect.set(x, cy + 6f - h, x + 2.6f, cy + 6f)
            canvas.drawRoundRect(rect, 1.3f, 1.3f, fill)
        }
    }

    private fun drawBatteryIcon(
        canvas: Canvas,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        ratio: Float,
        color: Int
    ) {
        subtlePaint.color = color
        subtlePaint.strokeWidth = 1.3f
        rect.set(x, y, x + w, y + h)
        canvas.drawRoundRect(rect, 3f, 3f, subtlePaint)
        fill.color = color
        rect.set(x + w + 1.5f, y + h * 0.28f, x + w + 4f, y + h * 0.72f)
        canvas.drawRoundRect(rect, 1f, 1f, fill)
        val innerW = (w - 4f) * ratio.coerceIn(0f, 1f)
        if (innerW > 0.5f) {
            rect.set(x + 2f, y + 2f, x + 2f + innerW, y + h - 2f)
            canvas.drawRoundRect(rect, 1.5f, 1.5f, fill)
        }
    }

    private fun formatPower(powerKw: Float, unit: DashState.PowerUnit): Pair<String, String> {
        return when (unit) {
            DashState.PowerUnit.WATT -> {
                val w = (powerKw * 1000f).coerceAtLeast(0f)
                Pair(String.format(Locale.US, "%.0f", w), "W")
            }
            DashState.PowerUnit.KILOWATT -> Pair(String.format(Locale.US, "%.1f", powerKw.coerceAtLeast(0f)), "kW")
            else -> {
                val kw = powerKw.coerceAtLeast(0f)
                if (kw >= 10f) Pair(String.format(Locale.US, "%.0f", kw * 1000f), "W")
                else Pair(String.format(Locale.US, "%.1f", kw), "kW")
            }
        }
    }

    private fun formatDuration(minutes: Int): String {
        val m = minutes.coerceAtLeast(0)
        val h = m / 60
        val r = m % 60
        return if (h > 0) "${h}h ${r}min" else "${r} min"
    }

    private fun accentColor(state: DashState): Int {
        return when (state.ambient) {
            DashState.Ambient.TRACK -> COL_ORANGE
            DashState.Ambient.BLAZE_RED -> Color.rgb(255, 72, 60)
            DashState.Ambient.MINT_BLUE -> Color.rgb(56, 220, 204)
            DashState.Ambient.AURORA_GREEN -> Color.rgb(64, 224, 120)
            DashState.Ambient.OFF -> COL_ORANGE
        }
    }

    private fun brightnessIndex(v: Int): Int {
        val steps = intArrayOf(25, 40, 60, 80, 100)
        var best = 0
        var diff = Int.MAX_VALUE
        for (i in steps.indices) {
            val d = abs(steps[i] - v)
            if (d < diff) { diff = d; best = i }
        }
        return best
    }

    private fun nitroDelayIndex(v: Float): Int {
        val steps = floatArrayOf(0.0f, 0.5f, 1.0f, 1.5f, 2.0f)
        var best = 0
        var diff = Float.MAX_VALUE
        for (i in steps.indices) {
            val d = abs(steps[i] - v)
            if (d < diff) { diff = d; best = i }
        }
        return best
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private fun blend(c1: Int, c2: Int, t: Float): Int {
        val a = t.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(c1) * (1 - a) + Color.red(c2) * a).toInt(),
            (Color.green(c1) * (1 - a) + Color.green(c2) * a).toInt(),
            (Color.blue(c1) * (1 - a) + Color.blue(c2) * a).toInt()
        )
    }

    private fun Float.roundToIntSafe(): Int = if (isNaN()) 0 else kotlin.math.round(this).toInt()

    // 让 drawText 拿到当前 canvas：在每次 draw 进入时设置
    init {
        // no-op
    }

    // 覆盖式入口包装：设置 currentCanvas
    fun render(canvas: Canvas, width: Int, height: Int, state: DashState) {
        currentCanvas = canvas
        draw(canvas, width, height, state)
        currentCanvas = null
    }

    companion object {
        private const val BASE_W = 800f
        private const val BASE_H = 480f

        private val COL_BG = Color.rgb(0, 0, 0)
        private val COL_WHITE = Color.rgb(246, 247, 249)
        private val COL_TEXT_SOFT = Color.rgb(206, 211, 219)
        private val COL_TEXT_DIM = Color.rgb(138, 144, 154)
        private val COL_TEXT_FAINT = Color.rgb(96, 102, 112)
        private val COL_LINE = Color.argb(22, 255, 255, 255)
        private val COL_TRACK = Color.argb(28, 255, 255, 255)
        private val COL_CARD = Color.argb(14, 255, 255, 255)
        private val COL_CARD_FOCUS = Color.argb(24, 255, 255, 255)
        private val COL_PILL = Color.argb(18, 255, 255, 255)
        private val COL_GREEN = Color.rgb(68, 214, 130)
        private val COL_ORANGE = Color.rgb(255, 106, 0)
    }
}
