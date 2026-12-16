package com.iris.su7sim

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
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 小米 SU7 仪表风格模拟渲染器。
 * 逻辑画布 1280×320（约 4:1 超宽，对齐 SU7 7.1″ 仪表屏比例）。
 *
 * 动画状态机：
 *   BOOT（待机车辆线稿 → 机械翻折 → 仪表揭示）
 *   → P 档驻车（大 P + 车辆俯视图 + 行驶能耗计算中）
 *   → P→D 过渡（大 P 让位车速、左侧车图让位 CLTC 续航、右侧能耗让位档位/瞬时功率）
 *   → D 档行驶循环（加速/巡航/回收/刹停，指针线、刻度、功率与氛围光联动）
 *   → D→P 过渡 → 循环。
 */
class Su7Renderer {

    private data class Mode(
        val label: String,
        val accent: Int,       // 强调/文本色
        val line: Int,         // 括号内红色/彩色参考线
        val glow: Int,         // 底部氛围光颜色
        val glowAlpha: Int
    )

    private val modes = arrayOf(
        Mode("ECO", Color.rgb(61, 223, 154), Color.rgb(61, 223, 154), Color.rgb(40, 200, 130), 72),
        Mode("COMFORT", Color.rgb(154, 216, 255), Color.rgb(120, 205, 255), Color.rgb(80, 150, 255), 64),
        Mode("SPORT", Color.rgb(244, 246, 250), Color.rgb(255, 59, 48), Color.rgb(255, 44, 34), 112),
        Mode("SPORT+", Color.rgb(255, 214, 170), Color.rgb(255, 90, 31), Color.rgb(255, 82, 20), 138)
    )
    private var modeIdx = 2
    private var prevModeIdx = 2
    private var modeChangedAt = -100000.0

    // 时钟（可暂停）
    private var lastWall = 0L
    private var clockMs = 0.0

    // 状态机
    private enum class Phase { BOOT, P_HOLD, P_TO_D, DRIVE, D_TO_P }
    private var phase = Phase.BOOT
    private var phaseT = 0.0
    private var driveT = 0.0

    // 车辆模拟量
    private var speed = 0f
    private var power = 0f
    private var rangeKm = 280f
    private var odoKm = 0f
    private var powerDisplay = 0

    // 绘制资源
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val rect = RectF()
    private val path = Path()
    private val pathTmp = Path()

    private val typeLight = Typeface.create("sans-serif-light", Typeface.NORMAL)
    private val typeThin = Typeface.create("sans-serif-thin", Typeface.NORMAL)
    private val typeMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val typeBold = Typeface.create("sans-serif", Typeface.BOLD)
    private val typeCondensed = Typeface.create("sans-serif-condensed", Typeface.BOLD)

    private var viewW = 0f
    private var viewH = 0f

    // ------------------------------------------------------------------ 生命周期

    fun onResume() {
        lastWall = System.currentTimeMillis()
    }

    fun onPause() {
        lastWall = 0L
    }

    fun replay() {
        phase = Phase.BOOT
        phaseT = 0.0
        driveT = 0.0
        speed = 0f
        power = 0f
        clockMs = 0.0
    }

    fun nextMode(dir: Int) {
        prevModeIdx = modeIdx
        modeIdx = (modeIdx + dir + modes.size) % modes.size
        modeChangedAt = clockMs
    }

    fun update(nowWall: Long) {
        if (lastWall == 0L) {
            lastWall = nowWall
            return
        }
        var dt = (nowWall - lastWall).toDouble().coerceIn(0.0, 80.0)
        lastWall = nowWall
        clockMs += dt
        phaseT += dt

        when (phase) {
            Phase.BOOT -> {
                if (phaseT >= 2100.0) {
                    phase = Phase.P_HOLD
                    phaseT = 0.0
                }
            }
            Phase.P_HOLD -> {
                speed = 0f
                power = 0f
                if (phaseT >= 1500.0) {
                    phase = Phase.P_TO_D
                    phaseT = 0.0
                }
            }
            Phase.P_TO_D -> {
                if (phaseT >= 680.0) {
                    phase = Phase.DRIVE
                    phaseT = 0.0
                    driveT = 0.0
                }
            }
            Phase.DRIVE -> {
                driveT += dt
                val target = speedCycle(driveT)
                val prevSpeed = speed
                val dv = target - speed
                speed += dv * min(1.0, dt / 1000.0 * 7.0).toFloat()
                if (speed < 0.05f) speed = 0f
                val dtSec = (dt / 1000.0).toFloat().coerceAtLeast(0.0001f)
                val dvRate = (speed - prevSpeed) / dtSec
                val pTarget = when {
                    speed < 0.4f -> 0f
                    dvRate > 6f -> min(180f, 28f + dvRate * 2.1f + speed * 0.7f)
                    dvRate < -6f -> max(-55f, dvRate * 1.6f)
                    else -> 4f + speed * 0.32f
                }
                power += (pTarget - power) * min(1.0, dt / 1000.0 * 5.0).toFloat()
                if (abs(power) < 0.15f) power = 0f
                val dkm = speed * dtSec / 3600f
                rangeKm = max(120f, rangeKm - dkm)
                odoKm += dkm
                if (driveT >= 20000.0) {
                    phase = Phase.D_TO_P
                    phaseT = 0.0
                }
            }
            Phase.D_TO_P -> {
                speed += (0f - speed) * min(1.0, dt / 1000.0 * 7.0).toFloat()
                power += (0f - power) * min(1.0, dt / 1000.0 * 8.0).toFloat()
                if (phaseT >= 680.0) {
                    phase = Phase.P_HOLD
                    phaseT = 0.0
                    speed = 0f
                    power = 0f
                }
            }
        }
        powerDisplay = power.roundToInt()
    }

