package com.example.aitranslator

import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import android.Manifest
import android.content.pm.PackageManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material3.MenuAnchorType
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri

class MainActivity : ComponentActivity() {

    private var selectedModelToStart = "model-en"
    private var selectedMode = "AUDIO"

    @RequiresApi(Build.VERSION_CODES.O)
    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            checkOverlayAndStart(selectedMode)
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, SubtitleOverlayService::class.java).apply {
                putExtra("resultCode", result.resultCode)
                putExtra("data", result.data)
                putExtra("selected_model", selectedModelToStart)
                putExtra("mode", selectedMode)
            }
            startForegroundService(serviceIntent)
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SettingsRepository.init(this)
        setContent {
            MaterialTheme {
                MainScreen()
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun MainScreen() {
        val context = LocalContext.current
        val models = remember {
            try {
                context.assets.list("")?.filter { it.startsWith("model-") } ?: listOf("model-en")
            } catch (e: Exception) {
                listOf("model-en")
            }
        }
        
        var expanded by remember { mutableStateOf(false) }
        var selectedModel by remember { mutableStateOf(if (models.contains("model-en")) "model-en" else models.firstOrNull() ?: "model-en") }

        val settings by SettingsRepository.settings.collectAsState()

        Box(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                item {
                    Spacer(modifier = Modifier.height(32.dp))
                    ExposedDropdownMenuBox(
                        expanded = expanded,
                        onExpandedChange = { expanded = !expanded }
                    ) {
                        OutlinedTextField(
                            value = selectedModel,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Select Vosk Model") },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                            modifier = Modifier.menuAnchor(type = androidx.compose.material3.ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled = true)
                        )
                        ExposedDropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false }
                        ) {
                            models.forEach { model ->
                                DropdownMenuItem(
                                    text = { Text(model) },
                                    onClick = {
                                        selectedModel = model
                                        expanded = false
                                    }
                                )
                            }
                        }
                    }
                    
                    Spacer(modifier = Modifier.height(24.dp))
                    
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Show Original Text")
                        Switch(
                            checked = settings.showOriginalText,
                            onCheckedChange = { SettingsRepository.updateSettings(settings.copy(showOriginalText = it)) }
                        )
                    }
                    
                    Spacer(modifier = Modifier.height(16.dp))
                    
                    Text("Text Size: ${settings.textSize.toInt()}sp")
                    Slider(
                        value = settings.textSize,
                        onValueChange = { SettingsRepository.updateSettings(settings.copy(textSize = it)) },
                        valueRange = 14f..40f
                    )
                    
                    Spacer(modifier = Modifier.height(16.dp))
                    
                    Text("Background Opacity: ${(settings.bgOpacity * 100).toInt()}%")
                    Slider(
                        value = settings.bgOpacity,
                        onValueChange = { SettingsRepository.updateSettings(settings.copy(bgOpacity = it)) },
                        valueRange = 0f..1f
                    )
                    
                    Spacer(modifier = Modifier.height(16.dp))
                    
                    ColorPicker("Original Text Color", settings.originalColor) { c ->
                        SettingsRepository.updateSettings(settings.copy(originalColor = c))
                    }
                    ColorPicker("Draft Text Color", settings.draftColor) { c ->
                        SettingsRepository.updateSettings(settings.copy(draftColor = c))
                    }
                    ColorPicker("Final Text Color", settings.finalColor) { c ->
                        SettingsRepository.updateSettings(settings.copy(finalColor = c))
                    }

                    Spacer(modifier = Modifier.height(32.dp))
                    
                    var currentMode by remember { mutableStateOf("AUDIO") }
                    
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        Button(
                            onClick = { currentMode = "AUDIO" },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (currentMode == "AUDIO") MaterialTheme.colorScheme.primary else Color.Gray
                            )
                        ) {
                            Text("Audio")
                        }
                        
                        Button(
                            onClick = { currentMode = "OCR" },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (currentMode == "OCR") MaterialTheme.colorScheme.primary else Color.Gray
                            )
                        ) {
                            Text("OCR")
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                    
                    val isServiceRunning by SubtitleOverlayService.isRunning.collectAsState()
                    
                    Button(
                        onClick = { 
                            if (isServiceRunning) {
                                val intent = Intent(context, SubtitleOverlayService::class.java)
                                intent.action = "STOP"
                                context.startService(intent)
                            } else {
                                selectedModelToStart = selectedModel
                                startTranslation(currentMode) 
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isServiceRunning) Color.Red else MaterialTheme.colorScheme.primary
                        )
                    ) {
                        Text(if (isServiceRunning) "Stop Translation" else "Start Translation")
                    }
                    Spacer(modifier = Modifier.height(32.dp))
                }
            }
        }
    }

    @Composable
    private fun ColorPicker(title: String, selectedColor: Long, onColorSelected: (Long) -> Unit) {
        val colors = listOf(
            0xFFFFFFFF, // White
            0xFF000000, // Black
            0xFFFFFF00, // Yellow
            0xFFFF9800, // Orange
            0xFF00FF00, // Green
            0xFF4CAF50, // Darker Green
            0xFF00FFFF, // Cyan
            0xFF2196F3, // Blue
            0xFFFF00FF, // Magenta
            0xFF9C27B0, // Purple
            0xFFCCCCCC, // LightGray
            0xFF888888, // Gray
            0xFFFF0000, // Red
            0xFFE91E63  // Pink
        )
        var showCustomDialog by remember { mutableStateOf(false) }
        
        if (showCustomDialog) {
            var red by remember { mutableFloatStateOf(Color(selectedColor).red) }
            var green by remember { mutableFloatStateOf(Color(selectedColor).green) }
            var blue by remember { mutableFloatStateOf(Color(selectedColor).blue) }
            
            AlertDialog(
                onDismissRequest = { showCustomDialog = false },
                title = { Text("Custom RGB") },
                text = {
                    Column {
                        Box(modifier = Modifier
                            .fillMaxWidth()
                            .height(60.dp)
                            .background(Color(red, green, blue)))
                        Spacer(Modifier.height(16.dp))
                        Text("Red: ${(red * 255).toInt()}")
                        Slider(value = red, onValueChange = { red = it })
                        Text("Green: ${(green * 255).toInt()}")
                        Slider(value = green, onValueChange = { green = it })
                        Text("Blue: ${(blue * 255).toInt()}")
                        Slider(value = blue, onValueChange = { blue = it })
                    }
                },
                confirmButton = {
                    TextButton(onClick = { 
                        val r = (red * 255).toInt()
                        val g = (green * 255).toInt()
                        val b = (blue * 255).toInt()
                        val colorLong = android.graphics.Color.argb(255, r, g, b).toLong() and 0xFFFFFFFFL
                        onColorSelected(colorLong)
                        showCustomDialog = false
                    }) { Text("Apply") }
                },
                dismissButton = {
                    TextButton(onClick = { showCustomDialog = false }) { Text("Cancel") }
                }
            )
        }
        
        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge)
            Spacer(modifier = Modifier.height(4.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(colors.size) { index ->
                    val colorLong = colors[index]
                    val colorObj = Color(colorLong)
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .background(colorObj, shape = CircleShape)
                            .border(
                                width = if (colorLong == selectedColor) 3.dp else 1.dp,
                                color = if (colorLong == selectedColor) MaterialTheme.colorScheme.primary else Color.Gray,
                                shape = CircleShape
                            )
                            .clickable { onColorSelected(colorLong) }
                    )
                }
                
                // Nút Custom Color
                item {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .background(Color.Transparent, shape = CircleShape)
                            .border(1.dp, Color.Gray, shape = CircleShape)
                            .clickable { showCustomDialog = true },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("RGB", fontSize = 12.sp)
                    }
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun startTranslation(mode: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                selectedMode = mode
                requestPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        checkOverlayAndStart(mode)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun checkOverlayAndStart(mode: String) {
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                "package:$packageName".toUri())
            startActivity(intent)
            return
        }

        val mpManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        // Bắt đầu MediaProjection cho cả Audio và OCR (vì OCR cũng cần quay màn hình)
        val intent = mpManager.createScreenCaptureIntent()
        // Save mode to use in result
        selectedMode = mode
        screenCaptureLauncher.launch(intent)
    }
}
