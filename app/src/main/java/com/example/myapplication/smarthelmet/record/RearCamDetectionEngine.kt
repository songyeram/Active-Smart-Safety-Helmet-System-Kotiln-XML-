package com.example.myapplication.smarthelmet.record

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient
import okhttp3.Request
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.BufferedInputStream
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * 후면 카메라 객체 인식 엔진.
 *
 * run(url, ...)  : 라즈베리 파이 MJPEG를 직접 물고 도는 통합 루프 (옛방식, 유지용)
 * detectBitmapFrame(bmp): 이미 얻은 1프레임 비트맵에 대해 감지만 돌리는 함수 (지금 우리가 쓰는 방식)
 */
class RearCamDetectionEngine(
    private val assets: AssetManager,
    private val modelFile: String = Defaults.MODEL,
    private val labelFile: String = Defaults.LABELS,
    private val useGpu: Boolean = Defaults.USE_GPU,
) : AutoCloseable {

    private val detector = Detector(assets, modelFile, labelFile, useGpu)

    suspend fun run(
        url: String,
        onFrame: ((Bitmap) -> Unit)? = null,
        onDetections: (RearDetectionResult) -> Unit,
    ) {
        val req = Request.Builder().url(url).build()
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        val ctx = currentCoroutineContext()

        val inferIntervalMs = 1000L / Defaults.INFER_FPS
        var lastInferTime = 0L
        var lastUiUpdate = 0L

        while (ctx.isActive) {
            try {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                    val input = BufferedInputStream(resp.body!!.byteStream(), 64 * 1024)

                    val buf = java.io.ByteArrayOutputStream(512 * 1024)
                    val decodeOpts = BitmapFactory.Options().apply {
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }

                    var prev = -1
                    fun now() = SystemClock.elapsedRealtime()

                    while (ctx.isActive) {
                        ctx.ensureActive()

                        // SOI (FFD8) 찾기
                        var b: Int
                        while (ctx.isActive) {
                            b = input.read()
                            if (b == -1) throw EOFExceptionLike
                            if (prev == 0xFF && b == 0xD8) {
                                buf.reset()
                                buf.write(0xFF)
                                buf.write(0xD8)
                                break
                            }
                            prev = b
                        }

                        // EOI (FFD9)까지 읽기
                        prev = -1
                        while (ctx.isActive) {
                            b = input.read()
                            if (b == -1) throw EOFExceptionLike
                            buf.write(b)
                            if (prev == 0xFF && b == 0xD9) break
                            prev = b
                        }

                        val bytes = buf.toByteArray()
                        val rawBmp = try {
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
                        } catch (_: Throwable) {
                            null
                        } ?: continue

                        val bmp = rawBmp.downscaleIfNeeded(Defaults.DOWNSCALE_MAX_W)
                        onFrame?.invoke(bmp)

                        val tNow = now()
                        if (tNow - lastInferTime < inferIntervalMs) continue
                        lastInferTime = tNow

                        val bmpForDetect = try {
                            bmp.copy(Bitmap.Config.ARGB_8888, false)
                        } catch (_: Throwable) { null } ?: continue

                        val detections = detector.detect(bmpForDetect)

                        val nowUi = now()
                        if (nowUi - lastUiUpdate > 330L) {
                            lastUiUpdate = nowUi
                            withContext(Dispatchers.Main) {
                                onDetections(
                                    RearDetectionResult(
                                        frameWidth = bmpForDetect.width,
                                        frameHeight = bmpForDetect.height,
                                        detections = detections,
                                    ),
                                )
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: EOFExceptionLikeInternal) {
                if (!ctx.isActive) break
                delay(120)
            } catch (_: Throwable) {
                if (!ctx.isActive) break
                delay(120)
            }
        }
    }

    /**
     * StreamActivity에서 현재 표시 중인 후방 MJPEG 프레임(이미 Bitmap 상태)을 넘기면
     * 감지만 돌리고 결과를 반환한다.
     *
     * 무거운 연산이니까 Dispatchers.Default 같은 백그라운드에서 호출할 것.
     */
    fun detectBitmapFrame(frameBitmap: Bitmap): RearDetectionResult {
        val bmpForDetect = frameBitmap
            .downscaleIfNeeded(Defaults.DOWNSCALE_MAX_W)
            .copy(Bitmap.Config.ARGB_8888, false)

        val detections = detector.detect(bmpForDetect)

        return RearDetectionResult(
            frameWidth = bmpForDetect.width,
            frameHeight = bmpForDetect.height,
            detections = detections,
        )
    }

    override fun close() {
        detector.close()
    }

    object Defaults {
        const val MODEL = "mobilenet_ssd.tflite"
        const val LABELS = "labelmap.txt"
        const val INPUT = 300
        const val MEAN = 127.5f
        const val STD = 127.5f
        const val SCORE_TH_DEFAULT = 0.40f
        const val SCORE_TH_PERSON = 0.20f

        // ▼ 차량/자전거 컷만 완화 (사람은 그대로)
        const val SCORE_TH_VEHICLE = 0.25f
        const val SCORE_TH_BICYCLE = 0.20f
        // ▲

        const val INFER_FPS = 6
        const val DOWNSCALE_MAX_W = 960
        const val USE_GPU = true
        const val LABEL_PERSON = "person"
        const val LABEL_BICYCLE = "bicycle"
        const val LABEL_VEHICLE = "vehicle"
    }

    // 내부용 EOF 표시
    private object EOFExceptionLikeInternal : Throwable()
    private val EOFExceptionLike get() = EOFExceptionLikeInternal

    /* -------------------- 필터 파라미터 -------------------- */

    // "사람" 후보 (유지)
    private object PersonFilterCfg {
        const val FULL_MIN_AR_H_OVER_W = 1.60f
        const val UPPER_MIN_AR_H_OVER_W = 1.70f
        const val UPPER_MAX_AR_H_OVER_W = 2.50f
        const val FULL_MIN_H_FRAC = 0.50f
        const val UPPER_MIN_H_FRAC = 0.40f
        const val MIN_AREA_FRAC = 0.010f
        const val MAX_AREA_FRAC = 0.35f
        const val DARK_MAX_AREA_FOR_REJECT = 0.06f
        const val DARK_MIN_MEAN_LUMA = 0.22f
        const val MIN_BOTTOM_FRAC_FOR_PERSON = 0.70f
    }

    // "차량" 후보 (완화)
    private object VehicleFilterCfg {
        const val MIN_AR_W_OVER_H = 1.00f        // 1.20 → 1.00
        const val MAX_AR_W_OVER_H = 4.50f
        const val MIN_AREA_FRAC = 0.010f         // 0.015 → 0.010
        const val MAX_AREA_FRAC = 0.40f
        const val MIN_BOTTOM_FRAC_FOR_VEHICLE = 0.32f // 0.38 → 0.32
    }

    // "자전거" 후보 (완화)
    private object BicycleFilterCfg {
        const val MIN_AR_W_OVER_H = 0.95f        // 1.05 → 0.95
        const val MAX_AR_W_OVER_H = 4.50f
        const val MIN_AREA_FRAC = 0.0055f        // 0.0085 → 0.0065
        const val MAX_AREA_FRAC = 0.35f
        const val MIN_BOTTOM_FRAC_FOR_BICYCLE = 0.28f // 0.38 → 0.32
    }

    private object PostCfg {
        const val NMS_IOU = 0.50f // 유지
    }

    /* -------------------- Detector -------------------- */

    private class Detector(
        private val assets: AssetManager,
        modelFile: String,
        labelFile: String,
        useGpu: Boolean,
    ) : AutoCloseable {

        private val inputSize = Defaults.INPUT
        private val intValues = IntArray(inputSize * inputSize)

        private val labels: List<String> = assets.open(labelFile)
            .bufferedReader()
            .useLines { seq ->
                seq.map { it.trim().removePrefix("\uFEFF") }
                    .filter { it.isNotEmpty() }
                    .toList()
            }

        private val interpreter: Interpreter
        private var gpu: GpuDelegate? = null
        private val isQuantized: Boolean

        private val bufF32: ByteBuffer =
            ByteBuffer.allocateDirect(1 * inputSize * inputSize * 3 * 4)
                .order(ByteOrder.nativeOrder())
        private val bufU8: ByteBuffer =
            ByteBuffer.allocateDirect(1 * inputSize * inputSize * 3)
                .order(ByteOrder.nativeOrder())

        // COCO class offset(+1) — 이 프로젝트 모델에서 안정 동작
        private var classOffset: Int = 1
        private var decidedOffset: Boolean = true

        // 자전거 박스 프레임간 스무딩 상태
        private var prevBikeBox: RectF? = null
        private var prevBikeTs: Long = 0L

        init {
            val opts = Interpreter.Options().apply {
                setNumThreads(Runtime.getRuntime().availableProcessors().coerceAtMost(4))
            }
            if (useGpu) {
                try {
                    gpu = GpuDelegate()
                    opts.addDelegate(gpu)
                } catch (_: Throwable) {
                    // GPU delegate 실패시 CPU 폴백
                }
            }

            val afd = assets.openFd(modelFile)
            FileInputStream(afd.fileDescriptor).use { fis ->
                val mapped = fis.channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    afd.startOffset,
                    afd.declaredLength
                )
                interpreter = Interpreter(mapped, opts)
            }
            isQuantized = interpreter.getInputTensor(0).dataType() == DataType.UINT8
        }

        override fun close() {
            try { gpu?.close() } catch (_: Throwable) {}
            interpreter.close()
        }

        fun detect(bitmap: Bitmap): List<RearDetection> {
            // 1) TFLite 인풋 준비
            val scaled = Bitmap.createScaledBitmap(bitmap, inputSize, inputSize, true)
            if (isQuantized) bufU8.clear() else bufF32.clear()

            var idx = 0
            scaled.getPixels(intValues, 0, inputSize, 0, 0, inputSize, inputSize)
            for (y in 0 until inputSize) {
                for (x in 0 until inputSize) {
                    val v = intValues[idx++]
                    val r = (v shr 16) and 0xFF
                    val g = (v shr 8) and 0xFF
                    val b = v and 0xFF
                    if (isQuantized) {
                        bufU8.put(r.toByte()); bufU8.put(g.toByte()); bufU8.put(b.toByte())
                    } else {
                        bufF32.putFloat((r - Defaults.MEAN) / Defaults.STD)
                        bufF32.putFloat((g - Defaults.MEAN) / Defaults.STD)
                        bufF32.putFloat((b - Defaults.MEAN) / Defaults.STD)
                    }
                }
            }

            // 2) 추론 (SSD: [loc, cls, scr, cnt])
            val num = 10
            val loc = Array(1) { Array(num) { FloatArray(4) } }
            val cls = Array(1) { FloatArray(num) }
            val scr = Array(1) { FloatArray(num) }
            val cnt = FloatArray(1)
            val outputs = mapOf(0 to loc, 1 to cls, 2 to scr, 3 to cnt)

            interpreter.runForMultipleInputsOutputs(
                arrayOf(if (isQuantized) bufU8 else bufF32),
                outputs
            )

            // 3) 1차 후보 생성
            val prelim = mutableListOf<RearDetection>()
            val n = num
            for (k in (0 until n).sortedByDescending { scr[0][it] }) {
                val rawScore = scr[0][k]

                // (A) COCO ID 매핑
                var id = cls[0][k].toInt().coerceAtLeast(0)
                if (classOffset == 1) id += 1
                val mappedById: String? = when (id) {
                    1 -> Defaults.LABEL_PERSON
                    2 -> Defaults.LABEL_BICYCLE
                    3, 4, 6, 7, 8 -> Defaults.LABEL_VEHICLE
                    else -> null
                }

                // (B) 텍스트 근접 매핑
                val mappedByText: String? = run {
                    val candLabels = listOfNotNull(
                        labels.getOrNull(id),
                        labels.getOrNull(id + 1),
                        labels.getOrNull(id - 1)
                    ).map { it.trim().lowercase() }

                    when {
                        "person" in candLabels -> Defaults.LABEL_PERSON
                        setOf("bicycle","bike","cycle","cyclist").any { it in candLabels } ->
                            Defaults.LABEL_BICYCLE
                        setOf("car","motorcycle","bus","truck","train",
                            "vehicle","auto","van","suv","pickup","jeep","lorry")
                            .any { it in candLabels } ->
                            Defaults.LABEL_VEHICLE
                        else -> null
                    }
                }

                val canon = mappedById ?: mappedByText ?: continue

                // 클래스별 점수 문턱
                val scoreTh = when (canon) {
                    Defaults.LABEL_PERSON  -> Defaults.SCORE_TH_PERSON
                    Defaults.LABEL_VEHICLE -> Defaults.SCORE_TH_VEHICLE
                    Defaults.LABEL_BICYCLE -> Defaults.SCORE_TH_BICYCLE
                    else                   -> Defaults.SCORE_TH_DEFAULT
                }
                if (rawScore < scoreTh) continue

                val b = loc[0][k]
                val ymin = b[0].coerceIn(0f, 1f)
                val xmin = b[1].coerceIn(0f, 1f)
                val ymax = b[2].coerceIn(0f, 1f)
                val xmax = b[3].coerceIn(0f, 1f)

                prelim += RearDetection(
                    id = when (canon) {
                        Defaults.LABEL_PERSON -> 1
                        Defaults.LABEL_BICYCLE -> 2
                        else -> 3
                    },
                    label = canon,
                    score = rawScore,
                    box = RectF(xmin, ymin, xmax, ymax),
                )
            }

            // --- PERSON FILTER (유지) ---
            val personsRaw = prelim.filter { it.label == Defaults.LABEL_PERSON }
            val personsFiltered = personsRaw.filter { d ->
                val w = (d.box.right - d.box.left).coerceAtLeast(0f)
                val h = (d.box.bottom - d.box.top).coerceAtLeast(0f)
                val area = w * h
                val arHOverW = if (w > 1e-6f) h / w else 999f
                val bottomFrac = d.box.bottom.coerceIn(0f, 1f)

                if (area < PersonFilterCfg.MIN_AREA_FRAC) return@filter false
                if (area > PersonFilterCfg.MAX_AREA_FRAC) return@filter false
                if (bottomFrac < PersonFilterCfg.MIN_BOTTOM_FRAC_FOR_PERSON) return@filter false

                val isFullBody =
                    (h >= PersonFilterCfg.FULL_MIN_H_FRAC) &&
                            (arHOverW >= PersonFilterCfg.FULL_MIN_AR_H_OVER_W)

                val isUpperBody =
                    (h >= PersonFilterCfg.UPPER_MIN_H_FRAC) &&
                            (arHOverW >= PersonFilterCfg.UPPER_MIN_AR_H_OVER_W) &&
                            (arHOverW <= PersonFilterCfg.UPPER_MAX_AR_H_OVER_W)

                if (!(isFullBody || isUpperBody)) return@filter false

                if (area <= PersonFilterCfg.DARK_MAX_AREA_FOR_REJECT) {
                    val luma = sampleMeanLuma(bitmap, d.box)
                    if (luma < PersonFilterCfg.DARK_MIN_MEAN_LUMA) return@filter false
                }
                true
            }

// ✅ 가장 가까운 1명만 유지 (화면 하단에 있는 사람)
            val personsToUse = personsFiltered.maxByOrNull { it.box.bottom }?.let { listOf(it) } ?: emptyList()

// --- VEHICLE FILTER (유지) ---
            val vehiclesRaw = prelim.filter { it.label == Defaults.LABEL_VEHICLE }
            val vehiclesFiltered = vehiclesRaw.filter { d ->
                val w = (d.box.right - d.box.left).coerceAtLeast(0f)
                val h = (d.box.bottom - d.box.top).coerceAtLeast(0f)
                val area = w * h
                val arWOverH = if (h > 1e-6f) w / h else 999f
                val bottomFrac = d.box.bottom.coerceIn(0f, 1f)

                if (area < VehicleFilterCfg.MIN_AREA_FRAC) return@filter false
                if (area > VehicleFilterCfg.MAX_AREA_FRAC) return@filter false
                if (arWOverH < VehicleFilterCfg.MIN_AR_W_OVER_H) return@filter false
                if (arWOverH > VehicleFilterCfg.MAX_AR_W_OVER_H) return@filter false
                if (bottomFrac < VehicleFilterCfg.MIN_BOTTOM_FRAC_FOR_VEHICLE) return@filter false

                true
            }
            val vehiclesToUse = vehiclesFiltered

// --- BICYCLE FILTER (정면 안정화 + 융합강화) ---
            val bicyclesRaw = prelim.filter { it.label == Defaults.LABEL_BICYCLE }
            val bicyclesFiltered = bicyclesRaw.filter { d ->
                val w = (d.box.right - d.box.left).coerceAtLeast(0f)
                val h = (d.box.bottom - d.box.top).coerceAtLeast(0f)
                val area = w * h
                val arWOverH = if (h > 1e-6f) w / h else 999f
                val bottomFrac = d.box.bottom.coerceIn(0f, 1f)

                val passLandscape =
                    (area >= BicycleFilterCfg.MIN_AREA_FRAC) &&
                            (area <= BicycleFilterCfg.MAX_AREA_FRAC) &&
                            (arWOverH >= BicycleFilterCfg.MIN_AR_W_OVER_H) &&
                            (arWOverH <= BicycleFilterCfg.MAX_AR_W_OVER_H) &&
                            (bottomFrac >= BicycleFilterCfg.MIN_BOTTOM_FRAC_FOR_BICYCLE)

                val passPortrait =
                    (arWOverH >= 0.55f) &&      // 정면 보완
                            (arWOverH <= BicycleFilterCfg.MAX_AR_W_OVER_H) &&
                            (area >= 0.0035f) &&
                            (area <= BicycleFilterCfg.MAX_AREA_FRAC) &&
                            (bottomFrac >= 0.18f)

                passLandscape || passPortrait
            }

// ⚙️ 정면 보완: 폭/높이비 0.8 미만이면 score 기준 완화
            val bicyclesRelaxed = bicyclesFiltered.map {
                val w = (it.box.right - it.box.left)
                val h = (it.box.bottom - it.box.top)
                val ar = if (h > 1e-6f) w / h else 1f
                if (ar < 0.8f && it.score < 0.23f) it.copy(score = it.score + 0.05f) else it
            }

// --- NMS ---
            val personsNms  = nms(personsToUse,  PostCfg.NMS_IOU)
            val vehiclesNms = nms(vehiclesToUse, PostCfg.NMS_IOU)
            val bicyclesNms = nms(bicyclesRelaxed, PostCfg.NMS_IOU)

// --- 자전거 중복 제거 강화 ---
            val bicyclesMerged = fuseAndLimitBicycles(bicyclesNms, iouTh = 0.25f, maxOut = 1)
            val bicyclesSmooth = smoothBicyclesTemporal(bicyclesMerged, ema = 0.65f, maxGapMs = 1500L)

// --- 병합 우선순위 ---
            val bicycleBoost = 0.05f
            val merged = mutableListOf<RearDetection>()
            merged += bicyclesSmooth.map { it.copy(score = it.score + bicycleBoost) }
            merged += personsNms
            merged += vehiclesNms

            return merged.sortedByDescending { it.score }
        }

        private fun sampleMeanLuma(
            bmp: Bitmap,
            box01: RectF,
            nx: Int = 8,
            ny: Int = 8
        ): Float {
            val x1 = (box01.left * bmp.width).toInt().coerceIn(0, bmp.width - 1)
            val y1 = (box01.top * bmp.height).toInt().coerceIn(0, bmp.height - 1)
            val x2 = (box01.right * bmp.width).toInt().coerceIn(x1 + 1, bmp.width)
            val y2 = (box01.bottom * bmp.height).toInt().coerceIn(y1 + 1, bmp.height)

            val w = x2 - x1
            val h = y2 - y1
            if (w <= 1 || h <= 1) return 1f

            var sum = 0f
            var cnt = 0
            val stepx = max(1, w / nx)
            val stepy = max(1, h / ny)

            var yy = y1
            while (yy < y2) {
                var xx = x1
                while (xx < x2) {
                    val c = bmp.getPixel(xx, yy)
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val l = (299 * r + 587 * g + 114 * b) / 255000f
                    sum += l
                    cnt++
                    xx += stepx
                }
                yy += stepy
            }
            return if (cnt == 0) 1f else sum / cnt
        }

        // --------- 자전거 박스 융합/스무딩 유틸 (Detector 내부) ----------

        // 같은 자전거 후보끼리 클러스터링하여 가중 평균 박스로 융합, 개수 제한
        private fun fuseAndLimitBicycles(
            dets: List<RearDetection>,
            iouTh: Float,
            maxOut: Int
        ): List<RearDetection> {
            if (dets.isEmpty()) return dets
            val sorted = dets.sortedByDescending { it.score }

            val clusters = mutableListOf<MutableList<RearDetection>>()
            for (d in sorted) {
                var placed = false
                for (c in clusters) {
                    val rep = c.first()
                    if (iou(rep.box, d.box) >= iouTh) {
                        c += d
                        placed = true
                        break
                    }
                }
                if (!placed) clusters += mutableListOf(d)
            }

            val fused = clusters.map { cluster ->
                var sum = 0f
                var lx = 0f; var ly = 0f; var rx = 0f; var ry = 0f
                var best = cluster[0]
                for (d in cluster) {
                    val w = d.score.coerceAtLeast(1e-3f)
                    sum += w
                    lx += d.box.left   * w
                    ly += d.box.top    * w
                    rx += d.box.right  * w
                    ry += d.box.bottom * w
                    if (d.score > best.score) best = d
                }
                val box = RectF(lx/sum, ly/sum, rx/sum, ry/sum)
                val box2 = expandBox01(box, padX = 0.03f, padY = 0.02f)
                best.copy(box = box2)
            }

            return fused.sortedByDescending { it.score }.take(maxOut)
        }

        // 프레임 간 스무딩(EMA). 충분히 가까우면 보간, 아니면 그대로.
        private fun smoothBicyclesTemporal(
            bikes: List<RearDetection>,
            ema: Float,
            maxGapMs: Long
        ): List<RearDetection> {
            if (bikes.isEmpty()) {
                if (SystemClock.elapsedRealtime() - prevBikeTs > maxGapMs) prevBikeBox = null
                return bikes
            }
            val best = bikes.first()
            val now = SystemClock.elapsedRealtime()
            val prev = prevBikeBox
            if (prev != null && iou(prev, best.box) >= 0.10f) {
                val sm = RectF(
                    lerp(prev.left,   best.box.left,   ema),
                    lerp(prev.top,    best.box.top,    ema),
                    lerp(prev.right,  best.box.right,  ema),
                    lerp(prev.bottom, best.box.bottom, ema)
                )
                prevBikeBox = RectF(sm)
                prevBikeTs = now
                return listOf(best.copy(box = sm)) + bikes.drop(1)
            } else {
                prevBikeBox = RectF(best.box)
                prevBikeTs = now
                return bikes
            }
        }

        private fun expandBox01(b: RectF, padX: Float, padY: Float): RectF {
            val cx = (b.left + b.right) * 0.5f
            val cy = (b.top + b.bottom) * 0.5f
            val hx = (b.right - b.left) * 0.5f + padX
            val hy = (b.bottom - b.top) * 0.5f + padY
            val left   = (cx - hx).coerceIn(0f, 1f)
            val top    = (cy - hy).coerceIn(0f, 1f)
            val right  = (cx + hx).coerceIn(0f, 1f)
            val bottom = (cy + hy).coerceIn(0f, 1f)
            return RectF(left, top, right, bottom)
        }

        private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
    }

    data class RearDetection(
        val id: Int,
        val label: String,
        val score: Float,
        val box: RectF,
    )

    data class RearDetectionResult(
        val frameWidth: Int,
        val frameHeight: Int,
        val detections: List<RearDetection>,
    )
}

/* -------------------- 유틸 -------------------- */

private fun iou(a: RectF, b: RectF): Float {
    val ix1 = max(a.left, b.left)
    val iy1 = max(a.top, b.top)
    val ix2 = min(a.right, b.right)
    val iy2 = min(a.bottom, b.bottom)
    val iw = max(0f, ix2 - ix1)
    val ih = max(0f, iy2 - iy1)
    val inter = iw * ih
    val union = (a.width() * a.height()) + (b.width() * b.height()) - inter
    return if (union <= 0f) 0f else inter / union
}

private fun nms(
    dets: List<RearCamDetectionEngine.RearDetection>,
    iouTh: Float
): List<RearCamDetectionEngine.RearDetection> {
    if (dets.isEmpty()) return dets
    val sorted = dets.sortedByDescending { it.score }.toMutableList()
    val keep = mutableListOf<RearCamDetectionEngine.RearDetection>()
    while (sorted.isNotEmpty()) {
        val best = sorted.removeAt(0)
        keep += best
        val it = sorted.iterator()
        while (it.hasNext()) {
            val d = it.next()
            if (iou(best.box, d.box) >= iouTh) {
                it.remove()
            }
        }
    }
    return keep
}

private fun Bitmap.downscaleIfNeeded(maxW: Int): Bitmap {
    if (width <= maxW) return this
    val ratio = maxW.toFloat() / width
    val newH = (height * ratio).toInt().coerceAtLeast(1)
    return Bitmap.createScaledBitmap(this, maxW, newH, true)
}
