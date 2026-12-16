package com.iris.zeehodash

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import java.io.ByteArrayOutputStream

/**
 * 基于 MediaCodec 的 H.264 (AVC) 编码器。
 *
 * - 输入：任意尺寸的 ARGB Bitmap（内部缩放/转换为严格 width×height 的 YUV420）。
 * - 输出：Annex B 访问单元（00 00 00 01 起始码）；关键帧前按需补 SPS/PPS。
 * - encode() 只在单线程串行调用；close() 幂等并释放 codec 与缓存。
 */
class H264Encoder(val width: Int, val height: Int, fps: Int = 30, bitRate: Int = 0) : AutoCloseable {

    private companion object {
        const val MIME = "video/avc"

        // MediaCodecInfo.CodecCapabilities 颜色格式常量（直接用数值避免不同 API 常量名差异）
        const val COLOR_FORMAT_YUV420_SEMI_PLANAR = 21      // NV12：Y + 交错 UV
        const val COLOR_FORMAT_YUV420_PLANAR = 19           // I420：Y + U + V
        const val COLOR_FORMAT_YUV420_YV12 = 20             // YV12：Y + V + U
        const val COLOR_FORMAT_YUV420_FLEXIBLE = 0x7F420888

        val COLOR_FORMAT_PRIORITY = intArrayOf(
            COLOR_FORMAT_YUV420_SEMI_PLANAR,
            COLOR_FORMAT_YUV420_PLANAR,
            COLOR_FORMAT_YUV420_YV12,
            COLOR_FORMAT_YUV420_FLEXIBLE
        )

        const val PROFILE_BASELINE = 0x01
        const val PROFILE_CONSTRAINED_BASELINE = 0x10000

        const val NAL_IDR = 5
        const val NAL_SPS = 7
        const val NAL_PPS = 8

        const val DEFAULT_MIN_BITRATE = 2_500_000
        const val DEFAULT_MAX_BITRATE = 12_000_000
        const val REFERENCE_PIXELS = 800L * 480L
        const val KEY_FRAME_INTERVAL_SECONDS = 1

        const val INPUT_DEQUEUE_TIMEOUT_US = 10_000L
        const val INPUT_DEQUEUE_MAX_MS = 100L
        const val OUTPUT_DEQUEUE_MAX_NS = 200_000_000L

        val CSD_KEYS = arrayOf("csd-0", "csd-1", "csd-2")
    }

    private val ySize = width * height
    private val chromaSize = (width / 2) * (height / 2)
    private val frameSize = ySize + chromaSize * 2
    private val frameDurationUs = 1_000_000L / fps

    // 复用缓冲区，避免每帧分配
    private val pixelArray = IntArray(ySize)
    private val yPlane = ByteArray(ySize)
    private val uPlane = ByteArray(chromaSize)
    private val vPlane = ByteArray(chromaSize)
    private val packedYuv = ByteArray(frameSize)

    private val bufferInfo = MediaCodec.BufferInfo()
    private val dstRect = Rect(0, 0, width, height)
    private var scaledBitmap: Bitmap? = null
    private var scaledCanvas: Canvas? = null
    private var scaledPaint: Paint? = null

    private var codec: MediaCodec? = null
    private var colorFormat: Int = COLOR_FORMAT_YUV420_SEMI_PLANAR
    private var nextPtsUs: Long = 0L
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var closed: Boolean = false

    init {
        require(width > 0 && height > 0) { "H264Encoder 尺寸无效: ${width}x${height}" }
        require(width % 2 == 0 && height % 2 == 0) {
            "H264Encoder 宽高必须为偶数（YUV420 要求）: ${width}x${height}"
        }
        require(fps > 0) { "H264Encoder fps 必须大于 0: $fps" }
        require(bitRate >= 0) { "H264Encoder bitRate 不能为负数: $bitRate" }

        val effectiveBitRate = if (bitRate > 0) {
            bitRate
        } else {
            val scaled = (DEFAULT_MIN_BITRATE.toLong() * width * height / REFERENCE_PIXELS).toInt()
            minOf(DEFAULT_MAX_BITRATE, maxOf(DEFAULT_MIN_BITRATE, scaled))
        }

        val selection = createCodec(width, height, fps, effectiveBitRate)
        codec = selection.codec
        colorFormat = selection.colorFormat
    }

