package io.github.gdlbo.makerplay.runtime.wolf

import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gdlbo.makerplay.runtime.wolf.support.SurfaceHostActivity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WolfSurfacePresentationTest {
    @Test
    fun adoptsSurfaceAndPresentsFramesAfterRestart() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val intent = Intent(instrumentation.targetContext, SurfaceHostActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(intent) as SurfaceHostActivity
        try {
            assertTrue(activity.awaitSurface())
            val jni = WolfNativeJni.tryCreate()!!
            repeat(2) {
                assertEquals("", jni.loopStartOnSurface(
                    activity.surfaceView.holder.surface, "WOLF surface test", 64, 64, "", "",
                ))
                try {
                    val rgba = ByteArray(64 * 64 * 4) { index ->
                        if (index % 4 == 0 || index % 4 == 3) 0xff.toByte() else 0
                    }
                    jni.loopSetExternalFrame(rgba, 64, 64)
                    assertTrue(jni.loopStep())
                    val bitmap = Bitmap.createBitmap(
                        activity.surfaceView.width, activity.surfaceView.height, Bitmap.Config.ARGB_8888,
                    )
                    val copied = CountDownLatch(1)
                    var result = -1
                    PixelCopy.request(activity.surfaceView, bitmap, { code ->
                        result = code
                        copied.countDown()
                    }, Handler(Looper.getMainLooper()))
                    assertTrue("PixelCopy timed out", copied.await(5, TimeUnit.SECONDS))
                    assertEquals(PixelCopy.SUCCESS, result)
                    val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
                    assertTrue("Expected a red frame, got ${Integer.toHexString(pixel)}",
                        android.graphics.Color.red(pixel) > 200 && android.graphics.Color.green(pixel) < 30)
                    bitmap.recycle()
                } finally {
                    jni.loopStop()
                }
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
}
