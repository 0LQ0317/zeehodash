package com.iris.zeehodash

import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sin

/**
 * 仪表盘状态与按键 / 演示数据逻辑。
 * 字段与方法签名严格对应 CONTRACT.md 第 5 节。
 */
class DashState {

    enum class Page { MAIN, SETTINGS }
    enum class Ambient { TRACK, BLAZE_RED, MINT_BLUE, AURORA_GREEN, OFF }
    enum class PowerUnit { AUTO, WATT, KILOWATT }

    var page: Page = Page.MAIN
    var settingsRow: Int = 0
    var brightness: Int = 100                 // 25/40/60/80/100
    var ambient: Ambient = Ambient.TRACK
    var powerUnit: PowerUnit = PowerUnit.AUTO
    var nitroEnabled: Boolean = true
    var nitroDelay: Float = 0.0f              // 0.0/0.5/1.0/1.5/2.0

    var speedKmh: Float = 0f
    var powerKw: Float = 0f
    var gear: String = "X1"
    var batteryPercent: Int = 49
    var rangeKm: Int = 100
    var tripKm: Float = 0f
    var rideMinutes: Int = 4
    var totalKm: Float = 24.1f
    var frontBar: String = "--"
    var rearBar: String = "--"
    var ambientTempC: Int = 20
    var modeLabel: String = "赛道"
    var timeText: String = "20:48"
    var readOnlyDemo: Boolean = true          // 演示数据标记（不影响绘制结构）

    private var lastTickMs: Long = 0L
    private var rideSeconds: Float = 0f

    /**
     * 车把按键处理：仅单击(2)与长按(4)生效。
     * 按键码：LEFT 0x1103 / RIGHT 0x1104 / UP 0x1105 / DOWN 0x1106 /
     *        ENTER 0x1107 / HOME 0x2010 / BACK 0x2012(不处理，整车上为倒车挡) / MODE 0x1070。
     */
    fun handleKey(code: Int, type: Int) {
        if (type != EVENT_CLICK && type != EVENT_LONG) return
        when (page) {
            Page.MAIN -> {
                // 主界面只有单击生效：UP 进设置页，MODE 切换页面
                if (type != EVENT_CLICK) return
                when (code) {
                    KEY_UP -> enterSettings()
                    KEY_MODE -> enterSettings()
                    else -> Unit
                }
            }
            Page.SETTINGS -> {
                when (code) {
                    KEY_UP -> settingsRow = wrap(settingsRow.coerceIn(0, ROW_COUNT - 1) - 1, ROW_COUNT)
                    KEY_DOWN -> settingsRow = wrap(settingsRow.coerceIn(0, ROW_COUNT - 1) + 1, ROW_COUNT)
                    KEY_LEFT -> stepOption(-1)
                    KEY_RIGHT -> stepOption(1)
                    KEY_ENTER -> {
                        if (type == EVENT_LONG) {
                            page = Page.MAIN
                        } else {
                            stepOption(1)
                        }
                    }
                    KEY_HOME -> {
                        if (type == EVENT_CLICK) page = Page.MAIN
                    }
                    KEY_MODE -> {
                        if (type == EVENT_CLICK) page = Page.MAIN
                    }
                    else -> Unit
                }
            }
        }
    }

    /**
     * 刷新时间文本与演示数据。
     * gpsSpeedKmh 非 null 时直接使用 GPS 速度；否则使用 0..38 的平滑正弦演示速度。
     */
    fun tick(nowMs: Long, gpsSpeedKmh: Float?) {
        val cal = Calendar.getInstance()
        cal.timeInMillis = nowMs
        timeText = String.format(
            Locale.US,
            "%02d:%02d",
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE)
        )

        val t = nowMs / 1000.0

