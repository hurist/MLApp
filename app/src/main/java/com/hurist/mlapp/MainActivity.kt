package com.hurist.mlapp

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.pose.Pose
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.PoseLandmark
import com.google.mlkit.vision.pose.defaults.PoseDetectorOptions
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

class MainActivity : AppCompatActivity() {

    // UI 组件
    private lateinit var viewFinder: PreviewView
    private lateinit var poseOverlay: PoseOverlayView
    private lateinit var tvTimer: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvDebug: TextView
    private lateinit var btnSwitchCam: Button
    private lateinit var btnPause: Button
    private lateinit var btnReset: Button

    private lateinit var cameraExecutor: ExecutorService

    // 相机相关
    private var cameraProvider: ProcessCameraProvider? = null
    private var lensFacing = CameraSelector.LENS_FACING_FRONT // 默认前置摄像头

    // 计时器状态
    private var isRunning = false        // 是否正在自动计时
    private var isManualPaused = false   // 是否被手动暂停
    private var sessionStartTime = 0L    // 本次开始时间点
    private var accumulatedTime = 0L     // 累积时长

    // 算法参数
    // 波动阈值：根据实际体验微调，建议在 12.0 - 15.0 之间
    private val MOTION_THRESHOLD = 12.0

    // 动作计数器
    private var activeCounter = 0   // 连续达标帧数
    private var inactiveCounter = 0 // 连续静止帧数

    // 波动数据缓冲区 (原始数据)
    private val yBuffer = ArrayList<Float>()

    // 【新增】低通滤波变量
    private var smoothedY = 0f
    private val SMOOTH_FACTOR = 0.3f // 滤波系数 (0.1~1.0)，越小越平滑但延迟越大


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // 初始化视图
        viewFinder = findViewById(R.id.viewFinder)
        poseOverlay = findViewById(R.id.poseOverlay)
        tvTimer = findViewById(R.id.tvTimer)
        tvStatus = findViewById(R.id.tvStatus)
        tvDebug = findViewById(R.id.tvDebug)
        btnSwitchCam = findViewById(R.id.btnSwitchCam)
        btnPause = findViewById(R.id.btnPause)
        btnReset = findViewById(R.id.btnReset)

        cameraExecutor = Executors.newSingleThreadExecutor()

        // 按钮监听器
        btnSwitchCam.setOnClickListener { toggleCamera() }
        btnPause.setOnClickListener { togglePause() }
        btnReset.setOnClickListener { resetTimer() }

        // 权限检查
        if (allPermissionsGranted()) {
            startCamera()
        } else {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // --- 1. 相机控制逻辑 ---

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            cameraProvider = cameraProviderFuture.get()
            bindCameraUseCases()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCameraUseCases() {
        val cameraProvider = cameraProvider ?: return

        // 预览
        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(viewFinder.surfaceProvider)
        }

        // 图像分析
        val imageAnalyzer = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST) // 只分析最新帧
            .build()
            .also { it.setAnalyzer(cameraExecutor, PoseAnalyzer()) }

        val cameraSelector = CameraSelector.Builder().requireLensFacing(lensFacing).build()

