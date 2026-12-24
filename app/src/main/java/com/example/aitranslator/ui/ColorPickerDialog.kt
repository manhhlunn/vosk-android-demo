package com.example.aitranslator.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun ColorPicker(title: String, selectedColor: Long, onColorSelected: (Long) -> Unit) {
    val colors = remember {
        listOf(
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
    }
    var showCustomDialog by remember { mutableStateOf(false) }

    if (showCustomDialog) {
        var red by remember(selectedColor) { mutableFloatStateOf(Color(selectedColor).red) }
        var green by remember(selectedColor) { mutableFloatStateOf(Color(selectedColor).green) }
        var blue by remember(selectedColor) { mutableFloatStateOf(Color(selectedColor).blue) }

        AlertDialog(
            onDismissRequest = { showCustomDialog = false },
            title = { Text("Tùy chỉnh màu RGB") },
            text = {
                Column {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(60.dp)
                            .background(Color(red, green, blue))
                    )
                    Spacer(Modifier.height(16.dp))
                    Text("Đỏ: ${(red * 255).toInt()}")
                    Slider(value = red, onValueChange = { red = it })
                    Text("Xanh lá: ${(green * 255).toInt()}")
                    Slider(value = green, onValueChange = { green = it })
                    Text("Xanh dương: ${(blue * 255).toInt()}")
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
                }) { Text("Áp dụng") }
            },
            dismissButton = {
                TextButton(onClick = { showCustomDialog = false }) { Text("Hủy") }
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
