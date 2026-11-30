package org.yapyap.gui.session

// Mobile push notifications are deferred.
actual fun platformNotificationSink(): NotificationSink = NotificationSink.NoOp
