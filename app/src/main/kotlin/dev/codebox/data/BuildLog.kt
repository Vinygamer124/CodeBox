package dev.codebox.data

/** Pulls Kotlin / javac / Gradle failures out of a GitHub Actions job log. */
object BuildLog {
    private val timestamp = Regex("^\\d{4}-\\d{2}-\\d{2}T[\\d:.]+Z ?")
    private val ansi = Regex("\u001B\\[[0-9;]*[A-Za-z]")
    private val javac = Regex(".*\\.(java|kt):\\d+(:\\d+)?: error:.*")

    fun clean(raw: String): List<String> = raw.lines().map { ansi.replace(timestamp.replace(it, ""), "") }

    fun errors(lines: List<String>): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < lines.size) {
            val l = lines[i]
            when {
                l.startsWith("e: ") || l.contains("##[error]") || javac.matches(l) ||
                    l.startsWith("FAILURE:") || l.contains("Execution failed for task") ->
                    out.add(l.replace("##[error]", "").trim())
                l.startsWith("* What went wrong:") -> {
                    out.add(l)
                    for (j in 1..3) lines.getOrNull(i + j)?.takeIf { it.isNotBlank() }?.let { out.add(it) }
                }
            }
            i++
        }
        return out.distinct()
    }
}
