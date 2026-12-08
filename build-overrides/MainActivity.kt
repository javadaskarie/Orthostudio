package com.orthostudio

import android.content.Context
import android.net.Uri
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.io.DataInputStream
import java.io.DataOutputStream
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import android.opengl.Matrix
import kotlin.math.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { OrthoStudioScreen() }
    }
}

@Composable
private fun OrthoStudioScreen() {
    val context = LocalContext.current
    var mesh by remember { mutableStateOf<FloatArray?>(null) }
    var fileName by remember { mutableStateOf("No model loaded") }
    var error by remember { mutableStateOf<String?>(null) }
    var glView by remember { mutableStateOf<FourViewGLSurface?>(null) }
    var knownLengthMm by remember { mutableStateOf("100") }
    var moveX by remember { mutableStateOf("0") }
    var moveY by remember { mutableStateOf("0") }
    var moveZ by remember { mutableStateOf("0") }
    var rotateZ by remember { mutableStateOf("0") }
    var scaleFactor by remember { mutableStateOf("1.0") }
    data class Snapshot(val vertices: FloatArray?, val name: String, val scaleMm: String)
    var undoStack by remember { mutableStateOf(listOf<Snapshot>()) }
    var redoStack by remember { mutableStateOf(listOf<Snapshot>()) }
    fun snapshot() = Snapshot(mesh?.copyOf(), fileName, knownLengthMm)
    fun rememberChange() { undoStack = undoStack + snapshot(); if (undoStack.size > 30) undoStack = undoStack.drop(1); redoStack = emptyList() }
    val saveProjectPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        val current = mesh
        if (uri != null && current != null) Thread {
            try {
                DataOutputStream(context.contentResolver.openOutputStream(uri)!!).use { out ->
                    out.writeInt(0x4F525448); out.writeInt(1); out.writeUTF(fileName); out.writeUTF(knownLengthMm)
                    out.writeInt(current.size); current.forEach { out.writeFloat(it) }
                }
                android.os.Handler(android.os.Looper.getMainLooper()).post { error = "پروژه OrthoStudio ذخیره شد." }
            } catch (_: Exception) { android.os.Handler(android.os.Looper.getMainLooper()).post { error = "ذخیره پروژه ناموفق بود." } }
        }.start()
    }
    val openProjectPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) Thread {
            try {
                val loaded = DataInputStream(context.contentResolver.openInputStream(uri)!!).use { input ->
                    require(input.readInt() == 0x4F525448) { "فایل پروژه معتبر نیست" }
                    require(input.readInt() == 1) { "نسخه پروژه پشتیبانی نمی‌شود" }
                    val name = input.readUTF(); val scale = input.readUTF(); val n = input.readInt()
                    require(n in 9..15000000 && n % 9 == 0) { "اندازه مش نامعتبر است" }
                    val v = FloatArray(n) { input.readFloat() }
                    Triple(v, name, scale)
                }
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    rememberChange(); mesh = loaded.first; fileName = loaded.second; knownLengthMm = loaded.third
                    glView?.setMesh(loaded.first); error = "پروژه باز شد."
                }
            } catch (_: Exception) { android.os.Handler(android.os.Looper.getMainLooper()).post { error = "بازکردن پروژه ناموفق بود." } }
        }.start()
    }
    val exportPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("model/stl")) { uri: Uri? ->
        val current = mesh
        val mm = knownLengthMm.toFloatOrNull()
        if (uri != null && current != null && mm != null && mm > 0f) {
            Thread {
                try {
                    val bytes = makeBinaryStl(current, mm / 2f, fileName)
                    context.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
                    android.os.Handler(android.os.Looper.getMainLooper()).post { error = "فایل STL بر حسب میلی‌متر ذخیره شد." }
                } catch (_: Exception) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post { error = "ذخیره فایل انجام نشد." }
                }
            }.start()
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            error = "در حال خواندن و پردازش فایل STL..."
            Thread {
                try {
                    val bytes = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                    val parsed = parseStl(bytes)
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        rememberChange()
                        mesh = parsed
                        glView?.setMesh(parsed)
                        fileName = uri.lastPathSegment?.substringAfterLast('/') ?: "STL model"
                        error = null
                    }
                } catch (e: Exception) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post { error = e.message ?: "خواندن فایل STL ناموفق بود." }
                }
            }.start()
        }
    }
    MaterialTheme(colorScheme = darkColorScheme(
        background = Color(0xFF171A20), surface = Color(0xFF222731),
        primary = Color(0xFF56B6C2), onSurface = Color(0xFFE7EAF0)
    )) {
        Row(Modifier.fillMaxSize().background(Color(0xFF171A20)).padding(10.dp)) {
            Column(Modifier.width(180.dp).fillMaxHeight().background(Color(0xFF222731), RoundedCornerShape(12.dp)).padding(12.dp).verticalScroll(rememberScrollState())) {
                Text("OrthoStudio", style = MaterialTheme.typography.titleLarge, color = Color.White)
                Spacer(Modifier.height(18.dp))
                Button(onClick = { picker.launch(arrayOf("model/stl", "application/sla", "application/octet-stream", "*/*")) }, modifier = Modifier.fillMaxWidth()) { Text("افزودن اسکن STL") }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedButton(onClick = { openProjectPicker.launch(arrayOf("application/octet-stream", "*/*")) }, modifier = Modifier.weight(1f)) { Text("بازکردن") }
                    OutlinedButton(onClick = { saveProjectPicker.launch("OrthoStudio.ortho") }, enabled = mesh != null, modifier = Modifier.weight(1f)) { Text("ذخیره") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedButton(onClick = { if (undoStack.isNotEmpty()) { redoStack = redoStack + snapshot(); val p = undoStack.last(); undoStack = undoStack.dropLast(1); mesh = p.vertices; fileName = p.name; knownLengthMm = p.scaleMm; glView?.setMesh(p.vertices) } }, enabled = undoStack.isNotEmpty(), modifier = Modifier.weight(1f)) { Text("Undo") }
                    OutlinedButton(onClick = { if (redoStack.isNotEmpty()) { undoStack = undoStack + snapshot(); val p = redoStack.last(); redoStack = redoStack.dropLast(1); mesh = p.vertices; fileName = p.name; knownLengthMm = p.scaleMm; glView?.setMesh(p.vertices) } }, enabled = redoStack.isNotEmpty(), modifier = Modifier.weight(1f)) { Text("Redo") }
                }
                Spacer(Modifier.height(12.dp))
                Text("مدل: $fileName", color = Color(0xFFCDD4DF), style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                Text(if (mesh == null) "برای شروع یک فایل STL انتخاب کنید." else "تعداد رأس‌ها: ${mesh!!.size / 3}", color = Color(0xFF9FAABD), style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(10.dp))
                Text("کالیبراسیون مقیاس", color = Color.White, style = MaterialTheme.typography.labelMedium)
                Text("طول بزرگ‌ترین بُعد (mm)", color = Color(0xFF9FAABD), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = knownLengthMm, onValueChange = { v -> if (v.length <= 9 && v.all { it.isDigit() || it == '.' }) knownLengthMm = v }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = { if (mesh != null && (knownLengthMm.toFloatOrNull() ?: 0f) > 0f) exportPicker.launch("OrthoStudio-calibrated.stl") }, enabled = mesh != null, modifier = Modifier.fillMaxWidth()) { Text("خروجی STL با مقیاس mm") }
                val calibrated = knownLengthMm.toFloatOrNull()?.takeIf { it > 0f }
                val extents = mesh?.let { v ->
                    var ax = Float.POSITIVE_INFINITY; var ay = ax; var az = ax
                    var bx = Float.NEGATIVE_INFINITY; var by = bx; var bz = bx
                    for (i in v.indices step 3) {
                        ax = min(ax, v[i]); bx = max(bx, v[i])
                        ay = min(ay, v[i+1]); by = max(by, v[i+1])
                        az = min(az, v[i+2]); bz = max(bz, v[i+2])
                    }
                    floatArrayOf(bx-ax, by-ay, bz-az)
                }
                if (calibrated != null && extents != null) {
                    val largest = max(extents[0], max(extents[1], extents[2])).coerceAtLeast(0.00001f)
                    Text("ابعاد تقریبی پس از کالیبراسیون", color = Color.White, style = MaterialTheme.typography.labelMedium)
                    Text("X: %.1f mm   Y: %.1f mm   Z: %.1f mm".format(extents[0]/largest*calibrated, extents[1]/largest*calibrated, extents[2]/largest*calibrated), color = Color(0xFF9FAABD), style = MaterialTheme.typography.bodySmall)
                }
                val metrics = remember(mesh, calibrated) {
                    if (mesh != null && calibrated != null) meshMetrics(mesh!!, calibrated / 2f) else null
                }
                if (metrics != null) {
                    Spacer(Modifier.height(8.dp))
                    Text("اندازه‌گیری مش", color = Color.White, style = MaterialTheme.typography.labelMedium)
                    Text("مساحت سطح: %.1f mm²".format(metrics.first), color = Color(0xFF9FAABD), style = MaterialTheme.typography.bodySmall)
                    Text("حجم تقریبی: %.1f mm³".format(metrics.second), color = Color(0xFF9FAABD), style = MaterialTheme.typography.bodySmall)
                    Text("حجم فقط برای مش بسته و جهت‌دار معتبر است.", color = Color(0xFFFFC078), style = MaterialTheme.typography.bodySmall)
                }

                var health by remember { mutableStateOf<MeshHealth?>(null) }
                LaunchedEffect(mesh) {
                    val currentMesh = mesh
                    health = if (currentMesh == null) null else withContext(Dispatchers.Default) { inspectMesh(currentMesh) }
                }
                val currentHealth = health
                if (currentHealth != null) {
                    Spacer(Modifier.height(8.dp))
                    Text("سلامت مش", color = Color.White, style = MaterialTheme.typography.labelMedium)
                    Text("مثلث‌ها: ${currentHealth.triangles} · لبه‌های مرزی: ${currentHealth.boundaryEdges}", color = Color(0xFF9FAABD), style = MaterialTheme.typography.bodySmall)
                    Text("مثلث‌های خراب/صفرمساحت: ${currentHealth.invalidTriangles} · لبه‌های غیرچندمنیفولد: ${currentHealth.nonManifoldEdges}", color = if (currentHealth.invalidTriangles > 0 || currentHealth.nonManifoldEdges > 0) Color(0xFFFFC078) else Color(0xFF9FAABD), style = MaterialTheme.typography.bodySmall)
                    Text(if (currentHealth.invalidTriangles == 0 && currentHealth.nonManifoldEdges == 0 && currentHealth.boundaryEdges == 0) "مش از نظر بررسی پایه بسته و بدون مثلث خراب است." else "این بررسی پایه است؛ برای اصلاح خودکار توپولوژی کافی نیست.", color = Color(0xFF9FAABD), style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(
                    onClick = {
                        val source = mesh
                        if (source != null) {
                            val (welded, mergedCount) = weldDuplicateVertices(source)
                            val cleaned = removeDegenerateTriangles(welded)
                            if (mergedCount > 0 || cleaned.size < welded.size) {
                                rememberChange()
                                mesh = cleaned
                                glView?.setMesh(cleaned)
                                error = "یکپارچه‌سازی انجام شد؛ رأس‌های ادغام‌شده: $mergedCount · مثلث‌های حذف‌شده پس از ادغام: ${(welded.size - cleaned.size) / 9}"
                            } else {
                                error = "رأس تکراری در تلورانس فعلی پیدا نشد."
                            }
                        }
                    },
                    enabled = mesh != null,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("یکپارچه‌سازی رأس‌های تکراری") }
                OutlinedButton(
                    onClick = {
                        val source = mesh
                        if (source != null) {
                            val repaired = removeDegenerateTriangles(source)
                            if (repaired.size in 9 until source.size) {
                                rememberChange()
                                mesh = repaired
                                glView?.setMesh(repaired)
                                error = "مثلث‌های خراب حذف شدند: ${(source.size - repaired.size) / 9}"
                            } else {
                                error = "مثلث خراب قابل حذف پیدا نشد."
                            }
                        }
                    },
                    enabled = mesh != null && currentHealth != null && currentHealth.invalidTriangles > 0,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("حذف مثلث‌های خراب") }
                Spacer(Modifier.height(10.dp))
                Text("تبدیل هندسی مدل", color = Color.White, style = MaterialTheme.typography.labelMedium)
                Text("جابجایی در فضای نرمال‌شده", color = Color(0xFF9FAABD), style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedTextField(value = moveX, onValueChange = { moveX = it.take(8) }, label = { Text("X") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = moveY, onValueChange = { moveY = it.take(8) }, label = { Text("Y") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = moveZ, onValueChange = { moveZ = it.take(8) }, label = { Text("Z") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                OutlinedTextField(value = rotateZ, onValueChange = { rotateZ = it.take(8) }, label = { Text("چرخش حول Z (درجه)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = scaleFactor, onValueChange = { scaleFactor = it.take(8) }, label = { Text("ضریب اندازه (مثلاً 1.1)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Button(onClick = {
                    val current = mesh
                    val x = moveX.toFloatOrNull(); val y = moveY.toFloatOrNull(); val z = moveZ.toFloatOrNull()
                    val angle = rotateZ.toFloatOrNull(); val factor = scaleFactor.toFloatOrNull()
                    if (current != null && x != null && y != null && z != null && angle != null && factor != null && factor in 0.01f..100f) {
                        rememberChange()
                        val changed = transformMesh(current, x, y, z, angle, factor)
                        mesh = changed; glView?.setMesh(changed); error = "تبدیل هندسی روی مدل اعمال شد."
                    } else error = "مقادیر تبدیل معتبر نیستند؛ ضریب اندازه باید بین 0.01 تا 100 باشد."
                }, enabled = mesh != null, modifier = Modifier.fillMaxWidth()) { Text("اعمال تبدیل به مدل") }
                OutlinedButton(onClick = { moveX = "0"; moveY = "0"; moveZ = "0"; rotateZ = "0"; scaleFactor = "1.0" }, modifier = Modifier.fillMaxWidth()) { Text("پاک‌کردن مقادیر تبدیل") }
                error?.let { Text(it, color = Color(0xFFFF8A80), style = MaterialTheme.typography.bodySmall) }
                Spacer(Modifier.height(10.dp))
                Text("کنترل دوربین", color = Color.White, style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedButton(onClick = { glView?.resetCamera() }, modifier = Modifier.weight(1f)) { Text("بازنشانی") }
                    OutlinedButton(onClick = { glView?.zoomBy(1.2f) }, modifier = Modifier.weight(1f)) { Text("+") }
                    OutlinedButton(onClick = { glView?.zoomBy(0.83f) }, modifier = Modifier.weight(1f)) { Text("−") }
                }
                Spacer(Modifier.weight(1f))
                Text("نمایش زنده مش سه‌بعدی", color = Color(0xFF56B6C2), style = MaterialTheme.typography.labelMedium)
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f).fillMaxHeight()) {
                Text("فضای طراحی · چهار نمای همگام", color = Color.White, modifier = Modifier.padding(bottom = 8.dp))
                AndroidView(factory = { ctx -> FourViewGLSurface(ctx).also { glView = it; it.setMesh(mesh) } },
                    update = { glView = it; it.setMesh(mesh) }, modifier = Modifier.fillMaxSize())
            }
        }
    }
}

private data class MeshHealth(val triangles: Int, val invalidTriangles: Int, val boundaryEdges: Int, val nonManifoldEdges: Int)

private fun weldDuplicateVertices(vertices: FloatArray, tolerance: Float = 0.00001f): Pair<FloatArray, Int> {
    val canonical = HashMap<String, FloatArray>()
    val output = vertices.copyOf()
    var merged = 0
    var i = 0
    while (i + 2 < vertices.size) {
        val x = vertices[i]
        val y = vertices[i + 1]
        val z = vertices[i + 2]
        if (x.isFinite() && y.isFinite() && z.isFinite()) {
            val qx = kotlin.math.round(x / tolerance).toLong()
            val qy = kotlin.math.round(y / tolerance).toLong()
            val qz = kotlin.math.round(z / tolerance).toLong()
            val key = "$qx,$qy,$qz"
            val point = canonical[key]
            if (point == null) {
                canonical[key] = floatArrayOf(x, y, z)
            } else {
                if (x != point[0] || y != point[1] || z != point[2]) merged++
                output[i] = point[0]
                output[i + 1] = point[1]
                output[i + 2] = point[2]
            }
        }
        i += 3
    }
    return Pair(output, merged)
}

private fun removeDegenerateTriangles(vertices: FloatArray): FloatArray {
    val cleaned = FloatArray(vertices.size)
    var out = 0
    var i = 0
    while (i + 8 < vertices.size) {
        var finite = true
        for (j in 0..8) if (!vertices[i + j].isFinite()) finite = false
        if (finite) {
            val ax = vertices[i].toDouble(); val ay = vertices[i + 1].toDouble(); val az = vertices[i + 2].toDouble()
            val bx = vertices[i + 3].toDouble(); val by = vertices[i + 4].toDouble(); val bz = vertices[i + 5].toDouble()
            val cx = vertices[i + 6].toDouble(); val cy = vertices[i + 7].toDouble(); val cz = vertices[i + 8].toDouble()
            val ux = bx - ax; val uy = by - ay; val uz = bz - az
            val wx = cx - ax; val wy = cy - ay; val wz = cz - az
            val nx = uy * wz - uz * wy; val ny = uz * wx - ux * wz; val nz = ux * wy - uy * wx
            if (nx * nx + ny * ny + nz * nz >= 1e-16) {
                for (j in 0..8) cleaned[out++] = vertices[i + j]
            }
        }
        i += 9
    }
    return cleaned.copyOf(out)
}

private fun inspectMesh(v: FloatArray): MeshHealth {
    val edgeUse = HashMap<String, Int>()
    fun vertexKey(i: Int): String {
        val x = kotlin.math.round(v[i] * 100000f).toInt()
        val y = kotlin.math.round(v[i + 1] * 100000f).toInt()
        val z = kotlin.math.round(v[i + 2] * 100000f).toInt()
        return "$x,$y,$z"
    }
    fun addEdge(a: String, b: String) {
        val key = if (a <= b) "$a|$b" else "$b|$a"
        edgeUse[key] = (edgeUse[key] ?: 0) + 1
    }
    var invalid = 0
    val triangles = v.size / 9
    for (t in 0 until triangles) {
        val i = t * 9
        var finite = true
        for (j in 0..8) if (!v[i + j].isFinite()) finite = false
        if (!finite) { invalid++; continue }
        val ax = v[i].toDouble(); val ay = v[i + 1].toDouble(); val az = v[i + 2].toDouble()
        val bx = v[i + 3].toDouble(); val by = v[i + 4].toDouble(); val bz = v[i + 5].toDouble()
        val cx = v[i + 6].toDouble(); val cy = v[i + 7].toDouble(); val cz = v[i + 8].toDouble()
        val ux = bx - ax; val uy = by - ay; val uz = bz - az
        val wx = cx - ax; val wy = cy - ay; val wz = cz - az
        val nx = uy * wz - uz * wy; val ny = uz * wx - ux * wz; val nz = ux * wy - uy * wx
        if (nx * nx + ny * ny + nz * nz < 1e-16) invalid++
        val a = vertexKey(i); val b = vertexKey(i + 3); val c = vertexKey(i + 6)
        addEdge(a, b); addEdge(b, c); addEdge(c, a)
    }
    return MeshHealth(triangles, invalid, edgeUse.values.count { it == 1 }, edgeUse.values.count { it > 2 })
}

private fun meshMetrics(vertices: FloatArray, scale: Float): Pair<Double, Double> {
    var area = 0.0
    var signedVolume = 0.0
    var i = 0
    while (i + 8 < vertices.size) {
        val ax = vertices[i].toDouble(); val ay = vertices[i + 1].toDouble(); val az = vertices[i + 2].toDouble()
        val bx = vertices[i + 3].toDouble(); val by = vertices[i + 4].toDouble(); val bz = vertices[i + 5].toDouble()
        val cx = vertices[i + 6].toDouble(); val cy = vertices[i + 7].toDouble(); val cz = vertices[i + 8].toDouble()
        val abx = bx - ax; val aby = by - ay; val abz = bz - az
        val acx = cx - ax; val acy = cy - ay; val acz = cz - az
        val nx = aby * acz - abz * acy
        val ny = abz * acx - abx * acz
        val nz = abx * acy - aby * acx
        area += 0.5 * sqrt(nx * nx + ny * ny + nz * nz)
        signedVolume += (ax * (by * cz - bz * cy) + ay * (bz * cx - bx * cz) + az * (bx * cy - by * cx)) / 6.0
        i += 9
    }
    val s = scale.toDouble()
    return Pair(area * s * s, abs(signedVolume) * s * s * s)
}

private fun transformMesh(input: FloatArray, tx: Float, ty: Float, tz: Float, degrees: Float, scale: Float): FloatArray {
    val out = input.copyOf()
    val radians = Math.toRadians(degrees.toDouble())
    val c = cos(radians).toFloat()
    val s = sin(radians).toFloat()
    for (i in out.indices step 3) {
        val x = input[i] * scale
        val y = input[i + 1] * scale
        out[i] = x * c - y * s + tx
        out[i + 1] = x * s + y * c + ty
        out[i + 2] = input[i + 2] * scale + tz
    }
    return out
}

private fun makeBinaryStl(vertices: FloatArray, scale: Float, name: String): ByteArray {
    val triangles = vertices.size / 9
    val out = ByteBuffer.allocate(84 + triangles * 50).order(ByteOrder.LITTLE_ENDIAN)
    out.put(("OrthoStudio " + name).toByteArray(Charsets.US_ASCII).copyOf(80))
    out.putInt(triangles)
    for (i in 0 until triangles) {
        val p = i * 9
        val ax = vertices[p + 3] - vertices[p]; val ay = vertices[p + 4] - vertices[p + 1]; val az = vertices[p + 5] - vertices[p + 2]
        val bx = vertices[p + 6] - vertices[p]; val by = vertices[p + 7] - vertices[p + 1]; val bz = vertices[p + 8] - vertices[p + 2]
        var nx = ay * bz - az * by; var ny = az * bx - ax * bz; var nz = ax * by - ay * bx
        val len = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-12f)
        nx /= len; ny /= len; nz /= len
        out.putFloat(nx); out.putFloat(ny); out.putFloat(nz)
        for (j in 0..8) out.putFloat(vertices[p + j] * scale)
        out.putShort(0)
    }
    return out.array()
}

private fun parseStl(data: ByteArray): FloatArray {
    require(data.size >= 15) { "فایل STL معتبر نیست" }
    fun readFloat(offset: Int): Float = ByteBuffer.wrap(data, offset, 4).order(ByteOrder.LITTLE_ENDIAN).float
    val count = if (data.size >= 84) ByteBuffer.wrap(data, 80, 4).order(ByteOrder.LITTLE_ENDIAN).int else -1
    val binaryExpected = count >= 0 && count <= 5_000_000 && 84L + count.toLong() * 50L == data.size.toLong()
    val values = ArrayList<Float>()
    if (binaryExpected) {
        var p = 84
        repeat(count) {
            p += 12
            repeat(9) { values.add(readFloat(p)); p += 4 }
            p += 2
        }
    } else {
        val text = data.toString(Charsets.US_ASCII)
        val regex = Regex("""vertex\s+([-+0-9.eE]+)\s+([-+0-9.eE]+)\s+([-+0-9.eE]+)""", RegexOption.IGNORE_CASE)
        regex.findAll(text).forEach { m ->
            for (i in 1..3) values.add(m.groupValues[i].toFloat())
        }
    }
    require(values.size >= 9 && values.size % 9 == 0) { "هیچ مثلث معتبری در STL پیدا نشد" }
    val raw = values.toFloatArray()
    var minX=Float.POSITIVE_INFINITY; var minY=minX; var minZ=minX
    var maxX=Float.NEGATIVE_INFINITY; var maxY=maxX; var maxZ=maxX
    for (i in raw.indices step 3) {
        minX=min(minX,raw[i]); maxX=max(maxX,raw[i])
        minY=min(minY,raw[i+1]); maxY=max(maxY,raw[i+1])
        minZ=min(minZ,raw[i+2]); maxZ=max(maxZ,raw[i+2])
    }
    val cx=(minX+maxX)/2f; val cy=(minY+maxY)/2f; val cz=(minZ+maxZ)/2f
    val span=max(0.00001f,max(maxX-minX,max(maxY-minY,maxZ-minZ)))
    for(i in raw.indices step 3) {
        raw[i]=(raw[i]-cx)*2f/span
        raw[i+1]=(raw[i+1]-cy)*2f/span
        raw[i+2]=(raw[i+2]-cz)*2f/span
    }
    return raw
}

private class FourViewGLSurface(context: Context) : GLSurfaceView(context) {
    private val rendererImpl = FourViewRenderer()
    private var lastX = 0f
    private var lastY = 0f
    private var lastDistance = 0f
    fun resetCamera() { rendererImpl.resetCamera() }
    fun zoomBy(factor: Float) { rendererImpl.zoomBy(factor) }
    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> { lastX = event.x; lastY = event.y; lastDistance = 0f; return true }
            android.view.MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) lastDistance = pointerDistance(event)
                return true
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    val d = pointerDistance(event)
                    if (lastDistance > 0f) rendererImpl.zoomBy((lastDistance / d.coerceAtLeast(1f)).coerceIn(0.85f, 1.18f))
                    lastDistance = d
                } else {
                    rendererImpl.rotateBy((event.x - lastX) * 0.55f, (event.y - lastY) * 0.55f)
                }
                lastX = event.x; lastY = event.y
                return true
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> { performClick(); return true }
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }
    private fun pointerDistance(e: android.view.MotionEvent): Float {
        val dx = e.getX(0) - e.getX(1); val dy = e.getY(0) - e.getY(1)
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }
    init {
        setEGLContextClientVersion(2)
        setRenderer(rendererImpl)
        renderMode = RENDERMODE_CONTINUOUSLY
        setBackgroundColor(android.graphics.Color.rgb(24,28,35))
    }
    fun setMesh(mesh: FloatArray?) { rendererImpl.setMesh(mesh) }
}

private class FourViewRenderer : GLSurfaceView.Renderer {
    @Volatile private var vertices: FloatArray? = null
    private var program = 0
    private var position = 0
    private var mvp = 0
    private var buffer: FloatBuffer? = null
    private var surfaceWidth = 1
    private var surfaceHeight = 1
    @Volatile private var cameraYaw = 28f
    @Volatile private var cameraPitch = 18f
    @Volatile private var cameraZoom = 1f
    fun rotateBy(dx: Float, dy: Float) {
        cameraYaw = (cameraYaw + dx) % 360f
        cameraPitch = (cameraPitch + dy).coerceIn(-88f, 88f)
    }
    fun zoomBy(factor: Float) { cameraZoom = (cameraZoom * factor).coerceIn(0.25f, 5f) }
    fun resetCamera() { cameraYaw = 28f; cameraPitch = 18f; cameraZoom = 1f }
    private val projection = FloatArray(16)
    private val view = FloatArray(16)
    private val vp = FloatArray(16)
    private val model = FloatArray(16)
    private val temp = FloatArray(16)
    private val vertexShader = """
        uniform mat4 uMVP;
        attribute vec3 aPosition;
        varying vec3 vPos;
        void main(){ vPos=aPosition; gl_Position=uMVP*vec4(aPosition,1.0); }
    """.trimIndent()
    private val fragmentShader = """
        precision mediump float;
        varying vec3 vPos;
        void main(){
          float light=0.72+0.28*abs(normalize(vPos+vec3(0.001)).z);
          gl_FragColor=vec4(vec3(0.62,0.72,0.78)*light,1.0);
        }
    """.trimIndent()
    fun setMesh(mesh: FloatArray?) {
        vertices = mesh
        buffer = mesh?.let { ByteBuffer.allocateDirect(it.size*4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(it); position(0) } }
    }
    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0.09f,0.11f,0.14f,1f)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        program=GLES20.glCreateProgram()
        val vs=shader(GLES20.GL_VERTEX_SHADER,vertexShader)
        val fs=shader(GLES20.GL_FRAGMENT_SHADER,fragmentShader)
        GLES20.glAttachShader(program,vs); GLES20.glAttachShader(program,fs); GLES20.glLinkProgram(program)
        position=GLES20.glGetAttribLocation(program,"aPosition")
        mvp=GLES20.glGetUniformLocation(program,"uMVP")
    }
    private fun shader(type:Int,src:String):Int {
        val s=GLES20.glCreateShader(type); GLES20.glShaderSource(s,src); GLES20.glCompileShader(s); return s
    }
    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) { surfaceWidth=width.coerceAtLeast(1); surfaceHeight=height.coerceAtLeast(1); GLES20.glViewport(0,0,width,height) }
    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val b=buffer ?: return
        val count=(vertices?.size ?: 0)/3
        if(count==0) return
        GLES20.glUseProgram(program)
        GLES20.glEnableVertexAttribArray(position)
        GLES20.glVertexAttribPointer(position,3,GLES20.GL_FLOAT,false,12,b)
        val w=surfaceWidth; val h=surfaceHeight
        val halfW=w/2; val halfH=h/2
        drawView(0,halfH,halfW,h-halfH,count,0)
        drawView(halfW,halfH,w-halfW,h-halfH,count,1)
        drawView(0,0,halfW,halfH,count,2)
        drawView(halfW,0,w-halfW,halfH,count,3)
        GLES20.glDisableVertexAttribArray(position)
    }
    private fun drawView(x:Int,y:Int,w:Int,h:Int,count:Int,kind:Int) {
        GLES20.glViewport(x,y,w.coerceAtLeast(1),h.coerceAtLeast(1))
        Matrix.setIdentityM(model,0)
        val yaw = Math.toRadians(cameraYaw.toDouble())
        val pitch = Math.toRadians(cameraPitch.toDouble())
        val eye=when(kind){
            0->floatArrayOf(0f,0f,3.2f)
            1->floatArrayOf(3.2f,0f,0f)
            2->floatArrayOf(0f,3.2f,0.001f)
            else->floatArrayOf((3.2*cos(pitch)*sin(yaw)).toFloat(),(3.2*sin(pitch)).toFloat(),(3.2*cos(pitch)*cos(yaw)).toFloat())
        }
        val upX=0f
        val upY=if(kind==2) 0f else 1f
        val upZ=if(kind==2) -1f else 0f
        Matrix.setLookAtM(view,0,eye[0],eye[1],eye[2],0f,0f,0f,upX,upY,upZ)
        val aspect=w.toFloat()/h.coerceAtLeast(1)
        if (kind == 3) {
            Matrix.perspectiveM(projection,0,42f/cameraZoom,aspect,0.1f,20f)
        } else {
            val extent = 1.25f/cameraZoom
            if (aspect >= 1f) Matrix.orthoM(projection,0,-extent*aspect,extent*aspect,-extent,extent,0.1f,20f)
            else Matrix.orthoM(projection,0,-extent,extent,-extent/aspect,extent/aspect,0.1f,20f)
        }
        Matrix.multiplyMM(temp,0,projection,0,view,0)
        Matrix.multiplyMM(vp,0,temp,0,model,0)
        GLES20.glUniformMatrix4fv(mvp,1,false,vp,0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES,0,count)
    }
}
