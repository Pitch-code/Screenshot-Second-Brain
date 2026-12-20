package com.shelfie.core.media

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.classify.ScreenshotClassifier
import com.shelfie.core.database.ShelfieDatabase
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.toDomain
import com.shelfie.core.model.IndexState
import com.shelfie.core.model.ScreenshotAction
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Locks down the Phase 1B classifier -> Room entity -> tile-domain action path. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrimaryActionPersistenceTest {

    private lateinit var database: ShelfieDatabase
    private lateinit var dao: ScreenshotDao

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            ShelfieDatabase::class.java,
        ).allowMainThreadQueries().build()
        dao = database.screenshotDao()
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun `classifier primary action survives persistence and domain mapping for tiles`() = runTest {
        val text = "Your OTP is 482913. Do not share this one-time password."
        val classification = ScreenshotClassifier().classify(text)
        assertThat(classification.primaryAction).isEqualTo(ScreenshotAction.COPY_CODE)

        val id = dao.insertDiscovered(
            ScreenshotEntity(
                mediaStoreId = 42,
                uri = "content://media/external/images/media/42",
                displayName = "Screenshot_42.png",
                relativePath = "Pictures/Screenshots/",
                dateAdded = 1_700_000_000,
                sizeBytes = 1_000,
                width = 1080,
                height = 2400,
            ),
        )
        assertThat(dao.claimForIndexing(id)).isEqualTo(1)
        assertThat(
            dao.saveIndexResult(
                screenshotId = id,
                text = text,
                category = classification.category,
                confidence = classification.confidence.toFloat(),
                categorySource = classification.source,
                categoryScore = classification.rawScore.toFloat(),
                categoryMargin = classification.scoreMargin.toFloat(),
                matchedRuleId = classification.matchedRuleId,
                classifierVersion = classification.classifierVersion,
                primaryValue = classification.primaryValue,
                primaryAction = classification.primaryAction,
                perceptualHash = null,
                blurScore = null,
                indexedAt = 1_700_000_001,
            ),
        ).isTrue()

        val entity = checkNotNull(dao.entityById(id))
        val tileModel = entity.toDomain()

        assertThat(entity.indexState).isEqualTo(IndexState.INDEXED)
        assertThat(entity.primaryAction).isEqualTo(ScreenshotAction.COPY_CODE)
        assertThat(tileModel.primaryAction).isEqualTo(ScreenshotAction.COPY_CODE)
        assertThat(tileModel.primaryValue).isEqualTo("482913")
    }
}
