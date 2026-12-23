package com.xaxaxax.moonclicker.di

import android.content.Context
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.core.CrashLogManager
import com.xaxaxax.moonclicker.ocr.OcrPack
import com.xaxaxax.moonclicker.ocr.OcrPackInstaller
import com.xaxaxax.moonclicker.permission.PermissionManager
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.shizuku.DisplayReclaimPort
import com.xaxaxax.moonclicker.shizuku.FileDisplayLeaseStore
import com.xaxaxax.moonclicker.shizuku.ManagedDisplayDescriptor
import com.xaxaxax.moonclicker.shizuku.VirtualDisplayReclaimer
import com.xaxaxax.moonclicker.ui.displaydetail.DisplayThumbnailCache
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import com.xaxaxax.moonclicker.shizuku.UserServiceAutoStopper
import com.xaxaxax.moonclicker.shizuku.UserServiceForegroundLease
import com.xaxaxax.moonclicker.shizuku.displayInfoList
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Singleton


@Module
@InstallIn(SingletonComponent::class)
object CoreModule {
    @Provides
    @Singleton
    fun provideShizukuManager(@ApplicationContext context: Context, appSettings: AppSettings, logStore: PersistentLogStore) = ShizukuManager(context, appSettings, logStore)

    @Provides
    @Singleton
    fun provideUserServiceAutoStopper(shizukuManager: ShizukuManager) = UserServiceAutoStopper(
        leases = shizukuManager.leases,
        serviceFlow = shizukuManager.serviceFlow,
        hasActiveDisplays = { service -> service.displayInfoList().any { it.isManaged || it.isMirrorActive } },
        stop = shizukuManager::stopUserService,
    )

    @Provides
    @Singleton
    fun provideUserServiceForegroundLease(shizukuManager: ShizukuManager) =
        UserServiceForegroundLease(shizukuManager.leases)

    @Provides
    @Singleton
    fun providePermissionManager(@ApplicationContext context: Context) = PermissionManager(context)

    @Provides
    @Singleton
    fun provideCrashLogManager(@ApplicationContext context: Context): CrashLogManager =
        CrashLogManager.forContext(context)

    /** 套件必須在 filesDir：`libonnxruntime.so` 放外部儲存會被 linker namespace 拒絕（ADR-0018）。 */
    @Provides
    @Singleton
    fun provideOcrPackInstaller(@ApplicationContext context: Context) = OcrPackInstaller(
        root = File(context.filesDir, "ocr"),
        downloadDir = context.cacheDir,
        pack = OcrPack.forThisProcess(),
        unsupportedAbi = OcrPack.processAbi(),
    )

    @Provides
    @Singleton
    fun provideVirtualDisplayReclaimer(
        @ApplicationContext context: Context,
        shizukuManager: ShizukuManager,
        logStore: PersistentLogStore,
        thumbnailCache: DisplayThumbnailCache,
    ): VirtualDisplayReclaimer = VirtualDisplayReclaimer(
        port = object : DisplayReclaimPort {
            override suspend fun listDisplays(): List<ManagedDisplayDescriptor> =
                shizukuManager.withService { service ->
                    service.displayInfoList().map { info ->
                        ManagedDisplayDescriptor(
                            displayId = info.displayId,
                            name = info.name ?: "Display ${info.displayId}",
                            isPhysical = info.isPhysical,
                            isManaged = info.isManaged,
                            isMirrorActive = info.isMirrorActive,
                        )
                    }
                }.getOrDefault(emptyList())

            override suspend fun activeDisplayIds(): Set<Int> = emptySet()

            override suspend fun destroyVirtualDisplay(displayId: Int): Boolean =
                shizukuManager.withService { service -> service.destroyVirtualDisplay(displayId) }.getOrDefault(false)

            override suspend fun releaseDisplayMirror(displayId: Int): Boolean =
                shizukuManager.withService { service -> service.releaseDisplayMirror(displayId) }.getOrDefault(false)
        },
        leaseStore = FileDisplayLeaseStore(File(context.filesDir, "display_leases.json")),
        logStore = logStore,
        onDisplayCleaned = { displayId -> thumbnailCache.remove(displayId) },
    )
}
