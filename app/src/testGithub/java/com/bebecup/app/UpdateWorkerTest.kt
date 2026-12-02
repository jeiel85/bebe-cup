package com.bebecup.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.bebecup.app.update.AutoUpdatePolicy
import com.bebecup.app.update.AutoUpdatePrefs
import com.bebecup.app.update.GithubUpdates
import com.bebecup.app.update.UpdateScheduler
import com.bebecup.app.update.UpdateWorker
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The GitHub build's 12-hour update check (설정 "앱을 열지 않아도 새 버전 확인"):
 * scheduled with a network constraint, retried with backoff when GitHub can't
 * be reached, and remembered so 설정 can say when it has failed for days.
 * The check itself is replaced, so nothing touches the network.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateWorkerTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = AutoUpdatePrefs(context)
    private var checks = 0

    private fun checkAnswers(reached: Boolean) {
        UpdateWorker.check = { _, _ -> checks++; reached }
    }

    @Before
    fun setUp() {
        context.getSharedPreferences("bebecup_github_update", Context.MODE_PRIVATE).edit().clear().commit()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build()
        )
    }

    @After
    fun tearDown() {
        UpdateWorker.check = GithubUpdates::backgroundCheck
    }

    private fun runWorker(attempt: Int = 0): ListenableWorker.Result = runBlocking {
        TestListenableWorkerBuilder<UpdateWorker>(context).setRunAttemptCount(attempt).build().doWork()
    }

    @Test
    fun `GitHub not reached is retried a few times, then left to the next period`() {
        checkAnswers(reached = false)
        assertEquals(ListenableWorker.Result.retry(), runWorker(attempt = 0))
        val since = prefs.checkFailingSince
        assertTrue(since > 0)
        assertEquals(ListenableWorker.Result.retry(), runWorker(attempt = AutoUpdatePolicy.MAX_CHECK_RETRIES - 1))
        assertEquals(ListenableWorker.Result.success(), runWorker(attempt = AutoUpdatePolicy.MAX_CHECK_RETRIES))
        // Counted from the first failure in a row, not the latest.
        assertEquals(since, prefs.checkFailingSince)

        checkAnswers(reached = true)
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(0L, prefs.checkFailingSince)
    }

    @Test
    fun `a check that throws counts as not reaching GitHub`() {
        UpdateWorker.check = { _, _ -> throw IOException("offline") }
        assertEquals(ListenableWorker.Result.retry(), runWorker())
        assertTrue(prefs.checkFailingSince > 0)
    }

    @Test
    fun `nothing is checked when the parent turned the background check off`() {
        checkAnswers(reached = false)
        prefs.backgroundCheck = false
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(0, checks)
        assertEquals(0L, prefs.checkFailingSince)
    }

    @Test
    fun `the schedule needs a network, survives app starts and runs the check`() {
        checkAnswers(reached = true)
        val workManager = WorkManager.getInstance(context)
        UpdateScheduler.sync(context)
        val first = workManager.getWorkInfosForUniqueWork(UpdateScheduler.WORK_NAME).get().single()
        assertEquals(WorkInfo.State.ENQUEUED, first.state)
        assertEquals(NetworkType.CONNECTED, first.constraints.requiredNetworkType)

        // Opening the app again keeps the one schedule.
        UpdateScheduler.sync(context)
        val again = workManager.getWorkInfosForUniqueWork(UpdateScheduler.WORK_NAME).get().single()
        assertEquals(first.id, again.id)

        // Without a network it waits; with one (and the delay passed) it checks.
        val driver = WorkManagerTestInitHelper.getTestDriver(context)!!
        driver.setInitialDelayMet(first.id)
        assertEquals(0, checks)
        driver.setAllConstraintsMet(first.id)
        assertEquals(1, checks)

        // Turning the background check off removes the schedule.
        prefs.backgroundCheck = false
        UpdateScheduler.sync(context)
        val off = workManager.getWorkInfosForUniqueWork(UpdateScheduler.WORK_NAME).get().single()
        assertEquals(WorkInfo.State.CANCELLED, off.state)
    }
}
