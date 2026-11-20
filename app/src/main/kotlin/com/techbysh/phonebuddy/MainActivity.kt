package com.techbysh.phonebuddy

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.techbysh.phonebuddy.feature.chat.ChatScreen
import com.techbysh.phonebuddy.feature.chat.ConversationListScreen
import com.techbysh.phonebuddy.feature.image.ImageScreen
import com.techbysh.phonebuddy.feature.knowledge.KnowledgeScreen
import com.techbysh.phonebuddy.feature.models.ModelsScreen
import com.techbysh.phonebuddy.feature.settings.SettingsScreen
import com.techbysh.phonebuddy.feature.ui.PhoneBuddyTheme
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { PhoneBuddyTheme { AppRoot() } }
    }
}

private data class Tab(val route: String, val label: String, val icon: ImageVector)

private val tabs = listOf(
    Tab("chats", "Chat", Icons.AutoMirrored.Filled.Chat),
    Tab("images", "Images", Icons.Default.Image),
    Tab("knowledge", "Knowledge", Icons.Default.MenuBook),
    Tab("models", "Models", Icons.Default.Download),
    Tab("settings", "Settings", Icons.Default.Settings),
)

@Composable
private fun AppRoot() {
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    // Download/image progress notifications need this on Android 13+.
    val notif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) { if (Build.VERSION.SDK_INT >= 33) notif.launch(Manifest.permission.POST_NOTIFICATIONS) }

    Scaffold(
        bottomBar = {
            if (route?.startsWith("chat/") != true) {
                NavigationBar {
                    tabs.forEach { t ->
                        NavigationBarItem(
                            selected = route == t.route,
                            onClick = {
                                nav.navigate(t.route) {
                                    popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = { Icon(t.icon, t.label) },
                            label = { Text(t.label) },
                        )
                    }
                }
            }
        },
    ) { pad ->
        NavHost(nav, startDestination = "chats", modifier = Modifier.padding(bottom = pad.calculateBottomPadding())) {
            composable("chats") { ConversationListScreen(onOpen = { id -> nav.navigate("chat/$id") }) }
            composable("chat/{id}") { ChatScreen(onBack = { nav.popBackStack() }) }
            composable("images") { ImageScreen() }
            composable("knowledge") { KnowledgeScreen() }
            composable("models") { ModelsScreen() }
            composable("settings") { SettingsScreen() }
        }
    }
}
