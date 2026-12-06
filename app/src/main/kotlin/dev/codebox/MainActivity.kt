package dev.codebox

import android.os.Bundle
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
        setContent { CodeBoxTheme { Root() } }
    }
}

@Composable
fun Root(vm: AppViewModel = viewModel()) {
    val snackbar = remember { SnackbarHostState() }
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
