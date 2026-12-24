package com.mazda2.carlauncher

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.media.audiofx.DynamicsProcessing
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlin.math.pow
import kotlin.math.roundToInt

// --- ส่วนที่ 1: โมดูลอ่านค่า OBD2 Bluetooth ---
data class CarTelemetry(
    val rpm: Int = 0,
    val speedKmh: Int = 0,
    val coolantTempC: Int = 0,
    val batteryVolt: Float = 0f,
    val isConnected: Boolean = false
)

class ObdBluetoothManager {
    private val sppUuid: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private var socket: BluetoothSocket? = null
    private var job: Job? = null

    @SuppressLint("MissingPermission")
    fun startReading(onDataUpdate: (CarTelemetry) -> Unit) {
        job = CoroutineScope(Dispatchers.IO).launch {
            try {
                val adapter = BluetoothAdapter.getDefaultAdapter() ?: return@launch
                val obdDevice = adapter.bondedDevices.firstOrNull {
                    it.name.contains("OBD", ignoreCase = true) || it.name.contains("ELM", ignoreCase = true)
                } ?: return@launch

                socket = obdDevice.createRfcommSocketToServiceRecord(sppUuid)
                socket?.connect()

                val outStream = socket!!.outputStream
                val inStream = socket!!.inputStream

                sendCommand(outStream, inStream, "ATZ")
                sendCommand(outStream, inStream, "ATE0")
                sendCommand(outStream, inStream, "ATSP0")

                while (isActive && socket?.isConnected == true) {
                    val rpmHex = sendCommand(outStream, inStream, "010C")
                    val speedHex = sendCommand(outStream, inStream, "010D")
                    val tempHex = sendCommand(outStream, inStream, "0105")
                    val voltStr = sendCommand(outStream, inStream, "ATRV")

                    val rpm = parseRpm(rpmHex)
                    val speed = parseSpeed(speedHex)
                    val temp = parseTemp(tempHex)
                    val volt = voltStr.replace("V", "").trim().toFloatOrNull() ?: 14.1f

                    withContext(Dispatchers.Main) {
                        onDataUpdate(CarTelemetry(rpm, speed, temp, volt, true))
                    }
                    delay(300)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun sendCommand(out: OutputStream, input: InputStream, cmd: String): String {
        out.write((cmd + "\r").toByteArray())
        out.flush()
        Thread.sleep(100)
        val buffer = ByteArray(256)
        val len = if (input.available() > 0) input.read(buffer) else 0
        return String(buffer, 0, len).replace(">", "").trim()
    }

    private fun parseRpm(raw: String): Int {
        val bytes = raw.split(" ").filter { it.length == 2 }
        return if (bytes.size >= 4) ((bytes[2].toInt(16) * 256) + bytes[3].toInt(16)) / 4 else 0
    }

    private fun parseSpeed(raw: String): Int {
        val bytes = raw.split(" ").filter { it.length == 2 }
        return if (bytes.size >= 3) bytes[2].toInt(16) else 0
    }

    private fun parseTemp(raw: String): Int {
        val bytes = raw.split(" ").filter { it.length == 2 }
        return if (bytes.size >= 3) bytes[2].toInt(16) - 40 else 0
    }

    fun stop() {
        job?.cancel()
        socket?.close()
    }
}

// --- ส่วนที่ 2: โมดูลปรับแต่งเสียง DSP / EQ 34-Band (20Hz - 40kHz) ---
class DspEqualizerController {
    private var dynamicsProcessing: DynamicsProcessing? = null
    val bandCount = 34
    val frequencies: List<Float> = List(bandCount) { i ->
        val minFreq = 20.0
        val maxFreq = 40000.0
        (minFreq * (maxFreq / minFreq).pow(i.toDouble() / (bandCount - 1))).toFloat()
    }

    init {
        try {
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.variantFavorites, 1,
                true, bandCount, false, 0, false, 0, false
            ).build()
            dynamicsProcessing = DynamicsProcessing(0, 0, config).apply { enabled = true }
            frequencies.forEachIndexed { index, freq ->
                dynamicsProcessing?.setPreEqBandAllChannelsTo(index, DynamicsProcessing.EqBand(true, freq, 0f))
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun setBandGain(bandIndex: Int, gainDb: Float) {
        val freq = frequencies[bandIndex]
        dynamicsProcessing?.setPreEqBandAllChannelsTo(bandIndex, DynamicsProcessing.EqBand(true, freq, gainDb))
    }
}

// --- ส่วนที่ 3: หน้าจอหลักและระบบควบคุมทั้งหมด ---
class MainActivity : ComponentActivity() {
    private val obdManager = ObdBluetoothManager()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            var currentScreen by remember { mutableStateOf("HOME") }
            var telemetry by remember { mutableStateOf(CarTelemetry(2400, 65, 88, 14.1f, false)) }
            val dspController = remember { DspEqualizerController() }

            LaunchedEffect(Unit) {
                obdManager.startReading { newData -> telemetry = newData }
            }

            Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF0B0F17)) {
                when (currentScreen) {
                    "HOME" -> CarDashboardScreen(
                        telemetry = telemetry,
                        onOpenEq = { currentScreen = "EQ" },
                        onOpen360 = { currentScreen = "CAM360" }
                    )
                    "EQ" -> DspEqualizerScreen(
                        controller = dspController,
                        onBack = { currentScreen = "HOME" }
                    )
                    "CAM360" -> Camera360CalibrationScreen(
                        onBack = { currentScreen = "HOME" }
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        obdManager.stop()
    }
}

@Composable
fun CarDashboardScreen(telemetry: CarTelemetry, onOpenEq: () -> Unit, onOpen360: () -> Unit) {
    val context = LocalContext.current

    Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
        Row(modifier = Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(modifier = Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth()
                        .background(Color(0xFF161E2E), RoundedCornerShape(16.dp))
                        .clickable { launchApp(context, "com.google.android.apps.maps") },
                    contentAlignment = Alignment.Center
                ) {
                    Text("แตะเพื่อเปิด Google Maps นำทาง", color = Color.Cyan, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                }

                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth()
                        .background(Color(0xFF161E2E), RoundedCornerShape(16.dp))
                        .clickable { onOpen360() },
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("กล้อง 360° & ลมยาง Mazda 2 (TPMS)", color = Color.White, fontWeight = FontWeight.Bold)
                        Spacer(modifier = Modifier.height(6.dp))
                        Text("หน้าซ้าย: 32 PSI | หน้าขวา: 32 PSI", color = Color(0xFF4ADE80), fontSize = 14.sp)
                        Text("หลังซ้าย: 32 PSI | หลังขวา: 32 PSI", color = Color(0xFF4ADE80), fontSize = 14.sp)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text("(แตะเพื่อเข้าสู่โหมดกล้อง 360° / คาริเบท)", color = Color.Gray, fontSize = 12.sp)
                    }
                }
            }

            Box(
                modifier = Modifier.weight(1f).fillMaxHeight()
                    .background(Color(0xFF121824), RoundedCornerShape(16.dp))
                    .padding(16.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    val statusText = if (telemetry.isConnected) "OBD2: เชื่อมต่อแล้ว" else "OBD2: โหมดจำลองค่า"
                    Text("MAZDA 2 (2009) • $statusText", color = Color.Cyan, fontSize = 13.sp)
                    Spacer(modifier = Modifier.height(14.dp))
                    Text("${telemetry.rpm} RPM", color = Color.White, fontSize = 42.sp, fontWeight = FontWeight.Bold)
                    Text("${telemetry.speedKmh} km/h", color = Color(0xFF38BDF8), fontSize = 36.sp, fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.height(18.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        Text("หม้อน้ำ: ${telemetry.coolantTempC}°C", color = Color(0xFFFACC15), fontSize = 18.sp)
                        Text("แบต: ${telemetry.batteryVolt}V", color = Color(0xFF4ADE80), fontSize = 18.sp)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth().height(64.dp)
                .background(Color(0xFF1E2638), RoundedCornerShape(16.dp))
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            DockButton("Google Maps") { launchApp(context, "com.google.android.apps.maps") }
            DockButton("กล้อง 360°") { onOpen360() }
            DockButton("YouTube") { launchApp(context, "com.google.android.youtube") }
            DockButton("Google") { launchApp(context, "com.google.android.googlequicksearchbox") }
            DockButton("โทรศัพท์") { context.startActivity(Intent(Intent.ACTION_DIAL)) }
            DockButton("DSP EQ 34-Band", isHighlight = true) { onOpenEq() }
        }
    }
}

@Composable
fun DspEqualizerScreen(controller: DspEqualizerController, onBack: () -> Unit) {
    val gains = remember { mutableStateListOf(*Array(34) { 0f }) }

    Column(modifier = Modifier.fillMaxSize().background(Color(0xFF0B0F17)).padding(16.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("34-BAND DSP EQUALIZER (20Hz - 40,000Hz)", color = Color.Cyan, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Button(onClick = onBack, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626))) {
                Text("กลับหน้าหลัก", color = Color.White)
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier.weight(1f).fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            controller.frequencies.forEachIndexed { index, freq ->
                val freqLabel = if (freq >= 1000) "${(freq / 100).roundToInt() / 10.0}k" else "${freq.roundToInt()}"
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(46.dp)) {
                    Text("${gains[index].roundToInt()}dB", color = Color.White, fontSize = 11.sp)
                    Box(modifier = Modifier.height(210.dp), contentAlignment = Alignment.Center) {
                        Slider(
                            value = gains[index],
                            onValueChange = { newValue ->
                                gains[index] = newValue
                                controller.setBandGain(index, newValue)
                            },
                            valueRange = -12f..12f,
                            modifier = Modifier.width(190.dp).rotate(270f)
                        )
                    }
                    Text(freqLabel, color = Color.Gray, fontSize = 11.sp)
                }
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = {
                gains.indices.forEach { gains[it] = 0f; controller.setBandGain(it, 0f) }
            }) { Text("รีเซ็ต (Flat)") }
            
            Button(onClick = {
                gains.indices.forEach { i ->
                    val presetVal = when {
                        i < 6 -> 4.5f
                        i > 26 -> 3.5f
                        else -> 0f
                    }
                    gains[i] = presetVal
                    controller.setBandGain(i, presetVal)
                }
            }) { Text("Preset: Mazda 2 Cabin") }
        }
    }
}

@Composable
fun Camera360CalibrationScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var selectedCam by remember { mutableStateOf("FRONT") }
    var brightness by remember { mutableFloatStateOf(50f) }
    var contrast by remember { mutableFloatStateOf(50f) }

    Column(modifier = Modifier.fillMaxSize().background(Color(0xFF0B0F17)).padding(14.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("360° CAMERA & CALIBRATION (ผ้า 440x120 cm)", color = Color.Cyan, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { launchApp(context, "com.android.camera360") }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7))) {
                    Text("เปิดภาพสด 360° โรงงาน")
                }
                Button(onClick = onBack, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626))) {
                    Text("กลับหน้าหลัก")
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Row(modifier = Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                modifier = Modifier.weight(1f).fillMaxHeight()
                    .background(Color(0xFF161E2E), RoundedCornerShape(16.dp)).padding(16.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val matW = size.width * 0.85f
                    val matH = size.height * 0.18f
                    val startX = (size.width - matW) / 2f

                    drawRect(Color.White, topLeft = Offset(startX, 20f), size = Size(matW, matH))
                    val sqSize = matH * 0.8f
                    drawRect(Color.Black, topLeft = Offset(startX + 15f, 20f + (matH - sqSize) / 2), size = Size(sqSize, sqSize))
                    drawRect(Color.Black, topLeft = Offset(startX + matW - sqSize - 15f, 20f + (matH - sqSize) / 2), size = Size(sqSize, sqSize))

                    val carW = matW * 0.38f
                    val carH = size.height * 0.45f
                    drawRect(Color(0xFF38BDF8), topLeft = Offset((size.width - carW) / 2f, (size.height - carH) / 2f), size = Size(carW, carH))

                    val rearY = size.height - matH - 20f
                    drawRect(Color.White, topLeft = Offset(startX, rearY), size = Size(matW, matH))
                    drawRect(Color.Black, topLeft = Offset(startX + 15f, rearY + (matH - sqSize) / 2), size = Size(sqSize, sqSize))
                    drawRect(Color.Black, topLeft = Offset(startX + matW - sqSize - 15f, rearY + (matH - sqSize) / 2), size = Size(sqSize, sqSize))
                }
            }

            Column(
                modifier = Modifier.weight(1f).fillMaxHeight()
                    .background(Color(0xFF121824), RoundedCornerShape(16.dp)).padding(14.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Text("เลือกปรับกล้องแต่ละจุด:", color = Color.White, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("FRONT", "REAR", "LEFT", "RIGHT").forEach { cam ->
                        Button(
                            onClick = { selectedCam = cam },
                            colors = ButtonDefaults.buttonColors(containerColor = if (selectedCam == cam) Color.Cyan else Color(0xFF2D3748))
                        ) { Text(cam, color = if (selectedCam == cam) Color.Black else Color.White) }
                    }
                }

                Text("ความสว่าง ($selectedCam): ${brightness.toInt()}%", color = Color.LightGray)
                Slider(value = brightness, onValueChange = { brightness = it }, valueRange = 0f..100f)

                Text("คอนทราสต์ ($selectedCam): ${contrast.toInt()}%", color = Color.LightGray)
                Slider(value = contrast, onValueChange = { contrast = it }, valueRange = 0f..100f)

                Box(modifier = Modifier.fillMaxWidth().border(1.dp, Color.Cyan, RoundedCornerShape(8.dp)).padding(10.dp)) {
                    Column {
                        Text("สเปกผ้า: 2-Strip Front/Rear (440cm x 120cm)", color = Color.Cyan, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        Text("• บล็อกสีดำ: 100x100 cm | ระยะห่างกึ่งกลาง: 110 cm", color = Color.White, fontSize = 12.sp)
                        Text("• มิติตัวรถอ้างอิง: Mazda 2 DE (3,900 x 1,695 mm)", color = Color.White, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
fun DockButton(label: String, isHighlight: Boolean = false, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(containerColor = if (isHighlight) Color(0xFF0284C7) else Color(0xFF2D3748)),
        shape = RoundedCornerShape(10.dp),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Text(label, color = Color.White, fontSize = 13.sp)
    }
}

fun launchApp(context: Context, packageName: String) {
    val intent = context.packageManager.getLaunchIntentForPackage(packageName)
    if (intent != null) context.startActivity(intent)
}
