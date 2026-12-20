package com.shelfie.core.media

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.classify.ScreenshotClassifier
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.ScreenshotTextEntity
import com.shelfie.core.datastore.UserRuleStore
import com.shelfie.core.model.CategorySource
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.ScreenshotAction
import com.shelfie.core.model.ScreenshotCategory
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Stored-text refresh with real Room and DataStore rule ownership. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ClassificationRefresherTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var database: ShelfieDatabase
    private lateinit var dao: ScreenshotDao
    private lateinit var dataStoreScope: CoroutineScope
    private lateinit var ruleStore: UserRuleStore
    private lateinit var refresher: ClassificationRefresher
    private var nextMediaStoreId = 1L

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            ShelfieDatabase::class.java,
        ).allowMainThreadQueries().build()
        dao = database.screenshotDao()

        dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore = PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { File(temporaryFolder.root, "classification-refresh.preferences_pb") },
        )
        ruleStore = UserRuleStore(dataStore)
        refresher = ClassificationRefresher(
            dao = dao,
            classifier = ScreenshotClassifier(),
            ruleStore = ruleStore,
            ruleMutationCoordinator = RuleMutationCoordinator(),
        )
    }

    @After
    fun tearDown() {
        dataStoreScope.cancel()
        database.close()
    }

    @Test
    fun `bounded refresh uses latest rules and preserves non-classification fields`() = runTest {
        val rule = checkNotNull(ruleStore.add("Zerodha", ScreenshotCategory.DOCUMENTS))
        val ruleText = "Zerodha Payment successful ₹5,000 paid to broker via UPI"
        val automaticText = "Payment successful ₹840 paid to Neha via UPI"
        val ruleOwned = insertWithText(
            text = ruleText,
            category = ScreenshotCategory.PAYMENTS,
            source = CategorySource.AUTOMATIC_TEXT,
            classifierVersion = 1,
            folderId = 71,
        )
        val automatic = insertWithText(
            text = automaticText,
            category = ScreenshotCategory.NOT_SORTED,
            source = CategorySource.UNSORTED,
            classifierVersion = 1,
            folderId = 72,
        )
        val manual = insertWithText(
            text = "483920 is your OTP. Do not share.",
            category = ScreenshotCategory.PRODUCTS,
            source = CategorySource.MANUAL,
            classifierVersion = 0,
            folderId = 73,
        )
        val visual = insertWithText(
            text = "",
            category = ScreenshotCategory.PETS_ANIMALS,
            source = CategorySource.AUTOMATIC_TEXT,
            classifierVersion = 0,
            folderId = 74,
        )

        val first = refresher.refreshBatch(limit = 1)
        assertThat(first.refreshedRows).isEqualTo(1)
        assertThat(first.normalizedVisualRows).isEqualTo(1)
        assertThat(first.workMayRemain).isTrue()

        val second = refresher.refreshBatch(limit = 1)
        assertThat(second.refreshedRows).isEqualTo(1)
        assertThat(second.normalizedVisualRows).isEqualTo(0)
        assertThat(second.workMayRemain).isFalse()

        val ruled = row(ruleOwned)
        assertThat(ruled.category).isEqualTo(ScreenshotCategory.DOCUMENTS)
        assertThat(ruled.categorySource).isEqualTo(CategorySource.USER_RULE)
        assertThat(ruled.matchedRuleId).isEqualTo(rule.id)
        assertThat(ruled.classifierVersion).isEqualTo(ScreenshotClassifier.VERSION)
        assertPreserved(ruled, ruleText, folderId = 71)

        val auto = row(automatic)
        assertThat(auto.category).isEqualTo(ScreenshotCategory.PAYMENTS)
        assertThat(auto.categorySource).isEqualTo(CategorySource.AUTOMATIC_TEXT)
        assertThat(auto.matchedRuleId).isNull()
        assertThat(auto.classifierVersion).isEqualTo(ScreenshotClassifier.VERSION)
        assertThat(auto.primaryValue).isEqualTo("840")
        assertPreserved(auto, automaticText, folderId = 72)

        val manuallyOwned = row(manual)
        assertThat(manuallyOwned.category).isEqualTo(ScreenshotCategory.PRODUCTS)
        assertThat(manuallyOwned.categorySource).isEqualTo(CategorySource.MANUAL)
        assertThat(manuallyOwned.classifierVersion).isEqualTo(0)
        assertThat(manuallyOwned.primaryValue).isEqualTo("old value")
        assertPreserved(manuallyOwned, "483920 is your OTP. Do not share.", folderId = 73)

        val visuallyOwned = row(visual)
        assertThat(visuallyOwned.category).isEqualTo(ScreenshotCategory.PETS_ANIMALS)
        assertThat(visuallyOwned.categorySource).isEqualTo(CategorySource.AUTOMATIC_VISUAL)
        assertThat(visuallyOwned.classifierVersion).isEqualTo(ScreenshotClassifier.VERSION)
        assertThat(visuallyOwned.primaryValue).isEqualTo("old value")
        assertPreserved(visuallyOwned, "", folderId = 74)
    }

    private suspend fun insertWithText(
        text: String,
        category: ScreenshotCategory,
        source: CategorySource,
        classifierVersion: Int,
        folderId: Long,
    ): Long {
        val mediaStoreId = nextMediaStoreId++
        val id = dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = mediaStoreId,
                uri = "content://test/$mediaStoreId",
                displayName = "fixture-$mediaStoreId.png",
                relativePath = "Pictures/Screenshots/",
                dateAdded = 1_800_000_000L + mediaStoreId,
                sizeBytes = 2_048,
                width = 1080,
                height = 2400,
                indexState = IndexState.INDEXED,
                category = category,
                categoryConfidence = if (source == CategorySource.MANUAL) 1f else 0.2f,
                categorySource = source,
                classifierVersion = classifierVersion,
                categoryScore = 1f,
                categoryMargin = 0.5f,
                primaryValue = "old value",
                primaryAction = ScreenshotAction.SHARE,
                perceptualHash = "fedcba9876543210",
                blurScore = 38.25f,
                indexedAt = 1_800_000_999L,
                attemptCount = 2,
                lastError = "keep this diagnostic",
                folderId = folderId,
            ),
        )
        dao.putText(ScreenshotTextEntity(id, text))
        return id
    }

    private suspend fun assertPreserved(
        row: ScreenshotEntity,
        text: String,
        folderId: Long,
    ) {
        assertThat(dao.textFor(row.id)).isEqualTo(text)
        assertThat(row.indexState).isEqualTo(IndexState.INDEXED)
        assertThat(row.attemptCount).isEqualTo(2)
        assertThat(row.perceptualHash).isEqualTo("fedcba9876543210")
        assertThat(row.blurScore).isEqualTo(38.25f)
        assertThat(row.indexedAt).isEqualTo(1_800_000_999L)
        assertThat(row.lastError).isEqualTo("keep this diagnostic")
        assertThat(row.folderId).isEqualTo(folderId)
    }

    private suspend fun row(id: Long): ScreenshotEntity = dao.byIds(listOf(id)).single()
}
