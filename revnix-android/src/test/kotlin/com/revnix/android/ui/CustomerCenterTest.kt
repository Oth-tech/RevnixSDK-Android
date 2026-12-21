package com.revnix.android.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class CustomerCenterTest {

    @Test
    fun `cancel event names`() {
        assertEquals("cancel_started", cancelEventName("started"))
        assertEquals("cancel_reason_too_expensive", cancelEventName("reason", "too_expensive"))
        assertEquals("cancel_saved_other", cancelEventName("saved", "other"))
        assertEquals("cancel_left_other", cancelEventName("left", "other"))
    }

    @Test
    fun `manage subscriptions url adds sku only when given`() {
        assertEquals(
            "https://play.google.com/store/account/subscriptions?package=com.example.app",
            manageSubscriptionsUrl("com.example.app"),
        )
        assertEquals(
            "https://play.google.com/store/account/subscriptions?package=com.example.app&sku=pro_monthly",
            manageSubscriptionsUrl("com.example.app", "pro_monthly"),
        )
    }
}
