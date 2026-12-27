package com.teama.laserguide

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.usb.UsbDevice
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.serenegiant.usb.IFrameCallback
import com.serenegiant.usb.UVCCamera
import com.teama.laserguide.databinding.ActivityMainBinding
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: android.content.SharedPreferences

    // Settings password hash for "1265"
    private val settingsPasswordHash =
        "9e2b6b04769262f9d3a36d915c9e15e7302c78004507a32350226f504a017b02"

    // OpenCV loaded flag
    private var opencvReady = false

    // USB OTG Camera helper
    private var cameraHelper: ICameraHelper? = null
    private val usbDevices = mutableListOf<UsbDevice>()
    private var currentDevice: UsbDevice? = null
    private var previewWidth = 640
    private var previewHeight = 480
    private val isProcessing = AtomicBoolean(false)

    // User settings (mirrored from main.py)
    private var lang = "ar"
    private var frameW = 720
    private var frameH = 720
    private var centerX = 360
    private var centerY = 360
    private var roiRadius = 330
    private var centerTol = 5
    private var minArea = 150
    private var aspectMin = 0.45
    private var filterShape = true
    private var whiteMin = 200
    private var whiteSMax = 60
    private var useRedBorder = false
    private var redSMin = 120
    private var redVMin = 80
    private var enlargeCircle = false

    // Password gate
    private var settingsVisible = false
    private var settingsUnlocked = false

    // Smoothing buffers
    private val smoothBuf = ArrayDeque<Triple<Double, Double, Double>>()
    private var smoothXY: Pair<Double, Double>? = null
    private var smoothR = 0.0
    private var missFrames = 0
    private var lastZoomFlag = false
    private var wasCentered = false

    // Calibration state
    private var calibrating = false
    private val calibSamples = mutableListOf<Pair<Double, Double>>()
    private var calibStartMs = 0L
    private val calibDurationMs = 1500L

    // Audio beep
    private var toneGen: ToneGenerator? = null

    // Reusable OpenCV kernels
    private lateinit var kernelOpen: Mat
    private lateinit var kernelClose: Mat

    // Reusable output bitmaps to avoid GC stutter
    private var outBitmap: Bitmap? = null
    private var maskBitmap: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Requirement 2: Keep phone screen awake continuously
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = getSharedPreferences("laser_settings", MODE_PRIVATE)
        loadSettings()

        opencvReady = OpenCVLoader.initLocal()
        if (opencvReady) {
            kernelOpen = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(5.0, 5.0))
            kernelClose = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(9.0, 9.0))
        } else {
            Toast.makeText(this, "OpenCV init failed", Toast.LENGTH_LONG).show()
        }

        try {
            toneGen = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
        } catch (_: Exception) {
        }

        setupUi()
        retranslate()
        initUsbCamera()
    }

    private fun sha256(s: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun verifyPasswordHash(input: String): Boolean {
        // Compute directly against "1265" SHA-256
        return sha256(input) == sha256("1265")
    }

    private fun initUsbCamera() {
        cameraHelper = CameraHelper().apply {
            setStateCallback(object : ICameraHelper.StateCallback {
                override fun onAttach(device: UsbDevice) {
                    runOnUiThread {
                        refreshDeviceList()
                        if (currentDevice == null) {
                            currentDevice = device
                            selectDevice(device)
                        }
                    }
                }

                override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) {
                    openCamera()
                }

                override fun onCameraOpen(device: UsbDevice) {
                    currentDevice = device
                    val sizes = supportedSizeList
                    if (!sizes.isNullOrEmpty()) {
                        // Prefer 640x480 or 1280x720 for smooth real-time processing
                        val chosen = sizes.firstOrNull { it.width == 1280 && it.height == 720 }
                            ?: sizes.firstOrNull { it.width == 800 && it.height == 600 }
                            ?: sizes.firstOrNull { it.width == 640 && it.height == 480 }
                            ?: sizes.maxByOrNull { it.width * it.height }
                            ?: sizes.first()
                        previewWidth = chosen.width
                        previewHeight = chosen.height
                        try {
                            setPreviewSize(chosen)
                        } catch (_: Exception) {
                        }
                    }
                    setFrameCallback(frameCallback, UVCCamera.PIXEL_FORMAT_NV21)
                    startPreview()
                    runOnUiThread {
                        binding.tvInfo.text = if (lang == "ar") {
                            "متصل بكاميرا OTG: ${device.productName ?: device.deviceName}"
                        } else {
                            "OTG Connected: ${device.productName ?: device.deviceName}"
                        }
                    }
                }

                override fun onCameraClose(device: UsbDevice) {}

                override fun onDeviceClose(device: UsbDevice) {}

                override fun onDetach(device: UsbDevice) {
                    runOnUiThread {
                        if (currentDevice?.deviceId == device.deviceId) {
                            currentDevice = null
                            wasCentered = false
                        }
                        refreshDeviceList()
                        binding.tvInfo.text = if (lang == "ar") {
                            "تم فصل كاميرا OTG — وصّل الكاميرا"
                        } else {
                            "OTG Camera disconnected"
                        }
                    }
                }

                override fun onCancel(device: UsbDevice) {}
            })
        }
        refreshDeviceList()
    }

    private fun refreshDeviceList() {
        val helper = cameraHelper ?: return
        val list = try {
            helper.deviceList ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        usbDevices.clear()
        usbDevices.addAll(list)
        val names = if (usbDevices.isEmpty()) {
            listOf(if (lang == "ar") "لا توجد كاميرا OTG" else "No OTG Camera")
        } else {
            usbDevices.mapIndexed { idx, d ->
                "OTG ${idx + 1}: ${d.productName ?: d.deviceName}"
            }
        }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spCamera.adapter = adapter
        if (currentDevice == null && usbDevices.isNotEmpty()) {
            val firstDev = usbDevices.first()
            currentDevice = firstDev
            try {
                helper.selectDevice(firstDev)
            } catch (_: Exception) {
            }
        }
    }

    private val frameCallback = IFrameCallback { frame: ByteBuffer? ->
        if (!opencvReady || frame == null) return@IFrameCallback
        if (!isProcessing.compareAndSet(false, true)) return@IFrameCallback

        try {
            val buf = frame.duplicate()
            buf.rewind()
            val size = previewWidth * previewHeight * 3 / 2
            if (buf.remaining() < size) return@IFrameCallback
            val nv21 = ByteArray(size)
            buf.get(nv21, 0, size)

            val yuv = Mat(previewHeight + previewHeight / 2, previewWidth, CvType.CV_8UC1)
            yuv.put(0, 0, nv21)
            val bgr = Mat()
            Imgproc.cvtColor(yuv, bgr, Imgproc.COLOR_YUV2BGR_NV21)
            yuv.release()

            val fitted = fitFrame(bgr, frameW, frameH)
            bgr.release()

            processFrame(fitted)
            fitted.release()
        } catch (_: Exception) {
        } finally {
            isProcessing.set(false)
        }
    }

    private fun fitFrame(src: Mat, targetW: Int, targetH: Int): Mat {
        val fw = src.cols()
        val fh = src.rows()
        val targetRatio = targetW.toDouble() / targetH.toDouble()
        val srcRatio = fw.toDouble() / fh.toDouble()
        val roi: Rect = if (srcRatio > targetRatio) {
            val newW = (fh * targetRatio).roundToInt().coerceIn(1, fw)
            val x0 = max(0, (fw - newW) / 2)
            Rect(x0, 0, newW, fh)
        } else {
            val newH = (fw / targetRatio).roundToInt().coerceIn(1, fh)
            val y0 = max(0, (fh - newH) / 2)
            Rect(0, y0, fw, newH)
        }
        val cropped = Mat(src, roi)
        val out = Mat()
        if (cropped.cols() != targetW || cropped.rows() != targetH) {
            Imgproc.resize(cropped, out, Size(targetW.toDouble(), targetH.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
        } else {
            cropped.copyTo(out)
        }
        cropped.release()
        return out
    }

    /**
     * Requirement 1: Digital Zoom that NEVER interrupts the camera AND NEVER shifts the zoom center!
     * Uses symmetric border padding when (centerX, centerY) is close to an edge so the crosshair
     * remains locked at the exact center of the zoomed viewport.
     */
    private fun applyLockedZoom(src: Mat, cxOrig: Int, cyOrig: Int, zoomFactor: Double): Mat {
        val fw = src.cols()
        val fh = src.rows()
        val cropW = max(16, (fw / zoomFactor).roundToInt())
        val cropH = max(16, (fh / zoomFactor).roundToInt())
        val halfW = cropW / 2
        val halfH = cropH / 2

        val leftPad = max(0, halfW - cxOrig)
        val topPad = max(0, halfH - cyOrig)
        val rightPad = max(0, (cxOrig + cropW - halfW) - fw)
        val bottomPad = max(0, (cyOrig + cropH - halfH) - fh)

        val x1 = max(0, cxOrig - halfW)
        val y1 = max(0, cyOrig - halfH)
        val x2 = min(fw, cxOrig + cropW - halfW)
        val y2 = min(fh, cyOrig + cropH - halfH)

        val patch = Mat(src, Rect(x1, y1, max(1, x2 - x1), max(1, y2 - y1)))
        val padded = Mat()
        if (leftPad > 0 || topPad > 0 || rightPad > 0 || bottomPad > 0) {
            Core.copyMakeBorder(
                patch, padded,
                topPad, bottomPad, leftPad, rightPad,
                Core.BORDER_CONSTANT, Scalar(0.0, 0.0, 0.0)
            )
        } else {
            patch.copyTo(padded)
        }
        patch.release()

        val zoomed = Mat()
        Imgproc.resize(padded, zoomed, Size(fw.toDouble(), fh.toDouble()), 0.0, 0.0, Imgproc.INTER_CUBIC)
        padded.release()
        return zoomed
    }

    private fun maskWhite(hsv: Mat): Mat {
        val m = Mat()
        Core.inRange(
            hsv,
            Scalar(0.0, 0.0, whiteMin.toDouble()),
            Scalar(180.0, whiteSMax.toDouble(), 255.0),
            m
        )
        Imgproc.medianBlur(m, m, 5)
        Imgproc.morphologyEx(m, m, Imgproc.MORPH_OPEN, kernelOpen, Point(-1.0, -1.0), 2)
        Imgproc.morphologyEx(m, m, Imgproc.MORPH_CLOSE, kernelClose, Point(-1.0, -1.0), 2)
        return m
    }

    private fun maskRedHalo(hsv: Mat): Mat {
        val m1 = Mat()
        val m2 = Mat()
        val m = Mat()
        Core.inRange(hsv, Scalar(0.0, redSMin.toDouble(), redVMin.toDouble()), Scalar(15.0, 255.0, 255.0), m1)
        Core.inRange(hsv, Scalar(145.0, redSMin.toDouble(), redVMin.toDouble()), Scalar(180.0, 255.0, 255.0), m2)
        Core.bitwise_or(m1, m2, m)
        m1.release()
        m2.release()
        Imgproc.GaussianBlur(m, m, Size(5.0, 5.0), 0.0)
        Imgproc.morphologyEx(m, m, Imgproc.MORPH_OPEN, kernelOpen, Point(-1.0, -1.0), 1)
        Imgproc.morphologyEx(m, m, Imgproc.MORPH_CLOSE, kernelOpen, Point(-1.0, -1.0), 2)
        return m
    }

    private fun weightedCenter(contour: MatOfPoint, rows: Int, cols: Int): Point? {
        val r = Imgproc.boundingRect(contour)
        if (r.width <= 0 || r.height <= 0) return null
        val pad = 2
        val x0 = max(0, r.x - pad)
        val y0 = max(0, r.y - pad)
        val x1 = min(cols, r.x + r.width + pad)
        val y1 = min(rows, r.y + r.height + pad)
        val rw = x1 - x0
        val rh = y1 - y0
        if (rw <= 0 || rh <= 0) return null

        val roi = Mat.zeros(rh, rw, CvType.CV_8UC1)
        val pts = contour.toArray().map { Point(it.x - x0, it.y - y0) }.toTypedArray()
        val shifted = MatOfPoint(*pts)
        Imgproc.drawContours(roi, listOf(shifted), -1, Scalar(255.0), -1)
        shifted.release()

        val dist = Mat()
        Imgproc.distanceTransform(roi, dist, Imgproc.DIST_L2, 5)
        val total = Core.sumElems(dist).`val`[0]
        if (total <= 0.0) {
            roi.release()
            dist.release()
            val mom = Imgproc.moments(contour)
            if (mom.m00 == 0.0) return null
            return Point(mom.m10 / mom.m00, mom.m01 / mom.m00)
        }

        val data = FloatArray(rw * rh)
        dist.get(0, 0, data)
        var sumX = 0.0
        var sumY = 0.0
        for (y in 0 until rh) {
            val rowOff = y * rw
            for (x in 0 until rw) {
                val w = data[rowOff + x].toDouble()
                if (w > 0.0) {
                    sumX += x * w
                    sumY += y * w
                }
            }
        }
        roi.release()
        dist.release()
        return Point(sumX / total + x0, sumY / total + y0)
    }

    private fun processFrame(inputFrame: Mat) {
        val cxOrig = centerX
        val cyOrig = centerY
        val tolOrig = centerTol
        val roiROrig = roiRadius

        val zoomActive = enlargeCircle && !calibrating
        val zoomFactor = if (zoomActive) 2.0 else 1.0

        val frame = if (zoomActive) {
            applyLockedZoom(inputFrame, cxOrig, cyOrig, zoomFactor)
        } else {
            inputFrame.clone()
        }

        val fw = frame.cols()
        val fh = frame.rows()
        // When zoom is active with locked padding, crosshair stays strictly at center of viewport!
        val cx = if (zoomActive) fw / 2 else cxOrig
        val cy = if (zoomActive) fh / 2 else cyOrig
        val roiR = (roiROrig * zoomFactor).roundToInt()
        val tol = (tolOrig * zoomFactor).roundToInt()

        if (zoomActive != lastZoomFlag) {
            smoothBuf.clear()
            smoothXY = null
            lastZoomFlag = zoomActive
        }

        val hsv = Mat()
        Imgproc.cvtColor(frame, hsv, Imgproc.COLOR_BGR2HSV)
        val maskFull = maskWhite(hsv)

        val mask = if (calibrating) {
            maskFull.clone()
        } else {
            val roiMask = Mat.zeros(maskFull.size(), CvType.CV_8UC1)
            Imgproc.circle(roiMask, Point(cx.toDouble(), cy.toDouble()), roiR, Scalar(255.0), -1)
            val masked = Mat()
            Core.bitwise_and(maskFull, roiMask, masked)
            roiMask.release()
            masked
        }
        maskFull.release()

        // Draw center markers
        val roiColor = if (zoomActive) Scalar(255.0, 200.0, 0.0) else Scalar(180.0, 180.0, 60.0)
        Imgproc.circle(frame, Point(cx.toDouble(), cy.toDouble()), roiR, roiColor, if (zoomActive) 2 else 1, Imgproc.LINE_AA)
        Imgproc.circle(frame, Point(cx.toDouble(), cy.toDouble()), tol, Scalar(255.0, 255.0, 0.0), 2, Imgproc.LINE_AA)
        Imgproc.drawMarker(frame, Point(cx.toDouble(), cy.toDouble()), Scalar(255.0, 255.0, 0.0), Imgproc.MARKER_CROSS, 18, 1)

        if (zoomActive) {
            Imgproc.putText(frame, "ZOOM 2x (LOCKED)", Point(10.0, 56.0), Imgproc.FONT_HERSHEY_SIMPLEX, 0.75, Scalar(255.0, 200.0, 0.0), 2, Imgproc.LINE_AA)
        }

        // Find largest white contour
        val contours = mutableListOf<MatOfPoint>()
        val hierarchy = Mat()
        Imgproc.findContours(mask, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
        hierarchy.release()

        val areaMin = minArea * zoomFactor * zoomFactor
        val nTotal = contours.size
        var nArea = 0
        var nShape = 0
        var best: MatOfPoint? = null
        var bestArea = 0.0

        for (c in contours) {
            val a = Imgproc.contourArea(c)
            if (a < areaMin) continue
            nArea++
            if (filterShape) {
                val br = Imgproc.boundingRect(c)
                if (br.width <= 0 || br.height <= 0) continue
                val ratio = min(br.width, br.height).toDouble() / max(br.width, br.height).toDouble()
                if (ratio < aspectMin) {
                    nShape++
                    continue
                }
            }
            if (a > bestArea) {
                bestArea = a
                best = c
            }
        }

        val previewMask = if (useRedBorder) Mat.zeros(fh, fw, CvType.CV_8UC3) else Mat.zeros(fh, fw, CvType.CV_8UC1)
        var infoText: String

        if (best != null) {
            missFrames = 0
            val hullIdx = MatOfInt()
            Imgproc.convexHull(best, hullIdx)
            val bestArr = best.toArray()
            val hullPts = hullIdx.toArray().map { bestArr[it] }.toTypedArray()
            hullIdx.release()
            val hull = MatOfPoint(*hullPts)
            val hullArea = Imgproc.contourArea(hull)

            val center = weightedCenter(hull, fh, fw)
            val rawBx: Double
            val rawBy: Double
            if (center != null) {
                rawBx = center.x
                rawBy = center.y
            } else {
                val m = Imgproc.moments(hull)
                rawBx = if (m.m00 != 0.0) m.m10 / m.m00 else cx.toDouble()
                rawBy = if (m.m00 != 0.0) m.m01 / m.m00 else cy.toDouble()
            }

            val mc = Point()
            val rArr = FloatArray(1)
            val hull2f = org.opencv.core.MatOfPoint2f(*hullPts)
            Imgproc.minEnclosingCircle(hull2f, mc, rArr)
            hull2f.release()
            val rawR = rArr[0].toDouble()

            smoothBuf.addLast(Triple(rawBx, rawBy, rawR))
            while (smoothBuf.size > 7) smoothBuf.removeFirst()

            val medX = median(smoothBuf.map { it.first })
            val medY = median(smoothBuf.map { it.second })
            val medR = median(smoothBuf.map { it.third })

            val cur = smoothXY
            if (cur == null) {
                smoothXY = Pair(medX, medY)
                smoothR = medR
            } else {
                val alpha = 0.25
                smoothXY = Pair(
                    alpha * medX + (1.0 - alpha) * cur.first,
                    alpha * medY + (1.0 - alpha) * cur.second
                )
                smoothR = alpha * medR + (1.0 - alpha) * smoothR
            }

            val bx = smoothXY!!.first
            val by = smoothXY!!.second
            val bi = Point(bx, by)

            if (calibrating) {
                calibSamples.add(Pair(rawBx, rawBy))
            }

            val ex = bx - cx
            val ey = by - cy
            val dist = sqrt(ex * ex + ey * ey)
            val centered = dist <= tol

            if (centered && !wasCentered) {
                playBeep()
            }
            wasCentered = centered

            val color = if (centered) Scalar(0.0, 220.0, 0.0) else Scalar(0.0, 60.0, 255.0)
            Imgproc.drawContours(previewMask, listOf(hull), -1, if (useRedBorder) Scalar(255.0, 255.0, 255.0) else Scalar(255.0), -1)

            // Optional Red Border / Halo
            var redInfo = ""
            if (useRedBorder) {
                val redMaskFull = maskRedHalo(hsv)
                val redMask = if (calibrating) {
                    redMaskFull.clone()
                } else {
                    val rm = Mat.zeros(redMaskFull.size(), CvType.CV_8UC1)
                    Imgproc.circle(rm, Point(cx.toDouble(), cy.toDouble()), roiR, Scalar(255.0), -1)
                    val out = Mat()
                    Core.bitwise_and(redMaskFull, rm, out)
                    rm.release()
                    out
                }
                redMaskFull.release()

                val rCnts = mutableListOf<MatOfPoint>()
                val rH = Mat()
                Imgproc.findContours(redMask, rCnts, rH, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
                rH.release()

                var bestRc: MatOfPoint? = null
                var bestRa = 0.0
                for (rc in rCnts) {
                    val ra = Imgproc.contourArea(rc)
                    if (ra < areaMin) continue
                    val rc2f = org.opencv.core.MatOfPoint2f(*rc.toArray())
                    val inside = Imgproc.pointPolygonTest(rc2f, bi, false) >= 0
                    rc2f.release()
                    if (inside && ra > bestRa) {
                        bestRa = ra
                        bestRc = rc
                    }
                }
                if (bestRc != null) {
                    val rHullIdx = MatOfInt()
                    Imgproc.convexHull(bestRc, rHullIdx)
                    val rArrAll = bestRc.toArray()
                    val rHullPts = rHullIdx.toArray().map { rArrAll[it] }.toTypedArray()
                    rHullIdx.release()
                    val rHull = MatOfPoint(*rHullPts)
                    val rCenter = weightedCenter(rHull, fh, fw)
                    if (rCenter != null) {
                        Imgproc.drawContours(frame, listOf(rHull), -1, Scalar(0.0, 0.0, 255.0), 2, Imgproc.LINE_AA)
                        Imgproc.drawContours(previewMask, listOf(rHull), -1, Scalar(0.0, 0.0, 220.0), 2)
                        Imgproc.drawMarker(frame, rCenter, Scalar(255.0, 0.0, 255.0), Imgproc.MARKER_TILTED_CROSS, 18, 2)
                        Imgproc.line(frame, bi, rCenter, Scalar(255.0, 0.0, 255.0), 1, Imgproc.LINE_AA)
                        val wrDx = bx - rCenter.x
                        val wrDy = by - rCenter.y
                        val wrD = sqrt(wrDx * wrDx + wrDy * wrDy)
                        redInfo = String.format(Locale.US, "\nW↔R: dx %+.1f dy %+.1f (%.1fpx)", wrDx, wrDy, wrD)
                    }
                    rHull.release()
                }
                rCnts.forEach { it.release() }
                redMask.release()
            }

            Imgproc.drawContours(frame, listOf(hull), -1, color, 2, Imgproc.LINE_AA)
            Imgproc.circle(frame, bi, smoothR.roundToInt() + 6, color, 3, Imgproc.LINE_AA)
            Imgproc.circle(frame, bi, 4, color, -1)

            if (!centered) {
                Imgproc.arrowedLine(frame, bi, Point(cx.toDouble(), cy.toDouble()), Scalar(0.0, 200.0, 255.0), 2, Imgproc.LINE_AA, 0, 0.2)
            }

            // HUD Banner
            val hudW = min(480, fw - 20)
            val hudH = 92
            val hudX = (fw - hudW) / 2
            val hudY = fh - hudH - 12
            val overlay = frame.clone()
            Imgproc.rectangle(overlay, Point(hudX.toDouble(), hudY.toDouble()), Point((hudX + hudW).toDouble(), (hudY + hudH).toDouble()), Scalar(20.0, 20.0, 20.0), -1)
            Core.addWeighted(overlay, 0.85, frame, 0.15, 0.0, frame)
            overlay.release()

            if (centered) {
                Imgproc.putText(frame, "CENTERED  OK", Point((hudX + 75).toDouble(), (hudY + 60).toDouble()), Imgproc.FONT_HERSHEY_SIMPLEX, 1.2, Scalar(0.0, 220.0, 0.0), 3, Imgproc.LINE_AA)
            } else {
                Imgproc.putText(frame, "NOT CENTERED", Point((hudX + 100).toDouble(), (hudY + 38).toDouble()), Imgproc.FONT_HERSHEY_SIMPLEX, 0.9, Scalar(0.0, 60.0, 255.0), 2, Imgproc.LINE_AA)
                val dir = buildString {
                    if (ex < -tol) append("LEFT ")
                    else if (ex > tol) append("RIGHT ")
                    if (ey < -tol) append("UP ")
                    else if (ey > tol) append("DOWN ")
                }.trim()
                Imgproc.putText(frame, String.format(Locale.US, "%s  |  %.1f px", dir, dist), Point((hudX + 70).toDouble(), (hudY + 74).toDouble()), Imgproc.FONT_HERSHEY_SIMPLEX, 0.7, Scalar(0.0, 200.0, 255.0), 2, Imgproc.LINE_AA)
            }

            val modeLabel = if (useRedBorder) "White+Red" else "White"
            infoText = String.format(
                Locale.US,
                "Mode: %s | %dx%d%s\ndx: %+.1f px  dy: %+.1f px  Dist: %.1f px\nArea: %d px² | ROI: %d px | Blobs: %d (✓%d ✗%d)%s",
                modeLabel, fw, fh, if (zoomActive) " [Z2x]" else "",
                ex, ey, dist, hullArea.toInt(), roiR, nTotal, nArea, nShape, redInfo
            )
            hull.release()
        } else {
            wasCentered = false
            missFrames++
            if (missFrames > 8) {
                smoothBuf.clear()
                smoothXY = null
            }
            Imgproc.putText(frame, "NO WHITE REGION IN ROI", Point(10.0, 28.0), Imgproc.FONT_HERSHEY_SIMPLEX, 0.7, Scalar(0.0, 60.0, 255.0), 2, Imgproc.LINE_AA)
            infoText = "Mode: ${if (useRedBorder) "White+Red" else "White"} | ${fw}x${fh}\nNo white region in ROI | Blobs: $nTotal (✓$nArea ✗$nShape)"
        }

        // Calibration progress check
        if (calibrating) {
            val elapsed = System.currentTimeMillis() - calibStartMs
            val n = calibSamples.size
            if (elapsed >= calibDurationMs && n >= 10) {
                finishCalibration()
            } else {
                Imgproc.putText(
                    frame,
                    String.format(Locale.US, "CALIBRATING... %d samples (%.1fs)", n, elapsed / 1000.0),
                    Point(10.0, 90.0),
                    Imgproc.FONT_HERSHEY_SIMPLEX, 0.65, Scalar(255.0, 200.0, 0.0), 2, Imgproc.LINE_AA
                )
            }
        }

        Imgproc.putText(frame, "M. teama | 01093087546", Point(10.0, (fh - 10).toDouble()), Imgproc.FONT_HERSHEY_SIMPLEX, 0.45, Scalar(150.0, 150.0, 150.0), 1, Imgproc.LINE_AA)

        // Convert main frame to Bitmap
        val rgba = Mat()
        Imgproc.cvtColor(frame, rgba, Imgproc.COLOR_BGR2RGBA)
        if (outBitmap == null || outBitmap?.width != fw || outBitmap?.height != fh) {
            outBitmap = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        }
        Utils.matToBitmap(rgba, outBitmap)
        rgba.release()

        // Convert mask preview when settings drawer is open
        var showMask: Bitmap? = null
        if (settingsVisible) {
            val mSmall = Mat()
            Imgproc.resize(previewMask, mSmall, Size(160.0, 120.0))
            val mRgba = Mat()
            if (mSmall.channels() == 1) {
                Imgproc.cvtColor(mSmall, mRgba, Imgproc.COLOR_GRAY2RGBA)
            } else {
                Imgproc.cvtColor(mSmall, mRgba, Imgproc.COLOR_BGR2RGBA)
            }
            if (maskBitmap == null) {
                maskBitmap = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
            }
            Utils.matToBitmap(mRgba, maskBitmap)
            mSmall.release()
            mRgba.release()
            showMask = maskBitmap
        }

        contours.forEach { it.release() }
        mask.release()
        hsv.release()
        previewMask.release()
        frame.release()

        val bmp = outBitmap
        runOnUiThread {
            if (bmp != null) binding.ivCamera.setImageBitmap(bmp)
            if (showMask != null) binding.ivMask.setImageBitmap(showMask)
            binding.tvInfo.text = infoText
        }
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[mid - 1] + sorted[mid]) / 2.0 else sorted[mid]
    }

    private fun playBeep() {
        try {
            toneGen?.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
        } catch (_: Exception) {
        }
    }

    private fun startCalibration() {
        if (calibrating) return
        if (currentDevice == null) {
            Toast.makeText(this, if (lang == "ar") "الكاميرا غير متصلة" else "No OTG camera", Toast.LENGTH_SHORT).show()
            return
        }
        calibrating = true
        calibSamples.clear()
        calibStartMs = System.currentTimeMillis()
        Toast.makeText(this, if (lang == "ar") "جارٍ المعايرة..." else "Calibrating...", Toast.LENGTH_SHORT).show()
    }

    private fun finishCalibration() {
        calibrating = false
        val samples = calibSamples.toList()
        calibSamples.clear()
        if (samples.size < 5) {
            runOnUiThread {
                Toast.makeText(this, if (lang == "ar") "لم يُكتشف الأبيض" else "No white region detected", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val avgX = median(samples.map { it.first }).roundToInt().coerceIn(0, frameW)
        val avgY = median(samples.map { it.second }).roundToInt().coerceIn(0, frameH)
        centerX = avgX
        centerY = avgY
        runOnUiThread {
            binding.sbCenterX.progress = centerX
            binding.sbCenterY.progress = centerY
            updateSliderLabels()
            Toast.makeText(this, "✓ ($avgX, $avgY)", Toast.LENGTH_SHORT).show()
        }
    }

    // ==================== UI & SETTINGS ====================
    private fun setupUi() {
        binding.cbZoom.isChecked = enlargeCircle
        binding.cbZoom.setOnCheckedChangeListener { _, isChecked ->
            enlargeCircle = isChecked
        }

        binding.btnCalibrate.setOnClickListener { startCalibration() }

        binding.btnSettings.setOnClickListener {
            if (settingsVisible) {
                binding.settingsPanel.visibility = View.GONE
                settingsVisible = false
                retranslate()
            } else {
                if (!settingsUnlocked) {
                    askPassword {
                        settingsUnlocked = true
                        binding.settingsPanel.visibility = View.VISIBLE
                        settingsVisible = true
                        retranslate()
                    }
                } else {
                    binding.settingsPanel.visibility = View.VISIBLE
                    settingsVisible = true
                    retranslate()
                }
            }
        }

        binding.btnSaveSettings.setOnClickListener {
            saveSettings()
            Toast.makeText(this, if (lang == "ar") "✓ تم الحفظ" else "✓ Saved", Toast.LENGTH_SHORT).show()
        }

        binding.rgLang.setOnCheckedChangeListener { _, checkedId ->
            lang = if (checkedId == R.id.rbAr) "ar" else "en"
            retranslate()
        }

        binding.btnRefreshCam.setOnClickListener {
            refreshDeviceList()
        }

        binding.spCamera.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position in usbDevices.indices) {
                    val dev = usbDevices[position]
                    if (dev.deviceId != currentDevice?.deviceId) {
                        currentDevice = dev
                        cameraHelper?.selectDevice(dev)
                    }
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.etFrameW.setText(frameW.toString())
        binding.etFrameH.setText(frameH.toString())
        binding.btnApplySize.setOnClickListener {
            val fw = binding.etFrameW.text.toString().toIntOrNull()
            val fh = binding.etFrameH.text.toString().toIntOrNull()
            if (fw == null || fh == null || fw !in 320..1600 || fh !in 320..1600) {
                Toast.makeText(this, if (lang == "ar") "قيمة بين 320 و 1600" else "Enter 320 to 1600", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            frameW = fw
            frameH = fh
            val maxRoi = min(fw, fh) / 2
            binding.sbCenterX.max = fw
            binding.sbCenterY.max = fh
            binding.sbRoiRadius.max = maxRoi
            centerX = centerX.coerceIn(0, fw)
            centerY = centerY.coerceIn(0, fh)
            roiRadius = roiRadius.coerceIn(30, maxRoi)
            binding.sbCenterX.progress = centerX
            binding.sbCenterY.progress = centerY
            binding.sbRoiRadius.progress = roiRadius
            updateSliderLabels()
            Toast.makeText(this, "✓ ${fw}×${fh}", Toast.LENGTH_SHORT).show()
        }

        // Sliders
        binding.sbWhiteV.progress = (whiteMin - 100).coerceIn(0, 155)
        binding.sbWhiteS.progress = whiteSMax.coerceIn(0, 180)
        binding.cbRedBorder.isChecked = useRedBorder
        binding.sbRedS.progress = (redSMin - 30).coerceIn(0, 225)
        binding.sbRedV.progress = (redVMin - 20).coerceIn(0, 235)
        binding.sbMinArea.progress = (minArea - 1).coerceIn(0, 1999)
        binding.sbRoundness.progress = (aspectMin / 0.05).roundToInt().coerceIn(0, 20)
        binding.cbFilterShape.isChecked = filterShape

        val maxRoi = min(frameW, frameH) / 2
        binding.sbCenterX.max = frameW
        binding.sbCenterY.max = frameH
        binding.sbRoiRadius.max = maxRoi
        binding.sbCenterX.progress = centerX.coerceIn(0, frameW)
        binding.sbCenterY.progress = centerY.coerceIn(0, frameH)
        binding.sbRoiRadius.progress = roiRadius.coerceIn(30, maxRoi)
        binding.sbDeadband.progress = centerTol.coerceIn(0, 100)

        fun onSeek(sb: SeekBar, fn: (Int) -> Unit) {
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        fn(progress)
                        updateSliderLabels()
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }

        onSeek(binding.sbWhiteV) { whiteMin = it + 100 }
        onSeek(binding.sbWhiteS) { whiteSMax = it }
        onSeek(binding.sbRedS) { redSMin = it + 30 }
        onSeek(binding.sbRedV) { redVMin = it + 20 }
        onSeek(binding.sbMinArea) { minArea = it + 1 }
        onSeek(binding.sbRoundness) { aspectMin = it * 0.05 }
        onSeek(binding.sbCenterX) { centerX = it }
        onSeek(binding.sbCenterY) { centerY = it }
        onSeek(binding.sbRoiRadius) { roiRadius = max(30, it) }
        onSeek(binding.sbDeadband) { centerTol = it }

        binding.cbRedBorder.setOnCheckedChangeListener { _, checked -> useRedBorder = checked }
        binding.cbFilterShape.setOnCheckedChangeListener { _, checked -> filterShape = checked }

        binding.btnResetCenter.setOnClickListener {
            centerX = frameW / 2
            centerY = frameH / 2
            binding.sbCenterX.progress = centerX
            binding.sbCenterY.progress = centerY
            updateSliderLabels()
        }

        if (lang == "ar") binding.rbAr.isChecked = true else binding.rbEn.isChecked = true
        updateSliderLabels()
    }

    private fun askPassword(onUnlocked: () -> Unit) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "••••"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            textAlignment = View.TEXT_ALIGNMENT_CENTER
        }
        AlertDialog.Builder(this)
            .setTitle(if (lang == "ar") "🔒 الإعدادات مقفولة" else "🔒 Settings Locked")
            .setMessage(if (lang == "ar") "أدخل الباسورد لفتح الإعدادات:" else "Enter password to open settings:")
            .setView(input)
            .setPositiveButton(if (lang == "ar") "فتح" else "Open") { _, _ ->
                if (verifyPasswordHash(input.text.toString())) {
                    onUnlocked()
                } else {
                    Toast.makeText(this, if (lang == "ar") "✗ باسورد غلط" else "✗ Wrong password", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(if (lang == "ar") "إلغاء" else "Cancel", null)
            .show()
    }

    private fun retranslate() {
        val ar = lang == "ar"
        binding.tvHeader.text = if (ar) "🎯  دليل الليزر" else "🎯  LASER GUIDE"
        binding.btnSettings.text = if (settingsVisible) (if (ar) "✕ إغلاق" else "✕ Close") else (if (ar) "⚙ الإعدادات" else "⚙ Settings")
        binding.cbZoom.text = if (ar) "⭕ تكبير (Zoom 2x)" else "⭕ Digital Zoom (2x)"
        binding.lblLive.text = if (ar) "📊  البيانات المباشرة" else "📊  LIVE DATA"
        binding.lblCalibSection.text = if (ar) "🎯  المعايرة التلقائية" else "🎯  Auto Calibration"
        binding.btnSaveSettings.text = if (ar) "💾  حفظ الإعدادات" else "💾  Save Settings"
        binding.lblLang.text = if (ar) "🌐  اللغة" else "🌐  Language"
        binding.lblCamera.text = if (ar) "📷  كاميرا OTG" else "📷  OTG Camera"
        binding.lblMaskPreview.text = if (ar) "🔍  معاينة الأبيض" else "🔍  White Preview"
        binding.lblFrameSize.text = if (ar) "📐  أبعاد الشاشة (X × Y)" else "📐  Frame Size (X × Y)"
        binding.btnApplySize.text = if (ar) "تطبيق" else "Apply"
        binding.lblWhiteSection.text = if (ar) "⚪  ضبط الأبيض" else "⚪  White Tuning"
        binding.lblRedSection.text = if (ar) "🔴  ضبط الحدود الحمراء" else "🔴  Red Border Tuning"
        binding.cbRedBorder.text = if (ar) "🔴  إضافة الحدود الحمراء (الهالة)" else "🔴  Show Red Border (Halo)"
        binding.lblFilterSection.text = if (ar) "🧹  إزالة النقط الصغيرة" else "🧹  Small Dot Filtering"
        binding.cbFilterShape.text = if (ar) "تفعيل فلتر الاستدارة" else "Enable roundness filter"
        binding.lblCentering.text = if (ar) "🎯  السنترة" else "🎯  Centering"
        binding.btnResetCenter.text = if (ar) "⟲  إعادة ضبط المركز" else "⟲  Reset Center"
        binding.btnCalibrate.text = if (ar) "⟲  معايرة السنتر (X, Y)" else "⟲  Calibrate Center (X, Y)"
        binding.tvCredit.text = if (ar) "تصميم المهندس محمد طعيمه" else "Designed by Eng. Mohamed Teama"
        binding.tvPhone.text = "📞  01093087546"
        updateSliderLabels()
    }

    private fun updateSliderLabels() {
        val ar = lang == "ar"
        binding.tvWhiteV.text = (if (ar) "سطوع الأبيض: " else "White brightness (V): ") + whiteMin
        binding.tvWhiteS.text = (if (ar) "تشبع الأبيض (أقصى): " else "White saturation max (S): ") + whiteSMax
        binding.tvRedS.text = (if (ar) "تشبع الأحمر (أدنى): " else "Red saturation min: ") + redSMin
        binding.tvRedV.text = (if (ar) "سطوع الأحمر (أدنى): " else "Red brightness min: ") + redVMin
        binding.tvMinArea.text = (if (ar) "أقل مساحة: " else "Min Area: ") + minArea
        binding.tvRoundness.text = String.format(Locale.US, "%s%.2f", if (ar) "الاستدارة: " else "Roundness: ", aspectMin)
        binding.tvCenterX.text = (if (ar) "المركز X: " else "Center X: ") + centerX
        binding.tvCenterY.text = (if (ar) "المركز Y: " else "Center Y: ") + centerY
        binding.tvRoiRadius.text = (if (ar) "نصف قطر ROI: " else "ROI Radius: ") + roiRadius
        binding.tvDeadband.text = (if (ar) "التسامح: " else "Deadband: ") + centerTol
    }

    private fun saveSettings() {
        prefs.edit()
            .putString("lang", lang)
            .putInt("frame_w", frameW)
            .putInt("frame_h", frameH)
            .putInt("center_x", centerX)
            .putInt("center_y", centerY)
            .putInt("roi_radius", roiRadius)
            .putInt("center_tol", centerTol)
            .putInt("min_area", minArea)
            .putFloat("aspect_min", aspectMin.toFloat())
            .putBoolean("filter_shape", filterShape)
            .putInt("white_min", whiteMin)
            .putInt("white_s_max", whiteSMax)
            .putBoolean("use_red_border", useRedBorder)
            .putInt("red_s_min", redSMin)
            .putInt("red_v_min", redVMin)
            .putBoolean("enlarge_circle", enlargeCircle)
            .apply()
    }

    private fun loadSettings() {
        lang = prefs.getString("lang", "ar") ?: "ar"
        frameW = prefs.getInt("frame_w", 720).coerceIn(320, 1600)
        frameH = prefs.getInt("frame_h", 720).coerceIn(320, 1600)
        val maxRoi = min(frameW, frameH) / 2
        centerX = prefs.getInt("center_x", frameW / 2).coerceIn(0, frameW)
        centerY = prefs.getInt("center_y", frameH / 2).coerceIn(0, frameH)
        roiRadius = prefs.getInt("roi_radius", min(330, maxRoi)).coerceIn(30, maxRoi)
        centerTol = prefs.getInt("center_tol", 5).coerceIn(0, 100)
        minArea = prefs.getInt("min_area", 150).coerceIn(1, 2000)
        aspectMin = prefs.getFloat("aspect_min", 0.45f).toDouble().coerceIn(0.0, 1.0)
        filterShape = prefs.getBoolean("filter_shape", true)
        whiteMin = prefs.getInt("white_min", 200).coerceIn(100, 255)
        whiteSMax = prefs.getInt("white_s_max", 60).coerceIn(0, 180)
        useRedBorder = prefs.getBoolean("use_red_border", false)
        redSMin = prefs.getInt("red_s_min", 120).coerceIn(30, 255)
        redVMin = prefs.getInt("red_v_min", 80).coerceIn(20, 255)
        enlargeCircle = prefs.getBoolean("enlarge_circle", false)
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            cameraHelper?.release()
        } catch (_: Exception) {
        }
        try {
            toneGen?.release()
        } catch (_: Exception) {
        }
    }
}
