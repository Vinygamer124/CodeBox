package dev.codebox.data

/** One `workflow_dispatch` input of a workflow (what github.com shows in its "Run workflow" form). */
data class WfInput(
    val name: String,
    val description: String,
    val type: String, // string | boolean | choice | number | environment
    val required: Boolean,
    val default: String,
    val options: List<String>
)

/** State of the "Run workflow" form: which workflow, on which branch, and its inputs. */
data class WorkflowForm(
    val workflow: GhWorkflow,
    val ref: String,
    val branches: List<String>,
    val dispatchable: Boolean,
    val inputs: List<WfInput>
)

/**
 * Tiny reader for the part of a workflow file that matters before a manual run: does `on:` contain
 * `workflow_dispatch`, and which `inputs:` does it declare. No YAML library is needed (and none works well on Android).
 */
object WorkflowYaml {
    data class Spec(val dispatch: Boolean, val inputs: List<WfInput>)

    private class Ln(val indent: Int, val text: String)

    private fun stripComment(s: String): String {
        var q = '\u0000'
        for (i in s.indices) {
            val c = s[i]
            if (q != '\u0000') { if (c == q) q = '\u0000'; continue }
            if (c == '"' || c == '\'') { q = c; continue }
            if (c == '#' && (i == 0 || s[i - 1] == ' ' || s[i - 1] == '\t')) return s.substring(0, i)
        }
        return s
    }

    private fun lines(src: String): List<Ln> = src.lineSequence().mapNotNull { raw ->
        val t = stripComment(raw.trimEnd('\r', '\n'))
        if (t.isBlank() || t.trim() == "---") null else Ln(t.length - t.trimStart().length, t.trim())
    }.toList()

    private fun unq(s: String): String {
        val t = s.trim()
        return if (t.length >= 2 && ((t.first() == '"' && t.last() == '"') || (t.first() == '\'' && t.last() == '\''))) t.substring(1, t.length - 1) else t
    }

    /** "key: value" -> key to value (value may be empty). Colons inside quotes or without a following space don't count. */
    private fun splitKey(t: String): Pair<String, String>? {
        var q = '\u0000'
        for (i in t.indices) {
            val c = t[i]
            if (q != '\u0000') { if (c == q) q = '\u0000'; continue }
            if (i == 0 && (c == '"' || c == '\'')) { q = c; continue }
            if (c == ':' && (i == t.length - 1 || t[i + 1] == ' ')) return unq(t.substring(0, i)) to t.substring(i + 1).trim()
        }
        return null
    }

    /** The lines that belong to the key at index [i] (everything indented deeper). */
    private fun child(l: List<Ln>, i: Int): List<Ln> {
        val p = l[i].indent
        var j = i + 1
        while (j < l.size && l[j].indent > p) j++
        return l.subList(i + 1, j)
    }

    fun parse(src: String): Spec {
        val l = lines(src)
        val onIdx = l.indexOfFirst { it.indent == 0 && splitKey(it.text)?.first.let { k -> k == "on" || k == "true" } }
        if (onIdx < 0) return Spec(false, emptyList())
        val rest = splitKey(l[onIdx].text)?.second.orEmpty()
        if (rest.isNotEmpty()) return Spec(Regex("\\bworkflow_dispatch\\b").containsMatchIn(rest), emptyList())
        val body = child(l, onIdx)
        if (body.isEmpty()) return Spec(false, emptyList())
        val ind = body.minOf { it.indent }
        var dispatch = false
        var inputs: List<WfInput> = emptyList()
        for (i in body.indices) {
            val ln = body[i]
            if (ln.indent != ind) continue
            if (ln.text.startsWith("-")) {
                if (ln.text.contains("workflow_dispatch")) dispatch = true
            } else if (splitKey(ln.text)?.first == "workflow_dispatch") {
                dispatch = true
                inputs = inputsOf(child(body, i))
            }
        }
        return Spec(dispatch, inputs)
    }

    private fun inputsOf(wd: List<Ln>): List<WfInput> {
        if (wd.isEmpty()) return emptyList()
        val ind = wd.minOf { it.indent }
        val idx = wd.indexOfFirst { it.indent == ind && splitKey(it.text)?.first == "inputs" }
        if (idx < 0) return emptyList()
        val inb = child(wd, idx)
        if (inb.isEmpty()) return emptyList()
        val ii = inb.minOf { it.indent }
        val out = ArrayList<WfInput>()
        for (k in inb.indices) {
            val ln = inb[k]
            if (ln.indent != ii) continue
            val kv = splitKey(ln.text) ?: continue
            out.add(inputOf(kv.first, child(inb, k)))
        }
        return out
    }

    private fun inputOf(name: String, props: List<Ln>): WfInput {
        var desc = ""
        var req = false
        var def = ""
        var type = ""
        val opts = ArrayList<String>()
        if (props.isNotEmpty()) {
            val pi = props.minOf { it.indent }
            for (k in props.indices) {
                val ln = props[k]
                if (ln.indent != pi) continue
                val kv = splitKey(ln.text) ?: continue
                val v = unq(kv.second)
                when (kv.first) {
                    "description" ->
                        desc = if (Regex("^[|>][+-]?$").matches(v)) child(props, k).joinToString(" ") { it.text } else v
                    "required" -> req = v.equals("true", ignoreCase = true)
                    "default" -> def = v
                    "type" -> type = v.lowercase()
                    "options" ->
                        if (v.startsWith("[")) {
                            v.trim('[', ']').split(',').map { unq(it) }.filter { it.isNotEmpty() }.forEach { opts.add(it) }
                        } else {
                            for (o in child(props, k)) if (o.text.startsWith("-")) opts.add(unq(o.text.removePrefix("-")))
                        }
                }
            }
        }
        if (type.isEmpty()) type = if (opts.isNotEmpty()) "choice" else "string"
        if (type == "choice" && def.isEmpty() && opts.isNotEmpty()) def = opts.first()
        if (type == "boolean") def = if (def.equals("true", ignoreCase = true)) "true" else "false"
        return WfInput(name, desc, type, req, def, opts)
    }
}
