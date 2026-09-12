package io.legado.app.service

import android.content.Context
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class BookSourceDedupWorkManagerTest {
    @Test
    fun `manual scan is scheduled as one unique work`() {
        val context = RuntimeEnvironment.getApplication().applicationContext as Context
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(Executor { }).build(),
        )
        BookSourceDedupScanWorker.enqueueOnce(context)
        val infos = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(BookSourceDedupScanWorker.manualWorkNameForTest())
            .get()
        assertEquals(1, infos.size)
    }
}
