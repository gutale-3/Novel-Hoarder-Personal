package com.example.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private fun Context.findActivity(): Activity? {
  var ctx = this
  while (ctx is ContextWrapper) {
    if (ctx is Activity) return ctx
    ctx = ctx.baseContext
  }
  return null
}

@Composable
fun NovelHoarderTheme(
  appTheme: AppTheme = AppTheme.IMMERSIVE_UI,
  content: @Composable () -> Unit,
) {
  val colorScheme = ThemeConfig.getColorScheme(appTheme)
  val isLightTheme = appTheme == AppTheme.PRISTINE_PAPER || appTheme == AppTheme.CLASSIC_LIGHT

  val view = LocalView.current
  if (!view.isInEditMode) {
    SideEffect {
      val window = view.context.findActivity()?.window ?: return@SideEffect
      val controller = WindowCompat.getInsetsController(window, view)
      controller.isAppearanceLightStatusBars = isLightTheme
      controller.isAppearanceLightNavigationBars = isLightTheme
    }
  }

  MaterialTheme(
    colorScheme = colorScheme,
    typography = Typography,
    content = content
  )
}
