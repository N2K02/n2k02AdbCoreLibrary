package dev.n2k02.adb.core

import android.graphics.Bitmap
import androidx.compose.material3.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import org.junit.Assert.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
class RenderedLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test fun lightNormal() = render(false, 1f, "light-normal")
    @Test fun darkLargeText() = render(true, 1.3f, "dark-large")

    private fun render(dark: Boolean, scale: Float, name: String) {
        var navigated = false
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                    AdbPageScaffold("Connection", Icons.AutoMirrored.Rounded.ArrowBack,
                        "Test App", { Icon(Icons.AutoMirrored.Rounded.ArrowBack, null) },
                        { navigated = true }) { Text("Connection state") }
                }
            }
        }
        compose.onAllNodesWithText("Connection").assertCountEquals(1)
        val page = compose.onNodeWithText("Connection").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val app = compose.onNodeWithText("Test App").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val body = compose.onNodeWithText("Connection state").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Single header titles must not collide", page.right <= app.left)
        assertTrue("Content must respect the scaffold top inset", body.top >= page.bottom)
        capture(name, scale)
        compose.onNodeWithContentDescription("Back to Settings").performClick()
        assertTrue(navigated)
    }

    // These are first-run evidence, not hand-authored pixel goldens or a device startup benchmark.
    private fun capture(name: String, fontScale: Float) {
        val started = System.nanoTime()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val elapsed = System.nanoTime() - started
        assertTrue(bitmap.width > 0 && bitmap.height > 0)
        val module = File("adb-core").takeIf { it.isDirectory } ?: File(".")
        val directory = File(module, "build/reports/ui-screenshots").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        // Inspect all pixels: a minimal header may occupy none of a coarse grid.
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        assertTrue("Rendered surface must not be blank", pixels.any { it != pixels[0] })
        File(directory, "$name.txt").writeText(
            "renderer=Robolectric-native API 35\nfontScale=$fontScale\nwidth=${bitmap.width}\nheight=${bitmap.height}\ncaptureNanos=$elapsed\n"
        )
    }

}
