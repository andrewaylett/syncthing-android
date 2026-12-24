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
package uk.aylett.syncthing

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.text.format.Formatter
import uk.aylett.syncthing.engine.SyncStatus

/** The notifications about big synchronisations. Small ones have none. */
object Notifications {
  const val PROGRESS = 1
  const val UNFINISHED = 2
  private const val CHANNEL = "big"

  fun progress(
    context: Context,
    status: SyncStatus?,
    stop: Notification.Action,
  ): Notification =
    builder(context)
      .setContentTitle(context.getString(R.string.big_progress))
      .setContentText(status?.describe(context))
      .setContentIntent(
        PendingIntent.getActivity(
          context,
          0,
          Intent(context, MainActivity::class.java),
          PendingIntent.FLAG_IMMUTABLE,
        ),
      ).setOngoing(true)
      .addAction(stop)
      .build()

  /** Offers to carry on, for when Android wants to hear that from the user. */
  fun showUnfinished(
    context: Context,
    status: SyncStatus?,
  ) = show(
    context,
    UNFINISHED,
    builder(context)
      .setContentTitle(context.getString(R.string.big_unfinished))
      .setContentText(status?.describe(context))
      .setContentIntent(SyncService.pendingIntent(context))
      .setAutoCancel(true)
      .build(),
  )

  /** Does nothing if the user has not allowed notifications. */
  fun show(
    context: Context,
    id: Int,
    notification: Notification,
  ) = manager(context).notify(id, notification)

  fun cancel(
    context: Context,
    id: Int,
  ) = manager(context).cancel(id)

  private fun builder(context: Context): Notification.Builder {
    manager(context).createNotificationChannel(
      NotificationChannel(
        CHANNEL,
        context.getString(R.string.big_channel),
        NotificationManager.IMPORTANCE_LOW,
      ),
    )
    return Notification
      .Builder(context, CHANNEL)
      .setSmallIcon(R.drawable.ic_notification)
      .setOnlyAlertOnce(true)
  }

  private fun manager(context: Context) = context.getSystemService(NotificationManager::class.java)
}

/** How much there is left to do, in words. */
fun SyncStatus.describe(context: Context): String =
  when {
    isSynchronised -> {
      context.getString(R.string.progress_done)
    }

    bytesToReceive + bytesToSend > 0 -> {
      context.getString(
        R.string.progress_left,
        Formatter.formatShortFileSize(context, bytesToReceive),
        Formatter.formatShortFileSize(context, bytesToSend),
      )
    }

    isBusy -> {
      context.getString(R.string.progress_busy)
    }

    else -> {
      context.getString(R.string.progress_waiting)
    }
  }
