package com.resonix.tv.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.resonix.tv.ui.components.NeoChip
import com.resonix.tv.ui.components.NeoPlayGlyph
import com.resonix.tv.ui.components.NeoProgress
import com.resonix.tv.ui.components.NeoTab
import com.resonix.tv.ui.components.NeoText
import com.resonix.tv.ui.formatTime
import com.resonix.tv.ui.theme.NeoColors
import com.resonix.tv.ui.theme.neuRaised

/**
 * On-screen display at the bottom of the video: title, progress, times, key hints and, when the
 * folder has more episodes, the Previous / Next episode buttons. [skipFocus]: -1 = no button chosen,
 * 0 = Previous, 1 = Next (UP moves the cursor onto the buttons, see PlayerScreen).
 */
@Composable
fun PlayerOsd(
    title: String,
    audioInfo: String,
    positionMs: Long,
    durationMs: Long,
    bufferedMs: Long,
    isPlaying: Boolean,
    modifier: Modifier = Modifier,
    hasPrevious: Boolean = false,
    hasNext: Boolean = false,
    skipFocus: Int = -1,
) {
    val progress = if (durationMs > 0) positionMs.toFloat() / durationMs else 0f
    val buffered = if (durationMs > 0) bufferedMs.toFloat() / durationMs else 0f
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 48.dp, vertical = 28.dp)
            .neuRaised(22.dp, 8.dp)
            .padding(horizontal = 28.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            NeoPlayGlyph(playing = isPlaying)
            Spacer(Modifier.width(14.dp))
            NeoText(
                text = title,
                size = 24.sp,
                weight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (audioInfo.isNotEmpty()) {
                NeoText(audioInfo, size = 16.sp, color = NeoColors.TextSecondary)
            }
        }
        NeoProgress(progress = progress, buffered = buffered)
        Row {
            NeoText(formatTime(positionMs), size = 16.sp, color = NeoColors.TextSecondary)
            Spacer(Modifier.weight(1f))
            NeoText(if (durationMs > 0) formatTime(durationMs) else "--:--", size = 16.sp, color = NeoColors.TextSecondary)
        }
        if (hasPrevious || hasNext) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                if (hasPrevious) NeoTab("|<  Previous episode", selected = false, focused = skipFocus == 0)
                if (hasNext) NeoTab("Next episode  >|", selected = false, focused = skipFocus == 1)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (skipFocus >= 0) {
                NeoChip("LEFT/RIGHT  choose")
                NeoChip("OK  go")
                NeoChip("DOWN  back")
            } else {
                NeoChip("LEFT/RIGHT  seek")
                NeoChip("OK  play/pause")
                if (hasPrevious || hasNext) NeoChip("UP  episodes")
                NeoChip("DOWN  audio & EQ")
                NeoChip("BACK  exit")
            }
        }
    }
}
