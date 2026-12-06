package com.aistudio.mediatool.navigation

import android.net.Uri
import androidx.navigation.NavType
import androidx.navigation.navArgument
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.aistudio.mediatool.ui.components.LocalRecentToolNavigator
import com.aistudio.mediatool.ui.screens.*

@Composable
fun AppNavigation() {
    val navController = rememberNavController()

    CompositionLocalProvider(
        LocalRecentToolNavigator provides { route ->
            navController.navigate(route) {
                launchSingleTop = true
            }
        },
    ) {
    NavHost(navController = navController, startDestination = Route.Main.path) {
        composable(Route.Main.path) {
            MainScreen(
                onNavigateToRecord = { navController.navigate(Route.Record.path) },
                onNavigateToTrim = { navController.navigate(Route.Trim.path) },
                onNavigateToJoin = { navController.navigate(Route.Join.path) },
                onNavigateToMix = { navController.navigate(Route.Mix.path) },
                onNavigateToImg2Vid = { navController.navigate(Route.Img2Vid.path) },
                onNavigateToSub = { navController.navigate(Route.Sub.path) },
                onNavigateToStem = { navController.navigate(Route.Stem.path) },
                onNavigateToVoiceCleanup = { navController.navigate(Route.VoiceCleanup.path) },
                onNavigateToSpatialSoundstage = { navController.navigate(Route.SpatialSoundstage.path) },
                onNavigateToAudioAnalyzer = { navController.navigate(Route.AudioAnalyzer.path) },
                onNavigateToOther = { navController.navigate(Route.Other.path) },
                onNavigateToSettings = { navController.navigate(Route.Settings.path) },
            )
        }
        composable(Route.Record.path) { RecordScreen(navController = navController) }
        composable(Route.Trim.path) { TrimScreen(navController = navController) }
        composable(Route.Join.path) { JoinScreen(navController = navController) }
        composable(Route.Mix.path) { MixScreen(navController = navController) }
        composable(Route.Img2Vid.path) { Img2VidScreen(navController = navController) }
        composable(Route.Sub.path) { SubScreen(navController = navController) }
        composable(Route.Stem.path) {
            StemScreen(onNavigateBack = { navController.popBackStack() },
                onAnalyze = { navController.navigate(Route.AudioAnalyzer.forSources(it)) })
        }
        composable(Route.VoiceCleanup.path) {
            VoiceCleanupScreen(onNavigateBack = { navController.popBackStack() },
                onAnalyze = { first, second -> navController.navigate(Route.AudioAnalyzer.forSources(first, second)) })
        }
        composable(Route.SpatialSoundstage.path) {
            SpatialSoundstageScreen(onNavigateBack = { navController.popBackStack() },
                onAnalyze = { navController.navigate(Route.AudioAnalyzer.forSources(it)) })
        }
        composable(
            Route.AudioAnalyzer.path + "?source={source}&comparison={comparison}",
            arguments = listOf(
                navArgument("source") { type = NavType.StringType; nullable = true; defaultValue = null },
                navArgument("comparison") { type = NavType.StringType; nullable = true; defaultValue = null },
            ),
        ) { entry ->
            AudioAnalyzerScreen(onNavigateBack = { navController.popBackStack() },
                initialSource = entry.arguments?.getString("source")?.let(Uri::parse),
                initialComparison = entry.arguments?.getString("comparison")?.let(Uri::parse))
        }
        composable(Route.Other.path) { OtherScreen(navController = navController) }
        composable(Route.Settings.path) { SettingsScreen(navController = navController) }
    }
    }
}
