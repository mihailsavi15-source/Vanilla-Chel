package com.apdt.remote

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.apdt.remote.ble.ApdtBleManager
import com.apdt.remote.ble.ConnectionState
import com.apdt.remote.protocol.PacketReassembler
import com.apdt.remote.protocol.ScreenRenderer
import com.apdt.remote.transfer.ApdtFileTransfer
import com.apdt.remote.ui.DPad
import com.apdt.remote.ui.theme.ApdtAccent
import com.apdt.remote.ui.theme.ApdtBackground
import com.apdt.remote.ui.theme.ApdtGlassBorder
import com.apdt.remote.ui.theme.ApdtGlassSurface
import com.apdt.remote.ui.theme.ApdtRemoteTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class PickedFile(val uri: Uri, val name: String, val size: Long)

class MainActivity : ComponentActivity() {

    private lateinit var ble: ApdtBleManager
    private val renderer = ScreenRenderer()
    private lateinit var reassembler: PacketReassembler
    private lateinit var transfer: ApdtFileTransfer

    // Assembles the device's text replies (ACKs etc.) one line at a time. Only ever touched
    // on the BLE callback thread, same as onBytes.
    private val consoleLine = StringBuilder()
    private val pickedFile = MutableStateFlow<PickedFile?>(null)

    private val openDocument = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) pickedFile.value = queryPicked(uri) }

    private val requiredPermissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.isNotEmpty() && results.values.all { it }) ble.startScanAndConnect()
        else ble.showStatus("Bluetooth permission denied - allow it in the app's settings")
    }

    private fun hasAllPermissions(): Boolean =
        requiredPermissions.all {
            checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ble = ApdtBleManager(applicationContext)
        transfer = ApdtFileTransfer(ble, lifecycleScope)
        reassembler = PacketReassembler { packet -> renderer.handlePacket(packet) }
        reassembler.onConsole = { bytes -> feedConsole(bytes) }
        ble.onSessionStart = {
            reassembler.reset()
            renderer.clear()
            consoleLine.setLength(0)
            transfer.cancel()
        }
        ble.onBytes = reassembler::feed

        setContent {
            ApdtRemoteTheme {
                AppScreen(
                    onConnectClick = {
                        if (hasAllPermissions()) ble.startScanAndConnect()
                        else permissionLauncher.launch(requiredPermissions)
                    },
                    onDisconnectClick = { ble.disconnect() },
                    onNav = { cmd -> ble.sendCommand("nav $cmd") },
                    ble = ble,
                    renderer = renderer,
                    transfer = transfer,
                    pickedFlow = pickedFile,
                    onPickFile = { openDocument.launch(arrayOf("*/*")) },
                    onSend = { fs, path -> startUpload(fs, path) }
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        ble.disconnect()
    }

    private fun feedConsole(bytes: ByteArray) {
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            when {
                c == 0x0A -> { // newline ends a line
                    val line = consoleLine.toString()
                    consoleLine.setLength(0)
                    if (line.isNotEmpty()) transfer.onConsoleLine(line)
                }
                c == 0x0D -> {} // drop CR
                consoleLine.length < 512 -> consoleLine.append(c.toChar())
            }
        }
    }

    private fun startUpload(fs: String, path: String) {
        val pf = pickedFile.value ?: return
        transfer.start(fs, path, pf.size) { contentResolver.openInputStream(pf.uri) }
    }

    private fun queryPicked(uri: Uri): PickedFile {
        var name = "file.bin"
        var size = -1L
        contentResolver.query(uri, null, null, null, null)?.use { cur ->
            if (cur.moveToFirst()) {
                val ni = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = cur.getColumnIndex(OpenableColumns.SIZE)
                if (ni >= 0 && !cur.isNull(ni)) name = cur.getString(ni) ?: name
                if (si >= 0 && !cur.isNull(si)) size = cur.getLong(si)
            }
        }
        return PickedFile(uri, name, size)
    }
}

@Composable
private fun AppScreen(
    onConnectClick: () -> Unit,
    onDisconnectClick: () -> Unit,
    onNav: (String) -> Unit,
    ble: ApdtBleManager,
    renderer: ScreenRenderer,
    transfer: ApdtFileTransfer,
    pickedFlow: StateFlow<PickedFile?>,
    onPickFile: () -> Unit,
    onSend: (String, String) -> Unit
) {
    val state by ble.state.collectAsStateWithLifecycle()
    val status by ble.statusText.collectAsStateWithLifecycle()

    Surface(modifier = Modifier.fillMaxSize(), color = ApdtBackground) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("APDT Remote", color = ApdtAccent, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(
                status,
                color = ApdtAccent.copy(alpha = 0.75f),
                fontSize = 13.sp,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(16.dp))

            ScreenMirror(renderer, modifier = Modifier.fillMaxWidth())

            Spacer(Modifier.height(20.dp))

            when (state) {
                ConnectionState.DISCONNECTED -> {
                    Button(
                        onClick = onConnectClick,
                        colors = ButtonDefaults.buttonColors(containerColor = ApdtAccent)
                    ) { Text("Connect to APDT", color = ApdtBackground) }
                }
                ConnectionState.SCANNING, ConnectionState.CONNECTING, ConnectionState.DISCOVERING -> {
                    Button(
                        onClick = onDisconnectClick,
                        colors = ButtonDefaults.buttonColors(containerColor = ApdtGlassSurface)
                    ) { Text("Cancel", color = ApdtAccent) }
                }
                ConnectionState.CONNECTED -> {
                    DPad(onNav = onNav, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(16.dp))
                    FileTransferCard(transfer, pickedFlow, onPickFile, onSend)
                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = onDisconnectClick,
                        colors = ButtonDefaults.buttonColors(containerColor = ApdtGlassSurface)
                    ) { Text("Disconnect", color = ApdtAccent) }
                }
            }
        }
    }
}

