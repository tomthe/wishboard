/*
 * Copyright (C) 2021-2025 The FlorisBoard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.patrickgold.florisboard.app.settings

import android.content.Intent
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Gesture
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Spellcheck
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.patrickgold.florisboard.BuildConfig
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.app.LocalNavController
import dev.patrickgold.florisboard.app.Routes
import dev.patrickgold.florisboard.ime.swipecollect.SwipeCollectActivity
import dev.patrickgold.florisboard.ime.swipecollect.UsageLogActivity
import dev.patrickgold.florisboard.lib.compose.FlorisScreen
import dev.patrickgold.florisboard.lib.util.InputMethodUtils
import dev.patrickgold.jetpref.datastore.ui.Preference
import dev.patrickgold.jetpref.datastore.ui.PreferenceGroup
import org.florisboard.lib.compose.FlorisErrorCard
import org.florisboard.lib.compose.FlorisWarningCard
import org.florisboard.lib.compose.stringRes

/**
 * [swipe-neural] Settings home, regrouped: the things one actually changes first, then the look, then
 * the swipe-research tools; everything rarely needed sits under "More" ([MoreScreen]).
 */
@Composable
fun HomeScreen() = FlorisScreen {
    title = stringRes(R.string.settings__home__title)
    navigationIconVisible = false
    previewFieldVisible = true

    val navController = LocalNavController.current
    val context = LocalContext.current

    content {
        val isFlorisBoardEnabled by InputMethodUtils.observeIsFlorisboardEnabled(foregroundOnly = true)
        val isFlorisBoardSelected by InputMethodUtils.observeIsFlorisboardSelected(foregroundOnly = true)
        if (!isFlorisBoardEnabled) {
            FlorisErrorCard(
                modifier = Modifier.padding(8.dp),
                showIcon = false,
                text = stringRes(R.string.settings__home__ime_not_enabled),
                onClick = { InputMethodUtils.showImeEnablerActivity(context) },
            )
        } else if (!isFlorisBoardSelected) {
            FlorisWarningCard(
                modifier = Modifier.padding(8.dp),
                showIcon = false,
                text = stringRes(R.string.settings__home__ime_not_selected),
                onClick = { InputMethodUtils.showImePicker(context) },
            )
        }

        PreferenceGroup(title = stringRes(R.string.swipe_home_group_typing)) {
            Preference(
                icon = Icons.Default.Language,
                title = stringRes(R.string.settings__localization__title),
                summary = stringRes(if (BuildConfig.LANGUAGE_LOCKED) R.string.swipe_home_localization_locked_summary else R.string.swipe_home_localization_summary),
                onClick = { navController.navigate(Routes.Settings.Localization) },
            )
            Preference(
                icon = Icons.Default.Gesture,
                title = stringRes(R.string.swipe_home_gestures_title),
                summary = stringRes(R.string.swipe_home_gestures_summary),
                onClick = { navController.navigate(Routes.Settings.Gestures) },
            )
            Preference(
                icon = Icons.Default.Spellcheck,
                title = stringRes(R.string.swipe_home_typing_title),
                summary = stringRes(R.string.swipe_home_typing_summary),
                onClick = { navController.navigate(Routes.Settings.Typing) },
            )
        }

        PreferenceGroup(title = stringRes(R.string.swipe_home_group_look)) {
            Preference(
                icon = Icons.Outlined.Palette,
                title = stringRes(R.string.settings__theme__title),
                summary = stringRes(R.string.swipe_home_theme_summary),
                onClick = { navController.navigate(Routes.Settings.Theme) },
            )
            Preference(
                icon = Icons.Outlined.Keyboard,
                title = stringRes(R.string.swipe_home_keyboard_title),
                summary = stringRes(R.string.swipe_home_keyboard_summary),
                onClick = { navController.navigate(Routes.Settings.Keyboard) },
            )
        }

        // [swipe-collect] tools for collecting training data for the swipe decoder
        PreferenceGroup(title = stringRes(R.string.swipe_home_group_research)) {
            Preference(
                icon = Icons.Default.Timeline,
                title = stringRes(R.string.swipe_home_usage_log_title),
                summary = stringRes(R.string.swipe_home_usage_log_summary),
                onClick = { context.startActivity(Intent(context, UsageLogActivity::class.java)) },
            )
            Preference(
                icon = Icons.Default.Science,
                title = stringRes(R.string.swipe_home_collector_title),
                summary = stringRes(R.string.swipe_home_collector_summary),
                onClick = { context.startActivity(Intent(context, SwipeCollectActivity::class.java)) },
            )
        }

        Preference(
            icon = Icons.Default.MoreHoriz,
            title = stringRes(R.string.swipe_home_more_title),
            summary = stringRes(R.string.swipe_home_more_summary),
            onClick = { navController.navigate(Routes.Settings.More) },
        )
    }
}
