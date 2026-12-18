@file:OptIn(ExperimentalMaterial3Api::class)

package dev.codebox.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import java.io.File

private val SYMBOLS = listOf("Tab" to "  ", "{" to "{", "}" to "}", "(" to "(", ")" to ")", "[" to "[", "]" to "]",
    "\"" to "\"", "'" to "'", ";" to ";", ":" to ":", "<" to "<", ">" to ">", "=" to "=", "/" to "/", "\\" to "\\",
    "$" to "$", "#" to "#", "&" to "&", "|" to "|", "_" to "_", "-" to "-", "+" to "+", "*" to "*")

/** Character offset of the start of 1-based [line] (clamped to the end of the text). */
private fun offsetOfLine(text: String, line: Int): Int {
    var idx = 0
    var l = 1
    while (l < line) {
        val nl = text.indexOf('\n', idx)
        if (nl < 0) return text.length
        idx = nl + 1
        l++
    }
    return idx
}

@Composable
fun EditorScreen(vm: AppViewModel, file: File) {
    var tf by remember(file) { mutableStateOf<TextFieldValue?>(null) }
    var original by remember(file) { mutableStateOf("") }
    var confirmClose by remember { mutableStateOf(false) }
    var wrap by remember { mutableStateOf(false) }
    var findOpen by remember { mutableStateOf(false) }
    var findText by remember { mutableStateOf("") }
    var replText by remember { mutableStateOf("") }
    var gotoDlg by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var fontSize by remember { mutableIntStateOf(13) }
    var info by remember { mutableStateOf("") }

    // undo / redo history (snapshots; a burst of typing is one step)
    val undo = remember(file) { ArrayList<TextFieldValue>() }
    val redo = remember(file) { ArrayList<TextFieldValue>() }
    val lastChange = remember(file) { longArrayOf(0L) }

    val scroll = rememberScrollState()
    val hScroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val lineHeightSp = fontSize + 5
    val lineHeightPx = with(LocalDensity.current) { lineHeightSp.sp.toPx() }

    LaunchedEffect(file) {
        val t = try {
            vm.load(file)
        } catch (e: Exception) {
            vm.snack = "Cannot read ${file.name}: ${e.message}"
            vm.editing = null
            return@LaunchedEffect
        }
        original = t
        tf = TextFieldValue(t)
    }
    val cur = tf
    val dirty = cur != null && cur.text != original

    fun close() { if (dirty) confirmClose = true else vm.editing = null }
    BackHandler { close() }

    fun change(nv: TextFieldValue) {
        val old = tf
        if (old != null && nv.text != old.text) {
            val now = System.currentTimeMillis()
            if (undo.isEmpty() || now - lastChange[0] > 800 || kotlin.math.abs(nv.text.length - old.text.length) > 1) {
                undo.add(old)
                if (undo.size > 200) undo.removeAt(0)
            }
            lastChange[0] = now
            redo.clear()
        }
        tf = nv
    }

    /** Scroll so the line holding [offset] is visible (only meaningful without word wrap). */
    fun reveal(text: String, offset: Int) {
        if (wrap) return
        val line = text.substring(0, offset.coerceIn(0, text.length)).count { it == '\n' }
        scope.launch { scroll.animateScrollTo(maxOf(0, (line * lineHeightPx).toInt() - 160)) }
    }

    fun doUndo() {
        val v = tf ?: return
        if (undo.isEmpty()) return
        redo.add(v)
        tf = undo.removeAt(undo.lastIndex)
    }

    fun doRedo() {
        val v = tf ?: return
        if (redo.isEmpty()) return
        undo.add(v)
        tf = redo.removeAt(redo.lastIndex)
    }

    fun findNext(forward: Boolean = true): Boolean {
        val v = tf ?: return false
        if (findText.isEmpty()) return false
        val t = v.text
        var i: Int
        if (forward) {
            i = t.indexOf(findText, v.selection.max, ignoreCase = true)
            if (i < 0) i = t.indexOf(findText, 0, ignoreCase = true)
        } else {
            val from = maxOf(0, v.selection.min - 1)
            i = t.lastIndexOf(findText, from, ignoreCase = true)
            if (i < 0) i = t.lastIndexOf(findText, t.length, ignoreCase = true)
        }
        if (i < 0) { info = "Not found"; return false }
        tf = TextFieldValue(t, TextRange(i, i + findText.length))
        info = ""
        reveal(t, i)
        return true
    }

    fun replaceOne() {
        val v = tf ?: return
        val s = v.selection
        if (findText.isNotEmpty() && s.length == findText.length && v.text.substring(s.min, s.max).equals(findText, ignoreCase = true)) {
            change(TextFieldValue(v.text.replaceRange(s.min, s.max, replText), TextRange(s.min + replText.length)))
        }
        findNext()
    }

    fun replaceAll() {
        val v = tf ?: return
        if (findText.isEmpty()) return
        val n = Regex(Regex.escape(findText), RegexOption.IGNORE_CASE).findAll(v.text).count()
        if (n == 0) { info = "Not found"; return }
        change(TextFieldValue(v.text.replace(findText, replText, ignoreCase = true), TextRange(0)))
        info = "Replaced $n"
    }

    val sel = cur?.selection?.start ?: 0
    val pos = remember(cur?.text, sel) {
        val t = cur?.text.orEmpty()
        val upTo = t.substring(0, sel.coerceIn(0, t.length))
        val line = upTo.count { it == '\n' } + 1
        val col = upTo.length - (upTo.lastIndexOf('\n') + 1) + 1
        "Ln $line, Col $col"
    }

    val style = TextStyle(
        fontFamily = FontFamily.Monospace, fontSize = fontSize.sp, lineHeight = lineHeightSp.sp,
        color = MaterialTheme.colorScheme.onBackground
    )

    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(file.name, maxLines = 1, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f, fill = false))
                            if (dirty) {
                                Spacer(Modifier.width(8.dp))
                                Icon(Icons.Default.Circle, "Unsaved changes", Modifier.size(8.dp), tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                        Text(pos, style = MaterialTheme.typography.bodySmall)
                    }
                },
                navigationIcon = { IconButton(onClick = { close() }) { Icon(Icons.Default.Close, "Close") } },
                actions = {
                    IconButton(onClick = { doUndo() }, enabled = undo.isNotEmpty() && cur != null) { Icon(Icons.AutoMirrored.Filled.Undo, "Undo") }
                    IconButton(onClick = { doRedo() }, enabled = redo.isNotEmpty() && cur != null) { Icon(Icons.AutoMirrored.Filled.Redo, "Redo") }
                    IconButton(onClick = { findOpen = !findOpen }) { Icon(Icons.Default.Search, "Find") }
                    TextButton(
                        onClick = { tf?.let { vm.saveFile(file, it.text); original = it.text } },
                        enabled = dirty
                    ) { Text("Save") }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text(if (wrap) "Word wrap: on" else "Word wrap: off") }, onClick = { menu = false; wrap = !wrap })
                            DropdownMenuItem(text = { Text("Go to line…") }, onClick = { menu = false; gotoDlg = true })
                            DropdownMenuItem(text = { Text("Bigger text") }, onClick = { menu = false; fontSize = minOf(24, fontSize + 1) })
                            DropdownMenuItem(text = { Text("Smaller text") }, onClick = { menu = false; fontSize = maxOf(9, fontSize - 1) })
                        }
                    }
                }
            )
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            if (cur == null) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            } else {
                if (findOpen) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = findText, onValueChange = { findText = it; info = "" }, singleLine = true,
                                label = { Text("Find") }, modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = { findNext(false) }) { Icon(Icons.Default.KeyboardArrowUp, "Previous match") }
                            IconButton(onClick = { findNext(true) }) { Icon(Icons.Default.KeyboardArrowDown, "Next match") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = replText, onValueChange = { replText = it }, singleLine = true,
                                label = { Text("Replace with") }, modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { replaceOne() }) { Text("Replace") }
                            TextButton(onClick = { replaceAll() }) { Text("All") }
                        }
                        if (info.isNotEmpty()) Text(info, style = MaterialTheme.typography.bodySmall)
                    }
                }
                val lineCount = remember(cur.text) { cur.text.count { it == '\n' } + 1 }
                val gutter = remember(lineCount) { (1..lineCount).joinToString("\n") }
                Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll)) {
                    Row {
                        if (!wrap) Text(
                            gutter,
                            modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 12.dp).widthIn(min = 28.dp),
                            style = style.copy(color = MaterialTheme.colorScheme.outline),
                            textAlign = TextAlign.End
                        )
                        Box(if (wrap) Modifier.weight(1f) else Modifier.weight(1f).horizontalScroll(hScroll)) {
                            BasicTextField(
                                value = cur, onValueChange = { change(it) },
                                textStyle = style,
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                                modifier = (if (wrap) Modifier.fillMaxWidth() else Modifier.widthIn(min = 320.dp))
                                    .padding(top = 12.dp, end = 12.dp, bottom = 64.dp, start = if (wrap) 12.dp else 0.dp)
                            )
                        }
                    }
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
                            change(TextFieldValue(v.text.replaceRange(s, e, ins), TextRange(s + ins.length)))
                        }, label = { Text(label, fontFamily = FontFamily.Monospace) })
                    }
                }
            }
        }
    }

    if (gotoDlg) TextPrompt("Go to line", "Line number", confirm = "Go", onDismiss = { gotoDlg = false }) { input ->
        gotoDlg = false
        val n = input.toIntOrNull()
        val v = tf
        if (n != null && v != null) {
            val off = offsetOfLine(v.text, n.coerceAtLeast(1))
            tf = TextFieldValue(v.text, TextRange(off))
            reveal(v.text, off)
        }
    }

    if (confirmClose) AlertDialog(
        onDismissRequest = { confirmClose = false },
        title = { Text("Unsaved changes") },
        text = { Text("Save your edits to ${file.name} before closing?") },
        confirmButton = {
            TextButton(onClick = { confirmClose = false; tf?.let { vm.saveFile(file, it.text) }; vm.editing = null }) { Text("Save") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { confirmClose = false }) { Text("Cancel") }
                TextButton(onClick = { confirmClose = false; vm.editing = null }) { Text("Discard") }
            }
        }
    )
}
