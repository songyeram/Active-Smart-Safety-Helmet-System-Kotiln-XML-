package com.example.myapplication.smarthelmet.ui

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * 차선 HUD 전용 OverlayView
 *
 * 이 View는 "최종 목적 차선인식"에서 요구한 디버그/보조 시각 요소를 그린다.
 *
 * 보여줄 것:
 *  - ROI 영역(하단 절반) 박스 테두리
 *  - 왼쪽 차선(빨간색), 오른쪽 차선(노란색)
 *  - 기준 수평선 (노란색)
 *  - 왼쪽/오른쪽 교점 녹색 사각형 2개
 *  - 중간점 파란 사각형 1개
 *  - 화면 정중앙 빨간 사각형 1개
 *  - offset 텍스트 ("offset: xxx px")
 *
 * 우리가 받는 좌표는 "픽셀 좌표 기준 정규화(0~1)"로 받는다.
 *   - 예: 0.5f 는 화면 폭/높이 대비 중간 위치
 * 이렇게 하면 StreamActivity에서 실제 해상도를 몰라도 안전하게 그릴 수 있다.
 *
 * => StreamActivity 쪽에서는, LaneProcessorClassic 결과(or 계산된 값)를
 *    화면 해상도(width,height)로 나눈 비율로 변환해서 submit()에 넣어주면 된다.
 */
class OverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    @Volatile
    private var model: LaneOverlayModel? = null

    private val paintRoi = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }

    private val paintLeftLane = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.RED           // 왼쪽 차선
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }

    private val paintRightLane = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.YELLOW        // 오른쪽 차선
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }

    private val paintGuideLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.YELLOW        // 기준 수평선
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }

    private val paintBoxLeftRight = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.GREEN         // 왼/오 차선 교점 박스
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    private val paintBoxMid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLUE          // 좌/우 중점 박스
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    private val paintBoxCenter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.RED           // 화면 중앙 박스
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    private val paintText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        textSize = 16f * resources.displayMetrics.scaledDensity
        strokeWidth = 1f
    }

    /**
     * LaneOverlayModel을 받아서 화면을 다시 그림
     */
    fun submit(m: LaneOverlayModel?) {
        model = m
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val m = model ?: return

        val W = width.toFloat().coerceAtLeast(1f)
        val H = height.toFloat().coerceAtLeast(1f)

        // ----- 1. ROI 영역(하단 절반 박스) -----
        // roiTopNorm, roiBottomNorm 은 0~1 비율. 예: top=0.5, bottom=1.0
        val roiTopY = (m.roiTopNorm * H)
        val roiBottomY = (m.roiBottomNorm * H)

        canvas.drawRect(
            0f,
            roiTopY,
            W,
            roiBottomY,
            paintRoi
        )

        // ----- 2. 왼쪽/오른쪽 차선 선분 그리기 -----
        // 각각 (x0Norm,y0Norm) -> (x1Norm,y1Norm)
        m.leftLane?.let { seg ->
            canvas.drawLine(
                seg.x0Norm * W, seg.y0Norm * H,
                seg.x1Norm * W, seg.y1Norm * H,
                paintLeftLane
            )
        }

        m.rightLane?.let { seg ->
            canvas.drawLine(
                seg.x0Norm * W, seg.y0Norm * H,
                seg.x1Norm * W, seg.y1Norm * H,
                paintRightLane
            )
        }

        // ----- 3. 기준 수평 라인 (probeYNorm) -----
        val guideY = m.probeYNorm * H
        canvas.drawLine(
            0f,
            guideY,
            W,
            guideY,
            paintGuideLine
        )

        // ----- 4. 작은 박스 찍기 -----
        // helper
        fun drawBox(normX: Float?, normY: Float, halfPx: Float, p: Paint) {
            if (normX == null) return
            val cx = normX * W
            val cy = normY * H
            canvas.drawRect(
                cx - halfPx,
                cy - halfPx,
                cx + halfPx,
                cy + halfPx,
                p
            )
        }

        // 왼쪽 / 오른쪽 교점 박스 (초록)
        drawBox(m.leftXNorm,  m.probeYNorm, 5f, paintBoxLeftRight)
        drawBox(m.rightXNorm, m.probeYNorm, 5f, paintBoxLeftRight)

        // 중간점 박스 (파랑)
        drawBox(m.midXNorm,   m.probeYNorm, 5f, paintBoxMid)

        // 화면 중심 박스 (빨강)
        drawBox(m.centerXNorm, m.probeYNorm, 5f, paintBoxCenter)


    }
}

/**
 * 차선 HUD에 필요한 모든 정보를 한 번에 넘기기 위한 데이터 모델
 *
 * 모든 좌표는 "정규화(normalized)" 값으로 넣는다.
 * - xNorm = x_px / frameWidth_px
 * - yNorm = y_px / frameHeight_px
 *
 * 이렇게 하면 StreamActivity에서 오버레이 View 크기와
 * 실제 비디오 비율이 좀 달라도(예: fitCenter 스케일링 등) 크게 무너지지 않는다.
 */
data class LaneOverlayModel(
    // ROI 박스 표시용 (보통 roiTopNorm=0.5f, roiBottomNorm=1.0f)
    val roiTopNorm: Float,
    val roiBottomNorm: Float,

    // 왼/오 차선 대표선
    val leftLane: LaneSegmentNorm?,   // 빨강
    val rightLane: LaneSegmentNorm?,  // 노랑

    // 기준 수평선 y 위치 (probeY)
    val probeYNorm: Float,

    // probeY에서의 각 x 지점들 (정규화 좌표)
    val leftXNorm: Float?,    // 왼쪽 차선과 교점
    val rightXNorm: Float?,   // 오른쪽 차선과 교점
    val midXNorm: Float?,     // (left+right)/2
    val centerXNorm: Float,   // 화면 중앙

    // "offset: xxx px" 같은 텍스트
    val offsetText: String?
)

/**
 * 정규화된 선분
 * (x0Norm,y0Norm) -> (x1Norm,y1Norm)
 */
data class LaneSegmentNorm(
    val x0Norm: Float,
    val y0Norm: Float,
    val x1Norm: Float,
    val y1Norm: Float
)