        // 速度
        val speed: Float = if (gpsSpeedKmh != null) {
            if (gpsSpeedKmh.isNaN()) 0f else gpsSpeedKmh.coerceAtLeast(0f)
        } else {
            val base = 18.5 + 16.5 * sin(t * 0.25)        // 2.0 .. 35.0
            val wobble = 2.5 * sin(t * 0.8 + 1.1)         // ±2.5
            (base + wobble).coerceIn(0.0, 38.0).toFloat()
        }
        speedKmh = speed

        // 功率：随速度平方增长，氮气开启时在高速度段叠加脉冲，之后平滑回落
        val ratio = (speed / 38f).coerceIn(0f, 1f)
        var target = 0.10f + 3.45f * ratio * ratio
        if (ratio > 0.05f) {
            target += 0.22f * ratio * sin(t * 2.3).toFloat()
        }
        if (nitroEnabled && ratio > 0.5f) {
            val pulse = sin(t * 0.8 - 0.4)
            if (pulse > 0.0) {
                target += 1.05f * ratio * pulse.toFloat()
            }
        }
        target = target.coerceIn(0f, 4.5f)
        powerKw = if (powerKw <= 0.001f) {
            target
        } else {
            (powerKw * 0.55f + target * 0.45f).coerceIn(0f, 4.5f)
        }

        // 里程 / 时长累加
        if (lastTickMs == 0L) {
            lastTickMs = nowMs
            return
        }
        var dtMs = nowMs - lastTickMs
        lastTickMs = nowMs
        if (dtMs <= 0L) return
        if (dtMs > 5000L) dtMs = 5000L
        val dtSec = dtMs / 1000f
        tripKm += speed * dtSec / 3600f
        rideSeconds += dtSec
        if (rideSeconds >= 60f) {
            val addMin = (rideSeconds / 60f).toInt()
            rideMinutes += addMin
            rideSeconds -= addMin * 60f
        }
    }

    private fun enterSettings() {
        page = Page.SETTINGS
        settingsRow = 0
    }

    private fun wrap(v: Int, n: Int): Int {
        val m = v % n
        return if (m < 0) m + n else m
    }

    /** 在当前设置行循环切换选项；dir=+1 前进一档，-1 后退一档 */
    private fun stepOption(dir: Int) {
        when (settingsRow.coerceIn(0, ROW_COUNT - 1)) {
            0 -> {
                var idx = 0
                var best = Int.MAX_VALUE
                for (i in brightnessSteps.indices) {
                    val d = abs(brightnessSteps[i] - brightness)
                    if (d < best) {
                        best = d
                        idx = i
                    }
                }
                brightness = brightnessSteps[wrap(idx + dir, brightnessSteps.size)]
            }
            1 -> {
                val steps = Ambient.values()
                ambient = steps[wrap(ambient.ordinal + dir, steps.size)]
            }
            2 -> {
                val steps = PowerUnit.values()
                powerUnit = steps[wrap(powerUnit.ordinal + dir, steps.size)]
            }
            3 -> {
                nitroEnabled = !nitroEnabled
            }
            4 -> {
                var idx = 0
                var best = Float.MAX_VALUE
                for (i in nitroDelaySteps.indices) {
                    val d = abs(nitroDelaySteps[i] - nitroDelay)
                    if (d < best) {
                        best = d
                        idx = i
                    }
                }
                nitroDelay = nitroDelaySteps[wrap(idx + dir, nitroDelaySteps.size)]
            }
        }
    }

    companion object {
        private const val KEY_LEFT = 0x1103
        private const val KEY_RIGHT = 0x1104
        private const val KEY_UP = 0x1105
        private const val KEY_DOWN = 0x1106
        private const val KEY_ENTER = 0x1107
        private const val KEY_HOME = 0x2010
        private const val KEY_MODE = 0x1070

        private const val EVENT_CLICK = 2
        private const val EVENT_LONG = 4

        private const val ROW_COUNT = 5

        private val brightnessSteps = intArrayOf(25, 40, 60, 80, 100)
        private val nitroDelaySteps = floatArrayOf(0.0f, 0.5f, 1.0f, 1.5f, 2.0f)
    }
}
