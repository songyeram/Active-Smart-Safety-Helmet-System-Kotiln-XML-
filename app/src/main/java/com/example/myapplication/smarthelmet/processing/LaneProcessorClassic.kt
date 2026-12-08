package com.example.myapplication.smarthelmet.processing

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.sqrt

/**
 * LaneProcessorClassic
 *
 * 목적:
 * - "최종 목표 차선인식"을 StreamActivity에서 그대로 쓸 수 있게 제공.
 * - processToBitmap(srcBitmap): Bitmap
 *
 * 주요 단계
 * 1) (필요하면 180도 회전)
 * 2) Gray + Blur + Canny
 * 3) 하단 ROI(하단 절반 직사각형) 마스킹
 * 4) HoughLinesP로 선분 검출
 * 5) slope 부호(기울기)로 왼/오 차선 후보 나누기
 * 6) 가중 평균(선 길이 기반)으로 좌/우 대표 직선 1개씩
 * 7) probeY 수평선 기준으로 차선 중앙과 화면 중앙 비교
 * 8) Canvas에 결과 HUD 그리기
 *
 * ✅ 2025-10-30 개선:
 * - 오른쪽(노란) 차선이 멀리 있는 가짜 선분(연석/건물 윤곽 등)으로 튀는 현상을 줄이기 위해
 *   하단부에 실제로 내려오는 선분만 후보에 사용하도록 필터(touchesBottomArea) 추가.
 *
 * ✅ 2025-10-30 UI 수정:
 * - ROI 테두리 색을 노란색 → 흰색으로 변경
 * - offset 텍스트( "offset: ..." )를 아예 안 그리도록 제거
 */