    private fun speedCycle(t: Double): Float {
        val dur = 20000.0
        val x = ((t % dur) + dur) % dur
        val times = doubleArrayOf(0.0, 1200.0, 6000.0, 10000.0, 12600.0, 15800.0, 20000.0)
        val vals = doubleArrayOf(0.0, 0.0, 88.0, 88.0, 62.0, 0.0, 0.0)
        for (i in 0 until times.size - 1) {
            if (x >= times[i] && x <= times[i + 1]) {
                val k = easeInOut((x - times[i]) / (times[i + 1] - times[i]))
                return (vals[i] + (vals[i + 1] - vals[i]) * k).toFloat()
            }
        }
        return 0f
    }

    // ------------------------------------------------------------------ 绘制入口

    fun draw(canvas: Canvas, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        currentCanvas = canvas
        viewW = width.toFloat()
        viewH = height.toFloat()
        canvas.drawColor(Color.BLACK)

        // 保持 1280:320（4:1）宽高比居中
        val scale = min(viewW / BASE_W, viewH / BASE_H)
        val dw = BASE_W * scale
        val dh = BASE_H * scale
        val left = (viewW - dw) / 2f
        val top = (viewH - dh) / 2f
        canvas.save()
        canvas.translate(left, top)
        canvas.scale(scale, scale)
        canvas.clipRect(0f, 0f, BASE_W, BASE_H)

        when (phase) {
            Phase.BOOT -> drawBoot(canvas)
            else -> drawDashboard(canvas, 1f)
        }

        canvas.restore()
        currentCanvas = null
    }

    // ------------------------------------------------------------------ 开机：待机线稿 + 翻折

    private fun drawBoot(canvas: Canvas) {
        val t = phaseT
        when {
            t < 700.0 -> {
                drawStandby(canvas, 1f)
            }
            t < 1150.0 -> {
                val k = (t - 700.0) / 450.0
                val sy = max(0.02f, abs(cos(k * Math.PI / 2)).toFloat())
                drawStandby(canvas, 1f)
                // 翻折压缩
                fill.color = Color.argb((k * 210).toInt().coerceIn(0, 210), 0, 0, 0)
                canvas.drawRect(0f, 0f, BASE_W, BASE_H, fill)
                canvas.save()
                canvas.scale(1f, sy, BASE_W / 2f, BASE_H / 2f)
                drawStandby(canvas, 1f - k.toFloat() * 0.4f)
                canvas.restore()
                drawSeam(canvas, 1f - k.toFloat())
            }
            t < 1350.0 -> {
                drawSeam(canvas, 0.4f)
            }
            else -> {
                val k = ((t - 1350.0) / 700.0).coerceIn(0.0, 1.0)
                val sy = max(0.02f, easeOutCubic(k).toFloat())
                canvas.save()
                canvas.scale(1f, sy, BASE_W / 2f, BASE_H / 2f)
                drawDashboard(canvas, k.toFloat())
                // 由暗到亮
                fill.color = Color.argb((255 * (1f - k.toFloat()) * 0.72f).toInt(), 0, 0, 0)
                canvas.drawRect(0f, 0f, BASE_W, BASE_H, fill)
                canvas.restore()
                drawSeam(canvas, (1f - k.toFloat()) * 0.8f + 0.1f)
            }
        }
        drawHint(canvas)
    }

    private fun drawSeam(canvas: Canvas, strength: Float) {
        val a = (strength * 140).toInt().coerceIn(0, 180)
        fill.shader = LinearGradient(
            0f, 158f, 0f, 162f,
            intArrayOf(Color.TRANSPARENT, Color.argb(a, 210, 230, 255), Color.TRANSPARENT),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 157f, BASE_W, 163f, fill)
        fill.shader = null
    }

