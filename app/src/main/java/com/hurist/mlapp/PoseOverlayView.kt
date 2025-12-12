package com.hurist.mlapp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.google.mlkit.vision.pose.Pose
import com.google.mlkit.vision.pose.PoseLandmark

class PoseOverlayView(context: Context, attrs: AttributeSet?) : View(context, attrs) {

    private var pose: Pose? = null
    private var imageWidth = 1
    private var imageHeight = 1
    private var isFrontCamera = true // 默认为前置

    // --- 画笔定义 ---
    private val pointPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        strokeWidth = 14f
        isAntiAlias = true
    }

    private val textPaint = Paint().apply {
        color = Color.YELLOW
        textSize = 32f
        isAntiAlias = true
        setShadowLayer(3f, 0f, 0f, Color.BLACK)
    }

    private val torsoPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 6f
        isAntiAlias = true
    }

    private val leftLimbPaint = Paint().apply {
        color = Color.rgb(180, 200, 255)
        style = Paint.Style.STROKE
        strokeWidth = 6f
        isAntiAlias = true
    }

    private val rightLimbPaint = Paint().apply {
        color = Color.rgb(255, 180, 180)
        style = Paint.Style.STROKE
        strokeWidth = 6f
        isAntiAlias = true
    }

    // 设置数据，增加了 isFront 参数
    fun setPose(newPose: Pose, imgW: Int, imgH: Int, isFront: Boolean) {
        this.pose = newPose
        this.imageWidth = imgW
        this.imageHeight = imgH
        this.isFrontCamera = isFront
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val currentPose = pose ?: return

        val scaleX = width.toFloat() / imageWidth
        val scaleY = height.toFloat() / imageHeight

        // --- 坐标转换 (处理镜像) ---
        fun tx(x: Float): Float {
            return if (isFrontCamera) {
                width - (x * scaleX) // 前置需镜像
            } else {
                x * scaleX // 后置正常
            }
        }

        fun ty(y: Float): Float = y * scaleY

        // --- 画线辅助函数 ---
        fun drawLine(startType: Int, endType: Int, paint: Paint) {
            val start = currentPose.getPoseLandmark(startType)
            val end = currentPose.getPoseLandmark(endType)
            if (start != null && end != null &&
                start.inFrameLikelihood > 0.5f && end.inFrameLikelihood > 0.5f) {
                canvas.drawLine(tx(start.position.x), ty(start.position.y),
                    tx(end.position.x), ty(end.position.y), paint)
            }
        }

        // 躯干
        drawLine(PoseLandmark.LEFT_SHOULDER, PoseLandmark.RIGHT_SHOULDER, torsoPaint)
        drawLine(PoseLandmark.LEFT_HIP, PoseLandmark.RIGHT_HIP, torsoPaint)
        drawLine(PoseLandmark.LEFT_SHOULDER, PoseLandmark.LEFT_HIP, torsoPaint)
        drawLine(PoseLandmark.RIGHT_SHOULDER, PoseLandmark.RIGHT_HIP, torsoPaint)

        // 左肢
        drawLine(PoseLandmark.LEFT_SHOULDER, PoseLandmark.LEFT_ELBOW, leftLimbPaint)
        drawLine(PoseLandmark.LEFT_ELBOW, PoseLandmark.LEFT_WRIST, leftLimbPaint)
        drawLine(PoseLandmark.LEFT_HIP, PoseLandmark.LEFT_KNEE, leftLimbPaint)
        drawLine(PoseLandmark.LEFT_KNEE, PoseLandmark.LEFT_ANKLE, leftLimbPaint)
        drawLine(PoseLandmark.LEFT_ANKLE, PoseLandmark.LEFT_HEEL, leftLimbPaint)
        drawLine(PoseLandmark.LEFT_HEEL, PoseLandmark.LEFT_FOOT_INDEX, leftLimbPaint)

        // 右肢
        drawLine(PoseLandmark.RIGHT_SHOULDER, PoseLandmark.RIGHT_ELBOW, rightLimbPaint)
        drawLine(PoseLandmark.RIGHT_ELBOW, PoseLandmark.RIGHT_WRIST, rightLimbPaint)
        drawLine(PoseLandmark.RIGHT_HIP, PoseLandmark.RIGHT_KNEE, rightLimbPaint)
        drawLine(PoseLandmark.RIGHT_KNEE, PoseLandmark.RIGHT_ANKLE, rightLimbPaint)
        drawLine(PoseLandmark.RIGHT_ANKLE, PoseLandmark.RIGHT_HEEL, rightLimbPaint)
        drawLine(PoseLandmark.RIGHT_HEEL, PoseLandmark.RIGHT_FOOT_INDEX, rightLimbPaint)

        // --- 画点和名字 ---
        for (landmark in currentPose.allPoseLandmarks) {
            if (landmark.inFrameLikelihood > 0.5f) {
                val x = tx(landmark.position.x)
                val y = ty(landmark.position.y)

                canvas.drawCircle(x, y, 8f, pointPaint)

                val name = getLandmarkName(landmark.landmarkType)
                if (name.isNotEmpty()) {
                    canvas.drawText(name, x - 20, y - 20, textPaint)
                }
            }
        }
    }

    private fun getLandmarkName(type: Int): String {
        return when (type) {
            PoseLandmark.NOSE -> "鼻"
            PoseLandmark.LEFT_SHOULDER -> "左肩"
            PoseLandmark.RIGHT_SHOULDER -> "右肩"
            PoseLandmark.LEFT_ELBOW -> "左肘"
            PoseLandmark.RIGHT_ELBOW -> "右肘"
            PoseLandmark.LEFT_WRIST -> "左腕"
            PoseLandmark.RIGHT_WRIST -> "右腕"
            PoseLandmark.LEFT_HIP -> "左胯"
            PoseLandmark.RIGHT_HIP -> "右胯"
            PoseLandmark.LEFT_KNEE -> "左膝"
            PoseLandmark.RIGHT_KNEE -> "右膝"
            // 其他部位为了屏幕整洁暂时隐藏，如有需要可取消注释
            // PoseLandmark.LEFT_ANKLE -> "左踝"
            // PoseLandmark.RIGHT_ANKLE -> "右踝"
            else -> ""
        }
    }
}