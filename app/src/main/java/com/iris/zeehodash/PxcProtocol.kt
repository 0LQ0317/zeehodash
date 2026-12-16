package com.iris.zeehodash

import org.json.JSONException
import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException

/**
 * 亿连 / PXC 协议的小端帧编解码与载荷解析。
 *
 * 协议事实（与 CarWithin 的 Swift 实现核对一致）：
 * - 控制帧：16 字节头 `u32 command | u32 size(=16+payloadLen) | u32 (command XOR size) | u32 identifier`，后跟 payload。
 * - 辅助帧：8 字节头 `u16 command | u16 payloadLen(<=8192) | u32 token`，后跟 payload。
 * - 所有多字节整数均为小端。
 */
object PxcProtocol {
    const val PORT_CONTROL = 10922
    const val PORT_AUX = 10711
    const val PORT_VIDEO = 10710
    const val PORT_ANNOUNCE = 10930

    /** 控制帧头长度。 */
    private const val CONTROL_HEAD = 16
    /** 构造控制帧时 payload 上限：size(16 + payloadLen) <= 65536。 */
    private const val CONTROL_MAX_PAYLOAD_WRITE = 65_536 - CONTROL_HEAD
    /** 读取控制帧时 size 的容错上限（>= 1MB），避免对端较大尺寸直接失败。 */
    private const val CONTROL_MAX_SIZE_READ = 1 shl 20
    /** 辅助帧头长度。 */
    private const val AUX_HEAD = 8
    private const val AUX_MAX_PAYLOAD = 8_192
    /** 按键事件类型缺省值：2 = 单击。 */
    private const val DEFAULT_KEY_TYPE = 2
    private const val TOUCH_MAX_X = 2048
    private const val TOUCH_MAX_Y = 1024

    data class Control(val command: Int, val identifier: Int, val payload: ByteArray)

    data class Aux(val command: Int, val token: Int, val payload: ByteArray)

    data class KeyEvent(val code: Int, val type: Int)

    data class TouchEvent(val x: Int, val y: Int, val slot: Int, val down: Boolean)