    /** 待机画面：白色线稿车侧影 */
    private fun drawStandby(canvas: Canvas, alpha: Float) {
        canvas.drawColor(Color.BLACK)
        // 顶光氛围
        glowPaint(660f, 40f, 500f, Color.argb(24, 90, 110, 140))
        val a = (alpha * 255).toInt().coerceIn(0, 255)
        val cx = 640f
        val ground = 214f
        // 车身线稿
        stroke.color = Color.argb((a * 0.88f).toInt(), 236, 240, 246)
        stroke.strokeWidth = 2.4f
        path.reset()
        path.moveTo(cx - 285f, ground - 22f)
        path.cubicTo(cx - 292f, ground - 46f, cx - 250f, ground - 54f, cx - 196f, ground - 60f)
        path.cubicTo(cx - 150f, ground - 92f, cx - 92f, ground - 112f, cx - 12f, ground - 113f)
        path.cubicTo(cx + 68f, ground - 114f, cx + 122f, ground - 96f, cx + 168f, ground - 68f)
        path.cubicTo(cx + 226f, ground - 62f, cx + 282f, ground - 52f, cx + 288f, ground - 30f)
        path.cubicTo(cx + 292f, ground - 14f, cx + 276f, ground - 6f, cx + 258f, ground - 4f)
        path.lineTo(cx + 168f, ground - 4f)
        path.lineTo(cx + 150f, ground - 18f)
        path.lineTo(cx - 150f, ground - 18f)
        path.lineTo(cx - 168f, ground - 4f)
        path.lineTo(cx - 256f, ground - 4f)
        path.cubicTo(cx - 274f, ground - 6f, cx - 285f, ground - 12f, cx - 285f, ground - 22f)
        canvas.drawPath(path, stroke)
        // 车窗分界线
        stroke.strokeWidth = 1.6f
        stroke.color = Color.argb((a * 0.55f).toInt(), 220, 226, 236)
        path.reset()
        path.moveTo(cx - 152f, ground - 64f)
        path.cubicTo(cx - 104f, ground - 92f, cx - 32f, ground - 104f, cx + 26f, ground - 102f)
        path.cubicTo(cx + 76f, ground - 100f, cx + 112f, ground - 86f, cx + 140f, ground - 66f)
        canvas.drawPath(path, stroke)
        // 腰线
        path.reset()
        path.moveTo(cx - 220f, ground - 34f)
        path.cubicTo(cx - 60f, ground - 44f, cx + 100f, ground - 44f, cx + 248f, ground - 32f)
        canvas.drawPath(path, stroke)
        // 车轮
        drawWheelOutline(canvas, cx - 158f, ground - 4f, 40f, a)
        drawWheelOutline(canvas, cx + 156f, ground - 4f, 40f, a)
        // 地面光带
        fill.shader = LinearGradient(
            cx - 300f, 0f, cx + 300f, 0f,
            intArrayOf(Color.TRANSPARENT, Color.argb((a * 0.20f).toInt(), 180, 205, 255), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(cx - 300f, 220f, cx + 300f, 222f, fill)
        fill.shader = null
        drawText("XIAOMI SU7", cx, 276f, 15f, Color.argb((a * 0.55f).toInt(), 200, 206, 216), typeMedium, Paint.Align.CENTER, 5f)
    }

    private fun drawWheelOutline(canvas: Canvas, cx: Float, groundY: Float, r: Float, a: Int) {
        stroke.color = Color.argb((a * 0.88f).toInt(), 236, 240, 246)
        stroke.strokeWidth = 2.2f
        canvas.drawCircle(cx, groundY, r, stroke)
        canvas.drawCircle(cx, groundY, r * 0.58f, stroke)
        // 轮辐
        stroke.strokeWidth = 1.4f
        for (i in 0 until 5) {
            val ang = Math.PI * 2 * i / 5.0
            canvas.drawLine(
                cx, groundY,
                cx + (cos(ang) * r * 0.54f).toFloat(),
                groundY + (sin(ang) * r * 0.54f).toFloat(),
                stroke
            )
        }
    }

    // ------------------------------------------------------------------ 主仪表

    private fun drawDashboard(canvas: Canvas, reveal: Float) {
        val rv = easeOutCubic(reveal.toDouble()).toFloat().coerceIn(0f, 1f)
        drawBackground(canvas, rv)
        val blend = dBlend()

        // 左区
        layer(canvas, ((1f - blend) * 255).toInt()) { drawLeftParked(canvas, rv) }
        layer(canvas, (blend * 255).toInt()) { drawLeftDrive(canvas, rv) }

        // 中区：模式标签、括号刻度、车速/档位、AutoHold
        drawModeLabel(canvas, rv)
        drawBrackets(canvas, rv)
        drawCenterBig(canvas, rv, blend)
        layer(canvas, (blend * 255).toInt()) { drawAutoHold(canvas) }

        // 右区
        layer(canvas, ((1f - blend) * 255).toInt()) { drawRightParked(canvas, rv) }
        layer(canvas, (blend * 255).toInt()) { drawRightDrive(canvas, rv) }

        drawHint(canvas)
    }

    private fun drawBackground(canvas: Canvas, rv: Float) {
        canvas.drawRect(0f, 0f, BASE_W, BASE_H, fill.also { it.color = Color.BLACK; it.shader = null })
        // 顶部极淡冷光
        fill.shader = RadialGradient(
            640f, -70f, 520f,
            intArrayOf(Color.argb(26, 70, 86, 112), Color.TRANSPARENT),
            floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, BASE_W, 240f, fill)
        fill.shader = null

        val glowColor = currentGlow(rv)
        val alpha = (Color.alpha(glowColor) * rv).toInt().coerceIn(0, 255)
        val c = Color.rgb(Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor))
        val pulse = 0.94f + 0.06f * sin((clockMs / 1000.0) * 2.4).toFloat()
        fill.shader = RadialGradient(
            640f, 350f, 470f,
            intArrayOf(
                Color.argb((alpha * pulse).toInt().coerceIn(0, 255), Color.red(c), Color.green(c), Color.blue(c)),
                Color.argb((alpha * 0.42f).toInt().coerceIn(0, 255), Color.red(c), Color.green(c), Color.blue(c)),
                Color.argb(0, Color.red(c), Color.green(c), Color.blue(c))
            ),
            floatArrayOf(0f, 0.48f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 150f, BASE_W, BASE_H, fill)
        fill.shader = null
    }

    private fun dBlend(): Float {
        return when (phase) {
            Phase.P_TO_D -> easeInOut((phaseT / 680.0).coerceIn(0.0, 1.0)).toFloat()
            Phase.DRIVE -> 1f
            Phase.D_TO_P -> (1.0 - easeInOut((phaseT / 680.0).coerceIn(0.0, 1.0))).toFloat()
            else -> 0f
        }
    }

    // ---------- 左区：P 档（温度 + 俯视车图）
    private fun drawLeftParked(canvas: Canvas, rv: Float) {
        val a = rv
        drawText("30°C", 54f, 62f, 21f, withA(Color.rgb(204, 209, 218), a), null, Paint.Align.LEFT)
        drawCarTopView(canvas, 172f, 192f, a)
    }

    private fun drawCarTopView(canvas: Canvas, cx: Float, cy: Float, a: Float) {
        // 俯视车图（纵向，车头朝上），宽 88 高 186
        val w = 88f
        val h = 186f
        val left = cx - w / 2
        val top = cy - h / 2
        val right = cx + w / 2
        val bottom = cy + h / 2

        // 车身
        rect.set(left, top, right, bottom)
        fill.shader = LinearGradient(
            0f, top, w, bottom,
            intArrayOf(withA(Color.rgb(44, 49, 60), a), withA(Color.rgb(22, 25, 31), a), withA(Color.rgb(32, 36, 45), a)),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, 36f, 36f, fill)
        fill.shader = null
        stroke.color = withA(Color.rgb(150, 160, 176), a * 0.55f)
        stroke.strokeWidth = 1.4f
        canvas.drawRoundRect(rect, 36f, 36f, stroke)

        // 前挡风
        rect.set(cx - 30f, top + 46f, cx + 30f, top + 86f)
        fill.color = withA(Color.rgb(12, 16, 22), a)
        canvas.drawRoundRect(rect, 14f, 14f, fill)
        stroke.color = withA(Color.rgb(120, 140, 170), a * 0.45f)
        canvas.drawRoundRect(rect, 14f, 14f, stroke)

        // 后窗 / 车顶
        rect.set(cx - 27f, bottom - 74f, cx + 27f, bottom - 36f)
        fill.color = withA(Color.rgb(14, 18, 24), a)
        canvas.drawRoundRect(rect, 11f, 11f, fill)

        // 引擎盖线条
        stroke.color = withA(Color.rgb(120, 128, 142), a * 0.45f)
        stroke.strokeWidth = 1.2f
        canvas.drawLine(cx - 16f, top + 14f, cx - 20f, top + 42f, stroke)
        canvas.drawLine(cx + 16f, top + 14f, cx + 20f, top + 42f, stroke)

        // 侧裙红色氛围条（SU7 运动感）
        stroke.color = withA(Color.rgb(255, 70, 50), a * 0.95f)
        stroke.strokeWidth = 2.6f
        canvas.drawLine(left - 1f, top + 84f, left - 1f, bottom - 64f, stroke)
        canvas.drawLine(right + 1f, top + 84f, right + 1f, bottom - 64f, stroke)
        // 尾灯红光
        fill.color = withA(Color.rgb(255, 70, 48), a * 0.95f)
        rect.set(cx - 30f, bottom - 16f, cx - 8f, bottom - 8f)
        canvas.drawRoundRect(rect, 3f, 3f, fill)
        rect.set(cx + 8f, bottom - 16f, cx + 30f, bottom - 8f)
        canvas.drawRoundRect(rect, 3f, 3f, fill)

        // 后视镜
        fill.color = withA(Color.rgb(38, 42, 52), a)
        rect.set(left - 8f, top + 74f, left + 4f, top + 90f)
        canvas.drawRoundRect(rect, 4f, 4f, fill)
        rect.set(right - 4f, top + 74f, right + 8f, top + 90f)
        canvas.drawRoundRect(rect, 4f, 4f, fill)

        // 车轮（俯视露边）
        fill.color = withA(Color.rgb(8, 9, 12), a)
        rect.set(left - 5f, top + 28f, left + 5f, top + 62f)
        canvas.drawRoundRect(rect, 4f, 4f, fill)
        rect.set(right - 5f, top + 28f, right + 5f, top + 62f)
        canvas.drawRoundRect(rect, 4f, 4f, fill)
        rect.set(left - 5f, bottom - 62f, left + 5f, bottom - 28f)
        canvas.drawRoundRect(rect, 4f, 4f, fill)
        rect.set(right - 5f, bottom - 62f, right + 5f, bottom - 28f)
        canvas.drawRoundRect(rect, 4f, 4f, fill)
    }

    // ---------- 左区：D 档（READY + CLTC 续航）
    private fun drawLeftDrive(canvas: Canvas, rv: Float) {
        val a = rv
        drawText("READY", 54f, 62f, 17f, withA(Color.rgb(63, 227, 196), a), typeBold, Paint.Align.LEFT, 0.8f)
        val rw = measure("READY", 17f, typeBold, 0.8f)
        drawText("32°C", 54f + rw + 14f, 62f, 16f, withA(Color.rgb(196, 202, 212), a), null, Paint.Align.LEFT)
        drawText("CLTC 续航", 54f, 110f, 14f, withA(Color.rgb(172, 178, 188), a), null, Paint.Align.LEFT)
        // 续航条
        val bx = 54f
        val by = 126f
        val bw = 196f
        val bh = 6f
        rect.set(bx, by, bx + bw, by + bh)
        fill.color = withA(Color.rgb(255, 255, 255), a * 0.18f)
        canvas.drawRoundRect(rect, bh / 2, bh / 2, fill)
        val ratio = (rangeKm / 400f).coerceIn(0f, 1f)
        rect.set(bx, by, bx + max(bh, bw * ratio), by + bh)
        fill.color = withA(Color.rgb(245, 247, 250), a * 0.95f)
        canvas.drawRoundRect(rect, bh / 2, bh / 2, fill)
        // 分段
        fill.color = withA(Color.BLACK, a)
        for (i in 1..3) {
            val x = bx + bw * i / 4f
            canvas.drawRect(x - 1f, by, x + 1f, by + bh, fill)
        }
        // 大数字
        val rStr = rangeKm.toInt().toString()
        drawText(rStr, 54f, 198f, 54f, withA(Color.rgb(246, 247, 249), a), typeBold, Paint.Align.LEFT)
        val nw = measure(rStr, 54f, typeBold)
        drawText("km", 54f + nw + 10f, 198f, 17f, withA(Color.rgb(190, 196, 206), a), null, Paint.Align.LEFT)
    }

    // ---------- 中区：模式标签
    private fun drawModeLabel(canvas: Canvas, rv: Float) {
        val cur = modes[modeIdx]
        val prev = modes[prevModeIdx]
        val t = ((clockMs - modeChangedAt) / 420.0).coerceIn(0.0, 1.0).toFloat()
        val cAccent = lerpColor(prev.accent, cur.accent, easeInOut(t.toDouble()).toFloat())
        if (t < 1f) {
            drawText(prev.label, 640f, 52f - 10f * t, 18f, withA(prev.accent, rv * (1f - t)), typeBold, Paint.Align.CENTER, 2.8f)
        }
        drawText(cur.label, 640f, 52f + 10f * (1f - t), 18f, withA(cAccent, rv * t.coerceAtLeast(if (t >= 1f) 1f else t)), typeBold, Paint.Align.CENTER, 2.8f)
    }

    // ---------- 中区：左右括号 + 刻度 + 参考线
    private fun drawBrackets(canvas: Canvas, rv: Float) {
        val lineColor = currentLine(rv)
        drawBracketSide(canvas, -1, rv, lineColor)
        drawBracketSide(canvas, 1, rv, lineColor)
    }

    private fun drawBracketSide(canvas: Canvas, side: Int, rv: Float, lineColor: Int) {
        val cx = 640f
        val top = 46f
        val bottom = 292f
        val slide = (1f - rv) * 34f
        val off = side * slide
        val a = rv.coerceIn(0f, 1f)

        // 括号弧
        stroke.color = withA(Color.rgb(244, 246, 250), a * 0.95f)
        stroke.strokeWidth = 3.4f
        path.reset()
        val xEnd = cx + side * 150f + off
        val xApex = cx + side * 188f + off
        path.moveTo(xEnd, top)
        path.cubicTo(xApex, top + 46f, xApex, bottom - 46f, xEnd, bottom)
        canvas.drawPath(path, stroke)

        // 刻度：沿竖线，内外侧短横线
        val rulerX = cx + side * 152f + off
        val y0 = top + 12f
        val y1 = bottom - 12f
        val ticks = 28
        val speedNorm = (abs(speed) / 120f).coerceIn(0f, 1f)
        for (i in 0..ticks) {
            val fy = y0 + (y1 - y0) * i / ticks
            val major = i % 5 == 0
            val len = if (major) 12f else 6f
            // 速度越高，靠近下方的刻度越亮
            val active = ((1f - i.toFloat() / ticks) <= speedNorm + 0.08f)
            val alpha = when {
                !active -> if (major) 0.38f else 0.22f
                major -> 0.95f
                else -> 0.55f
            }
            stroke.color = withA(Color.rgb(236, 240, 246), a * alpha)
            stroke.strokeWidth = if (major) 1.8f else 1.1f
            canvas.drawLine(rulerX, fy, rulerX - side * len, fy, stroke)
        }
        // 刻度数字 10（顶部）
        drawText("10", cx + side * 122f + off, top + 30f, 13f, withA(Color.rgb(206, 212, 222), a * 0.75f), typeMedium, Paint.Align.CENTER)

        // 参考线（红/主题色）
        val refY = top + (bottom - top) * 0.285f
        val lx0 = cx + side * 214f + off
        val lx1 = cx + side * 112f + off
        val pulse = 0.86f + 0.14f * sin((clockMs / 1000.0) * 1.8 + (if (side > 0) 1.2 else 0.0)).toFloat()
        stroke.color = withA(lineColor, a * pulse)
        stroke.strokeWidth = 2.6f
        canvas.drawLine(lx0, refY, lx1, refY, stroke)
        // 参考线端点
        fill.color = withA(lineColor, a * pulse)
        canvas.drawCircle(lx1, refY, 2.8f, fill)
        canvas.drawCircle(lx0, refY, 2.8f, fill)
    }

    // ---------- 中区：大 P / 车速
    private fun drawCenterBig(canvas: Canvas, rv: Float, blend: Float) {
        val cx = 640f
        // P 档大字
        if (blend < 0.999f) {
            val a = rv * (1f - blend)
            val scale = 0.92f + 0.08f * easeOutBack(rv.toDouble()).toFloat()
            canvas.save()
            canvas.translate(cx, 226f)
            canvas.scale(scale, scale)
            drawText("P", 0f, 0f, 154f, withA(Color.rgb(246, 247, 250), a), typeBold, Paint.Align.CENTER)
            canvas.restore()
        }
        // D 档车速
        if (blend > 0.001f) {
            val a = rv * blend
            val sp = speed.roundToInt()
            val s = sp.toString()
            val size = if (s.length >= 3) 124f else 150f
            val scale = 0.94f + 0.06f * easeOutCubic(blend.toDouble()).toFloat()
            canvas.save()
            canvas.translate(cx, 226f)
            canvas.scale(scale, scale)
            drawText(s, 0f, 0f, size, withA(Color.rgb(246, 247, 250), a), typeBold, Paint.Align.CENTER)
            canvas.restore()
            drawText("km/h", cx, 264f, 15f, withA(Color.rgb(190, 196, 206), a), null, Paint.Align.CENTER, 1.2f)
        }
    }

    // ---------- 中区右侧：AutoHold (H)
    private fun drawAutoHold(canvas: Canvas) {
        val hx = 880f
        val hy = 164f
        val hold = speed < 1.0f
        val col = if (hold) Color.rgb(61, 220, 122) else Color.rgb(120, 128, 140)
        val a = if (hold) 1f else 0.55f
        stroke.color = withA(col, a)
        stroke.strokeWidth = 2.4f
        canvas.drawCircle(hx, hy, 18f, stroke)
        // 两侧小括号
        stroke.strokeWidth = 1.6f
        path.reset()
        path.moveTo(hx - 27f, hy - 13f)
        path.quadTo(hx - 34f, hy, hx - 27f, hy + 13f)
        canvas.drawPath(path, stroke)
        path.reset()
        path.moveTo(hx + 27f, hy - 13f)
        path.quadTo(hx + 34f, hy, hx + 27f, hy + 13f)
        canvas.drawPath(path, stroke)
        drawText("H", hx, hy + 6f, 16f, withA(col, a), typeBold, Paint.Align.CENTER)
    }

    // ---------- 右区：P 档（计算中 / 行驶能耗）
    private fun drawRightParked(canvas: Canvas, rv: Float) {
        val a = rv
        // 分隔细线
        val lineY = 122f
        stroke.color = withA(Color.rgb(220, 226, 236), a * 0.22f)
        stroke.strokeWidth = 1.2f
        canvas.drawLine(900f, lineY, 1226f, lineY, stroke)
        // 计算中（带省略号呼吸）
        val dots = (clockMs / 420.0).toInt() % 4
        val calc = "计算中" + ".".repeat(dots)
        drawText(calc, 1226f, 198f, 38f, withA(Color.rgb(204, 210, 220), a), typeLight, Paint.Align.RIGHT)
        drawText("行驶能耗", 1226f, 264f, 15f, withA(Color.rgb(158, 164, 174), a), null, Paint.Align.RIGHT)
        drawText("kWh/100km", 1226f, 286f, 13f, withA(Color.rgb(136, 142, 152), a), null, Paint.Align.RIGHT, 0.6f)
    }

    // ---------- 右区：D 档（档位 + 瞬时功率）
    private fun drawRightDrive(canvas: Canvas, rv: Float) {
        val a = rv
        // 档位 P R N D
        val gears = arrayOf("P", "R", "N", "D")
        val xs = floatArrayOf(1092f, 1118f, 1144f, 1170f)
        for (i in gears.indices) {
            val active = gears[i] == "D"
            drawText(
                gears[i], xs[i], 60f,
                if (active) 19f else 16f,
                withA(if (active) Color.rgb(246, 247, 250) else Color.rgb(122, 130, 142), a),
                if (active) typeBold else typeMedium,
                Paint.Align.CENTER
            )
            if (active) {
                rect.set(xs[i] - 8f, 67f, xs[i] + 8f, 70f)
                fill.color = withA(Color.rgb(246, 247, 250), a)
                canvas.drawRoundRect(rect, 1.5f, 1.5f, fill)
            }
        }

        drawText("瞬时功率", 1226f, 108f, 14f, withA(Color.rgb(172, 178, 188), a), null, Paint.Align.RIGHT)

        // 功率细条
        val bx = 980f
        val by = 124f
        val bw = 246f
        val bh = 4f
        rect.set(bx, by, bx + bw, by + bh)
        fill.color = withA(Color.rgb(255, 255, 255), a * 0.16f)
        canvas.drawRoundRect(rect, bh / 2, bh / 2, fill)
        val ratio = (abs(power) / 180f).coerceIn(0f, 1f)
        if (ratio > 0.004f) {
            val fw = max(bh, bw * ratio)
            rect.set(bx, by, bx + fw, by + bh)
            fill.color = withA(if (power < 0) Color.rgb(72, 224, 138) else Color.rgb(246, 247, 250), a)
            canvas.drawRoundRect(rect, bh / 2, bh / 2, fill)
            fill.color = withA(Color.rgb(246, 247, 250), a)
            canvas.drawCircle(bx + fw, by + bh / 2f, 3.2f, fill)
        }

        // 功率数值
        val ps = powerDisplay.toString()
        val numColor = if (powerDisplay < 0) Color.rgb(100, 230, 160) else Color.rgb(246, 247, 249)
        drawText("kW", 1226f, 194f, 17f, withA(Color.rgb(190, 196, 206), a), null, Paint.Align.RIGHT)
        val kwW = measure("kW", 17f, null)
        drawText(ps, 1226f - kwW - 8f, 198f, 50f, withA(numColor, a), typeBold, Paint.Align.RIGHT)

        // 输出 / 回收箭头
        if (powerDisplay > 0) {
            drawPowerArrow(canvas, 1206f, 210f, 1, withA(Color.rgb(210, 216, 226), a * 0.55f))
        } else if (powerDisplay < 0) {
            drawPowerArrow(canvas, 1206f, 210f, -1, withA(Color.rgb(72, 224, 138), a * 0.9f))
        }
    }

    private fun drawPowerArrow(canvas: Canvas, x: Float, y: Float, dir: Int, color: Int) {
        stroke.color = color
        stroke.strokeWidth = 1.6f
        canvas.drawLine(x, y, x, y + dir * 9f, stroke)
        canvas.drawLine(x - 4.5f, y + dir * 4.5f, x, y + dir * 9f, stroke)
        canvas.drawLine(x + 4.5f, y + dir * 4.5f, x, y + dir * 9f, stroke)
    }

    // ---------- 底部操作提示
    private fun drawHint(canvas: Canvas) {
        val t = clockMs
        if (t > 6500.0) return
        val fade = if (t < 4600.0) 1f else (1f - (t - 4600.0) / 1900.0).toFloat().coerceIn(0f, 1f)
        drawText("◀ 切换驾驶模式      点击中央重播开机动画      切换驾驶模式 ▶", 640f, 307f, 11.5f,
            withA(Color.rgb(140, 146, 156), fade * 0.8f), null, Paint.Align.CENTER, 0.6f)
    }

    // ------------------------------------------------------------------ 工具

    private fun currentAccent(rv: Float): Int {
        val cur = modes[modeIdx]
        val prev = modes[prevModeIdx]
        val t = ((clockMs - modeChangedAt) / 420.0).coerceIn(0.0, 1.0).toFloat()
        return if (t >= 1f) cur.accent else lerpColor(prev.accent, cur.accent, easeInOut(t.toDouble()).toFloat())
    }

    private fun currentLine(rv: Float): Int {
        val cur = modes[modeIdx]
        val prev = modes[prevModeIdx]
        val t = ((clockMs - modeChangedAt) / 420.0).coerceIn(0.0, 1.0).toFloat()
        return if (t >= 1f) cur.line else lerpColor(prev.line, cur.line, easeInOut(t.toDouble()).toFloat())
    }

    private fun currentGlow(rv: Float): Int {
        val cur = modes[modeIdx]
        val prev = modes[prevModeIdx]
        val t = ((clockMs - modeChangedAt) / 420.0).coerceIn(0.0, 1.0).toFloat()
        val base = lerpColor(prev.glow, cur.glow, easeInOut(t.toDouble()).toFloat())
        val alpha = (prev.glowAlpha + (cur.glowAlpha - prev.glowAlpha) * easeInOut(t.toDouble()).toFloat()).toInt()
        return Color.argb(alpha, Color.red(base), Color.green(base), Color.blue(base))
    }

    private fun drawText(
        s: String, x: Float, y: Float, size: Float, color: Int,
        typeface: Typeface?, align: Paint.Align, spacing: Float = 0f
    ) {
        textPaint.textSize = size
        textPaint.color = color
        textPaint.textAlign = align
        textPaint.typeface = typeface ?: Typeface.create("sans-serif", Typeface.NORMAL)
        textPaint.letterSpacing = spacing
        textPaint.isFakeBoldText = false
        currentCanvas?.drawText(s, x, y, textPaint)
        textPaint.letterSpacing = 0f
    }

    private var currentCanvas: Canvas? = null

    private fun measure(s: String, size: Float, typeface: Typeface?, spacing: Float = 0f): Float {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.textSize = size
        p.typeface = typeface ?: Typeface.create("sans-serif", Typeface.NORMAL)
        p.letterSpacing = spacing
        return p.measureText(s)
    }

    private fun withA(color: Int, a: Float): Int {
        val alpha = (Color.alpha(color) * a.coerceIn(0f, 1f)).toInt().coerceIn(0, 255)
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun lerpColor(c1: Int, c2: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(c1) + (Color.red(c2) - Color.red(c1)) * f).roundToInt(),
            (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * f).roundToInt(),
            (Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * f).roundToInt()
        )
    }

    private fun easeInOut(t: Double): Double {
        val x = t.coerceIn(0.0, 1.0)
        return x * x * (3 - 2 * x)
    }

    private fun easeOutCubic(t: Double): Double {
        val x = 1.0 - t.coerceIn(0.0, 1.0)
        return 1.0 - x * x * x
    }

    private fun easeOutBack(t: Double): Double {
        val x = t.coerceIn(0.0, 1.0)
        val c1 = 1.70158
        val c3 = c1 + 1
        return 1 + c3 * Math.pow(x - 1, 3.0) + c1 * Math.pow(x - 1, 2.0)
    }

    private inline fun layer(canvas: Canvas, alpha: Int, block: () -> Unit) {
        if (alpha <= 0) return
        if (alpha >= 255) {
            block()
            return
        }
        val save = canvas.saveLayerAlpha(0f, 0f, BASE_W, BASE_H, alpha.coerceIn(0, 255))
        block()
        canvas.restoreToCount(save)
    }

    private fun glowPaint(cx: Float, cy: Float, radius: Float, color: Int) {
        val c = Color.rgb(Color.red(color), Color.green(color), Color.blue(color))
        fill.shader = RadialGradient(
            cx, cy, radius,
            intArrayOf(Color.argb(Color.alpha(color), Color.red(c), Color.green(c), Color.blue(c)), Color.TRANSPARENT),
            floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
        )
        currentCanvas?.drawRect(0f, 0f, BASE_W, BASE_H, fill)
        fill.shader = null
    }

    companion object {
        const val BASE_W = 1280f
        const val BASE_H = 320f
    }
}
