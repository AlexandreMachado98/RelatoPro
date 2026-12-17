package com.relatopro.app

import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.hilt.navigation.compose.hiltViewModel
import com.relatopro.app.ui.screens.dashboard.DashboardScreen
import com.relatopro.app.ui.screens.fieldmode.FieldModeScreen
import com.relatopro.app.ui.screens.templatebuilder.TemplateBuilderScreen
import com.relatopro.app.ui.theme.RelatoProTheme
import dagger.hilt.android.AndroidEntryPoint

import com.relatopro.app.ui.screens.myreports.MyReportsScreen
import androidx.navigation.NavType
import androidx.navigation.navArgument
import com.relatopro.app.ui.screens.dashboard.DashboardViewModel
import com.relatopro.app.ui.screens.templatebuilder.TemplateBuilderViewModel

import com.relatopro.app.ui.screens.auth.SplashScreen
import com.relatopro.app.ui.screens.auth.LoginScreen
import com.relatopro.app.ui.screens.dashboard.IndicatorsScreen
import com.relatopro.app.ui.screens.settings.*

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.relatopro.app.ui.theme.ThemeManager.init(this)

        // Atualização automática: enquanto o app está aberto, procura versão nova (no máximo a cada
        // 30 min) e, se houver, baixa e instala sozinho.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    com.relatopro.app.update.AppUpdater.checkAutomatically(this@MainActivity)
                    delay(5 * 60 * 1000L)
                }
            }
        }
        setContent {
            val themeMode by com.relatopro.app.ui.theme.ThemeManager.themeMode.collectAsState()

            RelatoProTheme(themeMode = themeMode) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    com.relatopro.app.update.AutoUpdateDialog()

                    val navController = rememberNavController()
                    
                    val handleLogout: () -> Unit = {
                        navController.navigate("login") {
                            popUpTo(0) { inclusive = true }
                            launchSingleTop = true
                        }
                    }

                    com.relatopro.app.ui.screens.MainAppScreen(
                        navController = navController,
                        onLogout = handleLogout
                    ) {
                        NavHost(
                            navController = navController,
                            startDestination = "splash",
                            enterTransition = {
                                androidx.compose.animation.fadeIn(animationSpec = androidx.compose.animation.core.tween(220)) +
                                androidx.compose.animation.slideInHorizontally(animationSpec = androidx.compose.animation.core.tween(240)) { width -> width / 4 }
                            },
                            exitTransition = {
                                androidx.compose.animation.fadeOut(animationSpec = androidx.compose.animation.core.tween(180)) +
                                androidx.compose.animation.slideOutHorizontally(animationSpec = androidx.compose.animation.core.tween(240)) { width -> -width / 4 }
                            },
                            popEnterTransition = {
                                androidx.compose.animation.fadeIn(animationSpec = androidx.compose.animation.core.tween(220)) +
                                androidx.compose.animation.slideInHorizontally(animationSpec = androidx.compose.animation.core.tween(240)) { width -> -width / 4 }
                            },
                            popExitTransition = {
                                androidx.compose.animation.fadeOut(animationSpec = androidx.compose.animation.core.tween(180)) +
                                androidx.compose.animation.slideOutHorizontally(animationSpec = androidx.compose.animation.core.tween(240)) { width -> width / 4 }
                            }
                        ) {
                            composable("splash") {
                                SplashScreen(
                                    onNavigateToDashboard = {
                                        navController.navigate("dashboard") {
                                            popUpTo("splash") { inclusive = true }
                                        }
                                    },
                                    onNavigateToLogin = {
                                        navController.navigate("login") {
                                            popUpTo("splash") { inclusive = true }
                                        }
                                    }
                                )
                            }
                            composable("login") {
                                LoginScreen(
                                    onNavigateToDashboard = {
                                        navController.navigate("dashboard") {
                                            popUpTo("login") { inclusive = true }
                                        }
                                    }
                                )
                            }
                            composable("dashboard") {
                                val viewModel = hiltViewModel<DashboardViewModel>()
                                DashboardScreen(
                                    viewModel = viewModel,
                                    onNavigateToChecklists = { navController.navigate("checklists") },
                                    onNavigateToFieldMode = { templateId, reportId ->
                                        if (reportId != null && reportId > 0) {
                                            navController.navigate("field_mode/$templateId?reportId=$reportId")
                                        } else {
                                            navController.navigate("field_mode/$templateId")
                                        }
                                    },
                                    onNavigateToMyReports = { navController.navigate("my_reports") },
                                    onNavigateToIndicators = { navController.navigate("indicators") },
                                    onNavigateToCompanies = { navController.navigate("companies") },
                                    onNavigateToNewChecklist = { navController.navigate("template_builder?templateId=0") }
                                )
                            }
                            composable("checklists") {
                                val viewModel = hiltViewModel<com.relatopro.app.ui.screens.checklists.ChecklistsViewModel>()
                                com.relatopro.app.ui.screens.checklists.ChecklistsScreen(
                                    viewModel = viewModel,
                                    onNavigateBack = { navController.popBackStack() },
                                    onNavigateToCreate = { navController.navigate("template_builder?templateId=0") },
                                    onNavigateToEdit = { templateId -> navController.navigate("template_builder?templateId=$templateId") },
                                    onNavigateToStartReport = { templateId -> navController.navigate("field_mode/$templateId") },
                                    onNavigateToSmartImport = { navController.navigate("smart_import") }
                                )
                            }
                            composable("smart_import") {
                                val viewModel = hiltViewModel<com.relatopro.app.ui.screens.importer.SmartImportViewModel>()
                                com.relatopro.app.ui.screens.importer.SmartImportScreen(
                                    viewModel = viewModel,
                                    onNavigateBack = { navController.popBackStack() },
                                    onStartReportWithTemplate = { templateId ->
                                        navController.navigate("field_mode/$templateId")
                                    },
                                    onNavigateToTemplates = {
                                        navController.navigate("checklists") {
                                            popUpTo("checklists") { inclusive = true }
                                        }
                                    }
                                )
                            }
                            composable("companies") {
                                val viewModel = hiltViewModel<com.relatopro.app.ui.screens.companies.CompaniesViewModel>()
                                com.relatopro.app.ui.screens.companies.CompaniesScreen(
                                    viewModel = viewModel,
                                    onNavigateBack = { navController.popBackStack() }
                                )
                            }
                            composable(
                                route = "template_builder?templateId={templateId}",
                                arguments = listOf(navArgument("templateId") { type = NavType.LongType; defaultValue = 0L })
                            ) { backStackEntry ->
                                val templateId = backStackEntry.arguments?.getLong("templateId") ?: 0L
                                val viewModel = hiltViewModel<TemplateBuilderViewModel>()
                                TemplateBuilderScreen(
                                    templateId = templateId,
                                    viewModel = viewModel,
                                    onNavigateBack = { navController.popBackStack() }
                                )
                            }
                            composable(
                                route = "field_mode/{templateId}?reportId={reportId}",
                                arguments = listOf(
                                    navArgument("templateId") { type = NavType.LongType },
                                    navArgument("reportId") { type = NavType.LongType; defaultValue = 0L }
                                )
                            ) { backStackEntry ->
                                val templateId = backStackEntry.arguments?.getLong("templateId") ?: 1L
                                val reportId = backStackEntry.arguments?.getLong("reportId") ?: 0L
                                FieldModeScreen(
                                    templateId = templateId,
                                    reportId = reportId,
                                    viewModel = hiltViewModel(),
                                    onNavigateBack = { navController.popBackStack() }
                                )
                            }
                            composable("indicators") {
                                val viewModel = hiltViewModel<com.relatopro.app.ui.screens.dashboard.IndicatorsViewModel>()
                                IndicatorsScreen(
                                    viewModel = viewModel,
                                    onNavigateBack = { navController.popBackStack() }
                                )
                            }
                            composable(
                                route = "my_reports?filter={filter}",
                                arguments = listOf(navArgument("filter") { type = NavType.StringType; defaultValue = "Todos" })
                            ) { backStackEntry ->
                                val filter = backStackEntry.arguments?.getString("filter") ?: "Todos"
                                MyReportsScreen(
                                    viewModel = hiltViewModel(),
                                    initialFilter = filter,
                                    onNavigateBack = { navController.popBackStack() },
                                    onNavigateToEditDraft = { templateId, reportId ->
                                        navController.navigate("field_mode/$templateId?reportId=$reportId")
                                    }
                                )
                            }
                            composable("history") {
                                com.relatopro.app.ui.screens.history.HistoryScreen(
                                    onNavigateBack = { navController.popBackStack() }
                                )
                            }
                            composable("profile") {
                                ProfileScreen(
                                    onNavigateBack = { navController.popBackStack() },
                                    onLogout = handleLogout
                                )
                            }
                            composable("settings") {
                                SettingsScreen(
                                    onNavigateBack = { navController.popBackStack() },
                                    onNavigateToProfile = { navController.navigate("profile") },
                                    onLogout = handleLogout
                                )
                            }
                            composable("help") {
                                HelpScreen(onNavigateBack = { navController.popBackStack() })
                            }
                        }
                    }
                }
            }
        }
    }
}
