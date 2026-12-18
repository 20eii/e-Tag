package com.emark.etag

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.*
import androidx.compose.runtime.*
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
        background = Ink, surface = Panel, primary = Cyan,
        onBackground = Color.White, onSurface = Color.White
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
            Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp, vertical = 18.dp)) {
                Text("e-TAG", color = Cyan, fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                Spacer(Modifier.height(8.dp))
                Text(
                    listOf("Perangkat Tag", "Radar & Kedekatan", "Peta Lokasi", "Guardian Center")[selected],
                    color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(22.dp))
                val descriptions = listOf(
                    "Jadikan perangkat ini sebagai Tag BLE atau cari Tag dari perangkat lain.",
                    "Pantau kekuatan sinyal, zona kedekatan, dan estimasi jarak Tag.",
                    "Lihat posisi perangkat dan lokasi Tag yang terakhir disinkronkan.",
                    "Pantau konektivitas, baterai, dan status Lost Mode."
                )
                ModuleIntro(
                    title = listOf("M1 • BLUETOOTH TAG", "M2 • RADAR", "M3 • PETA", "M4 • GUARDIAN")[selected],
                    description = descriptions[selected],
                    icon = tabs[selected].icon
                )
            }
        }
    }
}

@Composable
private fun ModuleIntro(title: String, description: String, icon: ImageVector) {
    Surface(modifier = Modifier.fillMaxWidth(), color = Panel, shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.size(54.dp).background(Cyan.copy(alpha = 0.12f), RoundedCornerShape(17.dp)), contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, tint = Cyan, modifier = Modifier.size(28.dp))
            }
            Text(title, color = Cyan, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
            Text(description, color = Color.White, fontSize = 16.sp, lineHeight = 23.sp)
            Text("Fondasi antarmuka • fitur perangkat menyusul", color = Muted, fontSize = 12.sp)
        }
    }
}