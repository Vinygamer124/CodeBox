package dev.codebox

import android.os.Bundle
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
import dev.codebox.ui.TermuxSetupDialog
import dev.codebox.ui.Screen
import dev.codebox.ui.WorkScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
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
        when (vm.screen) {
            Screen.LOGIN -> LoginScreen(vm, snackbar)
            Screen.HOME -> HomeScreen(vm, snackbar)
            Screen.WORK -> WorkScreen(vm, snackbar)
        }
        val f = vm.editing
        if (vm.screen == Screen.WORK && f != null) EditorScreen(vm, f)
        if (vm.termuxDialog) TermuxSetupDialog(vm)
        if (vm.storageDialog) StorageDialog(vm)
        vm.busy?.let { BusyOverlay(it) }
    }
}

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