        try {
            cameraProvider.unbindAll()
            cameraProvider.bindToLifecycle(this, cameraSelector, preview, imageAnalyzer)
        } catch (exc: Exception) {
            Log.e("Camera", "Use case binding failed", exc)
        }
    }

    private fun toggleCamera() {
        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
            CameraSelector.LENS_FACING_BACK
        } else {
            CameraSelector.LENS_FACING_FRONT
        }
        bindCameraUseCases() // 重新绑定
    }

    // --- 2. 计时器与按钮逻辑 ---

    private fun togglePause() {
        if (isManualPaused) {
            // 恢复
            isManualPaused = false
            btnPause.text = "暂停"
            tvStatus.text = "自动监测中..."
            tvStatus.setTextColor(0xFFAAAAAA.toInt())
        } else {
            // 暂停
            isManualPaused = true
            stopTimer(forceStop = true) // 强制停止计时
            btnPause.text = "恢复"
            tvStatus.text = "已手动暂停"
            tvStatus.setTextColor(0xFFFFA500.toInt()) // 橙色
        }
    }

    private fun resetTimer() {
        stopTimer(forceStop = true)
        accumulatedTime = 0L // 清零
        updateTimerUI(0)
        isManualPaused = false // 重置也顺便解锁暂停
        btnPause.text = "暂停"
        tvStatus.text = "已重置"
        tvStatus.setTextColor(0xFFAAAAAA.toInt())
        // 清空缓冲区
        yBuffer.clear()
        activeCounter = 0
        inactiveCounter = 0
    }

    private fun startTimer() {
        if (isRunning) return
        isRunning = true
        sessionStartTime = SystemClock.elapsedRealtime()
        tvStatus.text = "动作进行中"
        tvStatus.setTextColor(0xFF00FF00.toInt()) // 绿色
    }

    private fun stopTimer(forceStop: Boolean = false) {
        if (!isRunning && !forceStop) return

        // 如果之前在运行，把这段时间加到累积时间里
        if (isRunning) {
            val now = SystemClock.elapsedRealtime()
            accumulatedTime += (now - sessionStartTime)
        }

        isRunning = false
        if (!isManualPaused) {
            tvStatus.text = "等待动作..."
            tvStatus.setTextColor(0xFFAAAAAA.toInt())
        }
        // 更新 UI 以显示最终时间
        updateTimerUI(accumulatedTime)
    }

    private fun updateTimerUI(millis: Long) {
        val seconds = millis / 1000
        val min = seconds / 60
        val sec = seconds % 60
        tvTimer.text = String.format("%02d:%02d", min, sec)
    }

    // --- 3. 图像分析与算法 ---

    private inner class PoseAnalyzer : ImageAnalysis.Analyzer {
        val options = PoseDetectorOptions.Builder()
            .setDetectorMode(PoseDetectorOptions.STREAM_MODE)
            .build()
        val poseDetector = PoseDetection.getClient(options)

        @OptIn(ExperimentalGetImage::class)
        override fun analyze(imageProxy: ImageProxy) {
            val mediaImage = imageProxy.image
            if (mediaImage != null) {
                val rotationDegrees = imageProxy.imageInfo.rotationDegrees
                val image = InputImage.fromMediaImage(mediaImage, rotationDegrees)

                val isPortrait = rotationDegrees == 90 || rotationDegrees == 270
                val imgWidth = if (isPortrait) imageProxy.height else imageProxy.width
                val imgHeight = if (isPortrait) imageProxy.width else imageProxy.height

                poseDetector.process(image)
                    .addOnSuccessListener { pose ->
                        onPoseDetected(pose, imgWidth, imgHeight)
                    }
                    .addOnCompleteListener { imageProxy.close() }
            } else {
                imageProxy.close()
            }
        }
    }

    private fun onPoseDetected(pose: Pose, imgW: Int, imgH: Int) {
        // 更新 Overlay，传入当前是否是前置摄像头以便处理镜像
        val isFront = (lensFacing == CameraSelector.LENS_FACING_FRONT)
        runOnUiThread { poseOverlay.setPose(pose, imgW, imgH, isFront) }

        // 如果手动暂停，不跑算法
        if (isManualPaused) return

        // 获取左右侧手腕和胯部
        val rWrist = pose.getPoseLandmark(PoseLandmark.RIGHT_WRIST)
        val rHip = pose.getPoseLandmark(PoseLandmark.RIGHT_HIP)
        val lWrist = pose.getPoseLandmark(PoseLandmark.LEFT_WRIST)
        val lHip = pose.getPoseLandmark(PoseLandmark.LEFT_HIP)

        var targetRelativeY = 0f
        var handSide = ""

        // 计算置信度 (取手腕和胯部的最小值)
        val rScore = if (rWrist != null && rHip != null) min(rWrist.inFrameLikelihood, rHip.inFrameLikelihood) else 0f
        val lScore = if (lWrist != null && lHip != null) min(lWrist.inFrameLikelihood, lHip.inFrameLikelihood) else 0f

        // 选择检测哪只手
        if (rScore > 0.6f && rScore >= lScore) {
            // 右侧有效，且在中心走廊内
            if (isHandInCenterCorridor(rWrist!!, rHip!!, lHip)) {
                // 相对坐标计算：手腕Y - 胯部Y
                targetRelativeY = rWrist.position.y - rHip.position.y
                handSide = "右"
            } else {
                debugUI("右手偏离中心")
                return
            }
        } else if (lScore > 0.6f) {
            // 左侧有效
            if (isHandInCenterCorridor(lWrist!!, lHip!!, rHip)) {
                targetRelativeY = lWrist.position.y - lHip.position.y
                handSide = "左"
            } else {
                debugUI("左手偏离中心")
                return
            }
        } else {
            debugUI("等待手部和胯部...")
            if (activeCounter > 0) activeCounter-- // 缓慢重置状态
            return
        }

        calculateMovement(targetRelativeY, handSide)
    }

    // 空间限制：手必须在两胯之间
    private fun isHandInCenterCorridor(wrist: PoseLandmark, hip1: PoseLandmark, hip2: PoseLandmark?): Boolean {
        val wristX = wrist.position.x
        val minX: Float
        val maxX: Float

        if (hip2 != null && hip2.inFrameLikelihood > 0.5f) {
            minX = min(hip1.position.x, hip2.position.x) - 100
            maxX = max(hip1.position.x, hip2.position.x) + 100
        } else {
            minX = hip1.position.x - 200
            maxX = hip1.position.x + 200
        }
        return wristX in minX..maxX
    }

    private fun calculateMovement(rawRelativeY: Float, side: String) {
        // --- 1. 低通滤波 (Low Pass Filter) ---
        // 目的：消除 ML Kit 关键点检测的微小高频抖动（抽搐）

        // 如果是第一帧数据，直接初始化
        if (yBuffer.isEmpty()) {
            smoothedY = rawRelativeY
        } else {
            // EMA (Exponential Moving Average) 公式
            smoothedY = (rawRelativeY * SMOOTH_FACTOR) + (smoothedY * (1 - SMOOTH_FACTOR))
        }

        // --- 2. 填充缓冲区 ---
        yBuffer.add(smoothedY)

        // 保持最近 30 帧 (约 1 秒) 的数据用于分析节律
        if (yBuffer.size > 30) {
            yBuffer.removeAt(0)
        } else {
            // 数据不足 30 帧时不进行分析，避免计算偏差
            return
        }

        // --- 3. 计算幅度 (标准差 Standard Deviation) ---
        val mean = yBuffer.average()
        val variance = yBuffer.map { (it - mean).pow(2) }.average()
        val stdDev = sqrt(variance)

        // --- 4. 计算节律 (过零率 Zero Crossing Rate) ---
        // 目的：区分“单次大幅度动作”(如拿水杯) 和 “往复运动”(如目标动作)
        // 逻辑：计算波形穿过均值线的次数
        var zeroCrossings = 0
        for (i in 1 until yBuffer.size) {
            val prev = yBuffer[i - 1]
            val curr = yBuffer[i]

            // 判断是否穿过均值线 (一个在上面，一个在下面)
            if ((prev > mean && curr <= mean) || (prev < mean && curr >= mean)) {
                zeroCrossings++
            }
        }

        // --- 5. 综合判定 ---

        // 条件A: 幅度足够大
        val isAmplitudeEnough = stdDev > MOTION_THRESHOLD

        // 条件B: 节律在合理范围内
        // 30帧内穿过 3-12 次 (对应频率约 1.5Hz - 6Hz)
        // 低于 3 次可能是单次动作，高于 12 次可能是高频噪点
        val isRhythmic = zeroCrossings in 3..12

        runOnUiThread {
            // 调试信息：显示 幅度 | 节律
            // 例如: [右] 波动:18.5 | 节律:6
            tvDebug.text = "[$side] 波动:${String.format("%.1f", stdDev)} | 节律:$zeroCrossings"

            if (isAmplitudeEnough && isRhythmic) {
                // --- 判定为有效动作 ---
                activeCounter++
                inactiveCounter = 0

                // 启动门槛：连续 15 帧 (约 0.5秒) 符合特征才开始
                // 这能有效过滤掉短暂的误触
                if (!isRunning && activeCounter > 15) {
                    startTimer()
                }
            } else {
                // --- 判定为无效/静止 ---
                inactiveCounter++
                activeCounter = 0 // 一旦中断，立即重置活跃计数 (严格模式)

                // 停止门槛：连续 100 帧 (约 3-4秒) 静止才停止
                // 保持宽松，避免因为遮挡或短暂亦停顿导致计时中断
                if (isRunning && inactiveCounter > 100) {
                    stopTimer()
                }
            }

            // --- 6. UI 颜色反馈 ---
            val color = when {
                isAmplitudeEnough && isRhythmic -> 0xFF00FF00.toInt() // 绿：有效触发
                isAmplitudeEnough && !isRhythmic -> 0xFFFFA500.toInt() // 橙：幅度大但没节奏 (如伸懒腰)
                else -> 0xFFFFFF00.toInt() // 黄：静止
            }
            tvDebug.setTextColor(color)

            // 实时更新计时器 UI
            if (isRunning) {
                val now = SystemClock.elapsedRealtime()
                val currentRunTime = now - sessionStartTime
                updateTimerUI(accumulatedTime + currentRunTime)
            }
        }
    }

    private fun debugUI(msg: String) {
        runOnUiThread {
            tvDebug.text = msg
            tvDebug.setTextColor(0xFFAAAAAA.toInt())
        }
    }

    // --- 权限管理 ---
    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
            if (isGranted) startCamera()
        }

    private fun allPermissionsGranted() = ContextCompat.checkSelfPermission(
        baseContext, Manifest.permission.CAMERA
    ) == PackageManager.PERMISSION_GRANTED

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }
}