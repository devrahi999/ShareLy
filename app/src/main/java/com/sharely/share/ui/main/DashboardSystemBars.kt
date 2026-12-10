package com.sharely.share.ui.main

import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import com.sharely.share.R

internal fun AppCompatActivity.configureDashboardSystemBars() {
    val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    val background = getColor(R.color.color_background)
    val status = if (dark) SystemBarStyle.dark(background) else SystemBarStyle.light(background, Color.BLACK)
    val navigation = when {
        dark -> SystemBarStyle.dark(background)
        Build.VERSION.SDK_INT < 26 -> SystemBarStyle.dark(Color.BLACK)
        else -> SystemBarStyle.light(background, Color.BLACK)
    }
    enableEdgeToEdge(statusBarStyle = status, navigationBarStyle = navigation)
}
