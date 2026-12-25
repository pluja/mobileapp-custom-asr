package coredevices.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import theme.ExtendedTheme

@Composable
fun WarningBanner(text: String, modifier: Modifier = Modifier) {
    Banner(text, Icons.Default.Warning, ExtendedTheme.colors.warning, ExtendedTheme.colors.onWarning, modifier)
}

@Composable
fun SuccessBanner(text: String, modifier: Modifier = Modifier) {
    Banner(text, Icons.Default.CheckCircle, ExtendedTheme.colors.success, ExtendedTheme.colors.onSuccess, modifier)
}

@Composable
private fun Banner(text: String, icon: ImageVector, color: Color, contentColor: Color, modifier: Modifier) {
    Surface(
        color = color,
        contentColor = contentColor,
        shape = MaterialTheme.shapes.medium,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(icon, contentDescription = null)
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
