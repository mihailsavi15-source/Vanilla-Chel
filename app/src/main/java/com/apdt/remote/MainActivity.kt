package com.apdt.remote

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.apdt.remote.ble.ApdtBleManager
import com.apdt.remote.ble.ConnectionState
import com.apdt.remote.protocol.PacketReassembler
import com.apdt.remote.protocol.ScreenRenderer
import com.apdt.remote.ui.DPad
import com.apdt.remote.ui.theme.ApdtAccent
import com.apdt.remote.ui.theme.ApdtBackground
import com.apdt.remote.ui.theme.ApdtGlassBorder
import com.apdt.remote.ui.theme.ApdtGlassSurface
import com.apdt.remote.ui.theme.ApdtRemoteTheme
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {

    private lateinit var ble: ApdtBleManager
    private val renderer = ScreenRenderer()
    private lateinit var reassembler: PacketReassembler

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
        reassembler = PacketReassembler { packet -> renderer.handlePacket(packet) }
        ble.onSessionStart = {
            reassembler.reset()
            renderer.clear()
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
                    renderer = renderer
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        ble.disconnect()
    }
}

@Composable
private fun AppScreen(
    onConnectClick: () -> Unit,
    onDisconnectClick: () -> Unit,
    onNav: (String) -> Unit,
    ble: ApdtBleManager,
    renderer: ScreenRenderer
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
            Text(
                "APDT Remote",
                color = ApdtAccent,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold
            )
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
