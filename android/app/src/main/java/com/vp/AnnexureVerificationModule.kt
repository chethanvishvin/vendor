package com.vp

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.ExifInterface
import android.net.Uri
import android.util.Log
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableMap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class AnnexureVerificationModule(private val reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    override fun getName(): String = "AnnexureVerificationModule"

    private val workerExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var tfliteInterpreter: Interpreter? = null
    private val tfliteLock = Any()

    override fun invalidate() {
        workerExecutor.shutdown()
        synchronized(tfliteLock) {
            try {
                tfliteInterpreter?.close()
            } catch (_: Exception) {
            }
            tfliteInterpreter = null
        }
        super.invalidate()
    }

    private data class YoloBox(
        val classId: Int,
        val conf: Float,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val centerY: Float get() = (top + bottom) * 0.5f
    }

    private data class YoloVerifyResult(
        val hasSignature: Boolean,
        val hasSeal: Boolean,
        val bestSignatureConf: Float,
        val bestSealConf: Float,
        val signatureCount: Int,
        val sealCount: Int
    )

    private data class SealAnalysisResult(
        val hasSeal: Boolean,
        val hasSignature: Boolean,
        val isPaperBackground: Boolean,
        val isBlurry: Boolean = false,
        val totalBluePixels: Int,
        val bestWindowBluePixels: Int,
        val clusterWidth: Int,
        val clusterHeight: Int,
        val activeSubCells: Int,
        val reason: String
    )

    private data class InkComponent(
        val area: Int,
        val minX: Int,
        val minY: Int,
        val maxX: Int,
        val maxY: Int
    ) {
        val width: Int get() = maxX - minX + 1
        val height: Int get() = maxY - minY + 1
        val centerX: Float get() = (minX + maxX) / 2f
        val centerY: Float get() = (minY + maxY) / 2f
    }

    @ReactMethod
    fun verifyAnnexurePhoto(imageUri: String, options: ReadableMap?, promise: Promise) {
        workerExecutor.execute {
            var bitmap: Bitmap? = null
            try {
                bitmap = loadUprightBitmap(imageUri)
                if (bitmap == null) {
                    rejectWithVerificationError(
                        promise,
                        "UNREADABLE_IMAGE",
                        "Unable to read the captured Annexure image. Please retake the photo."
                    )
                    return@execute
                }

                if (bitmap.width < 250 || bitmap.height < 250) {
                    rejectWithVerificationError(
                        promise,
                        "LOW_RESOLUTION",
                        "Photo resolution is too low. Please retake a clear full-page photo of the Annexure-11."
                    )
                    return@execute
                }

                val qualityIssue = checkImageSharpnessAndLighting(bitmap)
                if (qualityIssue != null) {
                    val code = if (qualityIssue.contains("blurry", ignoreCase = true)) "BLURRY_IMAGE" else "POOR_LIGHTING"
                    rejectWithVerificationError(promise, code, qualityIssue)
                    return@execute
                }

                val stationName = options?.let {
                    if (it.hasKey("stationName") && !it.isNull("stationName")) it.getString("stationName") else null
                }?.trim() ?: ""

                val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                val inputImage = InputImage.fromBitmap(bitmap, 0)

                val capturedBitmap = bitmap
                recognizer.process(inputImage)
                    .addOnSuccessListener { visionText ->
                        workerExecutor.execute {
                            var workingBitmap = capturedBitmap
                            try {
                                val rotationNeeded = detectUprightRotationDegrees(visionText)
                                if (rotationNeeded != 0) {
                                    val rotated = rotateBitmap(workingBitmap, rotationNeeded.toFloat())
                                    if (rotated != workingBitmap) {
                                        workingBitmap.recycle()
                                        workingBitmap = rotated
                                    }
                                    val reInput = InputImage.fromBitmap(workingBitmap, 0)
                                    val finalBitmap = workingBitmap
                                    recognizer.process(reInput)
                                        .addOnSuccessListener { uprightText ->
                                            workerExecutor.execute {
                                                try {
                                                    evaluateRecognizedAnnexure(
                                                        finalBitmap,
                                                        uprightText,
                                                        stationName,
                                                        promise
                                                    )
                                                } catch (e: Exception) {
                                                    rejectWithVerificationError(
                                                        promise,
                                                        "VERIFICATION_ERROR",
                                                        e.message ?: "Failed to verify Annexure-11 document."
                                                    )
                                                } finally {
                                                    if (!finalBitmap.isRecycled) {
                                                        finalBitmap.recycle()
                                                    }
                                                }
                                            }
                                        }
                                        .addOnFailureListener { err ->
                                            if (!finalBitmap.isRecycled) {
                                                finalBitmap.recycle()
                                            }
                                            rejectWithVerificationError(
                                                promise,
                                                "OCR_FAILED",
                                                err.message ?: "OCR could not process the Annexure photo. Please retake clearly."
                                            )
                                        }
                                    return@execute
                                }

                                evaluateRecognizedAnnexure(
                                    workingBitmap,
                                    visionText,
                                    stationName,
                                    promise
                                )
                                if (!workingBitmap.isRecycled) {
                                    workingBitmap.recycle()
                                }
                            } catch (e: Exception) {
                                if (!workingBitmap.isRecycled) {
                                    workingBitmap.recycle()
                                }
                                rejectWithVerificationError(
                                    promise,
                                    "VERIFICATION_ERROR",
                                    e.message ?: "Failed to verify Annexure-11 document."
                                )
                            }
                        }
                    }
                    .addOnFailureListener { err ->
                        if (!capturedBitmap.isRecycled) {
                            capturedBitmap.recycle()
                        }
                        rejectWithVerificationError(
                            promise,
                            "OCR_FAILED",
                            err.message ?: "OCR could not process the Annexure photo. Please retake clearly."
                        )
                    }
            } catch (e: Exception) {
                bitmap?.let {
                    if (!it.isRecycled) it.recycle()
                }
                rejectWithVerificationError(
                    promise,
                    "VERIFICATION_ERROR",
                    e.message ?: "Failed to process Annexure image."
                )
            }
        }
    }

    private fun evaluateRecognizedAnnexure(
        bitmap: Bitmap,
        visionText: Text,
        stationName: String,
        promise: Promise
    ) {
        val fullText = visionText.text ?: ""
        val normalizedFull = normalizeText(fullText)
        val allLines = collectLines(visionText)

        if (normalizedFull.length < 160 || allLines.size < 6) {
            rejectWithVerificationError(
                promise,
                "TEXT_NOT_READABLE",
                "Image is not good — document text could not be read clearly by OCR. Please retake a sharp, well-lit photo of the full Annexure-11."
            )
            return
        }

        // 1. Confirm this is an Annexure-11 Work Completion Certificate
        val hasCompletionMarker =
            normalizedFull.contains("work completion") ||
                normalizedFull.contains("completion certificate") ||
                normalizedFull.contains("annexure 11") ||
                normalizedFull.contains("annexure11") ||
                normalizedFull.contains("annexure")

        val hasBodyMarker =
            normalizedFull.contains("sub total") ||
                normalizedFull.contains("subtotal") ||
                normalizedFull.contains("price schedule") ||
                normalizedFull.contains("clause 4") ||
                normalizedFull.contains("tested and commissioned") ||
                normalizedFull.contains("resilient network") ||
                normalizedFull.contains("substation in charge") ||
                normalizedFull.contains("substation incharge") ||
                normalizedFull.contains("superintending engineer")

        if (!hasCompletionMarker || !hasBodyMarker) {
            rejectWithVerificationError(
                promise,
                "NOT_ANNEXURE",
                "Image is not good or is not a valid Annexure-11 Work Completion Certificate. Please capture the full signed and sealed Annexure-11 page clearly."
            )
            return
        }

        // 2. Confirm this Annexure belongs to the selected station
        if (stationName.isNotBlank()) {
            val subjectRegionText = extractSubjectRegionText(allLines, normalizedFull)
            val matchedInSubject = doesStationMatch(stationName, subjectRegionText)
            val matchedAnywhere = matchedInSubject || doesStationMatch(stationName, normalizedFull)

            if (!matchedAnywhere) {
                rejectWithVerificationError(
                    promise,
                    "STATION_MISMATCH",
                    "Station mismatch: this Annexure-11 does not match \"$stationName\". Please upload the certificate for $stationName."
                )
                return
            }
        }

        // 3. Locate the Seal & Sign region strictly BELOW clause b. ("Sub Total - D of Price schedule clause 4")
        val roiRect = findSealAndSignRoi(bitmap.width, bitmap.height, allLines)
        Log.d("AnnexureVerify", "Bitmap=${bitmap.width}x${bitmap.height}, station=$stationName, roi=$roiRect")
        if (roiRect == null || roiRect.width() < 80 || roiRect.height() < 30) {
            rejectWithVerificationError(
                promise,
                "CLAUSE_ANCHOR_NOT_FOUND",
                "Could not locate the bottom signature & seal area below 'Price schedule clause 4'. Please capture the full lower half of the Annexure-11 clearly."
            )
            return
        }

        // 4. Verify ROI paper background & bottom sharpness first
        val roiQualityErr = checkRoiPaperAndSharpness(bitmap, roiRect)
        if (roiQualityErr != null) {
            val errCode = if (roiQualityErr.contains("blurry", ignoreCase = true)) "BLURRY_IMAGE" else "INVALID_BACKGROUND"
            rejectWithVerificationError(promise, errCode, roiQualityErr)
            return
        }

        // 5. Stage 2: Run YOLOv8n TFLite Seal & Signature Detector (with fallback to heuristic CV if model unavailable)
        val yoloResult = detectYoloSealAndSign(bitmap, roiRect)

        if (yoloResult != null) {
            Log.d(
                "AnnexureVerify",
                "YOLOv8n result: hasSign=${yoloResult.hasSignature} (conf=${"%.2f".format(yoloResult.bestSignatureConf)}, n=${yoloResult.signatureCount}), hasSeal=${yoloResult.hasSeal} (conf=${"%.2f".format(yoloResult.bestSealConf)}, n=${yoloResult.sealCount}), roi=$roiRect"
            )

            if (!yoloResult.hasSeal && !yoloResult.hasSignature) {
                rejectWithVerificationError(
                    promise,
                    "SEAL_AND_SIGN_MISSING",
                    "Image is not accepted — neither handwritten signature nor seal was detected. Both signature and seal are required."
                )
                return
            }

            if (!yoloResult.hasSeal) {
                rejectWithVerificationError(
                    promise,
                    "SEAL_NOT_DETECTED",
                    "Seal not detected. A signature alone cannot be accepted — both official seal (round or bar) and signature are required."
                )
                return
            }

            if (!yoloResult.hasSignature) {
                rejectWithVerificationError(
                    promise,
                    "SIGNATURE_NOT_DETECTED",
                    "Handwritten signature not detected. Both signature and seal are compulsory — please get it signed and re-upload."
                )
                return
            }

            val res = Arguments.createMap().apply {
                putBoolean("verified", true)
                putBoolean("hasSeal", true)
                putBoolean("hasSignature", true)
                putString("detectionEngine", "yolov8n_tflite")
                putDouble("signatureConfidence", yoloResult.bestSignatureConf.toDouble())
                putDouble("sealConfidence", yoloResult.bestSealConf.toDouble())
                putString("stationName", stationName)
                putString("message", "Annexure-11 verified (station matched, YOLOv8 detected signature and office seal).")
            }
            promise.resolve(res)
            return
        }

        // Fallback heuristic detector (only used if TFLite asset could not be loaded)
        val sealResult = detectSealInRoi(bitmap, roiRect, allLines)
        Log.d(
            "AnnexureVerify",
            "Heuristic fallback: hasSeal=${sealResult.hasSeal}, hasSign=${sealResult.hasSignature}, paper=${sealResult.isPaperBackground}, totalBlue=${sealResult.totalBluePixels}, bestWin=${sealResult.bestWindowBluePixels}, cluster=${sealResult.clusterWidth}x${sealResult.clusterHeight}, subCells=${sealResult.activeSubCells}, reason=${sealResult.reason}"
        )
        if (!sealResult.isPaperBackground) {
            rejectWithVerificationError(
                promise,
                "INVALID_BACKGROUND",
                "Image is not good — please place the Annexure-11 flat in clear lighting so the white paper, signature, and seal are clearly visible."
            )
            return
        }

        if (sealResult.isBlurry) {
            rejectWithVerificationError(
                promise,
                "BLURRY_IMAGE",
                sealResult.reason
            )
            return
        }

        if (!sealResult.hasSeal && !sealResult.hasSignature) {
            rejectWithVerificationError(
                promise,
                "SEAL_AND_SIGN_MISSING",
                "Neither handwritten signature nor office seal was detected below 'Price schedule clause 4'. Both signature and seal are required — please re-upload."
            )
            return
        }

        if (!sealResult.hasSeal) {
            rejectWithVerificationError(
                promise,
                "SEAL_NOT_DETECTED",
                sealResult.reason
            )
            return
        }

        if (!sealResult.hasSignature) {
            rejectWithVerificationError(
                promise,
                "SIGNATURE_NOT_DETECTED",
                "Handwritten signature not detected below 'Price schedule clause 4'. Both signature and office seal are compulsory — please get it signed and re-upload."
            )
            return
        }

        val res = Arguments.createMap().apply {
            putBoolean("verified", true)
            putBoolean("hasSeal", true)
            putBoolean("hasSignature", true)
            putString("detectionEngine", "heuristic_cv")
            putString("stationName", stationName)
            putInt("totalBluePixels", sealResult.totalBluePixels)
            putInt("bestWindowBluePixels", sealResult.bestWindowBluePixels)
            putInt("clusterWidth", sealResult.clusterWidth)
            putInt("clusterHeight", sealResult.clusterHeight)
            putInt("activeSubCells", sealResult.activeSubCells)
            putString("message", "Annexure-11 verified (station matched, signature and office seal detected).")
        }
        promise.resolve(res)
    }

    private fun findSealAndSignRoi(
        bitmapWidth: Int,
        bitmapHeight: Int,
        lines: List<Text.Line>
    ): Rect? {
        if (lines.isEmpty()) return null

        var avgLineHeight = 0f
        var lineCount = 0
        var minDocLeft = bitmapWidth
        var maxDocRight = 0

        var clauseBAnchorBottom = -1
        var clauseAOrIntroBottom = -1
        var signatureLineTop = -1
        var signatureLineBottom = -1

        for (line in lines) {
            val box = line.boundingBox ?: continue
            val norm = normalizeText(line.text)

            avgLineHeight += box.height().toFloat()
            lineCount++
            minDocLeft = min(minDocLeft, box.left)
            maxDocRight = max(maxDocRight, box.right)

            // Clause b. anchor: "b. The firm have successfully installed, Tested and commissioned as per Part-1 portion of Sub Total - D of Price schedule clause 4"
            val isClauseBLine =
                norm.contains("sub total d") ||
                    norm.contains("subtotal d") ||
                    norm.contains("sub total - d") ||
                    norm.contains("price schedule clause 4") ||
                    norm.contains("schedule clause 4") ||
                    norm.contains("clause 4") ||
                    norm.contains("tested and commissioned") ||
                    norm.contains("successfully installed")

            if (isClauseBLine) {
                clauseBAnchorBottom = max(clauseBAnchorBottom, box.bottom)
            }

            if (norm.contains("price schedule") || norm.contains("sub total") || norm.contains("bill of materials")) {
                clauseAOrIntroBottom = max(clauseAOrIntroBottom, box.bottom)
            }

            if (norm.contains("signature") ||
                norm.contains("substation in charge") ||
                norm.contains("substation incharge") ||
                norm.contains("je / ae") ||
                norm.contains("je ae")
            ) {
                if (signatureLineTop == -1 || box.top < signatureLineTop) {
                    signatureLineTop = box.top
                }
                signatureLineBottom = max(signatureLineBottom, box.bottom)
            }
        }

        val estLineHeight = if (lineCount > 0) max(14, (avgLineHeight / lineCount).toInt()) else max(18, bitmapHeight / 45)

        val topY = when {
            clauseBAnchorBottom > 0 -> clauseBAnchorBottom
            signatureLineTop > 0 -> max(0, signatureLineTop - estLineHeight * 7)
            clauseAOrIntroBottom > 0 -> clauseAOrIntroBottom + estLineHeight * 3
            else -> return null
        }

        // Extend all the way to the bottom of the page so seals stamped lower down are never clipped
        val bottomY = bitmapHeight

        if (bottomY - topY < estLineHeight * 2) {
            return null
        }

        val docWidth = max(maxDocRight - minDocLeft, (bitmapWidth * 0.5f).toInt())
        val sidePad = (docWidth * 0.15f).toInt()
        val leftX = max(0, min(minDocLeft - sidePad, (bitmapWidth * 0.05f).toInt()))
        val rightX = min(bitmapWidth, max(maxDocRight + sidePad, (bitmapWidth * 0.95f).toInt()))

        return Rect(leftX, max(0, topY), rightX, min(bitmapHeight, bottomY))
    }

    private fun detectSealInRoi(
        bitmap: Bitmap,
        roi: Rect,
        allLines: List<Text.Line>
    ): SealAnalysisResult {
        val width = roi.width()
        val height = roi.height()
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, roi.left, roi.top, width, height)

        val hsv = FloatArray(3)
        var paperLikeCount = 0
        var brightPaperCount = 0
        var paperRSum = 0L
        var paperGSum = 0L
        var paperBSum = 0L

        val gray = IntArray(width * height)

        // Pass 1: Grayscale + paper background estimation
        for (i in pixels.indices) {
            val px = pixels[i]
            val r = Color.red(px)
            val g = Color.green(px)
            val b = Color.blue(px)

            gray[i] = (0.299f * r + 0.587f * g + 0.114f * b).toInt()

            Color.RGBToHSV(r, g, b, hsv)
            val sat = hsv[1]
            val value = hsv[2]

            if (value >= 0.35f && sat <= 0.32f) {
                paperLikeCount++
                if (value >= 0.55f && sat <= 0.22f) {
                    brightPaperCount++
                    paperRSum += r
                    paperGSum += g
                    paperBSum += b
                }
            }
        }

        val paperRatio = paperLikeCount.toFloat() / pixels.size.toFloat()
        if (paperRatio < 0.25f) {
            return SealAnalysisResult(
                hasSeal = false,
                hasSignature = false,
                isPaperBackground = false,
                totalBluePixels = 0,
                bestWindowBluePixels = 0,
                clusterWidth = 0,
                clusterHeight = 0,
                activeSubCells = 0,
                reason = "Image is not good — document background is too dark or occluded."
            )
        }

        // Check sharpness specifically inside the bottom Sign & Seal ROI
        var roiLapSum = 0.0
        var roiLapSq = 0.0
        var roiLapCount = 0
        var ry = 1
        while (ry < height - 1) {
            var rx = 1
            while (rx < width - 1) {
                val idx = ry * width + rx
                val lap = (gray[idx - 1] + gray[idx + 1] + gray[idx - width] + gray[idx + width] - 4 * gray[idx]).toDouble()
                roiLapSum += lap
                roiLapSq += lap * lap
                roiLapCount++
                rx += 2
            }
            ry += 2
        }
        if (roiLapCount > 0) {
            val roiLapMean = roiLapSum / roiLapCount
            val roiLapVar = max(0.0, (roiLapSq / roiLapCount) - (roiLapMean * roiLapMean))
            Log.d("AnnexureVerify", "RoiLapVar=${roiLapVar.toInt()}")
            if (roiLapVar < 110.0) {
                return SealAnalysisResult(
                    hasSeal = false,
                    hasSignature = false,
                    isPaperBackground = true,
                    isBlurry = true,
                    totalBluePixels = 0,
                    bestWindowBluePixels = 0,
                    clusterWidth = 0,
                    clusterHeight = 0,
                    activeSubCells = 0,
                    reason = "Image is not good — the bottom signature & seal area is blurry. Please hold steady and retake a clear photo."
                )
            }
        }

        val avgPaperR = if (brightPaperCount > 0) (paperRSum / brightPaperCount).toFloat() else 215f
        val avgPaperG = if (brightPaperCount > 0) (paperGSum / brightPaperCount).toFloat() else 215f
        val avgPaperB = if (brightPaperCount > 0) (paperBSum / brightPaperCount).toFloat() else 215f
        val paperBMinusR = avgPaperB - avgPaperR
        val paperLum = 0.299f * avgPaperR + 0.587f * avgPaperG + 0.114f * avgPaperB

        // Build integral image of grayscale for O(1) 25x25 local-adaptive background subtraction
        val stride = width + 1
        val grayPrefix = LongArray((width + 1) * (height + 1))
        for (y in 0 until height) {
            var rowSum = 0L
            val rowOffset = y * width
            val pRowOffset = (y + 1) * stride
            val prevPRowOffset = y * stride
            for (x in 0 until width) {
                rowSum += gray[rowOffset + x]
                grayPrefix[pRowOffset + x + 1] = grayPrefix[prevPRowOffset + x + 1] + rowSum
            }
        }

        // Identify printed template label boxes ("Signature", "Substation In charge / JE / AE") inside ROI
        val templateLabelRects = collectTemplateLabelRectsInRoi(roi, allLines)

        // Pass 2: Build blue ink mask AND local-adaptive sharp non-template ink mask
        val blueMask = BooleanArray(width * height)
        val sharpInkMask = BooleanArray(width * height)
        var totalBluePixels = 0
        var totalSharpInkPixels = 0
        val rad = 12

        for (y in 0 until height) {
            val ay1 = max(0, y - rad)
            val ay2 = min(height - 1, y + rad)
            val rowOffset = y * width
            val absY = roi.top + y
            for (x in 0 until width) {
                val idx = rowOffset + x
                val px = pixels[idx]
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)

                Color.RGBToHSV(r, g, b, hsv)
                val hue = hsv[0]
                val sat = hsv[1]
                val value = hsv[2]

                val bMinusR = b - r
                val bMinusG = b - g
                val lum = gray[idx].toFloat()

                val isHsvBlue =
                    hue in 170f..285f &&
                        sat >= 0.10f &&
                        value in 0.06f..0.94f &&
                        bMinusR >= 6 &&
                        bMinusG >= -8

                val excessBlue = bMinusR - paperBMinusR
                val isWarmLightBlue =
                    hue in 170f..285f &&
                        bMinusR >= 5 &&
                        bMinusG >= -6 &&
                        excessBlue >= 18f &&
                        lum < (paperLum - 12f) &&
                        value >= 0.05f

                if (isHsvBlue || isWarmLightBlue) {
                    blueMask[idx] = true
                    totalBluePixels++
                }

                // Local-adaptive sharp ink (completely immune to smooth shadows; detects dark indigo & faded stamps)
                val ax1 = max(0, x - rad)
                val ax2 = min(width - 1, x + rad)
                val area = (ay2 - ay1 + 1) * (ax2 - ax1 + 1)
                val localSum =
                    grayPrefix[(ay2 + 1) * stride + (ax2 + 1)] -
                        grayPrefix[ay1 * stride + (ax2 + 1)] -
                        grayPrefix[(ay2 + 1) * stride + ax1] +
                        grayPrefix[ay1 * stride + ax1]
                val localMean = localSum.toFloat() / area.toFloat()

                if (lum < (localMean - 17f)) {
                    val absX = roi.left + x
                    val insideTemplateLabel = templateLabelRects.any { rect -> rect.contains(absX, absY) }
                    if (!insideTemplateLabel) {
                        sharpInkMask[idx] = true
                        totalSharpInkPixels++
                    }
                }
            }
        }

        val sharpPrefix = buildMaskPrefix(sharpInkMask, width, height, stride)

        // Extract 8-connected ink components inside ROI (fast primitive queue)
        val components = extractInkComponents(sharpInkMask, width, height)

        // Find densest stamp-sized sharp-ink window (46% x 30% of ROI width)
        val sharpWinW = min(width, max(100, (width * 0.46f).toInt()))
        val sharpWinH = min(height, max(60, (width * 0.30f).toInt()))
        val sharpSealEval = evaluateMaskWindow(
            mask = sharpInkMask,
            prefix = sharpPrefix,
            width = width,
            height = height,
            stride = stride,
            winW = sharpWinW,
            winH = sharpWinH
        )

        val winLeft = sharpSealEval.winX
        val winTop = sharpSealEval.winY
        val winRight = winLeft + min(sharpWinW, width - winLeft) - 1
        val winBottom = winTop + min(sharpWinH, height - winTop) - 1

        val glyphLimit = max(24, (width * 0.065f).toInt())
        val ringMinW = max(40, (width * 0.08f).toInt())
        val ringMinH = max(30, (width * 0.06f).toInt())
        val ringMinArea = max(200, (width * width * 0.00075f).toInt())

        var winSmallGlyphs = 0
        var hasEnclosedRingInWin = false
        var outerRingComp: InkComponent? = null

        for (comp in components) {
            val inWin =
                comp.centerX >= winLeft && comp.centerX <= winRight &&
                    comp.centerY >= winTop && comp.centerY <= winBottom
            if (!inWin) continue

            if (comp.width <= glyphLimit && comp.height <= glyphLimit) {
                winSmallGlyphs++
            }
            if (comp.width >= ringMinW && comp.height >= ringMinH && comp.area >= ringMinArea) {
                val aspect = comp.width.toFloat() / max(1, comp.height).toFloat()
                if (aspect in 0.65f..1.50f) {
                    hasEnclosedRingInWin = true
                    if (outerRingComp == null || comp.area > outerRingComp.area) {
                        outerRingComp = comp
                    }
                }
            }
        }

        // Also check generic non-template OCR stamp lines inside ROI (works for ANY unknown seal text)
        val stampOcrRects = collectNonTemplateStampOcrRects(roi, allLines)
        val hasStampOcr = stampOcrRects.isNotEmpty()

        // 1. SEAL VERIFICATION (strictly rejects pen-only signatures!)
        val minSharpTotalForSeal = max(700, (width * width * 0.0026f).toInt())
        val minSharpWinForSeal = max(500, (width * width * 0.0018f).toInt())
        val hasSufficientSealInk =
            totalSharpInkPixels >= minSharpTotalForSeal &&
                sharpSealEval.count >= minSharpWinForSeal &&
                sharpSealEval.clusterW >= max(45, (width * 0.09f).toInt()) &&
                sharpSealEval.clusterH >= max(20, (width * 0.038f).toInt())

        val hasStampStructure =
            winSmallGlyphs >= 14 ||
                (hasEnclosedRingInWin && winSmallGlyphs >= 6) ||
                (hasStampOcr && totalSharpInkPixels >= max(350, (width * width * 0.0012f).toInt()))

        val hasSeal = (hasSufficientSealInk && hasStampStructure) ||
            (hasStampOcr && sharpSealEval.count >= max(320, (width * width * 0.0011f).toInt()))

        // 2. SIGNATURE VERIFICATION (strictly rejects seal-only printouts with no handwritten signature!)
        val sealExcludeRect = buildSealFootprintRect(
            roi = roi,
            outerRingComp = outerRingComp,
            components = components,
            stampOcrRects = stampOcrRects,
            winLeft = winLeft,
            winTop = winTop,
            winRight = winRight,
            winBottom = winBottom,
            roiWidth = width
        )

        var outsideSealPixels = 0
        var hasOutsideStroke = false
        var hasOverlappingSignatureStroke = false
        val minOutsideStrokeSpan = max(14, (width * 0.028f).toInt())
        val minOverlapStrokeH = max(20, (width * 0.042f).toInt())
        val minOverlapStrokeArea = max(65, (width * width * 0.00022f).toInt())

        for (comp in components) {
            val isOutsideSeal =
                comp.maxX < sealExcludeRect.left ||
                    comp.minX > sealExcludeRect.right ||
                    comp.maxY < sealExcludeRect.top ||
                    comp.minY > sealExcludeRect.bottom

            if (isOutsideSeal) {
                outsideSealPixels += comp.area
                if (comp.width >= minOutsideStrokeSpan || comp.height >= minOutsideStrokeSpan) {
                    hasOutsideStroke = true
                }
            } else {
                // Check for a tall handwritten stroke overlapping the seal (not a concentric circle & not a small stamp word)
                val isConcentricCircle = outerRingComp != null && isConcentricRingComponent(comp, outerRingComp)
                val insideOcrStampLine = stampOcrRects.any { r ->
                    val absCx = roi.left + comp.centerX.toInt()
                    val absCy = roi.top + comp.centerY.toInt()
                    r.contains(absCx, absCy) && comp.height <= max(18, (width * 0.036f).toInt())
                }
                if (!isConcentricCircle && !insideOcrStampLine &&
                    comp.height >= minOverlapStrokeH &&
                    comp.area >= minOverlapStrokeArea
                ) {
                    hasOverlappingSignatureStroke = true
                }
            }
        }

        val hasSignature =
            (outsideSealPixels >= 35 && hasOutsideStroke) ||
                hasOverlappingSignatureStroke

        Log.d(
            "AnnexureVerify",
            "PaperRGB=(${avgPaperR.toInt()},${avgPaperG.toInt()},${avgPaperB.toInt()}), roi=${width}x${height}, blue=$totalBluePixels, sharpNonLabel=$totalSharpInkPixels, win=${sharpSealEval.count} (${sharpSealEval.clusterW}x${sharpSealEval.clusterH}), comps=${components.size}, winSmall=$winSmallGlyphs, ring=$hasEnclosedRingInWin, ocr=$hasStampOcr, outsidePx=$outsideSealPixels, overlapSign=$hasOverlappingSignatureStroke, hasSeal=$hasSeal, hasSign=$hasSignature"
        )

        val reason = when {
            !hasSeal -> "Office seal not detected below 'Price schedule clause 4'. A signature alone cannot be accepted — both official seal (round or bar) and signature are required."
            !hasSignature -> "Handwritten signature not detected below 'Price schedule clause 4'. Both signature and official seal are required."
            else -> "Seal and signature verified"
        }

        return SealAnalysisResult(
            hasSeal = hasSeal,
            hasSignature = hasSignature,
            isPaperBackground = true,
            totalBluePixels = totalBluePixels,
            bestWindowBluePixels = sharpSealEval.count,
            clusterWidth = sharpSealEval.clusterW,
            clusterHeight = sharpSealEval.clusterH,
            activeSubCells = sharpSealEval.activeSubCells,
            reason = reason
        )
    }

    private fun buildMaskPrefix(mask: BooleanArray, width: Int, height: Int, stride: Int): IntArray {
        val prefix = IntArray((width + 1) * (height + 1))
        for (y in 0 until height) {
            var rowSum = 0
            val rowOffset = y * width
            val pRowOffset = (y + 1) * stride
            val prevPRowOffset = y * stride
            for (x in 0 until width) {
                if (mask[rowOffset + x]) rowSum++
                prefix[pRowOffset + x + 1] = prefix[prevPRowOffset + x + 1] + rowSum
            }
        }
        return prefix
    }

    private fun collectTemplateLabelRectsInRoi(roi: Rect, allLines: List<Text.Line>): List<Rect> {
        val rects = mutableListOf<Rect>()
        for (line in allLines) {
            val box = line.boundingBox ?: continue
            if (!Rect.intersects(roi, box)) continue
            val norm = normalizeText(line.text)
            // Only mask clean printed template label lines, never a merged block containing stamp text
            val isPureTemplateLabel =
                norm == "signature" ||
                    ((norm.contains("substation in") || norm.contains("in charge") || norm.contains("incharge") || norm.contains("je ae")) &&
                        norm.length <= 38) ||
                    ((norm.contains("price schedule") || norm.contains("clause 4") || norm.contains("sub total")) &&
                        norm.length <= 75)
            if (isPureTemplateLabel) {
                rects.add(Rect(box.left - 2, box.top - 2, box.right + 2, box.bottom + 2))
            }
        }
        return rects
    }

    private data class WindowEval(
        val count: Int,
        val winX: Int,
        val winY: Int,
        val clusterW: Int,
        val clusterH: Int,
        val activeSubCells: Int,
        val activeCols: Int
    )

    private fun evaluateMaskWindow(
        mask: BooleanArray,
        prefix: IntArray,
        width: Int,
        height: Int,
        stride: Int,
        winW: Int,
        winH: Int
    ): WindowEval {
        val stepX = max(6, winW / 6)
        val stepY = max(6, winH / 6)

        var bestCount = 0
        var bestX = 0
        var bestY = 0

        var y = 0
        while (y <= height - winH) {
            var x = 0
            while (x <= width - winW) {
                val x2 = x + winW
                val y2 = y + winH
                val count =
                    prefix[y2 * stride + x2] -
                        prefix[y * stride + x2] -
                        prefix[y2 * stride + x] +
                        prefix[y * stride + x]
                if (count > bestCount) {
                    bestCount = count
                    bestX = x
                    bestY = y
                }
                x += stepX
            }
            y += stepY
        }

        val actualWinW = min(winW, width - bestX)
        val actualWinH = min(winH, height - bestY)
        var minBx = actualWinW
        var maxBx = -1
        var minBy = actualWinH
        var maxBy = -1

        for (wy in 0 until actualWinH) {
            val rowIdx = (bestY + wy) * width + bestX
            for (wx in 0 until actualWinW) {
                if (mask[rowIdx + wx]) {
                    if (wx < minBx) minBx = wx
                    if (wx > maxBx) maxBx = wx
                    if (wy < minBy) minBy = wy
                    if (wy > maxBy) maxBy = wy
                }
            }
        }

        val clusterW = if (maxBx >= minBx) (maxBx - minBx + 1) else 0
        val clusterH = if (maxBy >= minBy) (maxBy - minBy + 1) else 0

        var activeSubCells = 0
        var activeCols = 0
        if (clusterW > 0 && clusterH > 0) {
            val cellHasInk = BooleanArray(16)
            val colHasInk = BooleanArray(8)
            for (wy in minBy..maxBy) {
                val rowIdx = (bestY + wy) * width + bestX
                val cy = min(3, ((wy - minBy) * 4) / clusterH)
                for (wx in minBx..maxBx) {
                    if (mask[rowIdx + wx]) {
                        val cx = min(3, ((wx - minBx) * 4) / clusterW)
                        cellHasInk[cy * 4 + cx] = true
                        val colIdx = min(7, ((wx - minBx) * 8) / clusterW)
                        colHasInk[colIdx] = true
                    }
                }
            }
            activeSubCells = cellHasInk.count { it }
            activeCols = colHasInk.count { it }
        }

        return WindowEval(
            count = bestCount,
            winX = bestX,
            winY = bestY,
            clusterW = clusterW,
            clusterH = clusterH,
            activeSubCells = activeSubCells,
            activeCols = activeCols
        )
    }

    private fun extractInkComponents(mask: BooleanArray, width: Int, height: Int): List<InkComponent> {
        val total = width * height
        val visited = BooleanArray(total)
        val queue = IntArray(total)
        val components = mutableListOf<InkComponent>()

        for (startIdx in 0 until total) {
            if (!mask[startIdx] || visited[startIdx]) continue
            visited[startIdx] = true
            var head = 0
            var tail = 0
            queue[tail++] = startIdx

            var area = 0
            var minX = width
            var maxX = -1
            var minY = height
            var maxY = -1

            while (head < tail) {
                val cur = queue[head++]
                val cy = cur / width
                val cx = cur % width
                area++
                if (cx < minX) minX = cx
                if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy
                if (cy > maxY) maxY = cy

                val yStart = max(0, cy - 1)
                val yEnd = min(height - 1, cy + 1)
                val xStart = max(0, cx - 1)
                val xEnd = min(width - 1, cx + 1)

                for (ny in yStart..yEnd) {
                    val nRow = ny * width
                    for (nx in xStart..xEnd) {
                        val nIdx = nRow + nx
                        if (mask[nIdx] && !visited[nIdx]) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                }
            }

            if (area >= 4) {
                components.add(InkComponent(area, minX, minY, maxX, maxY))
            }
        }
        return components
    }

    private fun collectNonTemplateStampOcrRects(roi: Rect, allLines: List<Text.Line>): List<Rect> {
        val rects = mutableListOf<Rect>()
        for (line in allLines) {
            val box = line.boundingBox ?: continue
            if (!Rect.intersects(roi, box)) continue
            val norm = normalizeText(line.text)
            if (norm.contains("substation in") ||
                norm.contains("in charge") ||
                norm.contains("incharge") ||
                norm == "signature" ||
                norm.contains("je ae") ||
                norm.contains("clause 4") ||
                norm.contains("price schedule") ||
                norm.contains("sub total") ||
                norm.contains("subtotal") ||
                norm.contains("tested and commissioned")
            ) {
                continue
            }
            val letterCount = norm.count { it in 'a'..'z' }
            if (letterCount >= 4) {
                rects.add(box)
            }
        }
        return rects
    }

    private fun buildSealFootprintRect(
        roi: Rect,
        outerRingComp: InkComponent?,
        components: List<InkComponent>,
        stampOcrRects: List<Rect>,
        winLeft: Int,
        winTop: Int,
        winRight: Int,
        winBottom: Int,
        roiWidth: Int
    ): Rect {
        if (outerRingComp != null) {
            return Rect(outerRingComp.minX, outerRingComp.minY, outerRingComp.maxX, outerRingComp.maxY)
        }
        // For bar seals (no outer circle), shrink tightly around small word/glyph components & OCR stamp rects
        var minX = roiWidth
        var minY = Int.MAX_VALUE
        var maxX = -1
        var maxY = -1
        val maxWordH = max(20, (roiWidth * 0.040f).toInt())
        val maxWordW = max(55, (roiWidth * 0.12f).toInt())

        for (comp in components) {
            val inWin =
                comp.centerX >= winLeft && comp.centerX <= winRight &&
                    comp.centerY >= winTop && comp.centerY <= winBottom
            if (inWin && comp.height <= maxWordH && comp.width <= maxWordW) {
                minX = min(minX, comp.minX)
                minY = min(minY, comp.minY)
                maxX = max(maxX, comp.maxX)
                maxY = max(maxY, comp.maxY)
            }
        }
        for (r in stampOcrRects) {
            minX = min(minX, max(0, r.left - roi.left))
            minY = min(minY, max(0, r.top - roi.top))
            maxX = max(maxX, min(roiWidth - 1, r.right - roi.left))
            maxY = max(maxY, max(0, r.bottom - roi.top))
        }

        return if (maxX >= minX && maxY >= minY) {
            Rect(minX, minY, maxX, maxY)
        } else {
            Rect(winLeft, winTop, winRight, winBottom)
        }
    }

    private fun isConcentricRingComponent(comp: InkComponent, outerRing: InkComponent): Boolean {
        if (comp === outerRing) return true
        val dx = kotlin.math.abs(comp.centerX - outerRing.centerX)
        val dy = kotlin.math.abs(comp.centerY - outerRing.centerY)
        val tol = max(12f, outerRing.width * 0.18f)
        val aspect = comp.width.toFloat() / max(1, comp.height).toFloat()
        return dx <= tol && dy <= tol && aspect in 0.72f..1.38f && comp.width >= outerRing.width * 0.45f
    }

    private fun collectLines(visionText: Text): List<Text.Line> {
        val list = mutableListOf<Text.Line>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                list.add(line)
            }
        }
        return list
    }

    private fun extractSubjectRegionText(lines: List<Text.Line>, fallbackNormalized: String): String {
        val subjectLines = mutableListOf<String>()
        var capture = false
        for (line in lines) {
            val norm = normalizeText(line.text)
            if (norm.contains("for the office of") || norm.contains("work completion certificate for")) {
                capture = true
            }
            if (capture) {
                subjectLines.add(norm)
                if (norm.contains("ref") || norm.contains("dwa no") || norm.contains("dated")) {
                    break
                }
            }
        }
        return if (subjectLines.isNotEmpty()) subjectLines.joinToString(" ") else fallbackNormalized
    }

    private fun doesStationMatch(stationName: String, normalizedCorpus: String): Boolean {
        val cleanStation = normalizeText(stationName)
        if (cleanStation.isBlank()) return true
        if (normalizedCorpus.contains(cleanStation)) return true

        val stopWords = setOf(
            "sub", "station", "substation", "kv", "kptcl", "office", "of", "the",
            "and", "in", "at", "muzz", "o&m", "om"
        )
        val rawTokens = cleanStation.split(" ").filter { it.isNotBlank() }
        val distinctiveTokens = rawTokens.filter { token ->
            token.length >= 3 && !stopWords.contains(token) && !token.all { it.isDigit() }
        }

        val tokensToCheck = if (distinctiveTokens.isNotEmpty()) distinctiveTokens else rawTokens
        if (tokensToCheck.isEmpty()) return true

        val corpusWords = normalizedCorpus.split(" ").filter { it.isNotBlank() }
        var matched = 0
        for (token in tokensToCheck) {
            if (normalizedCorpus.contains(token)) {
                matched++
                continue
            }
            // Fuzzy word match (allow 1-2 edit distance for OCR artifacts like 0/O, 1/l)
            val maxDist = when {
                token.length >= 7 -> 2
                token.length >= 4 -> 1
                else -> 0
            }
            if (maxDist > 0 && corpusWords.any { word -> levenshtein(token, word) <= maxDist }) {
                matched++
            }
        }

        val requiredMatches = if (tokensToCheck.size <= 2) tokensToCheck.size else max(2, (tokensToCheck.size * 0.6f).toInt())
        return matched >= requiredMatches
    }

    private fun normalizeText(raw: String): String {
        return raw
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        if (kotlin.math.abs(a.length - b.length) > 3) return 99

        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            System.arraycopy(curr, 0, prev, 0, prev.size)
        }
        return prev[b.length]
    }

    private fun checkImageSharpnessAndLighting(bitmap: Bitmap): String? {
        val stepX = max(1, bitmap.width / 40)
        val stepY = max(1, bitmap.height / 40)
        var sum = 0.0
        var sumSq = 0.0
        var count = 0

        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val px = bitmap.getPixel(x, y)
                val lum = 0.299 * Color.red(px) + 0.587 * Color.green(px) + 0.114 * Color.blue(px)
                sum += lum
                sumSq += lum * lum
                count++
                x += stepX
            }
            y += stepY
        }

        if (count == 0) return "Unable to inspect image."
        val mean = sum / count
        val variance = max(0.0, (sumSq / count) - (mean * mean))
        val stdDev = sqrt(variance)

        if (mean < 35.0) {
            return "Image is not good (too dark). Please retake the Annexure-11 in bright lighting."
        }
        if (stdDev < 12.0) {
            return "Image is not good (blank or washed out). Please retake clearly."
        }

        // Laplacian edge-sharpness check across full page
        var lapSum = 0.0
        var lapSq = 0.0
        var lapCount = 0
        val lapStepY = max(2, bitmap.height / 180)
        val lapStepX = max(2, bitmap.width / 180)

        var ly = 2
        while (ly < bitmap.height - 2) {
            var lx = 2
            while (lx < bitmap.width - 2) {
                val g0 = pixelLum(bitmap.getPixel(lx, ly))
                val gL = pixelLum(bitmap.getPixel(lx - 1, ly))
                val gR = pixelLum(bitmap.getPixel(lx + 1, ly))
                val gU = pixelLum(bitmap.getPixel(lx, ly - 1))
                val gD = pixelLum(bitmap.getPixel(lx, ly + 1))
                val lap = gL + gR + gU + gD - 4.0 * g0
                lapSum += lap
                lapSq += lap * lap
                lapCount++
                lx += lapStepX
            }
            ly += lapStepY
        }

        if (lapCount > 0) {
            val lapMean = lapSum / lapCount
            val lapVar = max(0.0, (lapSq / lapCount) - (lapMean * lapMean))
            Log.d("AnnexureVerify", "ImageQuality: meanLum=${mean.toInt()}, std=${stdDev.toInt()}, lapVar=${lapVar.toInt()}")
            if (lapVar < 260.0) {
                return "Image is not good (blurry or out of focus). Please hold the camera steady and retake a clear photo."
            }
        }

        return null
    }

    private fun pixelLum(px: Int): Double {
        return 0.299 * Color.red(px) + 0.587 * Color.green(px) + 0.114 * Color.blue(px)
    }

    private fun loadUprightBitmap(uriString: String): Bitmap? {
        val orientation = readExifOrientation(uriString)
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openImageStream(uriString)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOpts)
        }
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

        val maxDim = 1600
        var sampleSize = 1
        while (boundsOpts.outWidth / sampleSize > maxDim || boundsOpts.outHeight / sampleSize > maxDim) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }

        val decoded = openImageStream(uriString)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return null

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            else -> return decoded
        }

        val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (rotated != decoded && !decoded.isRecycled) {
            decoded.recycle()
        }
        return rotated
    }

    private fun readExifOrientation(uriString: String): Int {
        return try {
            openImageStream(uriString)?.use { stream ->
                val exif = ExifInterface(stream)
                exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
    }

    private fun openImageStream(uriString: String): InputStream? {
        return try {
            when {
                uriString.startsWith("content://") ->
                    reactContext.contentResolver.openInputStream(Uri.parse(uriString))
                uriString.startsWith("file://") -> {
                    val path = Uri.parse(uriString).path ?: uriString.removePrefix("file://")
                    FileInputStream(File(path))
                }
                else -> FileInputStream(File(uriString))
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun detectUprightRotationDegrees(visionText: Text): Int {
        val angles = mutableListOf<Double>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                if (line.text.length < 4) continue
                val pts = line.cornerPoints ?: continue
                if (pts.size < 2) continue
                val dx = (pts[1].x - pts[0].x).toDouble()
                val dy = (pts[1].y - pts[0].y).toDouble()
                if (dx * dx + dy * dy < 100.0) continue
                val deg = Math.toDegrees(kotlin.math.atan2(dy, dx))
                angles.add(deg)
            }
        }
        if (angles.isEmpty()) return 0
        angles.sort()
        val median = angles[angles.size / 2]
        return when {
            median in 45.0..135.0 -> 270
            median in -135.0..-45.0 -> 90
            median > 135.0 || median < -135.0 -> 180
            else -> 0
        }
    }

    private fun rotateBitmap(source: Bitmap, degrees: Float): Bitmap {
        if (degrees == 0f) return source
        val matrix = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    private fun getOrLoadInterpreter(): Interpreter? {
        tfliteInterpreter?.let { return it }
        synchronized(tfliteLock) {
            tfliteInterpreter?.let { return it }
            return try {
                val afd = reactContext.assets.openFd("seal_signature_yolov8n.tflite")
                val mappedBuffer = FileInputStream(afd.fileDescriptor).use { fis ->
                    fis.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.length)
                }
                val opts = Interpreter.Options().apply {
                    setNumThreads(4)
                }
                val interpreter = Interpreter(mappedBuffer, opts)
                tfliteInterpreter = interpreter
                interpreter
            } catch (e: Exception) {
                Log.e("AnnexureVerify", "Failed to load seal_signature_yolov8n.tflite: ${e.message}", e)
                null
            }
        }
    }

    private fun checkRoiPaperAndSharpness(bitmap: Bitmap, roi: Rect): String? {
        val w = roi.width()
        val h = roi.height()
        if (w <= 2 || h <= 2) return null

        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, roi.left, roi.top, w, h)

        val hsv = FloatArray(3)
        var paperLikeCount = 0
        val gray = IntArray(w * h)

        for (i in pixels.indices) {
            val px = pixels[i]
            val r = Color.red(px)
            val g = Color.green(px)
            val b = Color.blue(px)
            gray[i] = (0.299f * r + 0.587f * g + 0.114f * b).toInt()
            Color.RGBToHSV(r, g, b, hsv)
            if (hsv[2] >= 0.35f && hsv[1] <= 0.32f) {
                paperLikeCount++
            }
        }

        val paperRatio = paperLikeCount.toFloat() / pixels.size.toFloat()
        if (paperRatio < 0.25f) {
            return "Image is not good — document background is too dark or occluded."
        }

        var roiLapSum = 0.0
        var roiLapSq = 0.0
        var roiLapCount = 0
        var ry = 1
        while (ry < h - 1) {
            var rx = 1
            while (rx < w - 1) {
                val idx = ry * w + rx
                val lap = (gray[idx - 1] + gray[idx + 1] + gray[idx - w] + gray[idx + w] - 4 * gray[idx]).toDouble()
                roiLapSum += lap
                roiLapSq += lap * lap
                roiLapCount++
                rx += 2
            }
            ry += 2
        }
        if (roiLapCount > 0) {
            val mean = roiLapSum / roiLapCount
            val lapVar = max(0.0, (roiLapSq / roiLapCount) - (mean * mean))
            Log.d("AnnexureVerify", "RoiLapVar=${lapVar.toInt()}")
            if (lapVar < 110.0) {
                return "Image is not good — the bottom signature & seal area is blurry. Please hold steady and retake a clear photo."
            }
        }
        return null
    }

    private fun detectYoloSealAndSign(bitmap: Bitmap, roiRect: Rect): YoloVerifyResult? {
        val interpreter = getOrLoadInterpreter() ?: return null
        return try {
            val cropLeft = roiRect.left.coerceIn(0, max(0, bitmap.width - 1))
            val cropTop = roiRect.top.coerceIn(0, max(0, bitmap.height - 1))
            val cropRight = roiRect.right.coerceIn(min(bitmap.width, cropLeft + 1), bitmap.width)
            val cropBottom = roiRect.bottom.coerceIn(min(bitmap.height, cropTop + 1), bitmap.height)
            val cropW = cropRight - cropLeft
            val cropH = cropBottom - cropTop
            if (cropW <= 1 || cropH <= 1) return null

            val inTensor = interpreter.getInputTensor(0)
            val inShape = inTensor.shape() // [1, inH, inW, 3]
            val inH = if (inShape.size >= 3) inShape[1] else 640
            val inW = if (inShape.size >= 3) inShape[2] else 640
            val inType = inTensor.dataType()

            // Crop upright bitmap to ROI and letterbox into inW x inH with neutral gray padding (114, 114, 114)
            val roiBitmap = Bitmap.createBitmap(bitmap, cropLeft, cropTop, cropW, cropH)
            val scale = min(inW.toFloat() / roiBitmap.width.toFloat(), inH.toFloat() / roiBitmap.height.toFloat())
            val newW = max(1, (roiBitmap.width * scale).toInt())
            val newH = max(1, (roiBitmap.height * scale).toInt())
            val padX = (inW - newW) / 2f
            val padY = (inH - newH) / 2f

            val letterboxed = Bitmap.createBitmap(inW, inH, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(letterboxed)
                canvas.drawColor(Color.rgb(114, 114, 114))
                val dstRect = RectF(padX, padY, padX + newW, padY + newH)
                canvas.drawBitmap(roiBitmap, null, dstRect, Paint(Paint.FILTER_BITMAP_FLAG))
            } finally {
                if (!roiBitmap.isRecycled) {
                    roiBitmap.recycle()
                }
            }

            val imgPixels = IntArray(inW * inH)
            letterboxed.getPixels(imgPixels, 0, inW, 0, 0, inW, inH)
            letterboxed.recycle()

            val inputBuffer = when (inType) {
                DataType.FLOAT32 -> {
                    val buf = ByteBuffer.allocateDirect(4 * inW * inH * 3).order(ByteOrder.nativeOrder())
                    for (px in imgPixels) {
                        buf.putFloat(Color.red(px) / 255f)
                        buf.putFloat(Color.green(px) / 255f)
                        buf.putFloat(Color.blue(px) / 255f)
                    }
                    buf.rewind()
                    buf
                }
                DataType.UINT8, DataType.INT8 -> {
                    val q = inTensor.quantizationParams()
                    val qScale = if (q.scale > 0f) q.scale else (1f / 255f)
                    val qZero = q.zeroPoint
                    val minQ = if (inType == DataType.INT8) -128 else 0
                    val maxQ = if (inType == DataType.INT8) 127 else 255
                    val buf = ByteBuffer.allocateDirect(inW * inH * 3).order(ByteOrder.nativeOrder())
                    for (px in imgPixels) {
                        val rf = Color.red(px) / 255f
                        val gf = Color.green(px) / 255f
                        val bf = Color.blue(px) / 255f
                        buf.put(((rf / qScale) + qZero).toInt().coerceIn(minQ, maxQ).toByte())
                        buf.put(((gf / qScale) + qZero).toInt().coerceIn(minQ, maxQ).toByte())
                        buf.put(((bf / qScale) + qZero).toInt().coerceIn(minQ, maxQ).toByte())
                    }
                    buf.rewind()
                    buf
                }
                else -> return null
            }

            val outTensor = interpreter.getOutputTensor(0)
            val outShape = outTensor.shape() // Expected [1, 6, 8400] or [1, 8400, 6]
            val outType = outTensor.dataType()
            if (outShape.size < 3) return null

            val d1 = outShape[1]
            val d2 = outShape[2]
            val totalFloats = d1 * d2

            val rawOut: FloatArray = when (outType) {
                DataType.FLOAT32 -> {
                    val outBuf = ByteBuffer.allocateDirect(4 * totalFloats).order(ByteOrder.nativeOrder())
                    interpreter.run(inputBuffer, outBuf)
                    outBuf.rewind()
                    val arr = FloatArray(totalFloats)
                    outBuf.asFloatBuffer().get(arr)
                    arr
                }
                DataType.UINT8, DataType.INT8 -> {
                    val outBuf = ByteBuffer.allocateDirect(totalFloats).order(ByteOrder.nativeOrder())
                    interpreter.run(inputBuffer, outBuf)
                    outBuf.rewind()
                    val q = outTensor.quantizationParams()
                    val qScale = if (q.scale > 0f) q.scale else 1f
                    val qZero = q.zeroPoint
                    val arr = FloatArray(totalFloats)
                    for (i in 0 until totalFloats) {
                        val rawByte = outBuf.get()
                        val rawVal = if (outType == DataType.UINT8) (rawByte.toInt() and 0xFF) else rawByte.toInt()
                        arr[i] = (rawVal - qZero) * qScale
                    }
                    arr
                }
                else -> return null
            }

            val channelsFirst = (d1 <= d2 && d1 >= 6) // [1, 6, 8400]
            val numChannels = if (channelsFirst) d1 else d2
            val numAnchors = if (channelsFirst) d2 else d1
            if (numChannels < 6) return null

            fun readVal(anchorIdx: Int, chIdx: Int): Float {
                return if (channelsFirst) {
                    rawOut[chIdx * numAnchors + anchorIdx]
                } else {
                    rawOut[anchorIdx * numChannels + chIdx]
                }
            }

            val confThreshold = 0.45f

            // Detect whether model outputs normalized [0..1] coords or pixel [0..inW] coords
            var maxBoxCoord = 0f
            for (i in 0 until numAnchors) {
                val s0 = readVal(i, 4)
                val s1 = readVal(i, 5)
                if (s0 >= confThreshold || s1 >= confThreshold) {
                    maxBoxCoord = max(maxBoxCoord, max(readVal(i, 2), readVal(i, 3)))
                }
            }
            val coordsNormalized = maxBoxCoord <= 2.0f

            val candidates = mutableListOf<YoloBox>()

            for (i in 0 until numAnchors) {
                val sigScore = readVal(i, 4)
                val sealScore = readVal(i, 5)
                if (max(sigScore, sealScore) < confThreshold) continue

                var cx = readVal(i, 0)
                var cy = readVal(i, 1)
                var bw = readVal(i, 2)
                var bh = readVal(i, 3)

                if (coordsNormalized) {
                    cx *= inW.toFloat()
                    cy *= inH.toFloat()
                    bw *= inW.toFloat()
                    bh *= inH.toFloat()
                }

                // Un-letterbox back to cropped ROI space, then offset to upright bitmap pixel space
                val roiCx = (cx - padX) / scale
                val roiCy = (cy - padY) / scale
                val roiW = bw / scale
                val roiH = bh / scale

                val left = cropLeft + roiCx - roiW * 0.5f
                val top = cropTop + roiCy - roiH * 0.5f
                val right = cropLeft + roiCx + roiW * 0.5f
                val bottom = cropTop + roiCy + roiH * 0.5f

                if (sigScore >= sealScore) {
                    candidates.add(YoloBox(0, sigScore, left, top, right, bottom))
                } else {
                    candidates.add(YoloBox(1, sealScore, left, top, right, bottom))
                }
            }

            val rawSigBoxes = applyNms(candidates.filter { it.classId == 0 }, 0.45f)
            val rawSealBoxes = applyNms(candidates.filter { it.classId == 1 }, 0.45f)

            // Cross-class IoU suppression (0.70): block duplicate boxes on one object while keeping overlapping seal + signature
            val combinedBoxes = (rawSigBoxes + rawSealBoxes).sortedByDescending { it.conf }
            val filteredBoxes = mutableListOf<YoloBox>()
            for (box in combinedBoxes) {
                val suppressed = filteredBoxes.any { kept ->
                    kept.classId != box.classId && computeIoU(box, kept) > 0.70f
                }
                if (!suppressed) {
                    filteredBoxes.add(box)
                }
            }

            val sigBoxes = filteredBoxes.filter { it.classId == 0 }
            val sealBoxes = filteredBoxes.filter { it.classId == 1 }

            val bestSigConf = sigBoxes.maxOfOrNull { it.conf } ?: 0f
            val bestSealConf = sealBoxes.maxOfOrNull { it.conf } ?: 0f

            YoloVerifyResult(
                hasSignature = sigBoxes.isNotEmpty(),
                hasSeal = sealBoxes.isNotEmpty(),
                bestSignatureConf = bestSigConf,
                bestSealConf = bestSealConf,
                signatureCount = sigBoxes.size,
                sealCount = sealBoxes.size
            )
        } catch (e: Exception) {
            Log.e("AnnexureVerify", "YOLOv8 inference error: ${e.message}", e)
            null
        }
    }

    private fun applyNms(boxes: List<YoloBox>, iouThreshold: Float): List<YoloBox> {
        if (boxes.size <= 1) return boxes
        val sorted = boxes.sortedByDescending { it.conf }
        val kept = mutableListOf<YoloBox>()
        for (box in sorted) {
            var suppressed = false
            for (k in kept) {
                if (computeIoU(box, k) > iouThreshold) {
                    suppressed = true
                    break
                }
            }
            if (!suppressed) kept.add(box)
        }
        return kept
    }

    private fun computeIoU(a: YoloBox, b: YoloBox): Float {
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = min(a.right, b.right)
        val interBottom = min(a.bottom, b.bottom)
        val interW = max(0f, interRight - interLeft)
        val interH = max(0f, interBottom - interTop)
        val interArea = interW * interH
        val areaA = max(0f, a.right - a.left) * max(0f, a.bottom - a.top)
        val areaB = max(0f, b.right - b.left) * max(0f, b.bottom - b.top)
        val union = areaA + areaB - interArea
        return if (union > 0f) interArea / union else 0f
    }

    private fun rejectWithVerificationError(promise: Promise, code: String, message: String) {
        promise.reject(code, message)
    }
}
