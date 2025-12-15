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
import kotlin.math.abs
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
    private var lensFacing = CameraSelector.LENS_FACING_FRONT

    // 计时器状态
    private var isRunning = false
    private var isManualPaused = false
    private var sessionStartTime = 0L
    private var accumulatedTime = 0L

    // --- 算法核心参数 (优化后) ---

    // 归一化阈值：动作幅度必须超过肩宽的 15%
    // 之前是像素值 12.0，现在是比例 0.15，适应不同距离
    private val NORMALIZED_AMPLITUDE_THRESHOLD = 0.15

    // 节奏频率限制 (Hz)：排除极快(抖动)和极慢(伸懒腰)
    private val MIN_FREQUENCY_HZ = 1.0 // 至少每秒1次往复
    private val MAX_FREQUENCY_HZ = 6.0 // 最多每秒6次往复

    // 动作计数器
    private var activeCounter = 0
    private var inactiveCounter = 0
    private val START_TRIGGER_FRAMES = 15 // 连续达标帧数触发开始
    private val STOP_TRIGGER_FRAMES = 90  // 连续未达标帧数触发暂停 (约3秒)

    // 数据缓冲区 (存储归一化后的数据)
    private val normalizedBuffer = ArrayList<Float>()
    private val BUFFER_SIZE = 30 // 约 1秒的数据

    // 滤波变量
    private var smoothedNormalizedY = 0f

    // 距离检测提示
    private var lastDistanceCheckTime = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        initViews()

        cameraExecutor = Executors.newSingleThreadExecutor()

        if (allPermissionsGranted()) {
            startCamera()
        } else {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun initViews() {
        viewFinder = findViewById(R.id.viewFinder)
        poseOverlay = findViewById(R.id.poseOverlay)
        tvTimer = findViewById(R.id.tvTimer)
        tvStatus = findViewById(R.id.tvStatus)
        tvDebug = findViewById(R.id.tvDebug)
        btnSwitchCam = findViewById(R.id.btnSwitchCam)
        btnPause = findViewById(R.id.btnPause)
        btnReset = findViewById(R.id.btnReset)

        btnSwitchCam.setOnClickListener { toggleCamera() }
        btnPause.setOnClickListener { togglePause() }
        btnReset.setOnClickListener { resetTimer() }
    }

    // --- 相机控制 ---

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            cameraProvider = cameraProviderFuture.get()
            bindCameraUseCases()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCameraUseCases() {
        val cameraProvider = cameraProvider ?: return
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(viewFinder.surfaceProvider) }

        // 图像分析配置
        val imageAnalyzer = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()
            .also { it.setAnalyzer(cameraExecutor, PoseAnalyzer()) }

        val cameraSelector = CameraSelector.Builder().requireLensFacing(lensFacing).build()

        try {
            cameraProvider.unbindAll()
            cameraProvider.bindToLifecycle(this, cameraSelector, preview, imageAnalyzer)
        } catch (exc: Exception) {
            Log.e("Camera", "Binding failed", exc)
        }
    }

    private fun toggleCamera() {
        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
            CameraSelector.LENS_FACING_BACK
        } else {
            CameraSelector.LENS_FACING_FRONT
        }
        bindCameraUseCases()
    }

    // --- 计时器逻辑 ---

    private fun togglePause() {
        if (isManualPaused) {
            isManualPaused = false
            btnPause.text = "暂停"
            tvStatus.text = "准备就绪"
            tvStatus.setTextColor(0xFFAAAAAA.toInt())
        } else {
            isManualPaused = true
            stopTimer(forceStop = true)
            btnPause.text = "恢复"
            tvStatus.text = "已暂停"
            tvStatus.setTextColor(0xFFFFA500.toInt())
        }
    }

    private fun resetTimer() {
        stopTimer(forceStop = true)
        accumulatedTime = 0L
        updateTimerUI(0)
        isManualPaused = false
        btnPause.text = "暂停"
        tvStatus.text = "已重置"
        tvStatus.setTextColor(0xFFAAAAAA.toInt())

        normalizedBuffer.clear()
        activeCounter = 0
        inactiveCounter = 0
    }

    private fun startTimer() {
        if (isRunning) return
        isRunning = true
        sessionStartTime = SystemClock.elapsedRealtime()
        tvStatus.text = "动作进行中"
        tvStatus.setTextColor(0xFF00FF00.toInt()) // Green
    }

    private fun stopTimer(forceStop: Boolean = false) {
        if (!isRunning && !forceStop) return
        if (isRunning) {
            val now = SystemClock.elapsedRealtime()
            accumulatedTime += (now - sessionStartTime)
        }
        isRunning = false
        if (!isManualPaused) {
            tvStatus.text = "动作停止"
            tvStatus.setTextColor(0xFFAAAAAA.toInt())
        }
        updateTimerUI(accumulatedTime)
    }

    private fun updateTimerUI(millis: Long) {
        val seconds = millis / 1000
        val min = seconds / 60
        val sec = seconds % 60
        tvTimer.text = String.format("%02d:%02d", min, sec)
    }

    // --- 核心算法部分 ---

    private inner class PoseAnalyzer : ImageAnalysis.Analyzer {
        // 优化1: 开启 GPU 加速
        val options = PoseDetectorOptions.Builder()
            .setDetectorMode(PoseDetectorOptions.STREAM_MODE)
            .setPreferredHardwareConfigs(PoseDetectorOptions.CPU_GPU)
            .build()
        val poseDetector = PoseDetection.getClient(options)

        @OptIn(ExperimentalGetImage::class)
        override fun analyze(imageProxy: ImageProxy) {
            val mediaImage = imageProxy.image
            if (mediaImage != null) {
                val rotationDegrees = imageProxy.imageInfo.rotationDegrees
                val image = InputImage.fromMediaImage(mediaImage, rotationDegrees)

                // 计算图像尺寸用于 UI 绘制
                val isPortrait = rotationDegrees == 90 || rotationDegrees == 270
                val imgWidth = if (isPortrait) imageProxy.height else imageProxy.width
                val imgHeight = if (isPortrait) imageProxy.width else imageProxy.height

                poseDetector.process(image)
                    .addOnSuccessListener { pose ->
                        processPose(pose, imgWidth, imgHeight)
                    }
                    .addOnFailureListener {
                        // 错误处理
                    }
                    .addOnCompleteListener { imageProxy.close() }
            } else {
                imageProxy.close()
            }
        }
    }

    private fun processPose(pose: Pose, imgW: Int, imgH: Int) {
        val isFront = (lensFacing == CameraSelector.LENS_FACING_FRONT)
        runOnUiThread { poseOverlay.setPose(pose, imgW, imgH, isFront) }

        if (isManualPaused) return

        // 1. 获取关键点：肩膀 (用于归一化参考)、手腕、胯部
        val lShoulder = pose.getPoseLandmark(PoseLandmark.LEFT_SHOULDER)
        val rShoulder = pose.getPoseLandmark(PoseLandmark.RIGHT_SHOULDER)
        val rWrist = pose.getPoseLandmark(PoseLandmark.RIGHT_WRIST)
        val rHip = pose.getPoseLandmark(PoseLandmark.RIGHT_HIP)
        val lWrist = pose.getPoseLandmark(PoseLandmark.LEFT_WRIST)
        val lHip = pose.getPoseLandmark(PoseLandmark.LEFT_HIP)

        // 2. 距离/参考尺度检测 (归一化核心)
        var bodyScale = 0f
        if (lShoulder != null && rShoulder != null &&
            lShoulder.inFrameLikelihood > 0.5f && rShoulder.inFrameLikelihood > 0.5f) {

            val dx = lShoulder.position.x - rShoulder.position.x
            val dy = lShoulder.position.y - rShoulder.position.y
            bodyScale = sqrt(dx * dx + dy * dy)

            // UI 提示：检查距离
            checkDistance(bodyScale, imgW)
        } else {
            debugUI("未检测到双肩", 0xFFFF0000.toInt())
            return
        }

        // 防止除以0
        if (bodyScale < 1.0f) bodyScale = 1.0f

        // 3. 选择置信度最高的一侧
        val rScore = min(rWrist?.inFrameLikelihood ?: 0f, rHip?.inFrameLikelihood ?: 0f)
        val lScore = min(lWrist?.inFrameLikelihood ?: 0f, lHip?.inFrameLikelihood ?: 0f)

        var rawDiffY = 0f
        var sideStr = ""

        if (rScore > 0.6f && rScore >= lScore) {
            // 右侧
            if (!isHandCentered(rWrist!!, rHip!!, lHip)) {
                debugUI("右手请居中", 0xFFFFFF00.toInt())
                return
            }
            rawDiffY = rWrist.position.y - rHip.position.y
            sideStr = "右"
        } else if (lScore > 0.6f) {
            // 左侧
            if (!isHandCentered(lWrist!!, lHip!!, rHip)) {
                debugUI("左手请居中", 0xFFFFFF00.toInt())
                return
            }
            rawDiffY = lWrist.position.y - lHip.position.y
            sideStr = "左"
        } else {
            // 无效
            if (activeCounter > 0) activeCounter--
            return
        }

        // 4. 归一化计算
        // 这里的 normalizedY 是一个比例，例如 0.5 代表手腕比胯部低半个肩宽
        val normalizedY = rawDiffY / bodyScale

        calculateRhythmAndAmplitude(normalizedY, sideStr)
    }

    // 检查手是否在躯干中心区域
    private fun isHandCentered(wrist: PoseLandmark, hipSelf: PoseLandmark, hipOther: PoseLandmark?): Boolean {
        val wristX = wrist.position.x
        val minX: Float
        val maxX: Float
        val tolerance = 150f // 像素容差，可微调

        if (hipOther != null && hipOther.inFrameLikelihood > 0.5f) {
            minX = min(hipSelf.position.x, hipOther.position.x) - tolerance
            maxX = max(hipSelf.position.x, hipOther.position.x) + tolerance
        } else {
            minX = hipSelf.position.x - tolerance
            maxX = hipSelf.position.x + tolerance
        }
        return wristX in minX..maxX
    }

    private fun calculateRhythmAndAmplitude(currentVal: Float, side: String) {
        // 5. 优化：自适应滤波 (1€ Filter 简化版)
        // 如果变化大（动作快），系数大（跟手）；变化小，系数小（平滑）
        val diff = abs(currentVal - smoothedNormalizedY)
        val dynamicFactor = if (diff > 0.05f) 0.7f else 0.1f // 阈值基于归一化比例

        if (normalizedBuffer.isEmpty()) smoothedNormalizedY = currentVal
        smoothedNormalizedY = (currentVal * dynamicFactor) + (smoothedNormalizedY * (1 - dynamicFactor))

        // 6. 存入缓冲区
        normalizedBuffer.add(smoothedNormalizedY)
        if (normalizedBuffer.size > BUFFER_SIZE) normalizedBuffer.removeAt(0)

        if (normalizedBuffer.size < BUFFER_SIZE) return

        // 7. 统计特征 (幅度 + 频率)
        val mean = normalizedBuffer.average()
        val variance = normalizedBuffer.map { (it - mean).pow(2) }.average()
        val stdDev = sqrt(variance) // 幅度：归一化后的标准差

        // 计算过零率 (Zero Crossing) 来估算频率
        var zeroCrossings = 0
        for (i in 1 until normalizedBuffer.size) {
            val prev = normalizedBuffer[i - 1]
            val curr = normalizedBuffer[i]
            if ((prev > mean && curr <= mean) || (prev < mean && curr >= mean)) {
                zeroCrossings++
            }
        }

        // 估算频率 (Hz) = (过零次数 / 2) / 时间跨度
        // 假设 30fps，Buffer 30帧约等于 1秒
        // 所以频率约等于 zeroCrossings / 2
        val estimatedFreq = zeroCrossings / 2.0

        // 8. 最终判定逻辑
        val isAmplitudeOK = stdDev > NORMALIZED_AMPLITUDE_THRESHOLD
        val isFrequencyOK = estimatedFreq in MIN_FREQUENCY_HZ..MAX_FREQUENCY_HZ

        runOnUiThread {
            // 显示调试数据：幅度(百分比) | 频率(Hz)
            val ampPct = (stdDev * 100).toInt()
            tvDebug.text = "[$side] 幅度:$ampPct% | 频率:${String.format("%.1f", estimatedFreq)}Hz"

            if (isAmplitudeOK && isFrequencyOK) {
                // 有效
                activeCounter++
                inactiveCounter = 0
                if (!isRunning && activeCounter >= START_TRIGGER_FRAMES) {
                    startTimer()
                }
                tvDebug.setTextColor(0xFF00FF00.toInt()) // 绿
            } else {
                // 无效
                inactiveCounter++
                // 快速重置活跃状态（如果是真的停了）
                if (inactiveCounter > 10) activeCounter = 0

                if (isRunning && inactiveCounter >= STOP_TRIGGER_FRAMES) {
                    stopTimer()
                }

                // 颜色反馈：幅度够但没频率(橙)，或者完全静止(黄)
                if (isAmplitudeOK) tvDebug.setTextColor(0xFFFFA500.toInt())
                else tvDebug.setTextColor(0xFFFFFF00.toInt())
            }

            // 更新实时计时
            if (isRunning) {
                val now = SystemClock.elapsedRealtime()
                updateTimerUI(accumulatedTime + (now - sessionStartTime))
            }
        }
    }

    private fun checkDistance(shoulderWidthPx: Float, screenWidth: Int) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastDistanceCheckTime < 1000) return // 每秒检查一次

        lastDistanceCheckTime = now

        // 假设：肩宽占屏幕宽度的 20% - 70% 是比较合理的范围
        // 竖屏时 screenWidth 实际上是图像宽度
        val ratio = shoulderWidthPx / screenWidth

        runOnUiThread {
            if (ratio < 0.2f) {
                tvStatus.text = "距离太远，请靠近"
                tvStatus.setTextColor(0xFFFF0000.toInt())
            } else if (ratio > 0.8f) {
                tvStatus.text = "距离太近，请后退"
                tvStatus.setTextColor(0xFFFF0000.toInt())
            } else if (!isRunning && !isManualPaused) {
                // 只有在没开始且没手动暂停时才覆盖状态文字
                tvStatus.text = "距离合适，准备开始"
                tvStatus.setTextColor(0xFFAAAAAA.toInt())
            }
        }
    }

    private fun debugUI(msg: String, color: Int) {
        runOnUiThread {
            tvDebug.text = msg
            tvDebug.setTextColor(color)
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