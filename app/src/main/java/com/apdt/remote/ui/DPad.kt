package com.apdt.remote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.apdt.remote.ui.theme.ApdtAccent
import com.apdt.remote.ui.theme.ApdtDanger
import com.apdt.remote.ui.theme.ApdtGlassBorder
import com.apdt.remote.ui.theme.ApdtGlassSurface

/**
 * Button layout chosen for APDT's horizontal-carousel / vertical-list menu style:
 * Up/Down move within a list, Left/Right (Prev/Next) move between carousel categories
 * or pages, the centre button is Select, and Back is a separate Esc button below.
 * Mirrors the firmware's serial "nav" command set 1:1 (nav up/down/prev/next/select/esc).
 */
@Composable
fun GlassButton(
    label: String,
    modifier: Modifier = Modifier,
    accent: Color = ApdtAccent,
    icon: (@Composable () -> Unit)? = null,
    onPress: () -> Unit
) {
    Box(
        modifier = modifier
            .background(ApdtGlassSurface, RoundedCornerShape(16.dp))
            .border(1.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(16.dp))
            .clickable { onPress() }
            .padding(12.dp),
        contentAlignment = Alignment.Center
    ) {
        if (icon != null) icon() else Text(label, color = accent)
    }
}

@Composable
fun DPad(onNav: (String) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            GlassButton(
                label = "Up",
                modifier = Modifier.size(64.dp),
                icon = { Icon(Icons.Filled.KeyboardArrowUp, contentDescription = "Up", tint = ApdtAccent) }
            ) { onNav("up") }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            GlassButton(
                label = "Prev",
                modifier = Modifier.size(64.dp),
                icon = { Icon(Icons.Filled.ArrowBack, contentDescription = "Prev", tint = ApdtAccent) }
            ) { onNav("prev") }

            GlassButton(
                label = "Select",
                modifier = Modifier.size(72.dp),
                accent = ApdtAccent,
                icon = { Icon(Icons.Filled.Check, contentDescription = "Select", tint = ApdtAccent) }
            ) { onNav("select") }

            GlassButton(
                label = "Next",
                modifier = Modifier.size(64.dp),
                icon = { Icon(Icons.Filled.ArrowForward, contentDescription = "Next", tint = ApdtAccent) }
            ) { onNav("next") }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            GlassButton(
                label = "Down",
                modifier = Modifier.size(64.dp),
                icon = { Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Down", tint = ApdtAccent) }
            ) { onNav("down") }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            GlassButton(
                label = "PrevPage",
                modifier = Modifier.size(56.dp),
                accent = ApdtGlassBorder
            ) { onNav("prevpage") }

            GlassButton(
                label = "Esc",
                modifier = Modifier.size(56.dp),
                accent = ApdtDanger,
                icon = { Icon(Icons.Filled.Close, contentDescription = "Esc", tint = ApdtDanger) }
            ) { onNav("esc") }

            GlassButton(
                label = "NextPage",
                modifier = Modifier.size(56.dp),
                accent = ApdtGlassBorder
            ) { onNav("nextpage") }
        }
    }
}
