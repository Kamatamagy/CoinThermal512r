package com.thermal.coinotg

import android.app.PendingIntent
import android.content.*
import android.graphics.*
import android.hardware.usb.*
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    companion object {
        const val VID = 0x04B4
        const val PID = 0xF7F7
        const val ACTION_USB_PERMISSION = "com.thermal.coinotg.USB_PERMISSION"

        const val W = 512
        const val H = 384
        const val STRIDE = 2560
        const val SKIP = 2560
        const val F_BYTES = SKIP + H * STRIDE

        const val TEMP_SCALE = 0.0172f
        const val TEMP_OFFSET = 231.4f
    }

    private lateinit var usbManager: UsbManager
    private lateinit var videoView: ImageView
    private lateinit var statusText: TextView

    @Volatile private var running = false
    @Volatile private var paletteIdx = 0
    @Volatile private var zoomLevel = 1.0f
    @Volatile private var showTemp = false
    @Volatile private var latestBitmap: Bitmap? = null

    private val palettes = listOf("WHITE", "BLACK", "IRONBOW", "HOT")
    private val zooms = listOf(1.0f, 1.5f, 2.0f, 3.0f, 4.0f)
    private var zoomIdx = 0

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_USB_PERMISSION) {
                val device: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                }
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && device != null) {
                    startUsbStream(device)
                } else {
                    statusText.text = "Нет разрешения на USB"
                }
            } else if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                running = false
                statusText.text = "Камера отключена"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        videoView = findViewById(R.id.videoView)
        statusText = findViewById(R.id.statusText)

        val btnConnect: Button = findViewById(R.id.btnConnect)
        val btnTemp: Button = findViewById(R.id.btnTemp)
        val btnPal: Button = findViewById(R.id.btnPal)
        val btnZoom: Button = findViewById(R.id.btnZoom)
        val btnSnap: Button = findViewById(R.id.btnSnap)

        btnConnect.setOnClickListener { findAndRequestUsb() }

        btnTemp.setOnClickListener {
            showTemp = !showTemp
            btnTemp.text = if (showTemp) "ТЕРМОМЕТРИЯ: ВКЛ" else "ТЕРМОМЕТРИЯ: ВЫКЛ"
            btnTemp.setBackgroundColor(if (showTemp) Color.parseColor("#885500") else Color.parseColor("#333333"))
        }

        btnPal.setOnClickListener {
            paletteIdx = (paletteIdx + 1) % palettes.size
            btnPal.text = "ПАЛИТРА: ${palettes[paletteIdx]}"
        }

        btnZoom.setOnClickListener {
            zoomIdx = (zoomIdx + 1) % zooms.size
            zoomLevel = zooms[zoomIdx]
            btnZoom.text = "ЗУМ: ${zoomLevel}x"
        }

        btnSnap.setOnClickListener { saveBitmapToGallery() }

        val filter = IntentFilter(ACTION_USB_PERMISSION).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }

        findAndRequestUsb()
    }

    private fun findAndRequestUsb() {
        val dev = usbManager.deviceList.values.firstOrNull { it.vendorId == VID && it.productId == PID }
        if (dev == null) {
            statusText.text = "COIN512R не найден (проверьте OTG)"
            return
        }
        if (usbManager.hasPermission(dev)) {
            startUsbStream(dev)
        } else {
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION), flags)
            usbManager.requestPermission(dev, pi)
        }
    }

    private fun startUsbStream(device: UsbDevice) {
        if (running) return
        val intf = device.getInterface(0)
        var epIn: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.direction == UsbConstants.USB_DIR_IN && ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                epIn = ep
                break
            }
        }
        val endpoint = epIn ?: return
        val conn = usbManager.openDevice(device) ?: return
        if (!conn.claimInterface(intf, true)) return

        running = true
        runOnUiThread { statusText.text = "USB COIN512R подключен!" }

        Thread {
            val pkt = ByteArray(16384)
            val ring = ByteArray(F_BYTES * 3)
            var ringLen = 0
            val pixels = IntArray(W * H)
            val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)

            while (running) {
                val read = conn.bulkTransfer(endpoint, pkt, pkt.size, 1000)
                if (read > 0) {
                    if (ringLen + read > ring.size) ringLen = 0
                    System.arraycopy(pkt, 0, ring, ringLen, read)
                    ringLen += read

                    val syncIdx = findSync(ring, ringLen)
                    if (syncIdx != -1 && ringLen >= syncIdx + F_BYTES) {
                        renderFrame(ring, syncIdx + SKIP, pixels, bmp, canvas, paint)
                        val rem = ringLen - (syncIdx + F_BYTES)
                        if (rem > 0) System.arraycopy(ring, syncIdx + F_BYTES, ring, 0, rem)
                        ringLen = rem
                    }
                }
            }
            conn.releaseInterface(intf)
            conn.close()
        }.start()
    }

    private fun findSync(buf: ByteArray, len: Int): Int {
        for (i in 0 until len - 4) {
            if (buf[i] == 0xAA.toByte() && buf[i + 1] == 0x55.toByte() &&
                buf[i + 2] == 0x38.toByte() && buf[i + 3] == 0x00.toByte()
            ) return i
        }
        return -1
    }

    private fun renderFrame(buf: ByteArray, offset: Int, pixels: IntArray, bmp: Bitmap, canvas: Canvas, paint: Paint) {
        val raw16 = IntArray(W * H)
        val hist = IntArray(16384)
        var maxRawT = 0
        var hotX = 0
        var hotY = 0
        var centerRawT = 0

        val z = zoomLevel
        val cw = (W / z).toInt()
        val ch = (H / z).toInt()
        val x0 = (W - cw) / 2
        val y0 = (H - ch) / 2

        for (y in 0 until H) {
            val sy = y0 + (y * ch) / H
            val rowTOff = offset + sy * STRIDE
            for (x in 0 until W) {
                val sx = x0 + (x * cw) / W
                val lo = buf[rowTOff + sx * 2].toInt() and 0xFF
                val hi = buf[rowTOff + sx * 2 + 1].toInt() and 0xFF
                val v = ((hi shl 8) or lo) and 0x3FFF
                raw16[y * W + x] = v
                hist[v]++

                if (v > maxRawT) {
                    maxRawT = v
                    hotX = x
                    hotY = y
                }
                if (x == W / 2 && y == H / 2) centerRawT = v
            }
        }

        val total = W * H
        val lowCut = total / 100
        val highCut = total - lowCut
        var acc = 0
        var minV = 0
        var maxV = 16383
        for (i in 0 until 16384) {
            acc += hist[i]
            if (acc >= lowCut) { minV = i; break }
        }
        acc = 0
        for (i in 0 until 16384) {
            acc += hist[i]
            if (acc >= highCut) { maxV = i; break }
        }
        val span = max(1, maxV - minV)

        val gray = IntArray(W * H)
        for (i in 0 until total) {
            gray[i] = min(255, max(0, ((raw16[i] - minV) * 255) / span))
        }

        for (y in 0 until H) {
            for (x in 0 until W) {
                val idx = y * W + x
                val finalG = if (x in 1 until W - 1 && y in 1 until H - 1) {
                    val sharp = gray[idx] * 5 - gray[idx - 1] - gray[idx + 1] - gray[idx - W] - gray[idx + W]
                    min(255, max(0, (gray[idx] + sharp) / 2))
                } else {
                    gray[idx]
                }
                pixels[idx] = applyPalette(finalG, paletteIdx)
            }
        }

        bmp.setPixels(pixels, 0, W, 0, 0, W, H)

        if (showTemp) {
            val cTemp = centerRawT * TEMP_SCALE - 273.15f + TEMP_OFFSET
            val hTemp = maxRawT * TEMP_SCALE - 273.15f + TEMP_OFFSET
            paint.color = Color.YELLOW
            canvas.drawCircle(W / 2f, H / 2f, 3f, paint)
            paint.color = Color.RED
            paint.strokeWidth = 2f
            canvas.drawLine(hotX - 7f, hotY - 7f, hotX + 7f, hotY + 7f, paint)
            canvas.drawLine(hotX - 7f, hotY + 7f, hotX + 7f, hotY - 7f, paint)
            paint.textSize = 14f
            canvas.drawText(String.format("%.1f°C", hTemp), min(W - 60f, hotX + 8f), max(18f, hotY - 6f), paint)
            runOnUiThread { statusText.text = String.format("Центр: %.1f°C | Пик: %.1f°C", cTemp, hTemp) }
        } else {
            runOnUiThread { statusText.text = "USB COIN512R | Зум ${z}x" }
        }

        val copy = bmp.copy(Bitmap.Config.ARGB_8888, false)
        latestBitmap = copy
        runOnUiThread { videoView.setImageBitmap(copy) }
    }

    private fun applyPalette(g: Int, mode: Int): Int {
        return when (mode) {
            1 -> {
                val inv = 255 - g
                Color.rgb(inv, inv, inv)
            }
            2 -> {
                val r = min(255, g * 2)
                val gr = max(0, (g - 128) * 2)
                val b = if (g < 128) g * 2 else max(0, 255 - (g - 128) * 2)
                Color.rgb(r, gr, b)
            }
            3 -> {
                val r = min(255, g * 3)
                val gr = min(255, max(0, (g - 85) * 3))
                val b = min(255, max(0, (g - 170) * 3))
                Color.rgb(r, gr, b)
            }
            else -> Color.rgb(g, g, g)
        }
    }

    private fun saveBitmapToGallery() {
        val bmp = latestBitmap ?: return
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "THERMAL_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ThermalAI")
            }
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return
        contentResolver.openOutputStream(uri)?.use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
        }
        Toast.makeText(this, "Снимок сохранён в Галерею!", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        running = false
        unregisterReceiver(usbReceiver)
        super.onDestroy()
    }
}