@Composable
private fun FileTransferCard(
    transfer: ApdtFileTransfer,
    pickedFlow: StateFlow<PickedFile?>,
    onPickFile: () -> Unit,
    onSend: (String, String) -> Unit
) {
    val picked by pickedFlow.collectAsStateWithLifecycle()
    val busy by transfer.busy.collectAsStateWithLifecycle()
    val progress by transfer.progress.collectAsStateWithLifecycle()
    val tStatus by transfer.status.collectAsStateWithLifecycle()

    var useSd by remember { mutableStateOf(false) }
    // Re-defaults the path whenever a different file is picked, but stays editable.
    var path by remember(picked?.name) {
        mutableStateOf(picked?.let { "/" + it.name } ?: "/")
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(ApdtGlassSurface, RoundedCornerShape(16.dp))
            .border(1.dp, ApdtGlassBorder, RoundedCornerShape(16.dp))
            .padding(14.dp)
    ) {
        Text("Send file to TimeBed", color = ApdtAccent, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        Spacer(Modifier.height(10.dp))

        Row(Modifier.fillMaxWidth()) {
            StorageToggle("Flash", !useSd, Modifier.weight(1f)) { useSd = false }
            Spacer(Modifier.width(10.dp))
            StorageToggle("SD card", useSd, Modifier.weight(1f)) { useSd = true }
        }

        Spacer(Modifier.height(10.dp))
        Button(
            onClick = onPickFile,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = ApdtGlassSurface)
        ) { Text(picked?.name ?: "Choose a file", color = ApdtAccent) }

        if (picked != null) {
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = path,
                onValueChange = { path = it },
                label = { Text("Path on device") },
                singleLine = true,
                enabled = !busy,
                textStyle = TextStyle(color = ApdtAccent),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = { onSend(if (useSd) "sd" else "flash", path) },
                enabled = !busy && path.length > 1,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = ApdtAccent)
            ) { Text(if (busy) "Sending..." else "Send to TimeBed", color = ApdtBackground) }
        }

        if (busy || tStatus.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            if (progress >= 0f) {
                LinearProgressIndicator(
                    progress = { progress },
                    color = ApdtAccent,
                    trackColor = ApdtGlassBorder,
                    modifier = Modifier.fillMaxWidth()
                )
            } else if (busy) {
                LinearProgressIndicator(
                    color = ApdtAccent,
                    trackColor = ApdtGlassBorder,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (tStatus.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(tStatus, color = ApdtAccent.copy(alpha = 0.8f), fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun StorageToggle(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        modifier = modifier,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) ApdtAccent else ApdtGlassSurface
        )
    ) { Text(label, color = if (selected) ApdtBackground else ApdtAccent) }
}

@Composable
private fun ScreenMirror(renderer: ScreenRenderer, modifier: Modifier = Modifier) {
    // The renderer paints into its bitmap in place, which Compose can't see. Polling its
    // counter caps redraws at ~30 fps however many packets arrive in between.
    var generation by remember { mutableLongStateOf(renderer.generation) }
    LaunchedEffect(renderer) {
        while (true) {
            generation = renderer.generation
            delay(33)
        }
    }

    // Keyed on generation: reading it here is what makes the picture update.
    val image = remember(generation) { renderer.bitmap.asImageBitmap() }

    Box(
        modifier = modifier
            .background(ApdtGlassSurface, RoundedCornerShape(20.dp))
            .border(2.dp, ApdtGlassBorder, RoundedCornerShape(20.dp))
            .padding(8.dp),
        contentAlignment = Alignment.Center
    ) {
        Image(
            bitmap = image,
            contentDescription = "T-Embed screen",
            filterQuality = FilterQuality.Medium,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(image.width.toFloat() / image.height)
        )
    }
}
