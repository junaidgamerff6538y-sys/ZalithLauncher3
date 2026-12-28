/*
 * Zalith Launcher 2
 * Copyright (C) 2025-2026 MovTery <movtery228@qq.com> and contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/gpl-3.0.txt>.
 */

package com.movtery.zalithlauncher3.game.launch

import android.content.Context
import com.movtery.zalithlauncher3.R
import com.movtery.zalithlauncher3.coroutine.Task
import com.movtery.zalithlauncher3.coroutine.TaskFlowExecutor
import com.movtery.zalithlauncher3.coroutine.TaskFlowRegistration
import com.movtery.zalithlauncher3.coroutine.TaskFlowType
import com.movtery.zalithlauncher3.coroutine.addTask
import com.movtery.zalithlauncher3.coroutine.buildPhase
import com.movtery.zalithlauncher3.game.account.Account
import com.movtery.zalithlauncher3.game.account.AccountsManager
import com.movtery.zalithlauncher3.game.account.authServerName
import com.movtery.zalithlauncher3.game.account.auth_server.AuthServerHelper
import com.movtery.zalithlauncher3.game.account.isLocalAccount
import com.movtery.zalithlauncher3.game.account.isMicrosoftAccount
import com.movtery.zalithlauncher3.game.account.isReloginRequired
import com.movtery.zalithlauncher3.game.account.microsoft.validateAccessToken
import com.movtery.zalithlauncher3.game.account.refreshMicrosoft
import com.movtery.zalithlauncher3.game.download.game.GameLibDownloader
import com.movtery.zalithlauncher3.game.renderer.RendererInterface
import com.movtery.zalithlauncher3.game.renderer.Renderers
import com.movtery.zalithlauncher3.game.renderer.detectFpeEmulatorMods
import com.movtery.zalithlauncher3.game.renderer.isSfpewConfiguredFor
import com.movtery.zalithlauncher3.game.renderer.loadRenderer
import com.movtery.zalithlauncher3.game.support.lwjgl3ify.patchLwjgl3ifyIfNeeded
import com.movtery.zalithlauncher3.game.version.download.BaseMinecraftDownloader
import com.movtery.zalithlauncher3.game.version.download.DownloadMode
import com.movtery.zalithlauncher3.game.version.download.MinecraftDownloader
import com.movtery.zalithlauncher3.game.version.installed.Version
import com.movtery.zalithlauncher3.game.version.installed.VersionFolders
import com.movtery.zalithlauncher3.game.version.installed.VersionInfoParser
import com.movtery.zalithlauncher3.game.version.installed.hasVulkanBackend
import com.movtery.zalithlauncher3.game.version.installed.utils.isBiggerVer
import com.movtery.zalithlauncher3.game.version.installed.utils.isLowerVer
import com.movtery.zalithlauncher3.game.version.mod.AllModReader
import com.movtery.zalithlauncher3.game.version.mod.isEnabled
import com.movtery.zalithlauncher3.game.versioninfo.models.GameManifest
import com.movtery.zalithlauncher3.ui.activities.runGame
import com.movtery.zalithlauncher3.ui.androidText
import com.movtery.zalithlauncher3.utils.GSON
import com.movtery.zalithlauncher3.utils.network.isNetworkAvailable
import com.movtery.zalithlauncher3.utils.string.getMessageOrToString
import com.movtery.zalithlauncher3.viewmodel.ErrorViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/** 账号凭据已被服务端拒绝 */
private class LaunchReloginRequired(
    val account: Account
) : RuntimeException()

/** 账号校验或刷新失败时抛出 */
private class LaunchCheckFailed(
    val account: Account,
    cause: Throwable
) : RuntimeException(cause)

/** 用户在渲染器不兼容确认框选择取消时抛出 */
private class LaunchRendererDeclined : RuntimeException("Launch declined at renderer compatibility check")


/**
 * 游戏启动器
 */
class GameLaunchFlow(scope: CoroutineScope) {
    private val taskExecutor = TaskFlowExecutor(
        scope = scope,
        registration = TaskFlowRegistration(
            type = TaskFlowType.GAME_LAUNCH,
            title = androidText(R.string.main_launch_game),
            hideable = false,
            onCancel = { cancel() }
        )
    )