    /**
     * 编码一帧。若本轮未在 200ms 内得到输出帧则返回 null，调用方重试即可。
     * @return Annex B H.264 访问单元（关键帧前自动补 SPS/PPS），或 null
     */
    @Synchronized
    fun encode(bitmap: android.graphics.Bitmap): ByteArray? {
        val codec = this.codec ?: return null
        if (closed) return null

        // 1. 等待输入 buffer：10ms 超时循环，最多等 100ms
        val inputDeadlineNs = System.nanoTime() + INPUT_DEQUEUE_MAX_MS * 1_000_000L
        var inputIndex = -1
        while (inputIndex < 0) {
            val index = codec.dequeueInputBuffer(INPUT_DEQUEUE_TIMEOUT_US)
            if (index >= 0) {
                inputIndex = index
                break
            }
            if (System.nanoTime() >= inputDeadlineNs) break
        }
        if (inputIndex < 0) return null

        // 2. Bitmap（ARGB）→ YUV420（BT.601 limited range）
        convertBitmapToYuv(bitmap)

        // 3. 写入输入 buffer 并入队
        val ptsUs = nextPtsUs
        if (colorFormat == COLOR_FORMAT_YUV420_FLEXIBLE) {
            val image = codec.getInputImage(inputIndex)
                ?: throw IllegalStateException("H264Encoder: getInputImage 返回 null")
            val planes = image.planes
            if (planes == null || planes.size < 3) {
                throw IllegalStateException("H264Encoder: 输入 Image 的 plane 数量不足")
            }
            writeImagePlane(planes[0], yPlane, width, height)
            writeImagePlane(planes[1], uPlane, width / 2, height / 2)
            writeImagePlane(planes[2], vPlane, width / 2, height / 2)
            codec.queueInputBuffer(inputIndex, 0, frameSize, ptsUs, 0)
        } else {
            packYuv()
            val inputBuffer = codec.getInputBuffer(inputIndex)
                ?: throw IllegalStateException("H264Encoder: getInputBuffer 返回 null")
            if (inputBuffer.capacity() < frameSize) {
                throw IllegalStateException(
                    "H264Encoder: 输入缓冲区过小 (${inputBuffer.capacity()} < $frameSize)"
                )
            }
            inputBuffer.clear()
            inputBuffer.put(packedYuv, 0, frameSize)
            codec.queueInputBuffer(inputIndex, 0, frameSize, ptsUs, 0)
        }
        nextPtsUs += frameDurationUs

        // 4. 取输出：循环直到拿到一帧或超时 200ms
        val outputDeadlineNs = System.nanoTime() + OUTPUT_DEQUEUE_MAX_NS
        while (true) {
            val remainingNs = outputDeadlineNs - System.nanoTime()
            if (remainingNs <= 0L) break
            val timeoutUs = maxOf(1L, remainingNs / 1000L)
            val outIndex = codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> continue
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    absorbFormat(codec.outputFormat)
                    continue
                }
                outIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> continue
                outIndex < 0 -> continue
            }

            var frame: ByteArray? = null
            try {
                val info = bufferInfo
                val flags = info.flags
                if ((flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    val configData = readOutput(codec, outIndex, info)
                    if (configData.isNotEmpty()) {
                        absorbParameterSets(normalizeAnnexB(configData))
                    }
                } else if (info.size > 0) {
                    val raw = readOutput(codec, outIndex, info)
                    val annexB = normalizeAnnexB(raw)
                    val mask = nalTypeMask(annexB)
                    val isKeyFrame = (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 ||
                        (mask and (1 shl NAL_IDR)) != 0
                    frame = if (isKeyFrame) prependParameterSetsIfMissing(annexB, mask) else annexB
                }
            } finally {
                codec.releaseOutputBuffer(outIndex, false)
            }
            if (frame != null) return frame
        }
        return null
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        val c = codec
        codec = null
        if (c != null) {
            try {
                c.stop()
            } catch (_: Exception) {
            }
            try {
                c.release()
            } catch (_: Exception) {
            }
        }
        scaledBitmap?.let { bmp ->
            if (!bmp.isRecycled) bmp.recycle()
        }
        scaledBitmap = null
        scaledCanvas = null
        scaledPaint = null
    }

