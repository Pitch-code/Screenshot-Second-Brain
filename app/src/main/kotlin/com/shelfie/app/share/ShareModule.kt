package com.shelfie.app.share

import com.shelfie.core.media.PrivateShareUriFactory
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class ShareModule {
    @Binds
    @Singleton
    abstract fun bindPrivateShareUriFactory(
        factory: FileProviderShareUriFactory,
    ): PrivateShareUriFactory
}
