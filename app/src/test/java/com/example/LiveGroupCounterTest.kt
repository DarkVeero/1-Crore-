package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.UserProfileEntity
import com.example.groups.GroupRepository
import com.example.notifications.ReminderScheduler
import com.example.ui.MainViewModel
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

// Live counter (owner order 28 Dec 2026): hub/home live listeners.
@RunWith(RobolectricTestRunner::class)
class LiveGroupCounterTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        FirebaseAuth.getInstance().signOut()
        WidgetAndFloatingBridge.resetForTest(context)
        GroupRepository.resetForTest(context)
        runBlocking { ReminderScheduler.resetForTest(context) }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        WidgetAndFloatingBridge.resetForTest(context)
        GroupRepository.resetForTest(context)
        db.close()
    }

    @Test
    fun liveListenersAttachDiffAndStop() = runBlocking {
        val userId = "live_vm_user"
        val now = System.currentTimeMillis()
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = userId, displayName = "Amina",
                setupCompleted = true,
                startedAtMillis = now - 86_400_000L
            )
        )
        val viewModel = MainViewModel(
            repository = DuroodRepository(
                localDb = db,
                firestore = FirebaseFirestore.getInstance(),
                auth = FirebaseAuth.getInstance(),
                appContext = context
            ),
            currentUserId = userId,
            fallbackDisplayName = "Amina",
            accountCreatedAtMillis = now - 86_400_000L,
            appContext = context
        )
        val attached = mutableListOf<String>()
        val detached = mutableListOf<String>()
        viewModel.groupListenerAttachHook = { groupId, _ ->
            attached.add(groupId)
            ({ detached.add(groupId) })
        }
        val vmStore = androidx.lifecycle.ViewModelStore()
        vmStore.put("live_vm", viewModel)
        try {
            ShadowLooper.idleMainLooper()
            // Hub khula: teeno groups live.
            viewModel.startLiveGroupCounters(listOf("g1", "g2", "g3"))
            assertEquals(3, viewModel.getLiveGroupListenerCountForTest())
            assertEquals(listOf("g1", "g2", "g3"), attached)
            // Wohi list dobara: koi naya attach nahi (quota).
            viewModel.startLiveGroupCounters(listOf("g1", "g2", "g3"))
            assertEquals(3, attached.size)
            // Ek group gaya, ek naya aaya: sirf wohi badla.
            viewModel.startLiveGroupCounters(listOf("g1", "g2", "g4"))
            assertEquals(listOf("g3"), detached)
            assertEquals(3, viewModel.getLiveGroupListenerCountForTest())
            // Max 5 se zyada kabhi nahi.
            viewModel.startLiveGroupCounters(
                listOf("g1", "g2", "g4", "g5", "g6", "g7")
            )
            assertEquals(5, viewModel.getLiveGroupListenerCountForTest())
            // Screen band: saaray band.
            viewModel.stopLiveGroupCounters()
            assertEquals(0, viewModel.getLiveGroupListenerCountForTest())
            assertEquals(6, detached.size)
        } finally {
            vmStore.clear()
        }
    }
}