    /**
     * 启动游戏
     * @param version 指定版本
     * @param skipAccountRefresh 跳过启动前的账号校验，直接使用现有凭据
     * @param onRendererUnsupported 挂起展示渲染器不兼容确认框，返回是否忽略风险继续启动
     * @param onRendererDeclined 用户在渲染器不兼容确认框选择取消
     */
    fun launch(
        context: Context,
        version: Version,
        skipAccountRefresh: Boolean = false,
        exitActivity: () -> Unit,
        onRendererUnsupported: suspend (RendererInterface, Version) -> Boolean = { _, _ -> true },
        onRendererDeclined: () -> Unit = {},
        onReloginRequired: (Account) -> Unit = {},
        onRefreshFailed: (Account, Throwable) -> Unit = { _, _ -> },
        isRunning: () -> Unit = {},
        onComplete: () -> Unit,
        onError: (ErrorViewModel.ThrowableMessage) -> Unit,
        onCancelled: () -> Unit = {},
    ) {
        if (taskExecutor.isRunning()) {
            //正在启动中，阻止这次启动请求
            isRunning()
            return
        }

        // 没有账号可用，无法启动游戏，按取消处理以释放启动流程状态
        val account = AccountsManager.currentAccountFlow.value ?: run {
            onCancelled()
            return
        }
        var errorReported = false
        val handleError: (ErrorViewModel.ThrowableMessage) -> Unit = { message ->
            if (!errorReported) {
                errorReported = true
                onError(message)
            }
        }

        taskExecutor.executePhasesAsync(
            onStart = {
                taskExecutor.addPhases(
                    listOf(
                        buildLaunchPhases(
                            context = context,
                            version = version,
                            account = account,
                            skipAccountRefresh = skipAccountRefresh,
                            exitActivity = exitActivity,
                            onRendererUnsupported = onRendererUnsupported,
                            onError = handleError
                        )
                    )
                )
            },
            onComplete = onComplete,
            onError = { th ->
                when (th) {
                    is LaunchReloginRequired -> onReloginRequired(th.account)
                    is LaunchCheckFailed -> onRefreshFailed(th.account, th.cause ?: th)
                    is LaunchRendererDeclined -> onRendererDeclined()
                    else -> handleError(
                        ErrorViewModel.ThrowableMessage(
                            title = androidText(R.string.generic_error),
                            message = androidText(th.getMessageOrToString())
                        )
                    )
                }
            },
            onCancel = onCancelled,
        )
    }

    /**
     * 取消当前的启动流程
     */
    fun cancel() {
        taskExecutor.cancel()
    }

    private fun buildLaunchPhases(
        context: Context,
        version: Version,
        account: Account,
        skipAccountRefresh: Boolean,
        exitActivity: () -> Unit,
        onRendererUnsupported: suspend (RendererInterface, Version) -> Boolean,
        onError: (ErrorViewModel.ThrowableMessage) -> Unit
    ): TaskFlowExecutor.TaskPhase {
        //检查是否联网，根据这个条件决定是否校验账号
        //以及，没有联网时，让微软账号、外置账号作为离线账号登录
        val hasNetwork = isNetworkAvailable(context)
        if (!hasNetwork && !account.isLocalAccount()) {
            version.offlineAccountLogin = true
        }

        return buildPhase {
            var launchManifest: GameManifest? = null

            if (hasNetwork && !skipAccountRefresh && AccountsManager.isLaunchCheckNeeded(account)) {
                //账号管理页正在刷新该账号时，直接使用现有凭据启动
                addTask(
                    icon = R.drawable.ic_login,
                    title = androidText(R.string.account_logging_in, account.username),
                    dispatcher = Dispatchers.IO
                ) { task ->
                    try {
                        if (account.isMicrosoftAccount()) {
                            checkMicrosoftAccount(task, account)
                        } else {
                            checkOtherAccount(task, context, account)
                        }
                        AccountsManager.markSessionValidated(account)
                        AccountsManager.suspendSaveAccount(account)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        if (e.isReloginRequired()) throw LaunchReloginRequired(account)
                        throw LaunchCheckFailed(account, e)
                    }
                }
            }

            // 检查游戏环境
            // 扫描模组列表，开启对应功能，并检查渲染器兼容性
            addTask(
                icon = R.drawable.ic_extension_outlined,
                title = androidText(R.string.launch_check_environment),
                dispatcher = Dispatchers.IO
            ) { task ->
                val patchedManifest = checkMods(version)
                checkRendererSupport(
                    version = version,
                    onRendererUnsupported = onRendererUnsupported
                )

                val manifest = patchedManifest ?: VersionInfoParser(version)
                    .setInheriting(skipIfNotExists = true)
                    .build()
                val manifestString = GSON.toJson(manifest)

                launchManifest = manifest
                version.launchManifest = manifestString

                // 如果打了补丁，此处需要重新检索一下依赖库并下载
                patchedManifest?.let {
                    val libDownloader = GameLibDownloader(
                        downloader = BaseMinecraftDownloader(version.getGameHome()),
                        gameJson = manifestString
                    )
                    libDownloader.schedule(task)
                    libDownloader.download(task)
                }
            }

            if (!version.skipGameIntegrityCheck()) {
                //校验并修复游戏文件
                addTask(
                    icon = R.drawable.ic_assignment_filled,
                    title = androidText(R.string.minecraft_download_stat_verify_task),
                    task = createGameDownloadTask(
                        context = context,
                        version = version,
                        jnaManifestProvider = {
                            checkNotNull(launchManifest) { "Launch manifest is not available" }
                        },
                        onError = onError
                    )
                )
            }

            //启动游戏
            addTask(
                icon = R.drawable.ic_rocket_launch_filled,
                title = androidText(R.string.main_launch_game)
            ) { _ ->
                launchManifest?.let { manifest ->
                    version.launchManifest = GSON.toJson(
                        VersionInfoParser(version)
                            .setManifest(manifest)
                            .setInheriting()
                            .build()
                    )
                }
                runGame(context, version, account)
                exitActivity()
            }
        }
    }

