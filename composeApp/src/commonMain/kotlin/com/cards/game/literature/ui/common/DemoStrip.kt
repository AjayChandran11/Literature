package com.cards.game.literature.ui.common

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cards.game.literature.analytics.Analytics
import com.cards.game.literature.analytics.AnalyticsEvent
import com.cards.game.literature.deeplink.DemoMode
import com.cards.game.literature.deeplink.InviteLink
import literature.composeapp.generated.resources.Res
import literature.composeapp.generated.resources.button_dismiss
import literature.composeapp.generated.resources.demo_strip_action
import literature.composeapp.generated.resources.demo_strip_body
import org.jetbrains.compose.resources.stringResource

/**
 * A thin strip above the whole app during a try-it visit ([DemoMode]): one line saying this is a
 * game against bots, a "Get app" action, and a close button. Renders nothing otherwise, so every
 * other platform and visit is unaffected.
 */
@Composable
fun DemoStrip(modifier: Modifier = Modifier) {
    val active by DemoMode.active.collectAsState()
    val dismissed by DemoMode.stripDismissed.collectAsState()
    if (!active || dismissed) return
    val uriHandler = LocalUriHandler.current
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.heightIn(min = 40.dp).padding(start = 12.dp, end = 2.dp)
        ) {
            Text(
                text = stringResource(Res.string.demo_strip_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(vertical = 6.dp)
            )
            TextButton(
                onClick = {
                    Analytics.log(AnalyticsEvent.GetAppClicked("demo_strip"))
                    runCatching { uriHandler.openUri(InviteLink.PLAY_STORE) }
                },
                contentPadding = PaddingValues(horizontal = 10.dp)
            ) {
                Text(stringResource(Res.string.demo_strip_action), fontWeight = FontWeight.Bold)
            }
            IconButton(onClick = DemoMode::dismissStrip, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = stringResource(Res.string.button_dismiss),
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
