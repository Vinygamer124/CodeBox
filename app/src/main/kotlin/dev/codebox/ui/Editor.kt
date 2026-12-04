@file:OptIn(ExperimentalMaterial3Api::class)

package dev.codebox.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File

private val SYMBOLS = listOf("⇥" to "  ", "{" to "{", "}" to "}", "(" to "(", ")" to ")", "[" to "[", "]" to "]",
    "\"" to "\"", "'" to "'", ";" to ";", "<" to "<", ">" to ">", "=" to "=", "/" to "/", "$" to "$")

@Composable
fun EditorScreen(vm: AppViewModel, file: File) {
    var tf by remember(file) { mutableStateOf<TextFieldValue?>(null) }
    var original by remember(file) { mutableStateOf("") }
    var confirmClose by remember { mutableStateOf(false) }
    LaunchedEffect(file) {
        val t = vm.load(file)
        original = t
        tf = TextFieldValue(t)
    }
    val cur = tf
    val dirty = cur != null && cur.text != original
    fun close() { if (dirty) confirmClose = true else vm.editing = null }
    BackHandler { close() }

    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = { Text(file.name + if (dirty) " •" else "", maxLines = 1) },
                navigationIcon = { IconButton(onClick = { close() }) { Icon(Icons.Default.Close, "Close") } },
                actions = {
                    TextButton(
                        onClick = { tf?.let { vm.saveFile(file, it.text); original = it.text } },
                        enabled = dirty
                    ) { Text("Save") }
                }
            )
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            if (cur == null) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            } else {
                Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                    BasicTextField(
                        value = cur, onValueChange = { tf = it },
                        textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = MaterialTheme.colorScheme.onBackground),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth().padding(12.dp)
                    )
                }
                Row(
                    Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SYMBOLS.forEach { (label, ins) ->
                        AssistChip(onClick = {
                            val v = tf ?: return@AssistChip
                            val s = v.selection.min
                            val e = v.selection.max
                            tf = TextFieldValue(v.text.replaceRange(s, e, ins), TextRange(s + ins.length))
                        }, label = { Text(label, fontFamily = FontFamily.Monospace) })
                    }
                }
            }
        }
    }

    if (confirmClose) ConfirmDialog("Discard changes?", "Unsaved edits to ${file.name} will be lost.", "Discard",
        onDismiss = { confirmClose = false }) { confirmClose = false; vm.editing = null }
}
