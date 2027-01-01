package ds2p.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Slate and mint, the colours of the icon.
private val Light = lightColorScheme(
    primary = Color(0xFF263238), onPrimary = Color.White,
    primaryContainer = Color(0xFFCBE7E3), onPrimaryContainer = Color(0xFF0C3A36),
    secondary = Color(0xFF1F7A70), onSecondary = Color.White,
    secondaryContainer = Color(0xFFCBE7E3), onSecondaryContainer = Color(0xFF0C3A36),
    tertiary = Color(0xFF1F7A70), onTertiary = Color.White,
    background = Color(0xFFF5F7F7), onBackground = Color(0xFF182125),
    surface = Color(0xFFF5F7F7), onSurface = Color(0xFF182125),
    surfaceVariant = Color(0xFFE4E9EA), onSurfaceVariant = Color(0xFF546167),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFEFF2F3), surfaceContainer = Color(0xFFE9EDEE),
    surfaceContainerHigh = Color(0xFFE4E9EA), surfaceContainerHighest = Color(0xFFDDE3E5),
    outline = Color(0xFF74838A), outlineVariant = Color(0xFFCFD7DA),
    error = Color(0xFFB3382C), onError = Color.White,
)
private val Dark = darkColorScheme(
    primary = Color(0xFF8FD3CC), onPrimary = Color(0xFF0B2B29),
    primaryContainer = Color(0xFF24504C), onPrimaryContainer = Color(0xFFCBE7E3),
    secondary = Color(0xFF8FD3CC), onSecondary = Color(0xFF0B2B29),
    secondaryContainer = Color(0xFF24504C), onSecondaryContainer = Color(0xFFCBE7E3),
    tertiary = Color(0xFF8FD3CC), onTertiary = Color(0xFF0B2B29),
    background = Color(0xFF12191C), onBackground = Color(0xFFE3E9EB),
    surface = Color(0xFF12191C), onSurface = Color(0xFFE3E9EB),
    surfaceVariant = Color(0xFF29353A), onSurfaceVariant = Color(0xFFA5B3B9),
    surfaceContainerLowest = Color(0xFF1A2327), surfaceContainerLow = Color(0xFF182024), surfaceContainer = Color(0xFF1F292D),
    surfaceContainerHigh = Color(0xFF29353A), surfaceContainerHighest = Color(0xFF334147),
    outline = Color(0xFF7F8F96), outlineVariant = Color(0xFF344248),
    error = Color(0xFFF2A093), onError = Color(0xFF4A110A),
)

private val Type = Typography().run {
    copy(
        headlineMedium = headlineMedium.copy(fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.5).sp),
        titleMedium = titleMedium.copy(letterSpacing = 0.sp),
        bodyLarge = bodyLarge.copy(letterSpacing = 0.sp),
        bodyMedium = bodyMedium.copy(letterSpacing = 0.sp),
        labelLarge = labelLarge.copy(fontSize = 15.sp, letterSpacing = 0.sp),
    )
}

val Rounded = RoundedCornerShape(12.dp)

@Composable
fun Ds2pTheme(content: @Composable () -> Unit) = MaterialTheme(
    if (isSystemInDarkTheme()) Dark else Light,
    shapes = Shapes(extraSmall = RoundedCornerShape(8.dp), small = RoundedCornerShape(8.dp), medium = Rounded, large = Rounded),
    typography = Type,
    content = content,
)
