package com.emark.etag

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val Ink = Color(0xFF080D18)
private val Panel = Color(0xFF111A2A)
private val Cyan = Color(0xFF45D6E8)
private val Muted = Color(0xFF91A0B8)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { ETagApp() }
    }
}

private data class ETagTab(val label: String, val icon: ImageVector)

@Composable
private fun ETagApp() {
    val tabs = listOf(
        ETagTab("Tag", Icons.Rounded.Bluetooth),
        ETagTab("Radar", Icons.Rounded.Explore),
        ETagTab("Peta", Icons.Rounded.Map),
        ETagTab("Guardian", Icons.Rounded.Security)
    )
    var selected by remember { mutableIntStateOf(0) }

    MaterialTheme(colorScheme = darkColorScheme(
        background = Ink,
        surface = Panel,
        primary = Cyan,
        onBackground = Color.White,
        onSurface = Color.White
    )) {
        Scaffold(
            containerColor = Ink,
            bottomBar = {
                NavigationBar(containerColor = Panel) {
                    tabs.forEachIndexed { index, tab ->
                        NavigationBarItem(
                            selected = selected == index,
                            onClick = { selected = index },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label) }
                        )
                    }
                }
            }
        ) { padding ->
            Column(
                modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp, vertical = 18.dp)
            ) {
                Text("e-TAG", color = Cyan, fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                Spacer(Modifier.height(8.dp))
                Text(
                    when (selected) {
                        0 -> "Perangkat Tag"
                        1 -> "Radar & Kedekatan"
                        2 -> "Peta Lokasi"
                        else -> "Guardian Center"
                    },
                    color = Color.White,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(22.dp))
                when (selected) {
                    0 -> ModuleIntro("M1 • BLUETOOTH TAG", "Jadikan perangkat ini sebagai Tag BLE atau cari Tag dari perangkat lain.", Icons.Rounded.Bluetooth)
                    1 -> ModuleIntro("M2 • RADAR", "Pantau kekuatan sinyal, zona kedekatan, dan estimasi jarak Tag.", Icons.Rounded.Explore)
                    2 -> ModuleIntro("M3 • PETA", "Lihat posisi perangkat dan lokasi Tag yang terakhir disinkronkan.", Icons.Rounded.Map)
                    else -> ModuleIntro("M4 • GUARDIAN", "Pantau konektivitas, baterai, dan status Lost Mode.", Icons.Rounded.Security)
                }
            }
        }
    }
}

@Composable
private fun ModuleIntro(title: String, description: String, icon: ImageVector) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = Panel,
        shape = RoundedCornerShape(24.dp)
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(
                modifier = Modifier.size(54.dp).background(Cyan.copy(alpha = 0.12f), RoundedCornerShape(17.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = Cyan, modifier = Modifier.size(28.dp))
            }
            Text(title, color = Cyan, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
            Text(description, color = Color.White, fontSize = 16.sp, lineHeight = 23.sp)
            Text("Modul sedang disiapkan", color = Muted, fontSize = 12.sp)
        }
    }
}
