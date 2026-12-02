package com.example.data.plugin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudStreamInstallPolicyTest {
    @Test
    fun `stale size differing from download accepts rebuilt artifact`() {
        assertTrue(CloudStreamInstallPolicy.shouldAcceptHashMismatch(33_922L, 57_909L))
    }

    @Test
    fun `missing declared size accepts rebuilt artifact`() {
        assertTrue(CloudStreamInstallPolicy.shouldAcceptHashMismatch(0L, 57_909L))
    }

    @Test
    fun `matching size with wrong hash is rejected`() {
        assertFalse(CloudStreamInstallPolicy.shouldAcceptHashMismatch(57_909L, 57_909L))
    }

    @Test
    fun `negative declared size is treated as unknown`() {
        assertTrue(CloudStreamInstallPolicy.shouldAcceptHashMismatch(-1L, 57_909L))
    }
}
