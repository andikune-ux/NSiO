package com.example.ui.components

import android.content.Context
import android.content.res.Configuration
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest

private data class ToastNotice(val message: String, val durationMs: Long)

private object AppToastBus {
    val events = MutableSharedFlow<ToastNotice>(extraBufferCapacity = 24)

    fun publish(message: String, duration: Int) {
        if (message.isBlank()) return
        events.tryEmit(ToastNotice(message, if (duration == Toast.LENGTH_LONG) 3_500L else 2_200L))
    }
}

/**
 * Toast-compatible call surface for existing screens. Messages are rendered by
 * the single in-app host so their position and appearance stay consistent.
 */
object Toast {
    const val LENGTH_SHORT = 0
    const val LENGTH_LONG = 1

    @Suppress("UNUSED_PARAMETER")
    fun makeText(context: Context, text: CharSequence, duration: Int): ToastMessage =
        ToastMessage(text.toString(), duration)

    class ToastMessage internal constructor(
        private val message: String,
        private val duration: Int
    ) {
        fun show() = AppToastBus.publish(message, duration)
    }
}

@Composable
fun AppToastHost(content: @Composable () -> Unit) {
    var currentNotice by remember { mutableStateOf<ToastNotice?>(null) }
    val navigationInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val isPortrait = LocalConfiguration.current.orientation == Configuration.ORIENTATION_PORTRAIT

    LaunchedEffect(Unit) {
        AppToastBus.events.collectLatest { notice ->
            currentNotice = notice
            delay(notice.durationMs)
            if (currentNotice == notice) currentNotice = null
        }
    }

    Box(Modifier.fillMaxSize()) {
        content()
        AnimatedVisibility(
            visible = currentNotice != null,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(
                    bottom = navigationInset + if (isPortrait) 84.dp else 24.dp
                )
                .padding(horizontal = 24.dp)
        ) {
            Row(
                modifier = Modifier
                    .background(Color(0xF222252B), RoundedCornerShape(24.dp))
                    .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(24.dp))
                    .padding(horizontal = 18.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Box(
                    Modifier
                        .size(7.dp)
                        .background(Color(0xFF8BE9FF), CircleShape)
                )
                androidx.compose.foundation.layout.Spacer(Modifier.size(10.dp))
                Text(
                    text = currentNotice?.message.orEmpty(),
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}
