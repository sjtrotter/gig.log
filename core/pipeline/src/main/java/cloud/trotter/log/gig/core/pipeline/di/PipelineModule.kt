package cloud.trotter.log.gig.core.pipeline.di

import android.content.Context
import cloud.trotter.log.gig.domain.capture.ReplayMetadataProvider
import cloud.trotter.log.gig.core.pipeline.CachingPlatformAppVersions
import cloud.trotter.log.gig.core.pipeline.PipelineStats
import cloud.trotter.log.gig.core.pipeline.PlatformAppVersions
import cloud.trotter.log.gig.core.pipeline.RecognitionHealthMonitor
import cloud.trotter.log.gig.core.pipeline.ReplayMetadataProviderImpl
import cloud.trotter.log.gig.core.pipeline.RotVisitConfirmations
import cloud.trotter.log.gig.core.pipeline.accessibility.AccessibilityPipeline
import cloud.trotter.log.gig.core.pipeline.census.MatchedSkeletonHold
import cloud.trotter.log.gig.domain.pipeline.RecognitionIncidents
import cloud.trotter.log.gig.domain.pipeline.ScreenReadmission
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class PipelineModule {

    // CaptureBus is bound in :core:data's per-variant CaptureBusModule
    // (debug → DiskCaptureBus, release → NoOpCaptureBus, #346).

    @Binds @Singleton
    abstract fun bindReplayMetadataProvider(impl: ReplayMetadataProviderImpl): ReplayMetadataProvider

    // #1560: Home reads the open recognition incidents from their one owner.
    @Binds @Singleton
    abstract fun bindRecognitionIncidents(impl: RecognitionHealthMonitor): RecognitionIncidents

    // #1573: the monitor tells the matched-skeleton hold of each confirmed rot visit.
    @Binds @Singleton
    abstract fun bindRotVisitConfirmations(impl: MatchedSkeletonHold): RotVisitConfirmations

    // #1056: the effect engine re-admits a platform's screen after a confirmed resume.
    @Binds @Singleton
    abstract fun bindScreenReadmission(impl: AccessibilityPipeline): ScreenReadmission

    companion object {

        /**
         * #937: the observed platform app's `versionName`.
         *
         * The `PackageManager` call is supplied as a lambda so the caching + fail-open logic in
         * [CachingPlatformAppVersions] stays a plain unit test — Android lives only at this DI
         * edge. `getPackageInfo` throws `NameNotFoundException` for an unknown package, which
         * the resolver treats as "unresolvable" and caches negatively.
         */
        @Provides @Singleton
        fun providePlatformAppVersions(
            @ApplicationContext context: Context,
            stats: PipelineStats,
        ): PlatformAppVersions = CachingPlatformAppVersions(
            lookup = { pkg ->
                @Suppress("DEPRECATION") // getPackageInfo(String, Int) — the flags overload is API 33+
                context.packageManager.getPackageInfo(pkg, 0).versionName
            },
            stats = stats,
        )
    }
}
