package com.orion.store

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.orion.store.data.explainRejectedImageLink
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeCoreDeviceTest {

    @Test
    fun testValidGifAndImageUrlsOnDevice() {
        val validGif = "https://example.com/animation.gif"
        val validTenor = "https://media.tenor.com/sample.gif"
        val validPng = "https://example.com/screenshot.png"

        assertNull(explainRejectedImageLink(validGif))
        assertNull(explainRejectedImageLink(validTenor))
        assertNull(explainRejectedImageLink(validPng))
    }

    @Test
    fun testInvalidUrlRejectionOnDevice() {
        val invalidUrl = "https://invalid-web-page.com/index.html"
        val rejected = explainRejectedImageLink(invalidUrl)
        assertNotNull(rejected)
    }
}
