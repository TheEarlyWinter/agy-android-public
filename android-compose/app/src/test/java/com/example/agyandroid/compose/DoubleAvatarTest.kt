package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.AppPrefs
import com.example.agyandroid.compose.data.BridgeJson
import com.example.agyandroid.compose.ui.chatAvatarFileName
import com.example.agyandroid.compose.ui.customAvatarFileName
import com.example.agyandroid.compose.ui.isChatAvatarFile
import com.example.agyandroid.compose.ui.isCompanionAvatarFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The home picture and the chat-row picture are separate slots: separate
 * prefs fields, separate private files (companion_avatar.* vs
 * chat_avatar.*), and clearing one must never delete the other.
 */
class DoubleAvatarTest {

    @Test
    fun chatAvatarPrefersItsOwnPicture() {
        val prefs = AppPrefs(avatarPath = "/h/home.png", chatAvatarPath = "/c/chat.png")
        assertEquals("/c/chat.png", prefs.effectiveChatAvatarPath())
    }

    @Test
    fun chatAvatarFollowsTheHomePictureWhenUnset() {
        val prefs = AppPrefs(avatarPath = "/h/home.png")
        assertEquals("/h/home.png", prefs.effectiveChatAvatarPath())
    }

    @Test
    fun chatAvatarStaysEmptyWhenBothAreEmpty() {
        assertEquals("", AppPrefs().effectiveChatAvatarPath())
    }

    @Test
    fun legacyPrefsWithoutTheChatFieldFollowTheHomePicture() {
        // A file saved before chatAvatarPath existed has no such field:
        // it must decode to the empty default and fall back to the home
        // picture, never fail to parse or lose the home picture.
        val prefs = BridgeJson.decodeFromString<AppPrefs>(
            """{"avatarPath":"/h/home.png"}"""
        )
        assertEquals("", prefs.chatAvatarPath)
        assertEquals("/h/home.png", prefs.effectiveChatAvatarPath())
    }

    @Test
    fun avatarFilePrefixesStayDisjoint() {
        val names = listOf(
            "companion_avatar.png",
            "companion_avatar.gif",
            "chat_avatar.png",
            "chat_avatar.webp",
            "avatar.img",
            "unrelated.txt"
        )
        for (name in names) {
            assertFalse(
                "'$name' must not match both clearers",
                isChatAvatarFile(name) && isCompanionAvatarFile(name)
            )
        }
        assertTrue(isCompanionAvatarFile("companion_avatar.png"))
        assertTrue(isChatAvatarFile("chat_avatar.png"))
        // The legacy pickAvatar slot belongs to neither clearer: the chat
        // clearing path can never reach it (or the home slots).
        assertFalse(isChatAvatarFile("avatar.img"))
        assertFalse(isCompanionAvatarFile("avatar.img"))
        assertFalse(isChatAvatarFile("companion_avatar.png"))
        assertFalse(isCompanionAvatarFile("chat_avatar.png"))
    }

    @Test
    fun avatarFileNamesCarryTheirOwnPrefix() {
        assertEquals("chat_avatar.png", chatAvatarFileName("image/png"))
        assertEquals("chat_avatar.jpg", chatAvatarFileName("image/jpeg"))
        assertEquals("chat_avatar.gif", chatAvatarFileName("image/gif"))
        assertEquals("chat_avatar.webp", chatAvatarFileName("image/webp"))
        assertEquals("chat_avatar.img", chatAvatarFileName(null))
        assertEquals("companion_avatar.png", customAvatarFileName("image/png"))
    }
}
