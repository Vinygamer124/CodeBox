package dev.codebox

import android.os.Bundle
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.ui.Alignment
import dev.codebox.ui.DownloadCard
import dev.codebox.ui.RepoSettingsDialog
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.codebox.ui.AppViewModel
import dev.codebox.ui.BusyOverlay
import dev.codebox.ui.CodeBoxTheme
import dev.codebox.ui.EditorScreen
import dev.codebox.ui.HomeScreen
import dev.codebox.ui.LoginScreen
import dev.codebox.ui.StorageDialog
import dev.codebox.ui.McpDialog
import dev.codebox.ui.TermuxSetupDialog
import dev.codebox.ui.Screen
import dev.codebox.ui.WorkScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Bring the Claude connector back after the app was killed.
        try { if (dev.codebox.data.Store(this).mcpEnabled) dev.codebox.data.McpService.start(this) } catch (_: Throwable) { }
        // If the previous run crashed, show the stack trace first instead of crashing again.
        val crashFile = File(filesDir, "crash.txt")
        val crash: String? = try { if (crashFile.exists()) crashFile.readText() else null } catch (e: Throwable) { null }
        setContent {
            CodeBoxTheme {
                var report by remember { mutableStateOf(crash) }
                val r = report
                if (r != null) CrashScreen(r) { crashFile.delete(); report = null } else Root()
            }
        }
    }
}

@Composable
fun Root(vm: AppViewModel = viewModel()) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(Unit) { vm.restoreLastRepo() }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(4000)
        vm.startupOk()
    }
    LaunchedEffect(vm.snack) {
        vm.snack?.let {
            snackbar.showSnackbar(it)
            vm.snack = null
        }
    }
    Box {
        val cur = vm.current
        // WORK without an open repository is only a transient state while closing/renaming: treat it as HOME
        val key = when {
            vm.screen == Screen.WORK && cur != null -> ScreenKey(Screen.WORK, cur.path)
            vm.screen == Screen.WORK -> ScreenKey(Screen.HOME, null)
            else -> ScreenKey(vm.screen, null)
        }
        AnimatedContent(
            targetState = key,
            transitionSpec = {
                val forward = targetState.screen.ordinal > initialState.screen.ordinal ||
                    (targetState.screen == initialState.screen && targetState.repo != initialState.repo)
                if (forward) {
                    (slideInHorizontally(tween(300)) { it / 3 } + fadeIn(tween(300))) togetherWith
                        (slideOutHorizontally(tween(300)) { -it / 5 } + fadeOut(tween(220)))
                } else {
                    (slideInHorizontally(tween(300)) { -it / 5 } + fadeIn(tween(300))) togetherWith
                        (slideOutHorizontally(tween(300)) { it / 3 } + fadeOut(tween(220)))
                }
            },
            label = "screen"
        ) { k ->
            when (k.screen) {
                Screen.LOGIN -> LoginScreen(vm, snackbar)
                Screen.HOME -> HomeScreen(vm, snackbar)
                Screen.WORK -> k.repo?.let { WorkScreen(vm, snackbar, File(it)) }
            }
        }
        AnimatedContent(
            targetState = if (vm.screen == Screen.WORK) vm.editing else null,
            transitionSpec = {
                if (targetState != null) {
                    (slideInVertically(tween(280)) { it / 8 } + fadeIn(tween(280))) togetherWith fadeOut(tween(120))
                } else {
                    fadeIn(tween(1)) togetherWith (slideOutVertically(tween(240)) { it / 8 } + fadeOut(tween(240)))
                }
            },
            label = "editor"
        ) { file -> if (file != null) EditorScreen(vm, file) }
        if (vm.termuxDialog) TermuxSetupDialog(vm)
        if (vm.storageDialog) StorageDialog(vm)
        if (vm.mcpDialog) McpDialog(vm)
        vm.repoSettings?.let { RepoSettingsDialog(vm, it) }
        vm.download?.let {
            DownloadCard(
                it, vm::cancelDownload,
                Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(start = 12.dp, end = 12.dp, bottom = 84.dp)
            )
        }
        vm.busy?.let { BusyOverlay(it, vm.busyProgress, if (vm.busyCancellable) vm::cancelBusy else null) }
    }
}

private data class ScreenKey(val screen: Screen, val repo: String?)

@Composable
fun CrashScreen(text: String, onContinue: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    Column(Modifier.fillMaxSize().statusBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("CodeBox crashed last time", style = androidx.compose.material3.MaterialTheme.typography.titleLarge)
        Text("Copy the text below and send it so it can be fixed.")
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            SelectionContainer { Text(text, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
        }
        OutlinedButton(onClick = { clipboard.setText(AnnotatedString(text)) }, modifier = Modifier.fillMaxWidth()) { Text("Copy error") }
        Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) { Text("Continue") }
    }
}
