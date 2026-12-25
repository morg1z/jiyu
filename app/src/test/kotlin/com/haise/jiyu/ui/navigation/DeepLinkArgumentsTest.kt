package com.haise.jiyu.ui.navigation

import android.content.Intent
import android.net.Uri
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Odkaz zvenčí s textem "null" místo id shodil appku přímo v Navigation (audit UI-11). */
@RunWith(RobolectricTestRunner::class)
class DeepLinkArgumentsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var nav: NavHostController

    private fun open(uri: String) {
        composeRule.setContent {
            nav = rememberNavController()
            NavHost(nav, startDestination = "home") {
                composable("home") { Text("home") }
                composable(Routes.DETAIL, detailArguments, detailDeepLinks) { Text("detail") }
                composable(Routes.READER, readerArguments, readerDeepLinks) { Text("reader") }
            }
        }
        composeRule.runOnIdle { assertTrue(nav.handleDeepLink(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))) }
        composeRule.waitForIdle()
    }

    private fun argument(name: String) = nav.currentBackStackEntry?.arguments?.getString(name)

    @Test
    fun `manga link with the literal id null opens without a crash`() {
        open("jiyu://manga?mangaId=null")

        assertEquals(Routes.DETAIL, nav.currentDestination?.route)
        assertNull(argument("mangaId"))
    }

    @Test
    fun `reader link with the literal id null opens without a crash`() {
        open("jiyu://reader?chapterId=null")

        assertEquals(Routes.READER, nav.currentDestination?.route)
        assertNull(argument("chapterId"))
    }

    @Test
    fun `ordinary links still carry their id`() {
        open("jiyu://reader?chapterId=src%3Ach%2F1")

        assertEquals("src:ch/1", argument("chapterId"))
    }
}