class LaneProcessorClassic(
    private val rotate180: Boolean = false,
    val env: EnvironmentMode = EnvironmentMode.CLOUD,
    private val procScale: Double = 0.60
) {
    enum class EnvironmentMode { CLOUD }

    // Canny 파라미터
    private val CANNY_LOW = 50.0
    private val CANNY_HIGH = 150.0
    private val GAUSS = 5.0

    // HoughLinesP 파라미터
    private val HOUGH_THRESHOLD = 30
    private val HOUGH_MIN_LINE_LEN = 31.0
    private val HOUGH_MAX_LINE_GAP = 10.0

    // 화면 아래 어느 정도(y 비율)까지 내려온 선만 신뢰할지 결정
    // 0.6 → 프레임 높이의 60% 아래에 실제로 닿는 선만 사용
    private val BOTTOM_Y_RATIO = 0.6

    /**
     * 외부에서 매 프레임마다 호출
     * 반환값: 차선/가이드/박스가 그려진 Bitmap
     */
    fun processToBitmap(srcBitmap: Bitmap): Bitmap {
        // 0. 필요하면 180도 회전
        val inputBitmap: Bitmap = if (rotate180) {
            val m = Matrix().apply {
                postRotate(180f, srcBitmap.width / 2f, srcBitmap.height / 2f)
            }
            Bitmap.createBitmap(srcBitmap, 0, 0, srcBitmap.width, srcBitmap.height, m, true)
        } else {
            srcBitmap
        }

        // 1. Bitmap -> Mat(RGBA)
        val rgba = Mat()
        Utils.bitmapToMat(inputBitmap, rgba)

        val width = rgba.cols()
        val height = rgba.rows()
        val viewCenterX = width / 2

        // 2. Gray 변환
        val gray = Mat()
        Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)

        // 3. Blur
        Imgproc.GaussianBlur(gray, gray, Size(GAUSS, GAUSS), 0.0)

        // 4. Canny
        val edges = Mat()
        Imgproc.Canny(gray, edges, CANNY_LOW, CANNY_HIGH)

        // 5. ROI 마스크: 하단 절반 직사각형
        val roiTop = (height * 0.5).toInt()
        val roiBottom = height

        val mask = Mat.zeros(edges.size(), CvType.CV_8UC1)
        val roiVertices = MatOfPoint(
            Point(0.0, roiBottom.toDouble()),
            Point(0.0, roiTop.toDouble()),
            Point(width.toDouble(), roiTop.toDouble()),
            Point(width.toDouble(), roiBottom.toDouble())
        )
        Imgproc.fillPoly(mask, listOf(roiVertices), Scalar(255.0))

        val maskedEdges = Mat()
        Core.bitwise_and(edges, mask, maskedEdges)

        // 6. 허프 변환으로 선분 후보 찾기
        val lines = Mat()
        Imgproc.HoughLinesP(
            maskedEdges,
            lines,
            1.0,                    // rho
            Math.PI / 180.0,        // theta
            HOUGH_THRESHOLD,
            HOUGH_MIN_LINE_LEN,
            HOUGH_MAX_LINE_GAP
        )

        // 7. 왼/오 후보로 나누고 가중 평균 (하단부 필터링 포함)
        data class LineCand(val slope: Double, val intercept: Double, val length: Double)

        val leftCands = ArrayList<LineCand>()
        val rightCands = ArrayList<LineCand>()

        val bottomYThreshold = height * BOTTOM_Y_RATIO

        for (i in 0 until lines.rows()) {
            val l = lines.get(i, 0)
            val x1 = l[0]; val y1 = l[1]
            val x2 = l[2]; val y2 = l[3]

            if (x1 == x2) continue // 수직선 (m 무한대) 제거. 필요시 허용 가능

            val slope = (y2 - y1) / (x2 - x1)
            val intercept = y1 - (slope * x1)
            val length = sqrt(
                (y2 - y1) * (y2 - y1) +
                        (x2 - x1) * (x2 - x1)
            )

            // 두 점 중 더 아래(y 큰 값)가 충분히 아래까지 내려와 있어야 신뢰
            val maxY = if (y1 > y2) y1 else y2
            val touchesBottomArea = maxY >= bottomYThreshold
            if (!touchesBottomArea) continue

            if (slope < 0) {
                // 왼쪽 차선
                leftCands.add(LineCand(slope, intercept, length))
            } else if (slope > 0) {
                // 오른쪽 차선
                rightCands.add(LineCand(slope, intercept, length))
            }
        }

        fun weightedAvg(cands: List<LineCand>): Pair<Double, Double>? {
            if (cands.isEmpty()) return null
            var sumW = 0.0
            var sumSlope = 0.0
            var sumIntercept = 0.0
            for (c in cands) {
                sumW += c.length
                sumSlope += c.slope * c.length
                sumIntercept += c.intercept * c.length
            }
            val mAvg = sumSlope / sumW
            val bAvg = sumIntercept / sumW
            return Pair(mAvg, bAvg) // slope m, intercept b
        }

        val leftMB = weightedAvg(leftCands)
        val rightMB = weightedAvg(rightCands)

        // 8. 대표선을 실제 화면 좌표 두 점으로 확장 (yBottom ~ yTop)
        val yBottom = roiBottom
        val yTop = roiTop

        fun lineToPoints(mb: Pair<Double, Double>?, yA: Int, yB: Int): Pair<Point, Point>? {
            if (mb == null) return null
            val (m, b) = mb
            // x = (y - b)/m
            val xA = ((yA - b) / m).toInt()
            val xB = ((yB - b) / m).toInt()
            return Pair(
                Point(xA.toDouble(), yA.toDouble()),
                Point(xB.toDouble(), yB.toDouble())
            )
        }

        val leftLinePts = lineToPoints(leftMB, yBottom, yTop)
        val rightLinePts = lineToPoints(rightMB, yBottom, yTop)

        // 9. probeY 수평선 기준으로 중앙 편차 계산
        val probeY = (roiBottom - 40).coerceAtLeast(roiTop)

        fun xAtY(mb: Pair<Double, Double>?, y: Int): Int? {
            if (mb == null) return null
            val (m, b) = mb
            return ((y - b) / m).toInt()
        }

        val xLeft = xAtY(leftMB, probeY)
        val xRight = xAtY(rightMB, probeY)
        val xMid = if (xLeft != null && xRight != null) {
            (xLeft + xRight) / 2
        } else null
        // offsetPx는 계산만 하고 지금은 화면에 그리지 않음
        @Suppress("UNUSED_VARIABLE")
        val offsetPx = if (xMid != null) xMid - viewCenterX else null

        // 10. 최종 HUD 그리기
        val out = inputBitmap.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out)

        // (1) ROI 테두리: 흰색
        val pROI = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }

        // (2) 왼쪽 차선 (흰색으로 변경)
        val pLeft = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE      // ★ 변경된 부분
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }

        // (3) 오른쪽 차선 (흰색으로 변경)
        val pRight = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE      // ★ 변경된 부분
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }

        // (4) probeY 수평 가이드 라인 (노랑 유지)
        val pGuide = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }

        // (5) 왼/오 차선 위치 작은 박스 (초록)
        val pBoxLeftRight = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.GREEN
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }

        // (6) 중점 박스 (파랑)
        val pBoxMid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLUE
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }

        // (7) 화면 중앙 박스 (빨강)
        val pBoxCenter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.RED
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }

        // ROI 박스(하단 절반 영역 테두리)
        c.drawRect(
            0f,
            roiTop.toFloat(),
            width.toFloat(),
            roiBottom.toFloat(),
            pROI
        )

        // 왼/오 차선 대표선 그리기
        leftLinePts?.let { (pA, pB) ->
            c.drawLine(
                pA.x.toFloat(), pA.y.toFloat(),
                pB.x.toFloat(), pB.y.toFloat(),
                pLeft
            )
        }
        rightLinePts?.let { (pA, pB) ->
            c.drawLine(
                pA.x.toFloat(), pA.y.toFloat(),
                pB.x.toFloat(), pB.y.toFloat(),
                pRight
            )
        }

        // probeY 수평 가이드 라인
        c.drawLine(
            0f,
            probeY.toFloat(),
            width.toFloat(),
            probeY.toFloat(),
            pGuide
        )

        // 작은 사각형 찍는 함수
        fun drawBox(x: Int?, paint: Paint) {
            if (x == null) return
            val half = 5
            c.drawRect(
                (x - half).toFloat(),
                (probeY - half).toFloat(),
                (x + half).toFloat(),
                (probeY + half).toFloat(),
                paint
            )
        }

        // 왼/오 위치 박스 (초록)
        drawBox(xLeft, pBoxLeftRight)
        drawBox(xRight, pBoxLeftRight)
        // 중점 박스 (파랑)
        drawBox(xMid, pBoxMid)
        // 화면 중앙 박스 (빨강)
        drawBox(viewCenterX, pBoxCenter)

        // Mat 해제
        rgba.release()
        gray.release()
        edges.release()
        mask.release()
        maskedEdges.release()
        lines.release()

        return out
    }
}