    /** 构造控制帧；payload 超过 65536-16 字节时抛 [IllegalArgumentException]。 */
    fun controlFrame(command: Int, identifier: Int = 0, payload: ByteArray = ByteArray(0)): ByteArray {
        if (payload.size > CONTROL_MAX_PAYLOAD_WRITE) {
            throw IllegalArgumentException(
                "控制帧载荷过长：${payload.size} 字节（上限 $CONTROL_MAX_PAYLOAD_WRITE）"
            )
        }
        val size = CONTROL_HEAD + payload.size
        val frame = ByteArray(size)
        putU32(frame, 0, command)
        putU32(frame, 4, size)
        putU32(frame, 8, command xor size)
        putU32(frame, 12, identifier)
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, frame, CONTROL_HEAD, payload.size)
        }
        return frame
    }

    /** 读取一帧控制帧；头截断、长度非法、异或校验失败、载荷截断都会抛 [IOException]。 */
    fun readControl(input: DataInputStream): Control {
        val head = ByteArray(CONTROL_HEAD)
        readFully(input, head, "控制帧头")
        val command = leU32(head, 0)
        val size = leU32(head, 4)
        val tag = leU32(head, 8)
        val identifier = leU32(head, 12)
        if (size < CONTROL_HEAD || size > CONTROL_MAX_SIZE_READ) {
            throw IOException("控制帧长度非法：$size")
        }
        if (tag != (command xor size)) {
            throw IOException("控制帧异或校验失败：command=0x${Integer.toHexString(command)} size=$size tag=$tag")
        }
        val payloadLen = size - CONTROL_HEAD
        val payload = ByteArray(payloadLen)
        if (payloadLen > 0) {
            readFully(input, payload, "控制帧载荷")
        }
        return Control(command, identifier, payload)
    }

    /** 构造辅助帧；payload 超过 8192 字节时抛 [IllegalArgumentException]。 */
    fun auxFrame(command: Int, token: Int = 0, payload: ByteArray = ByteArray(0)): ByteArray {
        if (command < 0 || command > 0xFFFF) {
            throw IllegalArgumentException("辅助帧 command 超出 u16：$command")
        }
        if (payload.size > AUX_MAX_PAYLOAD) {
            throw IllegalArgumentException(
                "辅助帧载荷过长：${payload.size} 字节（上限 $AUX_MAX_PAYLOAD）"
            )
        }
        val frame = ByteArray(AUX_HEAD + payload.size)
        putU16(frame, 0, command)
        putU16(frame, 2, payload.size)
        putU32(frame, 4, token)
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, frame, AUX_HEAD, payload.size)
        }
        return frame
    }

    /** 读取一帧辅助帧；头截断、载荷过长或载荷截断都会抛 [IOException]。 */
    fun readAux(input: DataInputStream): Aux {
        val head = ByteArray(AUX_HEAD)
        readFully(input, head, "辅助帧头")
        val command = leU16(head, 0)
        val length = leU16(head, 2)
        val token = leU32(head, 4)
        if (length > AUX_MAX_PAYLOAD) {
            throw IOException("辅助帧载荷过长：$length")
        }
        val payload = ByteArray(length)
        if (length > 0) {
            readFully(input, payload, "辅助帧载荷")
        }
        return Aux(command, token, payload)
    }

    /** 媒体配置载荷：LE u32(2=H.264 / 1=JPEG) + LE u16 width + LE u16 height。 */
    fun mediaConfig(width: Int, height: Int, h264: Boolean = true): ByteArray {
        if (width < 0 || width > 0xFFFF || height < 0 || height > 0xFFFF) {
            throw IllegalArgumentException("媒体尺寸超出 u16：${width}x$height")
        }
        val config = ByteArray(8)
        putU32(config, 0, if (h264) 2 else 1)
        putU16(config, 4, width)
        putU16(config, 6, height)
        return config
    }

    /** 去掉尾部 NUL 后解析 JSON（官方部分载荷以 NUL 结尾）。 */
    fun parseJson(payload: ByteArray): JSONObject {
        val end = trimmedLength(payload)
        if (end == 0) throw JSONException("控制 JSON 为空")
        return JSONObject(String(payload, 0, end, Charsets.UTF_8))
    }

    /**
     * 解析按键载荷：
     * - JSON `{"code":..,"type":..}`（兼容 `btnCode` / `key`，type 缺省 2，code<0 返回 null）；
     * - 小端二进制 u16×2（2 字节时仅 code，type 缺省 2）。
     */
    fun parseKeyEvent(payload: ByteArray): KeyEvent? {
        val end = trimmedLength(payload)
        if (end == 0) return null
        if (payload[0] == '{'.code.toByte()) {
            val json = try {
                JSONObject(String(payload, 0, end, Charsets.UTF_8))
            } catch (e: JSONException) {
                null
            }
            if (json != null) {
                val code = intValue(json.opt("code"))
                    ?: intValue(json.opt("btnCode"))
                    ?: intValue(json.opt("key"))
                    ?: return null
                if (code < 0) return null
                val type = intValue(json.opt("type")) ?: DEFAULT_KEY_TYPE
                return KeyEvent(code, type)
            }
        }
        return when {
            payload.size == 2 -> KeyEvent(leU16(payload, 0), DEFAULT_KEY_TYPE)
            payload.size >= 4 -> KeyEvent(leU16(payload, 0), leU16(payload, 2))
            else -> null
        }
    }

    /**
     * 宽松解析仪表屏触摸/按键事件载荷：
     * 从偏移 0 或 8 起 `u16 type, u16 x, u16 y, u16 slot`；type 0..4，x<=2048，y<=1024。
     * down = (type == 1 || type == 2)。
     */
    fun parseTouch(payload: ByteArray): TouchEvent? {
        if (payload.size < 8) return null
        for (base in intArrayOf(0, 8)) {
            if (payload.size < base + 8) continue
            val type = leU16(payload, base)
            val x = leU16(payload, base + 2)
            val y = leU16(payload, base + 4)
            val slot = leU16(payload, base + 6)
            if (type !in 0..4 || x > TOUCH_MAX_X || y > TOUCH_MAX_Y) continue
            return TouchEvent(x, y, slot, type == 1 || type == 2)
        }
        return null
    }

    /** 读取小端 u16。 */
    fun leU16(data: ByteArray, offset: Int): Int {
        if (offset < 0 || offset + 2 > data.size) {
            throw IndexOutOfBoundsException("leU16 越界：offset=$offset size=${data.size}")
        }
        return (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8)
    }

    /** 读取小端 u32（以 Int 位模式返回，可与写入值做异或比较）。 */
    fun leU32(data: ByteArray, offset: Int): Int {
        if (offset < 0 || offset + 4 > data.size) {
            throw IndexOutOfBoundsException("leU32 越界：offset=$offset size=${data.size}")
        }
        return leU16(data, offset) or (leU16(data, offset + 2) shl 16)
    }

    // ---------- 内部工具 ----------

    private fun putU16(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun putU32(target: ByteArray, offset: Int, value: Int) {
        putU16(target, offset, value and 0xFFFF)
        putU16(target, offset + 2, (value ushr 16) and 0xFFFF)
    }

    /** 读满指定长度；对流结束给出带上下文的 [IOException]。 */
    private fun readFully(input: DataInputStream, buffer: ByteArray, what: String) {
        try {
            input.readFully(buffer)
        } catch (e: EOFException) {
            throw IOException("$what 截断（期望 ${buffer.size} 字节）", e)
        }
    }

    /** 去掉尾部 NUL 后的有效长度。 */
    private fun trimmedLength(payload: ByteArray): Int {
        var end = payload.size
        while (end > 0 && payload[end - 1] == 0.toByte()) end--
        return end
    }

    /** JSON 字段宽松转 Int：兼容数字、数字字符串与十六进制字符串。 */
    private fun intValue(value: Any?): Int? = when (value) {
        is Int -> value
        is Long -> value.toInt()
        is Short -> value.toInt()
        is Byte -> value.toInt()
        is Double -> value.toInt()
        is Float -> value.toInt()
        is Number -> value.toInt()
        is String -> {
            val text = value.trim()
            if (text.isEmpty()) {
                null
            } else {
                text.toIntOrNull()
                    ?: text.removePrefix("0x").removePrefix("0X").toIntOrNull(16)
            }
        }
        else -> null
    }
}
