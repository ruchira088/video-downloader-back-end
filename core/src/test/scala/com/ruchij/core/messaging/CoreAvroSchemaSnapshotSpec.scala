package com.ruchij.core.messaging

import com.ruchij.core.messaging.MessagingTopic.given

// Add every new MessagingTopic defined in core here, so that its schema is snapshotted too
class CoreAvroSchemaSnapshotSpec
    extends AvroSchemaSnapshotSpec(
      "core",
      List(
        PasswordResetRequestedTopic,
        ScheduledVideoDownloadTopic,
        DownloadProgressTopic,
        WorkerStatusUpdateTopic,
        ScanVideoCommandTopic,
        VideoWatchMetricTopic
      )
    )
