package com.chickinfry.conformance.plain

import com.chickinfry.RealtimeSubscription
import com.chickinfry.SubscribeOptions
import com.chickinfry.client.Client
import com.chickinfry.client.ProbeSubscribeInput

internal const val realtimeFixture = true

internal suspend fun Client.subscribeForTrial(options: SubscribeOptions): RealtimeSubscription =
    probe.subscribe(ProbeSubscribeInput(), options)