    // ---------------------------------------------------------------------
    // 编码器选择与创建
    // ---------------------------------------------------------------------

    private data class EncoderDescriptor(
        val name: String,
        val colorFormats: Set<Int>,
        val baselineProfile: Int?,
        val sizeSupported: Boolean
    )

    private data class CodecCandidate(
        val name: String,
        val colorFormat: Int,
        val baselineProfile: Int?
    )

    private class CodecSelection(val codec: MediaCodec, val colorFormat: Int)

    private fun createCodec(width: Int, height: Int, fps: Int, bitRate: Int): CodecSelection {
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val descriptors = ArrayList<EncoderDescriptor>()
        for (info in codecList.codecInfos) {
            if (!info.isEncoder) continue
            val capabilities: MediaCodecInfo.CodecCapabilities = try {
                info.getCapabilitiesForType(MIME)
            } catch (_: Exception) {
                continue
            }
            val supportedColors: Set<Int> = capabilities.colorFormats?.toSet() ?: emptySet()
            if (supportedColors.isEmpty()) continue

            val videoCapabilities = capabilities.videoCapabilities
            val sizeSupported = try {
                videoCapabilities == null || videoCapabilities.isSizeSupported(width, height)
            } catch (_: Exception) {
                false
            }

            val profileLevels = capabilities.profileLevels
            var baselineProfile: Int? = null
            if (profileLevels != null) {
                if (profileLevels.any { it.profile == PROFILE_BASELINE }) {
                    baselineProfile = PROFILE_BASELINE
                } else if (profileLevels.any { it.profile == PROFILE_CONSTRAINED_BASELINE }) {
                    baselineProfile = PROFILE_CONSTRAINED_BASELINE
                }
            }

            descriptors.add(
                EncoderDescriptor(info.name, supportedColors, baselineProfile, sizeSupported)
            )
        }

        if (descriptors.isEmpty()) {
            throw IllegalStateException("H264Encoder 初始化失败: 设备没有可用的 video/avc 编码器")
        }

        // 尺寸能力匹配的编码器优先；同组内保持系统 codec 列表顺序
        val orderedDescriptors = descriptors.sortedByDescending { it.sizeSupported }
        val candidates = ArrayList<CodecCandidate>()
        for (colorFormat in COLOR_FORMAT_PRIORITY) {
            for (descriptor in orderedDescriptors) {
                if (descriptor.colorFormats.contains(colorFormat)) {
                    candidates.add(
                        CodecCandidate(descriptor.name, colorFormat, descriptor.baselineProfile)
                    )
                }
            }
        }

        if (candidates.isEmpty()) {
            val names = descriptors.joinToString { it.name }
            throw IllegalStateException(
                "H264Encoder 初始化失败: video/avc 编码器不支持任何 YUV420 输入格式 ($names)"
            )
        }

        var lastError: Exception? = null
        for (candidate in candidates) {
            val baselineProfile = candidate.baselineProfile
            val profiles = if (baselineProfile != null) {
                intArrayOf(baselineProfile, -1) // 失败时回退为不指定 profile
            } else {
                intArrayOf(-1)
            }
            for (profile in profiles) {
                val format = MediaFormat.createVideoFormat(MIME, width, height)
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, candidate.colorFormat)
                format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_FRAME_INTERVAL_SECONDS)
                if (profile >= 0) {
                    format.setInteger(MediaFormat.KEY_PROFILE, profile)
                }

                var created: MediaCodec? = null
                try {
                    val newCodec = MediaCodec.createByCodecName(candidate.name)
                    created = newCodec
                    newCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    newCodec.start()
                    return CodecSelection(newCodec, candidate.colorFormat)
                } catch (e: Exception) {
                    lastError = e
                    if (created != null) {
                        try {
                            created.stop()
                        } catch (_: Exception) {
                        }
                        try {
                            created.release()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }

        throw IllegalStateException(
            "H264Encoder 初始化失败: ${width}x${height}@${fps}fps, ${bitRate}bps, " +
                "codec=${candidates.first().name}, colorFormat=${candidates.first().colorFormat}: " +
                (lastError?.message ?: "编码器配置被拒绝"),
            lastError
        )
    }

    // ---------------------------------------------------------------------
    // ARGB Bitmap → YUV420（BT.601 limited range）
    // ---------------------------------------------------------------------

    private fun convertBitmapToYuv(source: Bitmap) {
        val target = if (source.width == width && source.height == height &&
            source.config == Bitmap.Config.ARGB_8888
        ) {
            source
        } else {
            val scaled = scaledBitmap ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                .also { bitmap ->
                    scaledBitmap = bitmap
                    scaledCanvas = Canvas(bitmap)
                    scaledPaint = Paint().apply {
                        isFilterBitmap = true
                        isAntiAlias = false
                        isDither = false
                    }
                }
            val canvas = scaledCanvas
                ?: throw IllegalStateException("H264Encoder: 缩放画布不可用")
            val paint = scaledPaint
                ?: throw IllegalStateException("H264Encoder: 缩放画笔不可用")
            canvas.drawColor(Color.BLACK)
            canvas.drawBitmap(source, null, dstRect, paint)
            scaled
        }

        target.getPixels(pixelArray, 0, width, 0, 0, width, height)
        argbToYuv()
    }

    private fun argbToYuv() {
        val pixels = pixelArray
        val yArr = yPlane
        val uArr = uPlane
        val vArr = vPlane
        val w = width
        val h = height
        var uvIndex = 0
        var row = 0
        while (row < h) {
            val top = row * w
            val bottom = top + w
            var col = 0
            while (col < w) {
                val p00 = pixels[top + col]
                val p01 = pixels[top + col + 1]
                val p10 = pixels[bottom + col]
                val p11 = pixels[bottom + col + 1]

                val r00 = (p00 shr 16) and 0xFF
                val g00 = (p00 shr 8) and 0xFF
                val b00 = p00 and 0xFF
                val r01 = (p01 shr 16) and 0xFF
                val g01 = (p01 shr 8) and 0xFF
                val b01 = p01 and 0xFF
                val r10 = (p10 shr 16) and 0xFF
                val g10 = (p10 shr 8) and 0xFF
                val b10 = p10 and 0xFF
                val r11 = (p11 shr 16) and 0xFF
                val g11 = (p11 shr 8) and 0xFF
                val b11 = p11 and 0xFF

                // Y = (66R + 129G + 25B + 128) >> 8 + 16
                yArr[top + col] = (((66 * r00 + 129 * g00 + 25 * b00 + 128) shr 8) + 16).toByte()
                yArr[top + col + 1] =
                    (((66 * r01 + 129 * g01 + 25 * b01 + 128) shr 8) + 16).toByte()
                yArr[bottom + col] =
                    (((66 * r10 + 129 * g10 + 25 * b10 + 128) shr 8) + 16).toByte()
                yArr[bottom + col + 1] =
                    (((66 * r11 + 129 * g11 + 25 * b11 + 128) shr 8) + 16).toByte()

                // 2x2 取平均后算 U/V：
                // U = (-38R - 74G + 112B + 128) >> 8 + 128
                // V = (112R - 94G - 18B + 128) >> 8 + 128
                val r = (r00 + r01 + r10 + r11 + 2) shr 2
                val g = (g00 + g01 + g10 + g11 + 2) shr 2
                val b = (b00 + b01 + b10 + b11 + 2) shr 2
                uArr[uvIndex] = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte()
                vArr[uvIndex] = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte()
                uvIndex++

                col += 2
            }
            row += 2
        }
    }

    /** 按所选颜色格式把 Y/U/V 平面打包到复用缓冲区。 */
    private fun packYuv() {
        when (colorFormat) {
            COLOR_FORMAT_YUV420_SEMI_PLANAR -> {
                // NV12: Y plane + interleaved U,V
                System.arraycopy(yPlane, 0, packedYuv, 0, ySize)
                var dst = ySize
                var i = 0
                while (i < chromaSize) {
                    packedYuv[dst++] = uPlane[i]
                    packedYuv[dst++] = vPlane[i]
                    i++
                }
            }
            COLOR_FORMAT_YUV420_PLANAR -> {
                // I420: Y + U + V
                System.arraycopy(yPlane, 0, packedYuv, 0, ySize)
                System.arraycopy(uPlane, 0, packedYuv, ySize, chromaSize)
                System.arraycopy(vPlane, 0, packedYuv, ySize + chromaSize, chromaSize)
            }
            COLOR_FORMAT_YUV420_YV12 -> {
                // YV12: Y + V + U
                System.arraycopy(yPlane, 0, packedYuv, 0, ySize)
                System.arraycopy(vPlane, 0, packedYuv, ySize, chromaSize)
                System.arraycopy(uPlane, 0, packedYuv, ySize + chromaSize, chromaSize)
            }
            else -> throw IllegalStateException("H264Encoder: 不支持的输入颜色格式 $colorFormat")
        }
    }

    /** Flexible YUV420 模式：按 plane 的 rowStride / pixelStride 写入。 */
    private fun writeImagePlane(
        plane: Image.Plane,
        source: ByteArray,
        planeWidth: Int,
        planeHeight: Int
    ) {
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (rowStride <= 0 || pixelStride <= 0) {
            throw IllegalStateException(
                "H264Encoder: Image plane 步长无效 (rowStride=$rowStride, pixelStride=$pixelStride)"
            )
        }
        val needed = (planeHeight - 1) * rowStride + (planeWidth - 1) * pixelStride + 1
        if (needed > buffer.capacity()) {
            throw IllegalStateException(
                "H264Encoder: Image plane 容量不足 (needed=$needed, capacity=${buffer.capacity()})"
            )
        }
        if (buffer.limit() < needed) buffer.limit(needed)

        if (pixelStride == 1 && rowStride == planeWidth) {
            var i = 0
            val total = planeWidth * planeHeight
            while (i < total) {
                buffer.put(i, source[i])
                i++
            }
            return
        }

        var srcOffset = 0
        var row = 0
        while (row < planeHeight) {
            var dst = row * rowStride
            var col = 0
            while (col < planeWidth) {
                buffer.put(dst, source[srcOffset++])
                dst += pixelStride
                col++
            }
            row++
        }
    }

    // ---------------------------------------------------------------------
    // 输出读取、Annex B 规范化与参数集处理
    // ---------------------------------------------------------------------

    private fun readOutput(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo): ByteArray {
        if (info.size <= 0) return ByteArray(0)
        val buffer = codec.getOutputBuffer(index)
            ?: throw IllegalStateException("H264Encoder: getOutputBuffer 返回 null")
        val offset = if (info.offset >= 0) info.offset else 0
        val end = offset + info.size
        if (end > buffer.capacity()) {
            throw IllegalStateException(
                "H264Encoder: 输出 buffer 越界 (offset=$offset, size=${info.size}, capacity=${buffer.capacity()})"
            )
        }
        if (buffer.limit() < end) buffer.limit(end)
        buffer.position(offset)
        val data = ByteArray(info.size)
        buffer.get(data, 0, info.size)
        return data
    }

    private fun absorbFormat(format: MediaFormat) {
        for (key in CSD_KEYS) {
            val buffer = format.getByteBuffer(key) ?: continue
            val dup = buffer.duplicate()
            dup.position(0)
            val length = dup.remaining()
            if (length <= 0) continue
            val bytes = ByteArray(length)
            dup.get(bytes)
            absorbParameterSets(normalizeAnnexB(bytes))
        }
    }

    private fun absorbParameterSets(annexB: ByteArray) {
        if (annexB.isEmpty()) return
        for (nal in splitNals(annexB)) {
            if (nal.isEmpty()) continue
            val type = nal[0].toInt() and 0x1F
            if (type != NAL_SPS && type != NAL_PPS) continue
            val withStartCode = ByteArray(4 + nal.size)
            withStartCode[3] = 1
            System.arraycopy(nal, 0, withStartCode, 4, nal.size)
            if (type == NAL_SPS) {
                sps = withStartCode
            } else {
                pps = withStartCode
            }
        }
    }

    private fun prependParameterSetsIfMissing(frame: ByteArray, nalMask: Int): ByteArray {
        val hasSps = (nalMask and (1 shl NAL_SPS)) != 0
        val hasPps = (nalMask and (1 shl NAL_PPS)) != 0
        if (hasSps && hasPps) return frame
        val spsBytes = if (hasSps) null else sps
        val ppsBytes = if (hasPps) null else pps
        if (spsBytes == null && ppsBytes == null) return frame

        val out = ByteArrayOutputStream(
            frame.size + (spsBytes?.size ?: 0) + (ppsBytes?.size ?: 0)
        )
        if (spsBytes != null) out.write(spsBytes, 0, spsBytes.size)
        if (ppsBytes != null) out.write(ppsBytes, 0, ppsBytes.size)
        out.write(frame, 0, frame.size)
        return out.toByteArray()
    }

    private fun normalizeAnnexB(data: ByteArray): ByteArray {
        if (data.isEmpty()) return data
        if (startsWithStartCode(data)) return data
        val converted = avccToAnnexB(data)
        if (converted != null) return converted
        // 既不是 Annex B 也不是合法 AVCC：当作裸 NAL，补 4 字节起始码
        val out = ByteArray(data.size + 4)
        out[3] = 1
        System.arraycopy(data, 0, out, 4, data.size)
        return out
    }

    private fun startsWithStartCode(data: ByteArray): Boolean {
        if (data.size >= 4 && data[0].toInt() == 0 && data[1].toInt() == 0 &&
            data[2].toInt() == 0 && data[3].toInt() == 1
        ) {
            return true
        }
        return data.size >= 3 && data[0].toInt() == 0 && data[1].toInt() == 0 &&
            data[2].toInt() == 1
    }

    /** AVCC（4 字节大端长度前缀）转 Annex B；解析失败返回 null。 */
    private fun avccToAnnexB(data: ByteArray): ByteArray? {
        val n = data.size
        var pos = 0
        val out = ByteArrayOutputStream(n + 16)
        var count = 0
        while (pos < n) {
            if (n - pos < 4) return null
            val length = ((data[pos].toInt() and 0xFF) shl 24) or
                ((data[pos + 1].toInt() and 0xFF) shl 16) or
                ((data[pos + 2].toInt() and 0xFF) shl 8) or
                (data[pos + 3].toInt() and 0xFF)
            if (length <= 0 || length > n - pos - 4) return null
            out.write(0)
            out.write(0)
            out.write(0)
            out.write(1)
            out.write(data, pos + 4, length)
            pos += 4 + length
            count++
        }
        if (count == 0) return null
        return out.toByteArray()
    }

    /** 扫描 Annex B 字节流中各 NAL 类型，返回位掩码（bit N 表示存在 NAL 类型 N）。 */
    private fun nalTypeMask(annexB: ByteArray): Int {
        var mask = 0
        val n = annexB.size
        var i = 0
        while (i + 3 <= n) {
            if (annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0 &&
                (annexB[i + 2].toInt() and 0xFF) == 1
            ) {
                val header = i + 3
                if (header < n) {
                    val type = annexB[header].toInt() and 0x1F
                    mask = mask or (1 shl type)
                }
                i = header
                continue
            }
            i++
        }
        return mask
    }

    /** 拆分 Annex B 为不含起始码的 NAL 单元（用于提取 SPS/PPS）。 */
    private fun splitNals(annexB: ByteArray): List<ByteArray> {
        val result = ArrayList<ByteArray>()
        val n = annexB.size
        var nalStart = -1
        var i = 0
        while (i + 3 <= n) {
            if (annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0 &&
                (annexB[i + 2].toInt() and 0xFF) == 1
            ) {
                if (nalStart >= 0) {
                    var end = i
                    while (end > nalStart && annexB[end - 1].toInt() == 0) end--
                    if (end > nalStart) result.add(annexB.copyOfRange(nalStart, end))
                }
                nalStart = i + 3
                i += 3
                continue
            }
            i++
        }
        if (nalStart in 0 until n) {
            var end = n
            while (end > nalStart && annexB[end - 1].toInt() == 0) end--
            if (end > nalStart) result.add(annexB.copyOfRange(nalStart, end))
        }
        return result
    }
}
