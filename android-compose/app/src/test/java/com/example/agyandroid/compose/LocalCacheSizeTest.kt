package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.displayCacheSize
import org.junit.Assert.assertEquals
import org.junit.Test

// The settings cache row after a one-tap clear must read exactly 0 B,
// even though the emptied SQLite file still holds its schema pages.
class LocalCacheSizeTest {

    @Test
    fun emptiedCacheDisplaysZeroBytes() {
        assertEquals(0L, displayCacheSize(rawBytes = 32_768L, sessions = 0, messages = 0, meta = 0))
        assertEquals(0L, displayCacheSize(rawBytes = 0L, sessions = 0, messages = 0, meta = 0))
    }

    @Test
    fun nonEmptyCacheShowsItsRealFootprint() {
        assertEquals(32_768L, displayCacheSize(rawBytes = 32_768L, sessions = 1, messages = 0, meta = 0))
        assertEquals(1_048_576L, displayCacheSize(rawBytes = 1_048_576L, sessions = 0, messages = 5, meta = 0))
        assertEquals(4096L, displayCacheSize(rawBytes = 4096L, sessions = 0, messages = 0, meta = 2))
    }
}
