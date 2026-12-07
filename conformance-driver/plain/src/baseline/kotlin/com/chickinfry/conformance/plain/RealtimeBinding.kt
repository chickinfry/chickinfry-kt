package com.chickinfry.conformance.plain

import com.chickinfry.RealtimeSubscription
import com.chickinfry.SubscribeOptions
import com.chickinfry.client.Client
import com.chickinfry.conformance.DriverFailure

internal const val realtimeFixture = false

internal suspend fun Client.subscribeForTrial(options: SubscribeOptions): RealtimeSubscription =
    throw DriverFailure("unimplemented")
