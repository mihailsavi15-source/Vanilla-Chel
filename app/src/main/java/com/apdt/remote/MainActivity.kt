package com.apdt.remote

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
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
import kotlinx.coroutines.launch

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
        if (results.values.all { it }) ble.startScanAndConnect()
    }

    private fun hasAllPermissions(): Boolean =
        requiredPermissions.all {
            checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ble = ApdtBleManager(applicationContext)
        reassembler = PacketReassembler { packet -> renderer.handlePacket(packet) }

        lifecycleScope.launch {
            ble.incomingBytes.collect { bytes -> reassembler.feed(bytes) }
        }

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
            Text(status, color = ApdtAccent.copy(alpha = 0.75f), fontSize = 13.sp)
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
                    Text("...", color = ApdtAccent)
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
    // ScreenRenderer mutates its bitmap in place and bumps `generation`; re-reading
    // generation here is what drives recomposition each time a new draw op lands.
    var gen by remember { mutableLongStateOf(-1L) }
    // Poll on the compose clock instead of a Flow: the renderer already lives on the
    // BLE callback thread and recomposition only needs "did anything change".
    androidx.compose.runtime.LaunchedEffect(Unit) {
        while (true) {
            if (gen != renderer.generation) gen = renderer.generation
            kotlinx.coroutines.delay(33)
        }
    }

    val bitmap: Bitmap = renderer.bitmap
    val aspect = bitmap.width.toFloat() / bitmap.height.toFloat()

    Box(
        modifier = modifier
            .aspectRatio(if (aspect.isFinite() && aspect > 0f) aspect else 16f / 9f)
            .background(ApdtGlassSurface, RoundedCornerShape(20.dp))
            .border(2.dp, ApdtGlassBorder, RoundedCornerShape(20.dp))
            .padding(8.dp),
        contentAlignment = Alignment.Center
    ) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = "T-Embed screen",
            filterQuality = FilterQuality.None,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(aspect.takeIf { it.isFinite() && it > 0f } ?: (16f / 9f))
        )
    }
}
