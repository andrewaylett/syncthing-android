/*
 * Copyright 2026 Andrew Aylett
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package uk.aylett.syncthing.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import uk.aylett.syncthing.R
import uk.aylett.syncthing.engine.SyncthingRunner.State
import uk.aylett.syncthing.ui.theme.SyncthingTheme

/** Shows Syncthing's own web GUI, or why it cannot be shown yet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
  state: State,
  progress: String?,
  guiPassword: String,
  canReachFiles: Boolean,
  onAllowFiles: () -> Unit,
  onStart: () -> Unit,
  onAbout: () -> Unit,
) {
  Scaffold(
    topBar = {
      TopAppBar(
        title = {
          Column {
            Text(stringResource(R.string.app_name))
            if (progress != null) Text(progress, style = MaterialTheme.typography.bodyMedium)
          }
        },
        actions = {
          TextButton(onClick = onAbout) { Text(stringResource(R.string.about)) }
        },
      )
    },
  ) { padding ->
    Column(Modifier.fillMaxSize().padding(padding)) {
      if (!canReachFiles) FilesCard(onAllowFiles)
      if (state is State.Running) {
        WebGui(state.api, guiPassword, Modifier.fillMaxWidth().weight(1f))
      } else {
        Status(state, onStart, Modifier.fillMaxWidth().weight(1f))
      }
    }
  }
}

@Composable
private fun FilesCard(onAllow: () -> Unit) {
  Card(Modifier.fillMaxWidth().padding(16.dp)) {
    Column(Modifier.padding(16.dp)) {
      Text(stringResource(R.string.files_explanation))
      TextButton(onClick = onAllow, modifier = Modifier.align(Alignment.End)) {
        Text(stringResource(R.string.files_allow))
      }
    }
  }
}

@Composable
private fun Status(
  state: State,
  onStart: () -> Unit,
  modifier: Modifier,
) {
  Column(
    modifier = modifier.padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Text(stringResource(state.title))
    if (state is State.Failed) Text(state.reason)
    if (state == State.Starting || state == State.Stopping) {
      CircularProgressIndicator()
    } else {
      Button(onClick = onStart) { Text(stringResource(R.string.start)) }
    }
  }
}

private val State.title: Int
  get() =
    when (this) {
      State.Stopped -> R.string.state_stopped
      State.Starting -> R.string.state_starting
      is State.Running -> R.string.state_running
      State.Stopping -> R.string.state_stopping
      is State.Failed -> R.string.state_failed
    }

@Preview
@Composable
private fun MainScreenPreview() {
  SyncthingTheme {
    MainScreen(
      state = State.Stopped,
      progress = null,
      guiPassword = "",
      canReachFiles = false,
      onAllowFiles = {},
      onStart = {},
      onAbout = {},
    )
  }
}
