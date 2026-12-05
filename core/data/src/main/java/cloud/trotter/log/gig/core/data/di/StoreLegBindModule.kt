package cloud.trotter.log.gig.core.data.di

import cloud.trotter.log.gig.core.data.location.StoreLegRepository
import cloud.trotter.log.gig.domain.location.StoreLegLookup
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** #1729: the store distance lookup the side-effect engine's store-leg evaluation asks. */
@Module
@InstallIn(SingletonComponent::class)
abstract class StoreLegBindModule {

    @Binds
    @Singleton
    abstract fun bindStoreLegLookup(impl: StoreLegRepository): StoreLegLookup
}
