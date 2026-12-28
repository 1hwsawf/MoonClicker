package com.xaxaxax.moonclicker

import android.content.Intent
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.xaxaxax.moonclicker.ui.about.AboutScreen
import com.xaxaxax.moonclicker.ui.permission.HealthCheckScreen
import com.xaxaxax.moonclicker.ui.developer.DeveloperOptionsScreen
import com.xaxaxax.moonclicker.ui.displaydetail.FullscreenDisplayActivity
import com.xaxaxax.moonclicker.ui.displays.DisplaysScreen
import com.xaxaxax.moonclicker.ui.scriptdetail.ScriptDetailScreen
import com.xaxaxax.moonclicker.ui.scripts.ScriptsScreen
import com.xaxaxax.moonclicker.ui.setting.SettingsCategory
import com.xaxaxax.moonclicker.ui.setting.SettingsCategoryScreen
import com.xaxaxax.moonclicker.ui.setting.SettingsScreen

@Composable
fun MoonClickerNavGraph(
    startDestination: Any = ScriptsRoute,
    navTarget: String? = null,
    onNavTargetOpened: () -> Unit = {},
    /** 設定頁有待處理的事（目前只有新版本）。 */
    settingsBadge: Boolean = false,
) {
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination
    val context = LocalContext.current

    fun isOnSettingsSubRoute(): Boolean = currentDestination?.hierarchy?.any {
        it.hasRoute(SettingsSubRoute::class) ||
            it.hasRoute(AboutRoute::class) ||
            it.hasRoute(HealthCheckRoute::class) ||
            it.hasRoute(DeveloperOptionsRoute::class)
    } == true

    /** Shared by the navigation bar and the notification deep link below. */
    fun navigateToTopLevel(route: Any) {
        if (currentDestination?.hasRoute(route::class) == true) {
            return
        }
        val onSettingsSub = isOnSettingsSubRoute()
        val leavingSettings = onSettingsSub || currentDestination?.hasRoute(SettingsRoute::class) == true
        val startDestId = navController.graph.findStartDestination().id

        if (route == SettingsRoute) {
            if (onSettingsSub && navController.popBackStack(SettingsRoute, inclusive = false)) {
                return
            }
            if (navController.popBackStack(SettingsRoute, inclusive = false)) {
                return
            }
            navController.navigate(SettingsRoute) {
                popUpTo(startDestId) {
                    inclusive = false
                    saveState = true
                }
                launchSingleTop = true
                restoreState = false
            }
            return
        }

        // 目标顶层页（脚本/显示器）已在栈中时直接弹出到目标页，彻底避免 mixed saveState/restoreState 卡在设置页
        if (navController.popBackStack(route, inclusive = false)) {
            return
        }
        navController.navigate(route) {
            popUpTo(startDestId) {
                inclusive = false
                saveState = !leavingSettings
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    // Deep link from a notification: script status opens Scripts, "update downloaded" opens Settings.
    LaunchedEffect(navTarget) {
        val route = when (navTarget) {
            NAV_TARGET_SCRIPTS -> ScriptsRoute
            NAV_TARGET_SETTINGS -> SettingsRoute
            else -> return@LaunchedEffect
        }
        navigateToTopLevel(route)
        onNavTargetOpened()
    }

    val isDetailScreen = currentDestination?.hierarchy?.any {
        it.hasRoute(DisplayDetailRoute::class) || it.hasRoute(ScriptDetailRoute::class)
    } == true

    val layoutType = if (isDetailScreen) {
        NavigationSuiteType.None
    } else {
        NavigationSuiteScaffoldDefaults.calculateFromAdaptiveInfo(
            currentWindowAdaptiveInfo()
        )
    }

    NavigationSuiteScaffold(
        layoutType = layoutType,
        navigationSuiteItems = {
            TopLevelDestination.entries.forEach { destination ->
                val isSelected = currentDestination?.hierarchy?.any {
                    it.hasRoute(destination.route::class)
                } == true || (destination == TopLevelDestination.SETTINGS && isOnSettingsSubRoute())
                item(
                    icon = {
                        BadgedBox(
                            badge = { if (destination == TopLevelDestination.SETTINGS && settingsBadge) Badge() },
                        ) {
                            Icon(destination.icon, contentDescription = stringResource(destination.labelRes))
                        }
                    },
                    label = { Text(stringResource(destination.labelRes)) },
                    selected = isSelected,
                    onClick = { navigateToTopLevel(destination.route) }
                )
            }
        }
    ) {

        NavHost(
            navController = navController,
            startDestination = startDestination
        ) {
            // --- DISPLAYS 群組 ---
            composable<DisplaysRoute> {
                DisplaysScreen(
                    onNavigateToDetail = { id ->
                        navController.navigate(DisplayDetailRoute(id))
                    }
                )
            }
            composable<DisplayDetailRoute> { backStackEntry ->
                val detail = backStackEntry.toRoute<DisplayDetailRoute>()

               val context = LocalContext.current
               LaunchedEffect(detail.id) {
                   context.startActivity(
                       Intent(context, FullscreenDisplayActivity::class.java).apply {
                           putExtra("displayId", detail.id.toIntOrNull() ?: -1)
                       }
                   )
                   navController.popBackStack()
               }
            }

            // --- SCRIPTS 群組 ---
            composable<ScriptsRoute> {
                ScriptsScreen(
                    onNavigateToDetail = { id ->
                        navController.navigate(ScriptDetailRoute(id))
                    }
                )
            }
            composable<ScriptDetailRoute> {
                ScriptDetailScreen(onNavigateBack = { navController.popBackStack() })
            }

            // --- SETTINGS 群組 ---
            composable<SettingsRoute> {
                SettingsScreen(
                    onNavigateToCategory = { category ->
                        navController.navigate(SettingsSubRoute(category.name))
                    },
                    onNavigateToHealthCheck = { navController.navigate(HealthCheckRoute) },
                    onNavigateToAbout = { navController.navigate(AboutRoute) },
                    onNavigateToDeveloperOptions = { navController.navigate(DeveloperOptionsRoute) },
                )
            }
            composable<SettingsSubRoute> { backStackEntry ->
                val subRoute = backStackEntry.toRoute<SettingsSubRoute>()
                SettingsCategoryScreen(
                    category = SettingsCategory.fromRouteName(subRoute.category),
                    onNavigateBack = { navController.popBackStack() },
                    onNavigateToHealthCheck = { navController.navigate(HealthCheckRoute) },
                )
            }
            composable<HealthCheckRoute> {
                HealthCheckScreen(onNavigateBack = { navController.popBackStack() })
            }
            composable<AboutRoute> {
                AboutScreen(onNavigateBack = { navController.popBackStack() })
            }
            composable<DeveloperOptionsRoute> {
                DeveloperOptionsScreen(onNavigateBack = { navController.popBackStack() })
            }
        }
    }
}
