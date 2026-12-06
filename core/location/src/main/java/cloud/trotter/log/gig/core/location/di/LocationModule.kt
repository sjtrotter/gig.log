package cloud.trotter.log.gig.core.location.di

import cloud.trotter.log.gig.core.location.AndroidStoreGeocoder
import cloud.trotter.log.gig.core.location.FusedLocationDataSource
import cloud.trotter.log.gig.core.location.LocationDataSource
import cloud.trotter.log.gig.domain.location.StoreGeocoder
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class LocationModule {

    @Binds
    @Singleton
    abstract fun bindLocationDataSource(
        impl: FusedLocationDataSource
    ): LocationDataSource

    /** #1729: the store distance lookup's address lookup (Android's Geocoder). */
    @Binds
    @Singleton
    abstract fun bindStoreGeocoder(
        impl: AndroidStoreGeocoder
    ): StoreGeocoder
}