    /**
     * 微软账号：向服务端校验缓存的凭据，被拒绝或已临近过期时静默刷新
     */
    private suspend fun checkMicrosoftAccount(task: Task, account: Account) {
        val expired = System.currentTimeMillis() > account.expiresAt - 5 * 60 * 1000
        if (expired || !validateAccessToken(account)) {
            account.refreshMicrosoft(task)
        }
    }

    /**
     * 外置账号：依次尝试 validate 与 refresh，均被服务端拒绝时再用账号密码重新登录
     */
    private suspend fun checkOtherAccount(task: Task, context: Context, account: Account) {
        task.updateMessage(androidText(R.string.account_logging_in, account.username))
        val helper = AuthServerHelper(
            baseUrl = account.otherBaseUrl!!,
            serverName = account.authServerName!!,
            email = account.otherAccount!!,
            password = account.otherPassword!!
        )
        if (!helper.validateOrRefresh(context, account)) {
            helper.passwordLogin(context, account)
        }
    }

    private fun createGameDownloadTask(
        context: Context,
        version: Version,
        jnaManifestProvider: () -> GameManifest,
        onError: (ErrorViewModel.ThrowableMessage) -> Unit
    ): Task {
        return MinecraftDownloader(
            context = context,
            version = version.getVersionInfo()?.minecraftVersion ?: version.getVersionName(),
            customName = version.getVersionName(),
            gameHome = version.getGameHome(),
            mode = DownloadMode.VERIFY_AND_REPAIR,
            jnaManifestProvider = jnaManifestProvider,
            onError = { message ->
                onError(
                    ErrorViewModel.ThrowableMessage(
                        title = androidText(R.string.minecraft_download_failed),
                        message = androidText(message)
                    )
                )
            }
        ).getDownloadTask()
    }

    /**
     * 扫描模组列表并开启对应功能
     * @return 经过补丁的游戏清单，为 null 则表示没什么补丁
     */
    private suspend fun checkMods(version: Version): GameManifest? {
        val modsDir = VersionFolders.MOD.getDir(version.getGameDir())
        val mods = AllModReader(modsDir).readAllLocals()
        version.fpeEmulatorModDetected = detectFpeEmulatorMods(mods)

        if (mods.any { it.id == "touchcontroller" && it.file.isEnabled() }) {
            version.enableTouchProxy = true
        }

        val patched = patchLwjgl3ifyIfNeeded(version, mods)
        return patched
    }

    /**
     * 渲染器兼容性检查
     */
    private suspend fun checkRendererSupport(
        version: Version,
        onRendererUnsupported: suspend (RendererInterface, Version) -> Boolean
    ) {
        val minecraftVersion = version.getVersionInfo()?.minecraftVersion
        val mcVer = minecraftVersion ?: version.getVersionName()

        // 26.2+ ships a Vulkan backend; use the built-in OpenGL wrapper instead of querying Vulkan drivers.
        if (version.hasVulkanBackend()) {
            version.forceOpenGLFallback = true
            val renderer = Renderers.setCurrentRenderer(version.getRenderer())
            version.setRendererInfo(renderer.getRendererName(), isPlugin = false)
            return
        }

        val renderer = Renderers.setCurrentRenderer(version.getRenderer())
        val loaded = loadRenderer(renderer, version)
        // FPE 支持可来自 SFPEW 兼容层，也可来自检测到的 FPE 模拟模组
        val fpeProvided = version.fpeEmulatorModDetected ||
                (loaded.sfpewLayerEnabled ?: isSfpewConfiguredFor(renderer, version))
        val unsupportedMin = loaded.getMinMCVersion()?.let { !fpeProvided && mcVer.isLowerVer(it) } ?: false
        val unsupportedMax = loaded.getMaxMCVersion()?.let { mcVer.isBiggerVer(it) } ?: false

        if ((unsupportedMin || unsupportedMax) && !onRendererUnsupported(renderer, version)) {
            throw LaunchRendererDeclined()
        }
    }
}
