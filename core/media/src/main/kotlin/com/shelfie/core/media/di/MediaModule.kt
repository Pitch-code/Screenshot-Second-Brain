package com.shelfie.core.media.di

import com.shelfie.core.classify.EntityExtractor
import com.shelfie.core.classify.ScreenshotClassifier
import com.shelfie.core.media.AndroidMediaStoreRequestFactory
import com.shelfie.core.media.AndroidReminderWorkOperations
import com.shelfie.core.media.ContentDigestService
import com.shelfie.core.media.LocalSha256ContentDigestService
import com.shelfie.core.media.MediaStoreRequestFactory
import com.shelfie.core.media.PickerFileDeletionBoundary
import com.shelfie.core.media.PickerOriginalStore
import com.shelfie.core.media.ReminderWorkOperations
import com.shelfie.core.media.ThumbnailPickerFileDeletionBoundary
import com.shelfie.core.media.backup.OrganizationBackupManager
import com.shelfie.core.media.backup.OrganizationRestoreRecovery
import com.shelfie.core.ocr.ThumbnailStore
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object MediaModule {

    @Provides
    @Singleton
    fun provideScreenshotClassifier(): ScreenshotClassifier =
        ScreenshotClassifier(extractor = EntityExtractor)

    @Provides
    @Singleton
    fun provideContentDigestService(
        service: LocalSha256ContentDigestService,
    ): ContentDigestService = service

    @Provides
    @Singleton
    fun provideMediaStoreRequestFactory(
        factory: AndroidMediaStoreRequestFactory,
    ): MediaStoreRequestFactory = factory

    @Provides
    @Singleton
    fun provideReminderWorkOperations(
        operations: AndroidReminderWorkOperations,
    ): ReminderWorkOperations = operations

    @Provides
    @Singleton
    fun provideOrganizationRestoreRecovery(
        manager: OrganizationBackupManager,
    ): OrganizationRestoreRecovery = manager

    @Provides
    @Singleton
    fun providePickerFileDeletionBoundary(
        thumbnailStore: ThumbnailStore,
        originalStore: PickerOriginalStore,
    ): PickerFileDeletionBoundary =
        ThumbnailPickerFileDeletionBoundary(thumbnailStore, originalStore)
}
